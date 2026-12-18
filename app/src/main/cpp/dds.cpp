#include "core.hpp"
#include <array>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <exception>
#include <mutex>
#include <thread>
#define BCDEC_IMPLEMENTATION
#include "bcdec.h"
namespace ms {
namespace {
enum class DdsFormat {RGB,BC1,BC2,BC3,BC4,BC5,BC6U,BC6S,BC7};
struct DdsInfo {
 unsigned w,h,levels,bits,offset,pitch;
 std::array<unsigned,4> masks;
 DdsFormat format=DdsFormat::RGB;
 TextureColor color=TextureColor::Role;
};
DdsInfo ddsInfo(const Bytes& b){
 require(b.size()>=128&&u32(b.data())==0x20534444&&u32(b.data()+4)==124&&u32(b.data()+76)==32,"DDS 文件头无效");
 DdsInfo d{u32(b.data()+16),u32(b.data()+12),std::max(1u,u32(b.data()+28)),u32(b.data()+88),128,0,
           {u32(b.data()+92),u32(b.data()+96),u32(b.data()+100),u32(b.data()+104)}};
 require(d.w&&d.h&&d.w<=8192&&d.h<=8192&&u32(b.data()+24)<=1&&(u32(b.data()+112)&0xfe00)==0,"不支持的 DDS 尺寸、立方体贴图或体积贴图");
 if(u32(b.data()+80)&4){switch(u32(b.data()+84)){
  case 0x31545844:d.format=DdsFormat::BC1;break;
  case 0x33545844:d.format=DdsFormat::BC2;break;
  case 0x35545844:d.format=DdsFormat::BC3;break;
  case 0x31495441:case 0x55344342:d.format=DdsFormat::BC4;d.color=TextureColor::Linear;break;
  case 0x32495441:case 0x55354342:d.format=DdsFormat::BC5;d.color=TextureColor::Linear;break;
  case 0x30315844:{
   require(b.size()>=148&&u32(b.data()+132)==3&&!(u32(b.data()+136)&4)&&u32(b.data()+140)==1,"DDS DX10 必须是单张二维贴图");
   d.offset=148;const auto dx=u32(b.data()+128);
   d.color=TextureColor::Linear;
   switch(dx){
    case 72:d.color=TextureColor::Srgb;[[fallthrough]];case 71:d.format=DdsFormat::BC1;break;
    case 75:d.color=TextureColor::Srgb;[[fallthrough]];case 74:d.format=DdsFormat::BC2;break;
    case 78:d.color=TextureColor::Srgb;[[fallthrough]];case 77:d.format=DdsFormat::BC3;break;
    case 80:d.format=DdsFormat::BC4;break;
    case 83:d.format=DdsFormat::BC5;break;
    case 95:d.format=DdsFormat::BC6U;break;
    case 96:d.format=DdsFormat::BC6S;break;
    case 99:d.color=TextureColor::Srgb;[[fallthrough]];case 98:d.format=DdsFormat::BC7;break;
    case 29:d.color=TextureColor::Srgb;[[fallthrough]];case 28:d.bits=32;d.masks={0xff,0xff00,0xff0000,0xff000000};break;
    case 91:d.color=TextureColor::Srgb;[[fallthrough]];case 87:d.bits=32;d.masks={0xff0000,0xff00,0xff,0xff000000};break;
    default:require(false,"不支持的 DDS DXGI 格式 "+std::to_string(dx));
   }
   break;
  }
  default:require(false,"不支持的 DDS FourCC");
 }}
 if(d.format==DdsFormat::RGB){
  require(d.bits==24||d.bits==32,"DDS RGB bits");
  d.pitch=(u32(b.data()+8)&8)?u32(b.data()+20):d.w*(d.bits/8);
  require(d.pitch>=d.w*(d.bits/8)&&d.masks[0]&&d.masks[1]&&d.masks[2],"DDS RGB pitch/masks 无效");
 }
 return d;
}
struct PixelChannel {unsigned mask=0,shift=0;};
PixelChannel pixelChannel(unsigned mask){
 PixelChannel c;
 if(mask){while(!(mask&1)){mask>>=1;c.shift++;}require((mask&(mask+1))==0,"DDS 颜色掩码不连续");c.mask=mask;}
 return c;
}
unsigned component(unsigned pixel,PixelChannel c,unsigned fallback){return c.mask?((uint64_t((pixel>>c.shift)&c.mask)*255)+c.mask/2)/c.mask:fallback;}
unsigned ddsBlock(DdsFormat fmt){return fmt==DdsFormat::BC1||fmt==DdsFormat::BC4?8:16;}
uint64_t ddsLevelSize(const DdsInfo& d,unsigned w,unsigned h,unsigned level){
 if(d.format!=DdsFormat::RGB)return uint64_t((w+3)/4)*((h+3)/4)*ddsBlock(d.format);
 // Legacy 24-bit DDS files also use DWORD-aligned rows. Infer this from the declared top-level pitch.
 const unsigned row=w*(d.bits/8),original=d.w*(d.bits/8);
 const unsigned stride=level==0?d.pitch:(d.pitch>original&&d.pitch==(original+3u)/4*4?(row+3u)/4*4:row);
 return uint64_t(stride)*h;
}
// The app can already decode two textures concurrently. Share a persistent pool of
// at most two background helpers across all images; small mips and pool creation
// failures stay local. Workers are created once and joined at process exit.
struct RowJob {
 unsigned count=0,chunk=0;
 void (*run)(void*,unsigned,unsigned)=nullptr;
 void* context=nullptr;
 std::atomic<unsigned> next{0};
 unsigned remaining=0,users=0;
 std::exception_ptr error;
};
class RowPool {
 std::mutex mutex;
 std::condition_variable ready;
 std::deque<RowJob*> queue;
 std::vector<std::thread> workers;
 bool stopping=false;
 void eraseLocked(RowJob* job){
  const auto at=std::find(queue.begin(),queue.end(),job);
  if(at!=queue.end())queue.erase(at);
 }
 void finishLocked(RowJob* job){
  if(--job->remaining==0){
   eraseLocked(job);
   ready.notify_all();
  }
 }
 void runChunk(RowJob* job,unsigned first){
  try{job->run(job->context,first,std::min(job->count,first+job->chunk));}
  catch(...){
   std::lock_guard<std::mutex> lock(mutex);
   if(!job->error)job->error=std::current_exception();
  }
  std::lock_guard<std::mutex> lock(mutex);
  finishLocked(job);
 }
 void worker(){
  for(;;){
   RowJob* job=nullptr;
   {
    std::unique_lock<std::mutex> lock(mutex);
    ready.wait(lock,[&]{return stopping||!queue.empty();});
    if(queue.empty())return;
    job=queue.front();
    ++job->users;
   }
   for(;;){
    const unsigned first=job->next.fetch_add(job->chunk,std::memory_order_relaxed);
    if(first>=job->count)break;
    runChunk(job,first);
   }
   {
    std::lock_guard<std::mutex> lock(mutex);
    --job->users;
    ready.notify_all();
   }
  }
 }
public:
 RowPool(){
  try{workers.reserve(2);}catch(const std::exception&){return;}
  for(unsigned i=0;i<2;i++){
   try{workers.emplace_back([this]{worker();});}catch(const std::exception&){break;}
  }
 }
 RowPool(const RowPool&)=delete;RowPool& operator=(const RowPool&)=delete;
 ~RowPool(){
  {
   std::lock_guard<std::mutex> lock(mutex);
   stopping=true;
  }
  ready.notify_all();
  for(auto& thread:workers)if(thread.joinable())thread.join();
 }
 bool usable()const{return !workers.empty();}
 template<class F> void run(RowJob& job,F& fn){
  job.run=[](void* context,unsigned first,unsigned end){(*static_cast<F*>(context))(first,end);};
  job.context=&fn;
  job.remaining=(job.count+job.chunk-1)/job.chunk;
  {
   std::lock_guard<std::mutex> lock(mutex);
   if(!stopping&&!workers.empty())queue.push_back(&job);
   ready.notify_all();
  }
  for(;;){
   const unsigned first=job.next.fetch_add(job.chunk,std::memory_order_relaxed);
   if(first>=job.count)break;
   runChunk(&job,first);
  }
  std::unique_lock<std::mutex> lock(mutex);
  // All chunks have been claimed, so no worker needs to find this stack job again.
  eraseLocked(&job);
  ready.wait(lock,[&]{return job.remaining==0&&job.users==0;});
  lock.unlock();
  if(job.error)std::rethrow_exception(job.error);
 }
};
RowPool& rowPool(){static RowPool pool;return pool;}
template<class F> void rows(unsigned count,unsigned pixels,F fn){
 if(pixels<(1u<<20)||count<32){fn(0,count);return;}
 auto& pool=rowPool();
 if(!pool.usable()){fn(0,count);return;}
 RowJob job;
 job.count=count;
 job.chunk=(count+31)/32;
 pool.run(job,fn);
}
struct SrgbTables {
 std::array<uint16_t,256> linear{};
 std::array<uint8_t,65536> encoded{};
 SrgbTables(){
  for(unsigned i=0;i<linear.size();i++){
   const float v=i/255.f;
   const float linearValue=v<=.04045f?v/12.92f:std::pow((v+.055f)/1.055f,2.4f);
   linear[i]=uint16_t(std::lround(double(linearValue)*65535.0));
  }
  for(unsigned i=0;i<encoded.size();i++){
   const float v=i/65535.f;encoded[i]=uint8_t(std::lround(255*(v<=.0031308f?12.92f*v:1.055f*std::pow(v,1/2.4f)-.055f)));
  }
 }
};
const SrgbTables& tables(){static const SrgbTables t;return t;}
// Keep the original sample order and sRGB rounding. The fourth channel is linear.
inline void box2(const uint8_t* a,const uint8_t* b,uint8_t* dst,const SrgbTables* t){
 if(t){
  for(unsigned c=0;c<3;c++){
   const unsigned sum=unsigned(t->linear[a[c]])+t->linear[a[4+c]]+t->linear[b[c]]+t->linear[b[4+c]];
   dst[c]=t->encoded[(sum+2)>>2];
  }
  dst[3]=uint8_t((a[3]+a[7]+b[3]+b[7]+2)>>2);
 }else for(unsigned c=0;c<4;c++)dst[c]=uint8_t((a[c]+a[4+c]+b[c]+b[4+c]+2)>>2);
}
// Append directly to the reserved mip chain. Only an oversized level still
// requiring another filter pass needs its own scratch buffer.
void appendLevel(Bytes& dest,const Bytes& b,const DdsInfo& d,unsigned w,unsigned h,unsigned level,size_t off,bool half=false,bool srgb=false){
 const auto len=ddsLevelSize(d,w,h,level);require(off<=b.size()&&len<=b.size()-off,"DDS mipmap 数据不完整");
 if(half)require(d.format!=DdsFormat::RGB&&w%4==0&&h%4==0,"DDS 缩图需要完整压缩块");
 const auto start=dest.size();
 dest.resize(start+(half?1ull:4ull)*w*h);
 auto* pixels=dest.data()+start;
 if(d.format==DdsFormat::RGB){
  const auto stride=len/h;
  std::array<PixelChannel,4> masks{};for(unsigned c=0;c<4;c++)masks[c]=pixelChannel(d.masks[c]);
  const bool rgba=d.bits==32&&d.masks==std::array<unsigned,4>{0xff,0xff00,0xff0000,0xff000000};
  const bool bgra=d.bits==32&&d.masks==std::array<unsigned,4>{0xff0000,0xff00,0xff,0xff000000};
  rows(h,w*h,[&](unsigned first,unsigned end){
   for(unsigned y=first;y<end;y++){
    const auto* p=b.data()+off+stride*y;
    auto* dst=pixels+4ull*y*w;
    if(rgba){std::memcpy(dst,p,4*w);continue;}
    if(bgra){
     for(unsigned x=0;x<w;x++,p+=4,dst+=4){dst[0]=p[2];dst[1]=p[1];dst[2]=p[0];dst[3]=p[3];}
     continue;
    }
    for(unsigned x=0;x<w;x++,p+=d.bits/8,dst+=4){
     unsigned v=unsigned(p[0])|(unsigned(p[1])<<8)|(unsigned(p[2])<<16);if(d.bits==32)v|=unsigned(p[3])<<24;
     for(unsigned c=0;c<4;c++)dst[c]=component(v,masks[c],c==3?255:0);
    }
   }
  });
  return;
 }
 const auto block=ddsBlock(d.format),bx=(w+3)/4,by=(h+3)/4;
 const auto* t=half&&srgb?&tables():nullptr;
 rows(by,w*h,[&](unsigned first,unsigned end){
  for(unsigned y=first;y<end;y++)for(unsigned x=0;x<bx;x++){
   // DDS payloads need not be aligned to the loads used by bcdec.
   alignas(8) uint8_t input[16];std::memcpy(input,b.data()+off+(uint64_t(y)*bx+x)*block,block);
   alignas(8) uint8_t rgba[64]={};uint8_t rg[32];float rgb[48];
   switch(d.format){
    case DdsFormat::RGB:break;
    case DdsFormat::BC1:bcdec_bc1(input,rgba,16);break;
    case DdsFormat::BC2:bcdec_bc2(input,rgba,16);break;
    case DdsFormat::BC3:bcdec_bc3(input,rgba,16);break;
    case DdsFormat::BC4:bcdec_bc4(input,rg,4);for(int k=0;k<16;k++){rgba[k*4]=rg[k];rgba[k*4+3]=255;}break;
    case DdsFormat::BC5:bcdec_bc5(input,rg,8);for(int k=0;k<16;k++){rgba[k*4]=rg[k*2];rgba[k*4+1]=rg[k*2+1];rgba[k*4+3]=255;}break;
    case DdsFormat::BC6U:case DdsFormat::BC6S:bcdec_bc6h_float(input,rgb,12,d.format==DdsFormat::BC6S);for(int k=0;k<16;k++){for(int c=0;c<3;c++)rgba[k*4+c]=uint8_t(std::round(std::clamp(rgb[k*3+c],0.f,1.f)*255));rgba[k*4+3]=255;}break;
    case DdsFormat::BC7:bcdec_bc7(input,rgba,16);break;
   }
   if(half){
    // Aligned BC blocks each contribute exactly four output texels. Avoid
    // materializing the oversized RGBA level (256 MiB at 8192 square).
    auto* dst=pixels+4ull*(y*w+x*2);
    box2(rgba,rgba+16,dst,t);box2(rgba+8,rgba+24,dst+4,t);
    box2(rgba+32,rgba+48,dst+2*w,t);box2(rgba+40,rgba+56,dst+2*w+4,t);
   }else{
    const unsigned width=std::min(4u,w-x*4);
    for(unsigned j=0;j<4&&y*4+j<h;j++)std::memcpy(pixels+4ull*((y*4+j)*w+x*4),rgba+16*j,4*width);
   }
  }
 });
}
void filterMip(const uint8_t* src,uint8_t* next,unsigned w,unsigned h,bool srgb){
 const unsigned nw=std::max(1u,w/2),nh=std::max(1u,h/2);
 const auto* t=srgb?&tables():nullptr;
 if(!(w%2||h%2)){
  rows(nh,w*h,[&](unsigned first,unsigned end){
   for(unsigned y=first;y<end;y++){
    const auto* a=src+8ull*y*w;
    auto* dst=next+4ull*y*nw;
    for(unsigned x=0;x<nw;x++,a+=8,dst+=4)box2(a,a+4*w,dst,t);
   }
  });
  return;
 }
 for(unsigned y=0;y<nh;y++)for(unsigned x=0;x<nw;x++){
  const unsigned x0=x*w/nw,x1=(x+1)*w/nw,y0=y*h/nh,y1=(y+1)*h/nh,count=(x1-x0)*(y1-y0);
  uint64_t samples[4]{};
  for(unsigned j=y0;j<y1;j++)for(unsigned i=x0;i<x1;i++)for(unsigned c=0;c<4;c++){
   const auto v=src[4ull*(j*w+i)+c];samples[c]+=t&&c!=3?t->linear[v]:v;
  }
  for(unsigned c=0;c<4;c++)next[4ull*(y*nw+x)+c]=srgb&&c!=3?
   t->encoded[size_t((samples[c]+count/2)/count)]:uint8_t((samples[c]+count/2)/count);
 }
}
void appendMip(Bytes& chain,size_t& last,unsigned& w,unsigned& h,bool srgb){
 const auto nw=std::max(1u,w/2),nh=std::max(1u,h/2);
 const size_t dst=chain.size();
 chain.resize(dst+4ull*nw*nh);
 filterMip(chain.data()+last,chain.data()+dst,w,h,srgb);
 last=dst;w=nw;h=nh;
}
}
Texture decodeDds(const Bytes& b){
 const auto d=ddsInfo(b);Texture out{d.w,d.h,{}};
 appendLevel(out.pixels,b,d,d.w,d.h,0,d.offset);
 return out;
}
std::optional<Texture> decodeGpuDds(const Bytes& b,TextureColor overrideColor){
 const auto d=ddsInfo(b);
 if(d.format==DdsFormat::BC6S||d.format==DdsFormat::BC6U)return {};
 require(d.levels<=textureMipCount(d.w,d.h),"DDS mipmap 数超出尺寸允许的范围");
 const bool canOverride=d.format<=DdsFormat::BC3||d.format==DdsFormat::BC7;
 Texture out{d.w,d.h,{},d.levels,canOverride&&overrideColor!=TextureColor::Role?overrideColor:d.color};
 out.pixels.reserve(textureBytes(d.w,d.h,d.levels));
 size_t offset=d.offset;
 unsigned w=d.w,h=d.h;
 for(unsigned level=0;level<d.levels;level++){
  appendLevel(out.pixels,b,d,w,h,level,offset);
  offset+=ddsLevelSize(d,w,h,level);w=std::max(1u,w/2);h=std::max(1u,h/2);
 }
 return out;
}
std::optional<Texture> packBlockDds(const Bytes& b){
 const auto d=ddsInfo(b);
 if(d.format==DdsFormat::RGB)return {};
 constexpr TextureStorage formats[]={TextureStorage::Rgba8,TextureStorage::BC1,TextureStorage::BC2,TextureStorage::BC3,
  TextureStorage::BC4,TextureStorage::BC5,TextureStorage::BC6U,TextureStorage::BC6S,TextureStorage::BC7};
 require(d.levels<=textureMipCount(d.w,d.h),"DDS mipmap 数超出尺寸允许的范围");
 const auto storage=formats[unsigned(d.format)];
 const auto size=textureBytes(d.w,d.h,d.levels,storage);
 require(size<=b.size()-d.offset,"DDS mipmap 数据不完整");
 return Texture{d.w,d.h,Bytes(b.begin()+d.offset,b.begin()+d.offset+size),d.levels,d.color,storage};
}
void buildTextureMips(Texture& texture,bool roleLinear){
 require(texture.storage==TextureStorage::Rgba8&&texture.w&&texture.h&&texture.mips==1&&texture.pixels.size()==4ull*texture.w*texture.h,"RGBA 贴图数据无效");
 const bool srgb=!texture.linear(roleLinear);
 unsigned w=texture.w,h=texture.h;size_t last=0;
 texture.pixels.reserve(textureBytes(w,h,textureMipCount(w,h)));
 while(w>1||h>1){
  appendMip(texture.pixels,last,w,h,srgb);
  ++texture.mips;
 }
}
static Texture decodeModelChain(const Bytes& b,bool roleLinear,TextureColor overrideColor,unsigned limit,size_t prefix){
 require(limit==1024||limit==2048||limit==4096,"模型贴图分辨率上限无效");
 const auto d=ddsInfo(b);require(d.levels<=textureMipCount(d.w,d.h),"DDS mipmap 数超出尺寸允许的范围");
 const bool canOverride=d.format<=DdsFormat::BC3||d.format==DdsFormat::BC7;
 Texture out{0,0,{},0,canOverride&&overrideColor!=TextureColor::Role?overrideColor:d.color};
 const bool srgb=!out.linear(roleLinear);
 unsigned w=d.w,h=d.h;size_t offset=d.offset,last=0;
 for(unsigned level=0;level<d.levels;level++){
  const auto size=ddsLevelSize(d,w,h,level);require(offset<=b.size()&&size<=b.size()-offset,"DDS mipmap 数据不完整");
  if((w<=limit&&h<=limit)||level+1==d.levels){
   if(!out.mips)out.pixels.resize(prefix);
   const bool half=(w>limit||h>limit)&&!(w%4||h%4)&&d.format!=DdsFormat::RGB;
   const auto decodedW=half?w/2:w,decodedH=half?h/2:h;
   last=out.pixels.size();
   if(decodedW<=limit&&decodedH<=limit){
    if(!out.mips)out.pixels.reserve(prefix+textureBytes(decodedW,decodedH,textureMipCount(decodedW,decodedH)));
    appendLevel(out.pixels,b,d,w,h,level,offset,half,srgb);
    w=decodedW;h=decodedH;
   }else{
    Bytes scratch;
    appendLevel(scratch,b,d,w,h,level,offset,half,srgb);
    w=decodedW;h=decodedH;
    while(w>limit||h>limit){
     const auto nw=std::max(1u,w/2),nh=std::max(1u,h/2);
     if(nw<=limit&&nh<=limit){
      out.pixels.reserve(prefix+textureBytes(nw,nh,textureMipCount(nw,nh)));
      out.pixels.resize(prefix+4ull*nw*nh);
      filterMip(scratch.data(),out.pixels.data()+prefix,w,h,srgb);
     }else{
      Bytes next(4ull*nw*nh);
      filterMip(scratch.data(),next.data(),w,h,srgb);
      scratch.swap(next);
     }
     w=nw;h=nh;
    }
   }
   if(!out.mips){out.w=w;out.h=h;}
   ++out.mips;
  }
  offset+=size;
  if(level+1<d.levels){w=std::max(1u,w/2);h=std::max(1u,h/2);}
 }
 while(w>1||h>1){
  appendMip(out.pixels,last,w,h,srgb);++out.mips;
 }
 return out;
}
Texture decodeModelDds(const Bytes& b,bool roleLinear,TextureColor overrideColor,unsigned limit){
 return decodeModelChain(b,roleLinear,overrideColor,limit,0);
}
Texture decodeModelPayload(const Bytes& b,bool roleLinear,TextureColor overrideColor,unsigned limit){
 auto t=decodeModelChain(b,roleLinear,overrideColor,limit,16);
 auto* p=t.pixels.data();put32(p,t.w);put32(p+4,t.h);put32(p+8,t.mips);put32(p+12,unsigned(t.color));
 return t;
}
}
