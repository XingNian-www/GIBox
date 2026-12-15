// Standalone Linux test of production Vulkan dispatch + CPU repair. See tools/test_vk_astc.py.
#include "core.hpp"
#include "vk_astc_encode.hpp"
#include <astcenc.h>
#include <chrono>
#include <iostream>
#include <future>
#include <memory>
#include <stdexcept>

#if !GIBOX_HAS_VULKAN_ASTC
#error Vulkan headers required for this test
#endif

namespace {
using namespace ms;
using Use = TextureUse;
using Q = AstcQuality;
struct Thresholds { unsigned alpha,rgb,rms; };
Thresholds thresholds(Use use,Q quality) {
    constexpr Thresholds ui[]={{5,64,8},{8,80,12},{12,96,16}};
    constexpr Thresholds color[]={{0,64,8},{2,80,12},{4,96,16}};
    constexpr Thresholds normal[]={{0,4,4},{0,8,8},{0,12,12}};
    return (use==Use::Ui ? ui : use==Use::Normal ? normal : color)[unsigned(quality)];
}
using Storage = TextureStorage;
using Color = TextureColor;
using std::to_string;

void check(bool ok, const std::string& msg) {
    if (!ok) throw std::runtime_error(msg);
}

struct Level {
    unsigned w, h;
    size_t src, dst, size;
};

Storage format(Use use) { return use == Use::Color ? Storage::Astc6x6 : Storage::Astc4x4; }
unsigned side(Use use) { return use == Use::Color ? 6 : 4; }

std::vector<Level> layout(const Texture& t, Use use) {
    std::vector<Level> levels;
    unsigned w = t.w, h = t.h;
    size_t src = 0, dst = 0;
    for (unsigned i = 0; i < t.mips; ++i) {
        size_t size = textureLevelBytes(w, h, format(use));
        levels.push_back({w, h, src, dst, size});
        src += size_t(w) * h * 4;
        dst += size;
        w = std::max(1u, w / 2);
        h = std::max(1u, h / 2);
    }
    check(src == t.pixels.size(), "bad fixture length");
    return levels;
}

template<class Pixel>
Texture fixture(unsigned w, unsigned h, Color color, bool mips, Pixel pixel) {
    unsigned count = mips ? textureMipCount(w, h) : 1;
    Texture t{w, h, Bytes(textureBytes(w, h, count)), count, color};
    auto levels = layout(t, Use::Color);
    for (unsigned i = 0; i < count; ++i) {
        auto l = levels[i];
        for (unsigned y = 0; y < l.h; ++y) for (unsigned x = 0; x < l.w; ++x) {
            auto* p = t.pixels.data() + l.src + (size_t(y) * l.w + x) * 4;
            if (!i) {
                pixel(x, y, p);
                continue;
            }
            auto prev = levels[i - 1];
            for (unsigned c = 0; c < 4; ++c) {
                int sum = 0;
                for (unsigned j = 0; j < 2; ++j) for (unsigned k = 0; k < 2; ++k) {
                    size_t pos = size_t(std::min(2*y+j, prev.h-1)) * prev.w + std::min(2*x+k, prev.w-1);
                    sum += t.pixels[prev.src + pos*4 + c];
                }
                p[c] = sum / 4;
            }
        }
    }
    return t;
}

// Independent oracle for every decoded texel. For raw GPU batches ignore only the listed
// rejected blocks. Final encodeAstc results have no exclusions, even in the smallest mips.
void verify(const Texture& t, Use use, const Bytes& data, const std::vector<GpuAstcResult>* raw = nullptr, Q quality = Q::High) {
    auto limits=thresholds(use,quality);
    astcenc_config cfg{};
    auto profile = t.color == Color::Srgb ? ASTCENC_PRF_LDR_SRGB : ASTCENC_PRF_LDR;
    unsigned b = side(use);
    check(astcenc_config_init(profile, b, b, 1, ASTCENC_PRE_FAST, ASTCENC_FLG_DECOMPRESS_ONLY, &cfg)
          == ASTCENC_SUCCESS, "Arm config");
    astcenc_context* ptr = nullptr;
    check(astcenc_context_alloc(&cfg, 1, &ptr, nullptr) == ASTCENC_SUCCESS, "Arm context");
    std::unique_ptr<astcenc_context, decltype(&astcenc_context_free)> ctx(ptr, astcenc_context_free);
    constexpr astcenc_swizzle swz{ASTCENC_SWZ_R, ASTCENC_SWZ_G, ASTCENC_SWZ_B, ASTCENC_SWZ_A};
    auto levels = layout(t, use);
    check(data.size() == levels.back().dst + levels.back().size, "bad ASTC chain length");
    for (unsigned i = 0; i < t.mips; ++i) {
        auto l = levels[i];
        std::string where = "mip " + to_string(i) + " ";
        Bytes decoded(size_t(l.w) * l.h * 4);
        void* slice = decoded.data();
        astcenc_image out{l.w, l.h, 1, ASTCENC_TYPE_U8, &slice};
        check(astcenc_decompress_image(ctx.get(), data.data()+l.dst, l.size, &out, &swz, 0) == ASTCENC_SUCCESS
              && astcenc_decompress_reset(ctx.get()) == ASTCENC_SUCCESS, where + "Arm decode");
        unsigned cols = (l.w+b-1)/b, rows = (l.h+b-1)/b;
        Bytes rejected(cols * rows);
        if (raw) {
            const auto& r = raw->at(i);
            check(r.ok && r.rejectedCount == r.rejected.size(), where + "incomplete reject list");
            for (auto packed : r.rejected) {
                unsigned x = packed & 65535, y = packed >> 16;
                check(x < cols && y < rows && !rejected[y*cols+x], where + "bad reject coordinate");
                rejected[y*cols+x] = 1;
            }
        }
        uint64_t sse = 0;
        for (unsigned y = 0; y < l.h; ++y) for (unsigned x = 0; x < l.w; ++x) {
            if (rejected[(y/b)*cols+x/b]) continue;
            for (unsigned c = 0; c < 4; ++c) {
                size_t pos = (size_t(y)*l.w+x)*4+c;
                int diff = int(t.pixels[l.src+pos]) - int(decoded[pos]);
                int limit = c == 3 ? limits.alpha : limits.rgb;
                if (c == 3) {
                    auto alphaClass=[](unsigned a){return a==0 ? 0 : a<128 ? 1 : a<255 ? 2 : 3;};
                    check(alphaClass(t.pixels[l.src+pos])==alphaClass(decoded[pos]), where+"alpha class changed");
                }
                if (std::abs(diff) > limit) throw std::runtime_error(where + "pixel " + to_string(x) + ","
                    + to_string(y) + " channel " + to_string(c) + " expected " + to_string(t.pixels[l.src+pos])
                    + " got " + to_string(decoded[pos]) + " limit " + to_string(limit));
                if (c < 3) sse += diff*diff;
            }
        }
        if (raw) check(sse == raw->at(i).acceptedColorError, where + "GPU/Arm SSE mismatch");
        if (!raw) check(sse <= uint64_t(l.w)*l.h*3*limits.rms*limits.rms, where + "RGB RMSE exceeded");
    }
}

struct Batch {
    Bytes bytes;
    std::vector<GpuAstcResult> results;
};

Batch dispatch(const Texture& t, Use use, bool enabled, Q quality = Q::High) {
    auto limits=thresholds(use,quality);
    std::vector<GpuAstcMipJob> jobs;
    for (auto l : layout(t, use)) {
        jobs.push_back({l.w, l.h, side(use), t.color == Color::Srgb, limits.alpha,
                        limits.rgb, l.src, l.dst, uint32_t(l.size/16),unsigned(quality)});
    }
    Batch batch{Bytes(textureBytes(t.w, t.h, t.mips, format(use))), {}};
    bool ok = gpuEncodeAstcBatch(t.pixels.data(), t.pixels.size(), batch.bytes.data(), batch.bytes.size(),
                                 jobs, batch.results);
    check(ok == enabled, enabled ? "Vulkan dispatch failed (check ICD)" : "GPU disable ignored");
    if (enabled) {
        check(batch.results.size() == jobs.size(), "missing GPU results");
        verify(t, use, batch.bytes, &batch.results,quality);
    }
    return batch;
}

Texture encode(Texture t, Use use, Q quality = Q::High) {
    auto out = encodeAstc(std::move(t), use == Use::Normal, use, false, false, 0, -1,quality);
    check(out.has_value(), "encodeAstc returned null");
    return std::move(*out);
}

Texture checked(const Texture& t, Use use, bool fallback = false, Q quality = Q::High) {
    Texture out = encode(t, use,quality);
    check(out.w == t.w && out.h == t.h && out.mips == t.mips && out.color == t.color, "metadata changed");
    if (fallback) check(out.storage == Storage::Rgba8 && out.pixels == t.pixels, "expected exact RGBA fallback");
    else {
        check(out.storage == format(use), "unexpected storage " + to_string(unsigned(out.storage)));
        verify(t, use, out.pixels,nullptr,quality);
    }
    return out;
}

void bench(const char* name, const Texture& t, Use use, int runs, Q quality = Q::High) {
    using Clock = std::chrono::steady_clock;
    auto warm = encode(t, use,quality);
    std::vector<double> times;
    for (int i = 0; i < runs; ++i) {
        auto input = t;
        auto start = Clock::now();
        auto out = encode(std::move(input), use,quality);
        times.push_back(std::chrono::duration<double, std::milli>(Clock::now()-start).count());
        check(out.storage == warm.storage, "benchmark format changed");
    }
    std::sort(times.begin(), times.end());
    std::cout << "BENCH encodeAstc " << name << " " << t.w << 'x' << t.h << " mips=" << t.mips
              << " result=" << (warm.storage == Storage::Rgba8 ? "RGBA" : "ASTC") << " n=" << runs
              << " median_ms=" << (times[(runs-1)/2]+times[runs/2])/2 << '\n';
}
} // namespace

int main(int argc, char** argv) {
    if (argc != 3) return 2;
    bool gpu = std::string(argv[1]) == "vulkan";
    int runs = std::stoi(argv[2]);
    int failures = 0;
    auto test = [&](const char* name, auto body) {
        try {
            body();
            std::cout << "PASS " << name << std::endl;
        } catch (const std::exception& e) {
            std::cerr << "FAIL " << name << " " << e.what() << std::endl;
            ++failures;
        }
    };
    auto gradient = [](unsigned x, unsigned y, uint8_t* p) {
        p[0] = 100 + x*120/255; p[1] = 90 + y*100/255; p[2] = 110 + (x+y)*90/510; p[3] = 255;
        if (x < 64 && y < 64) { p[0] = 120; p[1] = 110; p[2] = 125; }
    };
    auto color = fixture(256, 256, Color::Srgb, true, gradient);
    test("Vulkan availability and color 9 mips", [&] {
        auto batch = dispatch(color, Use::Color, gpu);
        auto out = checked(color, Use::Color);
        if (gpu) {
            check(batch.results.front().rejectedCount == 0, "gradient rejected");
            check(!std::memcmp(out.pixels.data(), batch.bytes.data(), textureLevelBytes(256,256,out.storage)),
                  "production mip0 did not use Vulkan output");
        }
    });
    auto normal = fixture(259, 131, Color::Linear, true, [](unsigned x, unsigned y, uint8_t* p) {
        p[0] = 124 + x/32; p[1] = 126 + y/32; p[2] = 254; p[3] = 255;
    });
    test("Normal 9 mips odd edges", [&] {
        auto batch = dispatch(normal, Use::Normal, gpu);
        if (gpu) check(!batch.results[0].rejectedCount, "smooth Normal rejected");
        checked(normal, Use::Normal);
    });
    test("Normal late mip fallback", [&] {
        auto t = normal;
        auto l = layout(t, Use::Normal).at(5);
        for (unsigned i = 0; i < l.w*l.h; ++i) {
            for (unsigned c = 0; c < 3; ++c) t.pixels[l.src + i*4+c] = (73*i + 51*c*i*i + 29*c) & 255;
        }
        checked(t, Use::Normal, true);
    });
    if (gpu) test("binary dual-plane RGB and RGBA", [&] {
        for (bool alpha : {false, true}) {
            auto t = fixture(128, 65, Color::Linear, false, [=](unsigned x, unsigned y, uint8_t* p) {
                p[0] = (x%2 ? 144 : 112); p[1] = alpha ? 127 : (y%2 ? 144 : 112);
                p[2] = 253; p[3] = alpha ? (y%2 ? 223 : 32) : 255;
            });
            auto batch = dispatch(t, Use::Normal, true);
            check(!batch.results[0].rejectedCount && (batch.bytes[0] | ((batch.bytes[1]&7)<<8)) == 0x441,
                  "dual-plane candidate not used");
            checked(t, Use::Normal);
        }
    });
    test("Normal mixed GPU blocks and CPU repair", [&] {
        auto t = fixture(256, 256, Color::Linear, false, [](unsigned x, unsigned y, uint8_t* p) {
            bool hard = x < 64 && y < 80;
            p[0] = hard ? (112 + (x%3)*16) : 125 + x/32;
            p[1] = hard ? (y%2 ? 144 : 112) : 128;
            p[2] = 253; p[3] = 255;
        });
        auto batch = dispatch(t, Use::Normal, gpu);
        auto out = checked(t, Use::Normal);
        if (!gpu) return;
        auto& r = batch.results.front();
        check(r.rejectedCount > 0 && r.rejectedCount <= 1024, "fixture missed repair path");
        Bytes rejected(4096);
        for (unsigned xy : r.rejected) rejected[(xy>>16)*64+(xy&65535)] = 1;
        for (unsigned i = 0; i < rejected.size(); ++i) {
            bool changed = std::memcmp(&out.pixels[i*16], &batch.bytes[i*16], 16) != 0;
            check(changed == bool(rejected[i]), "incorrect repaired block set");
        }
        std::cout << "repaired=" << r.rejectedCount << "/4096\n";
    });
    auto noise = fixture(512, 512, Color::Srgb, false, [](unsigned x, unsigned y, uint8_t* p) {
        p[0] = x; p[1] = y; p[2] = x+y; p[3] = (x*73+y*151) ^ (x*y);
    });
    test("high rejection alpha fallback", [&] {
        auto batch = dispatch(noise, Use::Color, gpu);
        if (gpu) check(batch.results[0].rejectedCount > batch.bytes.size()/64, "fixture missed overflow path");
        checked(noise, Use::Color, true);
    });
    test("quality presets, exact data and disabled transforms", [&] {
        auto legacy=encodeAstc(color,false,Use::Color,false,false,0,-1);
        check(legacy && legacy->pixels==encode(color,Use::Color,Q::High).pixels,"default quality changed");
        for (auto q : {Q::High,Q::Balanced,Q::Fast,Q::Off}) {
            checked(color,Use::Exact,true,q);
            checked(color,Use::Color,q==Q::Off,q);
            checked(normal,Use::Normal,q==Q::Off,q);
            if (q!=Q::Off && gpu) {
                dispatch(color,Use::Color,true,q);
                dispatch(normal,Use::Normal,true,q);
            }
        }
        auto flipped=encodeAstc(normal,true,Use::Normal,true,false,0,-1,Q::Off);
        check(flipped && flipped->storage==Storage::Rgba8 && flipped->mips==normal.mips,"disabled flip format");
        for (auto l:layout(normal,Use::Normal)) for (unsigned y=0;y<l.h;++y)
            check(!std::memcmp(flipped->pixels.data()+l.src+y*l.w*4,
                  normal.pixels.data()+l.src+(l.h-1-y)*l.w*4,l.w*4),"disabled flip pixels");
        auto fitted=encodeAstc(normal,false,Use::Ui,false,false,1,0,Q::Off);
        check(fitted && fitted->storage==Storage::Rgba8 && fitted->w==259 && fitted->h==259 &&
              fitted->pixels[3]==0,"disabled fit");
        auto avatar=encodeAstc(normal,false,Use::Ui,false,true,0,-1,Q::Off);
        check(avatar && avatar->storage==Storage::Rgba8 && avatar->w==131 && avatar->h==131 &&
              avatar->pixels[3]==0,"disabled circle");
    });
    test("model retry preserves the chain and leaves strict paths unchanged", [&] {
        auto mixed=fixture(96,48,Color::Srgb,false,[](unsigned x,unsigned y,uint8_t* p){
            p[0]=uint8_t(x*2);p[1]=uint8_t(y*2);p[2]=123;p[3]=uint8_t((x+y)%3);
        });
        for(auto q:{Q::Balanced,Q::Fast}){
            check(encode(mixed,Use::Color,q).storage==Storage::Rgba8,"fixture should reject strict alpha");
            auto retry=encodeAstc(mixed,false,Use::Color,false,false,0,-1,q,true);
            check(retry&&retry->storage==Storage::Astc4x4&&retry->mips==mixed.mips&&
                retry->pixels.size()==textureBytes(mixed.w,mixed.h,mixed.mips,Storage::Astc4x4),"missing model retry");
            auto exact=encodeAstc(mixed,false,Use::Exact,false,false,0,-1,q,true);
            check(exact&&exact->pixels==mixed.pixels,"data map changed");
            auto rejected=encodeAstc(noise,false,Use::Color,false,false,0,-1,q,true);
            check(rejected&&rejected->pixels==noise.pixels,"unacceptable retry mutated fallback");
        }
    });
    test("bounded color alpha loss at 2 and 4", [&] {
        for (auto span : {2u,4u}) {
            auto variation=fixture(192,96,Color::Srgb,false,[=](unsigned x,unsigned,uint8_t* p){
                p[0]=p[1]=p[2]=120; p[3]=90+span*(x%2);
            });
            if (gpu) {
                auto high=dispatch(variation,Use::Color,true);
                auto balanced=dispatch(variation,Use::Color,true,Q::Balanced);
                auto fast=dispatch(variation,Use::Color,true,Q::Fast);
                check(high.results[0].rejectedCount==512 && balanced.results[0].rejectedCount==(span==2?0u:512u) &&
                      fast.results[0].rejectedCount==0,"color alpha thresholds not enforced");
            }
            checked(variation,Use::Color,false,span==2?Q::Balanced:Q::Fast);
        }
    });
    test("alpha endpoints and 128 cutout across tiers", [&] {
        auto edges=fixture(128,64,Color::Srgb,false,[](unsigned x,unsigned y,uint8_t* p){
            constexpr uint8_t a[]={0,1,2,3,126,127,128,129,252,253,254,255};
            p[0]=p[1]=p[2]=100+25*(x%4); p[3]=a[(x/4%3)*4+y%4];
        });
        for(auto q : {Q::High,Q::Balanced,Q::Fast}) {
            if(gpu) {
                auto batch=dispatch(edges,Use::Ui,true,q);
                check(batch.results[0].rejectedCount>0,"crossing candidate accepted");
            }
            auto out=encode(edges,Use::Ui,q);
            if(out.storage==Storage::Rgba8) check(out.pixels==edges.pixels,"alpha fallback mutated");
            else verify(edges,Use::Ui,out.pixels,nullptr,q);
        }
    });
    test("UI sRGB varying alpha", [&] {
        auto ui = fixture(129, 97, Color::Srgb, false, [](unsigned x, unsigned y, uint8_t* p) {
            p[0] = 90+x; p[1] = 80+y; p[2] = 125; p[3] = 15+(x+y)/2;
        });
        auto batch = dispatch(ui, Use::Ui, gpu);
        if (gpu) check(!batch.results[0].rejectedCount, "UI rejected");
        checked(ui, Use::Ui);
        for (auto q : {Q::Balanced,Q::Fast}) {
            if(gpu)dispatch(ui,Use::Ui,true,q);
            checked(ui,Use::Ui,false,q);
        }
    });
    if (gpu) {
        test("linear 6x6 narrow and partial blocks", [&] {
            for (auto w : {1u, 5u, 7u, 67u, 129u}) {
                auto t = fixture(w, 71, Color::Linear, true, gradient);
                auto batch = dispatch(t, Use::Color, true);
                check(batch.results.front().rejectedCount < layout(t, Use::Color).front().size/16,
                      "no accepted edge blocks");
            }
        });
        test("sRGB exact alpha rounding", [&] {
            // At weight 21 with endpoints 0 and 2 the linear estimate is 0, Arm sRGB yields 1.
            // Such a block must be rejected or encoded differently. A second ramp uses exact sRGB values.
            auto t = fixture(128, 64, Color::Srgb, false, [](unsigned x, unsigned, uint8_t* p) {
                unsigned a = x%4;
                p[0] = p[1] = p[2] = 10 + a*30;
                p[3] = a == 3 ? 2 : (a >= (x < 64 ? 2u : 1u));
            });
            auto batch = dispatch(t, Use::Normal, true);
            check(batch.results[0].rejectedCount < batch.bytes.size()/16, "no accepted 4x4 alpha blocks");
            auto diffuse = fixture(132, 66, Color::Srgb, false, [](unsigned x, unsigned, uint8_t* p) {
                unsigned a = x%6;
                p[0] = p[1] = p[2] = 10 + a*20;
                p[3] = x < 66 ? (a == 5 ? 2 : a >= 3) : (a >= 4 ? 2 : a >= 2);
            });
            auto blocks = dispatch(diffuse, Use::Color, true);
            check(blocks.results[0].rejectedCount < blocks.bytes.size()/16, "no accepted 6x6 alpha blocks");
        });
    }
    if (gpu) test("overflow skips copy; invalid batches rejected", [&] {
        GpuAstcMipJob j{512,512,6,true,0,64,0,0,8};
        Bytes dst(textureLevelBytes(512,512,Storage::Astc6x6),0x9b);
        std::vector<GpuAstcResult> results;
        auto submit = [&](std::vector<GpuAstcMipJob> jobs) {
            return gpuEncodeAstcBatch(noise.pixels.data(),noise.pixels.size(),dst.data(),dst.size(),jobs,results);
        };
        check(submit({j}) && results[0].ok && results[0].rejectedCount > 8 && results[0].rejected.size() <= 8,
              "rejection overflow handling");
        check(std::all_of(dst.begin(),dst.end(),[](uint8_t v){return v==0x9b;}), "overflow copied invalid data");
        check(!submit({j,j}), "overlapping destinations accepted");
        j.quality=3;
        check(!submit({j}),"disabled GPU job accepted");
        j.quality=0;
        j.srcByteOffset=4;
        check(!submit({j}), "short source accepted");
        j.srcByteOffset=0; j.dstByteOffset=16;
        check(!submit({j}), "short destination accepted");
    });
    test("two simultaneous callers and exact textures", [&] {
        auto task = std::async(std::launch::async,[&]{checked(color, Use::Color);});
        checked(normal, Use::Normal);
        checked(color, Use::Exact, true);
        task.get();
    });
    if (runs) test("benchmarks", [&] {
        bench("Color", color, Use::Color, runs);
        bench("Normal", normal, Use::Normal, runs);
        bench("noisy-alpha", noise, Use::Color, runs);
        auto large = fixture(1024,1024,Color::Srgb,true,[](unsigned x,unsigned y,uint8_t* p){
            p[0]=105+x/24; p[1]=100+y/32; p[2]=127; p[3]=255;
        });
        auto flat = fixture(1024,1024,Color::Linear,true,[](unsigned x,unsigned y,uint8_t* p){
            p[0]=124+x/128; p[1]=126+y/128; p[2]=254; p[3]=255;
        });
        checked(large, Use::Color);
        checked(flat, Use::Normal);
        bench("large-color",large,Use::Color,runs);
        bench("large-normal",flat,Use::Normal,runs);
        for(auto q : {Q::Balanced,Q::Fast}) {
            checked(large,Use::Color,false,q);
            checked(flat,Use::Normal,false,q);
            bench(q==Q::Balanced?"balanced-color":"fast-color",large,Use::Color,runs,q);
            bench(q==Q::Balanced?"balanced-normal":"fast-normal",flat,Use::Normal,runs,q);
        }
        auto l=layout(flat,Use::Normal).at(7);
        for(unsigned i=0;i<l.w*l.h;++i)for(unsigned c=0;c<3;++c)
            flat.pixels[l.src+i*4+c]=(73*i+51*c*i*i+29*c)&255;
        checked(flat, Use::Normal, true);
        bench("late-mip",flat,Use::Normal,runs);
    });
    return failures ? 1 : 0;
}
