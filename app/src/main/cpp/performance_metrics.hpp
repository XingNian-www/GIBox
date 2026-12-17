#pragma once
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <map>
#include <mutex>
#include <string>

namespace ms::performance {
struct Usage { uint64_t geometryBytes=0,textureBytes=0; };
struct Resources {
 uint64_t registryVersion=0,budgetBytes=0,budgetUsedBytes=0,textureLimitBytes=0,textureUsedBytes=0;
 uint64_t sharedGeometryBytes=0,sharedTextureBytes=0;
 std::map<std::string,Usage> mods;
};
struct Snapshot : Resources {
 uint64_t frameSamples=0,fpsMilli=0,avgFrameUs=0,p95FrameUs=0,p99FrameUs=0;
};
inline uint64_t clockUs(){
 return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

// Track successful present calls, not scanout times. No Vulkan timers or waits.
class Metrics {
 static constexpr uint64_t window=3000000;
 std::mutex frames,resources;
 std::array<uint64_t,1024> times{};
 size_t head=0,count=0;
  Resources latest;
  uint64_t publication=0;
public:
 void present(uint64_t now){
  std::lock_guard<std::mutex> guard(frames);
  if(count){
   auto prev=times[(head+times.size()-1)%times.size()];
   if(now<=prev)return;
   if(now-prev>window)count=0;
  }
  times[head]=now;head=(head+1)%times.size();count=std::min(count+1,times.size());
 }
  uint64_t publish(Resources next){
   std::lock_guard<std::mutex> guard(resources);
   std::swap(latest,next);
   return ++publication;
  }
  // Another device may have replaced the published ownership map since this
  // device last sampled. A valid ticket allows scalar-only updates.
  bool refreshBudget(uint64_t ticket,uint64_t total,uint64_t used,uint64_t limit,uint64_t textures){
   std::lock_guard<std::mutex> guard(resources);
   if(!ticket||ticket!=publication)return false;
   latest.budgetBytes=total;latest.budgetUsedBytes=used;
   latest.textureLimitBytes=limit;latest.textureUsedBytes=textures;
   return true;
  }
 Snapshot read(uint64_t now){
  Snapshot out;
  {std::lock_guard<std::mutex> guard(resources);static_cast<Resources&>(out)=latest;}
  std::array<uint64_t,1024> intervals;
  uint64_t span=0;
  {
   std::lock_guard<std::mutex> guard(frames);
   for(size_t i=1;i<count;++i){
    const size_t index=(head+times.size()-i)%times.size();
    auto prev=times[(index+times.size()-1)%times.size()];
    if(times[index]>now)continue;
    if(now-prev>window)break;
    auto delta=times[index]-prev;
    intervals[out.frameSamples++]=delta;span+=delta;
   }
  }
  if(span){
   auto n=out.frameSamples;
   out.avgFrameUs=(span+n/2)/n;
   out.fpsMilli=(1000000000ull*n+span/2)/span;
   std::sort(intervals.begin(),intervals.begin()+n);
   out.p95FrameUs=intervals[(95*n-1)/100];out.p99FrameUs=intervals[(99*n-1)/100];
  }
  return out;
 }
};
inline Metrics metrics;
inline Snapshot snapshot(){return metrics.read(clockUs());}
}
