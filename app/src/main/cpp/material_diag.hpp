#pragma once
#include <atomic>
#include <array>
#include <chrono>
#include <map>
#include <mutex>
#include <string>
#include <cstdint>

namespace ms::matdiag {
using Clock=std::chrono::steady_clock;
inline uint64_t nowMs(){return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now().time_since_epoch()).count();}
struct Part {std::string mod,pass;uint64_t seenAt;};
using Key=std::pair<unsigned,unsigned>;
inline std::mutex mutex;
inline std::map<Key,Part> parts;
inline uint64_t catalog=0;
inline std::atomic<uint64_t> deadline{0},generation{0},appliedCount{0};
inline std::atomic<uint64_t> matchedCount{0};
inline std::atomic<unsigned> profileId{0},slotId{0},selected{0};
struct Channel {
 std::atomic<uint64_t> plans{0},restored{0};
 std::atomic<uint32_t> slots{0};
};
inline std::array<Channel,3> channels{};
inline std::atomic<uint64_t> indirect{0};
inline std::atomic<uint64_t> revision{0};
inline void select(unsigned profile,unsigned slot,uint64_t version,unsigned value,uint64_t duration=60000){
 std::lock_guard<std::mutex> lock(mutex);
 selected.store(0);
 revision.fetch_add(1);
 for(auto& c:channels){c.plans=0;c.restored=0;c.slots=0;}
 indirect=0;
 profileId.store(profile);slotId.store(slot);generation.store(version);
 matchedCount.store(0);appliedCount.store(0);deadline.store(nowMs()+duration);
 if(value<=6)selected.store(value);
}
inline unsigned mode(unsigned profile,unsigned slot,uint64_t version){
 const auto value=selected.load();
 if(!value||profileId.load()!=profile||slotId.load()!=slot||generation.load()!=version||nowMs()>=deadline.load())return 0;
 if(selected.load()!=value)return 0;
 matchedCount.fetch_add(1,std::memory_order_relaxed);
 return value;
}
inline void applied(unsigned value){if(value&&value==selected.load())appliedCount.fetch_add(1,std::memory_order_relaxed);}
inline void record(uint64_t ticket,unsigned value,unsigned roles,unsigned restored,
                   const std::array<unsigned,3>& bindings,bool gated){
 if(!value)return;
 std::lock_guard<std::mutex> lock(mutex);
 if(revision.load()!=ticket||selected.load()!=value)return;
 if(gated)++indirect;
 for(unsigned i=0;i<3;++i){
  if(!(roles&(1u<<i)))continue;
  auto& c=channels[i];++c.plans;
  if(bindings[i]<32)c.slots.fetch_or(1u<<bindings[i]);
  if(restored&(1u<<i))++c.restored;
 }
 if(restored)applied(value);
}
inline void seen(unsigned profile,unsigned slot,uint64_t version,const std::string& mod,const std::string& pass){
 // Record a given draw slot at most once a second on each rendering thread.
 struct Stamp {uint64_t time=0,version=0;unsigned profile=0,slot=0;};
 static thread_local Stamp stamps[128];
 auto& s=stamps[(profile*31u+slot)%128];const auto now=nowMs();
 if(s.time&&s.version==version&&s.profile==profile&&s.slot==slot&&now-s.time<1000)return;
 std::unique_lock<std::mutex> lock(mutex,std::try_to_lock);if(!lock)return;
 if(version!=catalog){catalog=version;parts.clear();}
 const Key key{profile,slot};
 if(parts.size()>=256&&!parts.count(key))return;
 parts.insert_or_assign(key,Part{mod,pass,now});s={now,version,profile,slot};
}
}
