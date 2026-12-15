#include "core.hpp"
#include "loading_images.hpp"
#include "vk_astc_encode.hpp"
#include <astcenc.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <memory>
#include <thread>
#include <vector>

namespace ms {
namespace {
Texture transformLevel(Texture level,bool flip,bool circle,unsigned width,unsigned height,int fit){
 if(flip){
  const auto row=4ull*level.w;
  for(unsigned y=0;y<level.h/2;y++){
   auto* a=level.pixels.data()+y*row;
   std::swap_ranges(a,a+row,level.pixels.data()+(level.h-1-y)*row);
  }
 }
 if(circle){
  auto cropped=circleAvatar(level.w,level.h,std::move(level.pixels));
  cropped.color=level.color;
  return cropped;
 }
 if(fit!=0&&fit!=1)return level;
 Texture fitted{width,height,Bytes(4ull*width*height),1,level.color};
 const float sx=float(width)/level.w,sy=float(height)/level.h;
 const float scale=fit==1?std::max(sx,sy):std::min(sx,sy);
 for(unsigned y=0;y<height;y++)for(unsigned x=0;x<width;x++){
  const float u=(float(x)+.5f-width*.5f)/scale+level.w*.5f;
  const float v=(float(y)+.5f-height*.5f)/scale+level.h*.5f;
  if(u>=0&&u<level.w&&v>=0&&v<level.h){
   std::memcpy(fitted.pixels.data()+4ull*(size_t(y)*width+x),
               level.pixels.data()+4ull*(size_t(v)*level.w+size_t(u)),4);
  }
 }
 return fitted;
}

// A context is exclusive to one caller. Keep only the last single- and multi-thread
// configuration on each conversion thread. Never reuse a failed astcenc operation.
struct CodecSlot {
 std::unique_ptr<astcenc_context,decltype(&astcenc_context_free)> ctx{nullptr,astcenc_context_free};
 unsigned threads=0,block=0;
 astcenc_profile profile{};
 float effort=0;
 astcenc_context* get(const astcenc_config& cfg,unsigned n,float quality){
  if(ctx&&threads==n&&block==cfg.block_x&&profile==cfg.profile&&effort==quality)return ctx.get();
  ctx.reset();
  astcenc_context* next=nullptr;
  if(astcenc_context_alloc(&cfg,n,&next,nullptr)!=ASTCENC_SUCCESS)return nullptr;
  ctx.reset(next);
  threads=n;block=cfg.block_x;profile=cfg.profile;effort=quality;
  return next;
 }
};

// Reuse workers across strips and encode/decode passes. astcenc needs all N
// participants, so start no codec work until every worker has been created.
class CodecTeam {
 std::mutex mutex;
 std::condition_variable ready,done;
 std::vector<std::thread> workers;
 std::function<bool(unsigned)> task;
 unsigned generation=0,pending=0;
 bool stop=false,ok=true;
 void worker(unsigned id){
  unsigned seen=0;
  std::unique_lock<std::mutex> lock(mutex);
  for(;;){
   ready.wait(lock,[&]{return stop||seen!=generation;});
   if(stop)return;
   seen=generation;
   lock.unlock();
   bool success=task(id);
   lock.lock();
   ok&=success;
   if(--pending==0)done.notify_one();
  }
 }
public:
 ~CodecTeam(){
  {std::lock_guard<std::mutex> lock(mutex);stop=true;}
  ready.notify_all();
  for(auto& thread:workers)thread.join();
 }
 template<class F> bool run(unsigned n,F fn){
  if(n==1)return fn(0);
  if(workers.empty()){
   workers.reserve(n-1);
   try{for(unsigned i=1;i<n;++i)workers.emplace_back(&CodecTeam::worker,this,i);}
   catch(const std::system_error&){return false;}
  }
  if(workers.size()!=n-1)return false;
  std::unique_lock<std::mutex> lock(mutex);
  task=fn;ok=true;pending=n-1;++generation;
  lock.unlock();ready.notify_all();
  bool caller=fn(0);
  lock.lock();done.wait(lock,[&]{return pending==0;});
  task=nullptr;
  return ok&&caller;
 }
};

struct QualityLimits {
 unsigned alpha,channel,rmse;
 uint64_t budget(unsigned w,unsigned h)const{return uint64_t(w)*h*3*rmse*rmse;}
 // Mirrors rejectTexel in vk_astc.comp. Preserve both endpoint classes and the 128 cutout.
 bool accepts(const uint8_t* source,const uint8_t* decoded,uint64_t& colorError)const{
  const int a=source[3],b=decoded[3];
  if(a!=b&&(a==0||a==255||b==0||b==255||(a<128)!=(b<128)||std::abs(a-b)>int(alpha)))return false;
  for(unsigned c=0;c<3;c++){
   const int error=int(source[c])-int(decoded[c]);
   if(std::abs(error)>int(channel))return false;
   colorError+=unsigned(error*error);
  }
  return true;
 }
};
QualityLimits limitsFor(TextureUse use,AstcQuality quality){
 const unsigned q=unsigned(quality);
 // Normal maps may carry unrelated data in alpha. Keep it exact at every setting.
 if(use==TextureUse::Normal)return {0,4+4*q,4+4*q};
 const unsigned alpha=use==TextureUse::Ui?(q==0?5u:4u+4*q):2*q;
 return {alpha,64+16*q,8+4*q};
}
}

static std::optional<Texture> encodePass(Texture input,bool roleLinear,TextureUse use,bool flip,bool circle,float aspect,int fit,AstcQuality quality,bool rescue){
 require(quality<=AstcQuality::Off,"ASTC 质量档位无效");
 const auto levels=textureMipCount(input.w,input.h);
 require(input.storage==TextureStorage::Rgba8&&input.w&&input.h&&input.mips&&input.mips<=levels&&
         input.pixels.size()==textureBytes(input.w,input.h,input.mips),"ASTC 输入纹理无效");
 unsigned width=input.w,height=input.h;
 if(circle){width=height=std::min(width,height);}
 else if(aspect>0&&(fit==0||fit==1)){
  const unsigned edge=std::max(width,height);
  width=aspect>=1?edge:unsigned(std::max(1l,std::lround(edge*aspect)));
  height=aspect>=1?unsigned(std::max(1l,std::lround(edge/aspect))):edge;
 }
 const unsigned mips=std::min(input.mips,textureMipCount(width,height));
 Texture rgba{width,height,{},mips,input.color};
 const bool transform=flip||circle||(aspect>0&&(fit==0||fit==1));
 if(transform){
  rgba.pixels.reserve(textureBytes(width,height,mips));
  size_t offset=0;
  unsigned w=input.w,h=input.h,ow=width,oh=height;
  for(unsigned i=0;i<mips;i++){
   const auto bytes=textureLevelBytes(w,h,TextureStorage::Rgba8);
   auto level=transformLevel({w,h,Bytes(input.pixels.begin()+offset,input.pixels.begin()+offset+bytes),1,input.color},
                             flip,circle,ow,oh,aspect>0?fit:-1);
   require(level.w==ow&&level.h==oh,"转换后的贴图 mip 尺寸无效");
   rgba.pixels.insert(rgba.pixels.end(),level.pixels.begin(),level.pixels.end());
   offset+=bytes;w=std::max(1u,w/2);h=std::max(1u,h/2);ow=std::max(1u,ow/2);oh=std::max(1u,oh/2);
  }
 }else{rgba.pixels=std::move(input.pixels);}
 if(use==TextureUse::Exact||quality==AstcQuality::Off)return rgba;
 const auto limits=limitsFor(use,quality);
 const unsigned block=use==TextureUse::Color&&!rescue?6:4;
 const auto storage=block==6?TextureStorage::Astc6x6:TextureStorage::Astc4x4;
 Texture compressed{width,height,Bytes(textureBytes(width,height,mips,storage)),mips,rgba.color,storage};
 if(compressed.pixels.size()>=rgba.pixels.size())return rgba;
 astcenc_config config{};
 const auto profile=rgba.linear(roleLinear)?ASTCENC_PRF_LDR:ASTCENC_PRF_LDR_SRGB;
 const float effort=rescue||quality==AstcQuality::Fast?ASTCENC_PRE_FASTEST:
                    quality==AstcQuality::High&&use==TextureUse::Normal?ASTCENC_PRE_MEDIUM:ASTCENC_PRE_FAST;
 if(astcenc_config_init(profile,block,block,1,effort,0,&config)!=ASTCENC_SUCCESS)return rgba;
 const unsigned hw=std::thread::hardware_concurrency();
 const unsigned mtThreads=width*height>=256u*256u?std::clamp(hw?hw:2u,1u,4u):1u;
 thread_local CodecSlot slots[3];
 astcenc_config repairConfig{};
 if(rescue&&astcenc_config_init(profile,4,4,1,ASTCENC_PRE_MEDIUM,0,&repairConfig)!=ASTCENC_SUCCESS)return rgba;
 CodecTeam team;
 constexpr astcenc_swizzle swizzle{ASTCENC_SWZ_R,ASTCENC_SWZ_G,ASTCENC_SWZ_B,ASTCENC_SWZ_A};
 auto roundTrip=[&](unsigned w,unsigned h,unsigned threads,void* src,uint8_t* dst,size_t bytes,Bytes& check,bool repair=false){
  auto& slot=slots[repair?2:threads>1];
  auto* ctx=slot.get(repair?repairConfig:config,threads,repair?ASTCENC_PRE_MEDIUM:effort);
  if(!ctx)return false;
  check.resize(size_t(w)*h*4);
  void* out=check.data();
  astcenc_image image{w,h,1,ASTCENC_TYPE_U8,&src};
  astcenc_image decoded{w,h,1,ASTCENC_TYPE_U8,&out};
  if(!team.run(threads,[&](unsigned t){
       return astcenc_compress_image(ctx,&image,&swizzle,dst,bytes,t)==ASTCENC_SUCCESS;
     })||astcenc_compress_reset(ctx)!=ASTCENC_SUCCESS||
     !team.run(threads,[&](unsigned t){
       return astcenc_decompress_image(ctx,dst,bytes,&decoded,&swizzle,t)==ASTCENC_SUCCESS;
     })||astcenc_decompress_reset(ctx)!=ASTCENC_SUCCESS){
   slot.ctx.reset();
   return false;
  }
  return true;
 };
 const bool isSrgb=!rgba.linear(roleLinear);


 // Pre-compute mip layout so we can batch all GPU-eligible mips (>= 64x64) in one single Vulkan submit.
 struct MipLayout {
  unsigned w=0,h=0;
  size_t rawOffset=0,rawBytes=0;
  size_t encodedOffset=0,encodedBytes=0;
 };
 std::vector<MipLayout> mipInfo(mips);
 {
  size_t ro=0,eo=0;
  unsigned mw=width,mh=height;
  for(unsigned i=0;i<mips;i++){
   const auto rb=textureLevelBytes(mw,mh,TextureStorage::Rgba8);
   const auto eb=textureLevelBytes(mw,mh,storage);
   mipInfo[i]={mw,mh,ro,rb,eo,eb};
   ro+=rb;eo+=eb;mw=std::max(1u,mw/2);mh=std::max(1u,mh/2);
  }
 }

 std::vector<GpuAstcMipJob> gpuJobs;
 size_t gpuSrcBytes=0,gpuDstBytes=0;
 for(unsigned i=0;i<mips;i++){
  if(rescue||mipInfo[i].w*mipInfo[i].h<64u*64u)break;
  const uint32_t bx=(mipInfo[i].w+block-1u)/block;
  const uint32_t by=(mipInfo[i].h+block-1u)/block;
  const uint32_t totalBlocks=bx*by;
  // Limit CPU work after successful GPU submissions. Vulkan failures
  // still fall back to astcenc regardless of quality.
  uint32_t cap=std::max(64u,totalBlocks/4u);
  if(quality==AstcQuality::Balanced)cap=std::clamp(totalBlocks/8u,64u,8192u);
  if(quality==AstcQuality::Fast)cap=std::clamp(totalBlocks/32u,16u,512u);
  cap=std::min(totalBlocks,cap);
  gpuJobs.push_back({mipInfo[i].w,mipInfo[i].h,block,isSrgb,limits.alpha,limits.channel,
                     mipInfo[i].rawOffset,mipInfo[i].encodedOffset,cap,unsigned(quality)});
  gpuSrcBytes=mipInfo[i].rawOffset+mipInfo[i].rawBytes;
  gpuDstBytes=mipInfo[i].encodedOffset+mipInfo[i].encodedBytes;
 }

 using Clock=std::chrono::steady_clock;
 const auto start=Clock::now();
 auto elapsed=[](Clock::time_point t){return std::chrono::duration_cast<std::chrono::microseconds>(Clock::now()-t).count();};
 long long gpuUs=0,patchUs=0,cpuUs=0;
 unsigned gpuLevels=0,cpuLevels=0,patched=0,rejected=0,submittedBlocks=0;
 auto finish=[&](Texture& result,const char* reason,unsigned level)->std::optional<Texture>{
#ifdef __ANDROID__
  GIBOX_ASTC_LOG("%ux%u use=%u quality=%u mips=%u result=%s level=%u gpuMips=%u cpuMips=%u rejected=%u/%u patched=%u gpuUs=%lld patchUs=%lld cpuUs=%lld totalUs=%lld",
   width,height,unsigned(use),unsigned(quality),mips,reason,level,gpuLevels,cpuLevels,rejected,submittedBlocks,patched,
   gpuUs,patchUs,cpuUs,static_cast<long long>(elapsed(start)));
#else
  (void)start;(void)reason;(void)level;(void)gpuLevels;(void)cpuLevels;(void)rejected;(void)submittedBlocks;
  (void)patched;(void)gpuUs;(void)patchUs;(void)cpuUs;
#endif
  return std::move(result);
 };
 // Stripe boundaries coincide with ASTC block rows. Preserve the whole mip's
 // SSE budget while bounding decode scratch and stopping on the first bad stripe.
 Bytes checked;
 auto cpuLevel=[&](const MipLayout& ml){
  ++cpuLevels;
  uint64_t error=0,alphaError=0;
  const uint64_t limit=limits.budget(ml.w,ml.h);
  const unsigned stride=(ml.w+block-1)/block;
  const unsigned rows=block*std::max(1u,8192u/stride);
  for(unsigned y=0;y<ml.h;y+=rows){
   const unsigned h=std::min(rows,ml.h-y);
   auto* src=rgba.pixels.data()+ml.rawOffset+size_t(y)*ml.w*4;
   auto* dst=compressed.pixels.data()+ml.encodedOffset+size_t(y/block)*stride*16;
   const auto bytes=textureLevelBytes(ml.w,h,storage);
   if(!roundTrip(ml.w,h,bytes>=4096?mtThreads:1,src,dst,bytes,checked))return false;
   if(rescue){
    const bool normal=use==TextureUse::Normal;
    // Refit sparse cutout failures in isolation. Nudge only the encoder's working
    // copy. Every decoded candidate is compared with the untouched original.
    Bytes tile(64),decoded,encoded(16);
    auto outside=[&](size_t k){
     if((src[k]<128)!=(checked[k]<128)||std::abs(int(src[k])-checked[k])>(normal?1:64))return true;
     for(unsigned c=1;c<=3;c++)if(std::abs(int(src[k-c])-checked[k-c])>(normal?16:80))return true;
     return false;
    };
    unsigned retries=0;
    for(unsigned by=0;by<h;by+=4)for(unsigned bx=0;bx<ml.w;bx+=4){
     const unsigned tw=std::min(4u,ml.w-bx),th=std::min(4u,h-by);
     const auto base=4ull*(by*ml.w+bx);
     bool fix=false;
     for(unsigned j=0;j<th&&!fix;j++)for(unsigned x=0;x<tw;x++){
      const auto k=base+4*(j*ml.w+x)+3;
      if(outside(k)){fix=true;break;}
     }
     if(!fix)continue;
     if(normal||++retries>128)return false;
     for(unsigned j=0;j<th;j++)std::memcpy(tile.data()+4*j*tw,src+base+4*j*ml.w,tw*4);
     for(int attempt=0;fix;attempt++){
      if(attempt==6)return false;
      for(unsigned j=0;j<th;j++)for(unsigned x=0;x<tw;x++){
       const auto k=base+4*(j*ml.w+x)+3;
       auto& a=tile[4*(j*tw+x)+3];
       if((src[k]<128)!=(checked[k]<128))a=uint8_t(std::clamp(int(a)+(src[k]<128?-1:1)*(4<<attempt),0,255));
       else if(std::abs(int(src[k])-checked[k])>64)a=uint8_t(std::clamp(int(a)+(int(src[k])-checked[k])/3,0,255));
      }
      if(!roundTrip(tw,th,1,tile.data(),encoded.data(),16,decoded,true))return false;
      fix=false;
      for(unsigned j=0;j<th;j++){
       std::memcpy(checked.data()+base+4*j*ml.w,decoded.data()+4*j*tw,tw*4);
       for(unsigned x=0;x<tw;x++){
        const auto k=base+4*(j*ml.w+x)+3;
        if(outside(k))fix=true;
       }
      }
     }
     std::memcpy(dst+16*(by/4*stride+bx/4),encoded.data(),16);
    }
    for(size_t i=0;i<checked.size();i+=4){
     const int a=src[i+3],b=checked[i+3];
     if((a<128)!=(b<128)||std::abs(a-b)>(normal?1:64))return false;
     alphaError+=(a-b)*(a-b);
     for(unsigned c=0;c<3;c++){
      const int diff=int(src[i+c])-checked[i+c];
      if(std::abs(diff)>(normal?16:80))return false;
      error+=diff*diff;
     }
    }
    if(alphaError>uint64_t(ml.w)*ml.h*64)return false;
   }else for(size_t i=0;i<checked.size();i+=4)if(!limits.accepts(src+i,checked.data()+i,error))return false;
   if(error>limit)return false;
  }
  return true;
 };
 // All levels below the GPU threshold have the same CPU path regardless of
 // GPU availability. Reject an unsuitable tail before uploading the large mips.
 for(unsigned i=mips;i>gpuJobs.size();--i){
  const bool ok=cpuLevel(mipInfo[i-1]);
  cpuUs=elapsed(start);
  if(!ok)return finish(rgba,"rgba-tail",i-1);
 }

 auto patchRejectedBlocks=[&](const MipLayout& ml,const uint32_t* blocks,uint32_t count,
                              uint64_t& totalError,bool writeBack)->bool{
  const uint8_t* sliceBytes=rgba.pixels.data()+ml.rawOffset;
  uint8_t* destination=compressed.pixels.data()+ml.encodedOffset;
  const uint32_t blocksX=(ml.w+block-1u)/block;
  constexpr uint32_t kChunk=2048u;
  Bytes stripIn,stripOut,stripDec;
  for(uint32_t off=0;off<count;){
   // Try a small first strip before committing thousands of hard blocks to astcenc.
   const uint32_t n=std::min(count-off,off==0&&count>kChunk?64u:kChunk);
   const unsigned patchThreads=n>=256u?mtThreads:1u;
   const unsigned stripW=n*block;
   stripIn.resize(size_t(stripW)*block*4u);
   stripOut.resize(size_t(n)*16u);
   for(uint32_t i=0;i<n;i++){
    const uint32_t packed=blocks[off+i];
    const uint32_t bx=packed&0xFFFFu,by=packed>>16;
    if(bx>=blocksX||by>=(ml.h+block-1)/block)return false;
    const unsigned x0=bx*block,y0=by*block;
    const unsigned validW=std::min(block,ml.w-x0),validH=std::min(block,ml.h-y0);
    for(unsigned y=0;y<block;y++){
     const unsigned sy=y0+std::min(y,validH-1u);
     auto* dst=stripIn.data()+(size_t(y)*stripW+size_t(i)*block)*4;
     auto* src=sliceBytes+(size_t(sy)*ml.w+x0)*4;
     std::memcpy(dst,src,validW*4);
     for(unsigned x=validW;x<block;++x)std::memcpy(dst+x*4,src+(validW-1)*4,4);
    }
   }
   if(!roundTrip(stripW,block,patchThreads,stripIn.data(),stripOut.data(),stripOut.size(),stripDec))return false;
   for(uint32_t i=0;i<n;i++){
    const uint32_t packed=blocks[off+i];
    const uint32_t bx=packed&0xFFFFu,by=packed>>16;
    const unsigned x0=bx*block,y0=by*block;
    const unsigned validW=std::min(block,ml.w-x0),validH=std::min(block,ml.h-y0);
    for(unsigned y=0;y<validH;y++){
     for(unsigned x=0;x<validW;x++){
      const size_t sOff=(size_t(y)*stripW+size_t(i)*block+x)*4u;
      const uint8_t* sp=stripIn.data()+sOff;
      const uint8_t* dp=stripDec.data()+sOff;
      if(!limits.accepts(sp,dp,totalError))return false;
     }
    }
    if(writeBack){
     std::memcpy(destination+(size_t(by)*blocksX+bx)*16u,stripOut.data()+size_t(i)*16u,16u);
    }
   }
   off+=n;
   if(writeBack)patched+=n;
  }
  return true;
 };

 // The shader's 6x6 RGBA mode has a 4x4 weight grid. Along the first column,
 // the first two texels are 10/16 of a grid step apart, so their weights can
 // differ by at most 40/64. Even with rounding, alpha cannot jump by >161.
 // Check a bounded set of these guaranteed rejects with the real CPU codec.
 if(use==TextureUse::Color&&!gpuJobs.empty()&&width>=256&&height>=256){
  const auto beforeProbe=Clock::now();
  std::array<uint32_t,8> probe{};
  unsigned n=0;
  for(unsigned j=0;j<8&&n<probe.size();++j)for(unsigned i=0;i<8&&n<probe.size();++i){
   const unsigned bx=i*(width/block-1)/7,by=j*(height/block-1)/7;
   const auto* a=rgba.pixels.data()+4ull*(size_t(by)*width+bx)*block+3;
   if(std::abs(int(*a)-int(a[4*width]))>161+2*int(limits.alpha))probe[n++]=(by<<16)|bx;
  }
  uint64_t error=0;
  const bool ok=!n||patchRejectedBlocks(mipInfo.front(),probe.data(),n,error,false);
  patchUs+=elapsed(beforeProbe);
  if(!ok)return finish(rgba,"rgba-alpha",0);
 }
 std::vector<GpuAstcResult> gpuResults;
 const auto gpuStart=Clock::now();
 const bool gpuBatchOk=!gpuJobs.empty()&&
  gpuEncodeAstcBatch(rgba.pixels.data(),gpuSrcBytes,compressed.pixels.data(),gpuDstBytes,gpuJobs,gpuResults);
 gpuUs=elapsed(gpuStart);
 if(gpuBatchOk)for(size_t i=0;i<gpuResults.size();++i){
  rejected+=gpuResults[i].rejectedCount;
  submittedBlocks+=mipInfo[i].encodedBytes/16;
 }
 for(size_t left=gpuJobs.size();left>0;--left){
  const unsigned mip=unsigned(left-1);
  const auto& ml=mipInfo[mip];
  if(gpuBatchOk&&mip<gpuResults.size()&&gpuResults[mip].ok){
   const auto& gpuRes=gpuResults[mip];
   const uint32_t cap=gpuJobs[mip].maxRejectCap;
   const auto patchStart=Clock::now();
   const uint64_t limit=limits.budget(ml.w,ml.h);
   uint64_t error=gpuRes.acceptedColorError;
   if(gpuRes.rejectedCount<=cap&&gpuRes.rejected.size()==gpuRes.rejectedCount&&error<=limit){
    const bool ok=gpuRes.rejectedCount==0||
      patchRejectedBlocks(ml,gpuRes.rejected.data(),gpuRes.rejectedCount,error,true);
    patchUs+=elapsed(patchStart);
    if(!ok)return finish(rgba,"rgba-patch",mip);
    if(error<=limit){++gpuLevels;continue;}
    if(quality!=AstcQuality::High)return finish(rgba,"rgba-error",mip);
   }else if(quality!=AstcQuality::High){
    return finish(rgba,"rgba-budget",mip);
   }else if(!gpuRes.rejected.empty()){
    // Probe interior blocks using the exact CPU configuration before full re-encoding.

    std::vector<uint32_t> probe;
    probe.reserve(64);
    for(uint32_t packed:gpuRes.rejected){
     const uint32_t bx=packed&0xFFFFu,by=packed>>16;
     if((bx+1u)*block<=ml.w&&(by+1u)*block<=ml.h){
      probe.push_back(packed);
      if(probe.size()>=64u)break;
     }
    }
    if(!probe.empty()){
     uint64_t dummyErr=0;
     const bool ok=patchRejectedBlocks(ml,probe.data(),uint32_t(probe.size()),dummyErr,false);
     patchUs+=elapsed(patchStart);
     if(!ok)return finish(rgba,"rgba-probe",mip);
    }
   }
  }
  const auto cpuStart=Clock::now();
  const bool ok=cpuLevel(ml);
  cpuUs+=elapsed(cpuStart);
  if(!ok)return finish(rgba,"rgba-cpu",mip);
 }
 return finish(compressed,rescue?"astc-model-retry":gpuLevels?"astc-gpu":"astc-cpu",0);
}
std::optional<Texture> encodeAstc(Texture input,bool roleLinear,TextureUse use,bool flip,bool circle,float aspect,int fit,AstcQuality quality,bool model){
 auto first=encodePass(std::move(input),roleLinear,use,flip,circle,aspect,fit,quality,false);
 if(model&&first&&first->storage==TextureStorage::Rgba8&&(use==TextureUse::Color||use==TextureUse::Normal)&&
    (quality==AstcQuality::Balanced||quality==AstcQuality::Fast))
  return encodePass(std::move(*first),roleLinear,use,false,false,0,-1,quality,true);
 return first;
}
}
