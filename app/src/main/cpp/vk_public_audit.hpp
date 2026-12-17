// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdio>
#include <cstdint>
#include <deque>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace ms::vkcap {
// Opt-in, read-only diagnostics. The game writes neither control.json nor
// public variables through this object. Persisting a snapshot is worker work.
class PublicAudit {
public:
 bool enabled=false,panel=false; // frozen before installing the Vulkan callbacks
 static constexpr size_t capacity=512;
 struct Event {uint64_t serial,us;std::string kind,detail;};
 struct State {
  bool active=false;
  unsigned tracking=0,health=0; // verified PC shader routes in the registry
  unsigned trackingSeen=0; // distinct rules executed by submitted draws this session
  std::array<float,6> states{};
  float hp=-1,request=0;
  uint64_t sampleMs=0,accepted=0,rejected=0;
  std::string reason{};
 };
 struct Snapshot {
  uint64_t serial=0,dropped=0;
  std::string display;
  std::deque<Event> entries;
 };
 static uint64_t nowUs(){
  return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
 }
 // Keep over two minutes of consecutive nonempty windows, plus sparse
 // evidence across the same 576-window horizon, within 160 files.
 static unsigned windowSlot(uint64_t n){
  return n%18==17?128+(n/18)%32:(n-n/18)%128;
 }
 void event(std::string kind,std::string detail){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  append(std::move(kind),std::move(detail));
 }
 void once(std::string kind,std::string detail){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  if(seen.size()>=capacity||!seen.emplace(kind,detail.substr(0,384)).second)return;
  append(std::move(kind),std::move(detail));
 }
 // The upstream command list clears the inputs on Present. Log only the
 // transitions, separately from the six derived, user-visible states.
 void trackingInputs(const std::array<bool,7>& flags){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  if(haveInputs&&lastInputs==flags)return;
  haveInputs=true;lastInputs=flags;
  char text[128];
  std::snprintf(text,sizeof text,"swim=%d underwater=%d droplets=%d statusIcon=%d rain=%d jump=%d down=%d",
   flags[0],flags[1],flags[2],flags[3],flags[4],flags[5],flags[6]);
  append("tracking-inputs",text);
 }
 void offset(float dy,float face,std::string_view role,std::string_view missing,uint32_t hash){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  auto tag=std::string(role.empty()?"unmapped":role);
  char key[16];std::snprintf(key,sizeof key,"%08x",hash);
  auto& target=missing.empty()?ready:blocked;
  const auto identity=tag+":"+key;
  auto& opposite=missing.empty()?blocked:ready;
  opposite.erase(identity);
  const bool fresh=target.size()<64&&target.emplace(identity).second;
  if(fresh){
   append(missing.empty()?"offset-pipeline":"offset-missing",tag+" vs="+key+" "+std::string(missing));
  }
  if(lastY!=dy||lastFace!=face||lastRole.empty()){
   char values[112];
   std::snprintf(values,sizeof values,"offset=%.6g faceOffset=%.6g",double(dy),double(face));
   append("offset-request",values);
  }
  lastY=dy;lastFace=face;lastRole=std::move(tag);lastOffsetUs=nowUs();
 }
 void update(const State& s){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  const uint64_t now=nowUs();
  if(!s.active){
   if(display!="Public libraries inactive"){
    display="Public libraries inactive";append("state",display);
    lastState.clear();lastSample.clear();ready.clear();blocked.clear();seen.clear();haveInputs=false;
    lastOffsetUs=0;lastRole.clear();latestRejected=false;
   }
   return;
  }
  char text[432];
  const auto value=[&](unsigned i){return s.tracking&&s.states[i]!=0?'1':s.tracking<6?'?':'0';};
  std::snprintf(text,sizeof text,"Tracking %u/6  underwater:%c swimming:%c wet:%c\nraining:%c gliding:%c climbing:%c  seen:%u",
                s.tracking,value(0),value(1),value(2),value(3),value(4),value(5),s.trackingSeen);
  std::string tracking=text;
  if(lastState!=tracking){lastState=tracking;append("tracking",tracking);}
  std::snprintf(text,sizeof text,"HPActive=%.0f health=%.6g verified=%u",double(s.request),double(s.hp),s.health);
  std::string signature=std::string(text)+" "+s.reason;
  if(s.accepted<lastAccepted||s.rejected<lastRejected)latestRejected=false;
  lastAccepted=s.accepted;lastRejected=s.rejected;
  if(lastSample!=signature){lastSample=signature;append("health",signature);}
  // Keep clock changes out of the trace. Rebuild glyphs only on a visible change.
  const bool valid=s.health&&s.sampleMs&&s.hp>=0&&s.hp<=1&&!latestRejected&&s.request;
  const auto label=!s.health?"unmapped":!s.request?"inactive":latestRejected?"invalid":!valid?"waiting":"ok";
  const auto sample=s.health&&s.sampleMs?std::to_string(s.sampleMs)+"ms":"-";
  const auto ratio=valid?std::to_string(s.hp):"?";
  std::snprintf(text,sizeof text,"\nHPActive:%.0f %s  health:%s %s @%s",double(s.request),
                s.request?"requested":"idle",ratio.c_str(),label,sample.c_str());
  auto next=tracking+text;
  if(!lastOffsetUs||now-lastOffsetUs>1500000){
   next+="\nOffset: idle";
  }else{
   std::snprintf(text,sizeof text,"\noffset:%.3g faceOffset:%.3g %s",double(lastY),double(lastFace),lastRole.c_str());
   next+=text;
  }
  next+="\nVS ready: "+names(ready)+"\nVS missing: "+names(blocked);
  if(next!=display){display=std::move(next);++serial;}
 }
 void sampled(bool accepted,std::string_view reason,uint64_t number){
  if(!enabled)return;
  std::lock_guard<std::mutex> lock(mutex);
  latestRejected=!accepted;
  append(accepted?"sample":"sample-rejected",std::to_string(number)+" "+std::string(reason));
 }
 std::string panelText()const{
  if(!enabled||!panel)return {};
  std::lock_guard<std::mutex> lock(mutex);
  return display;
 }
 Snapshot snapshot(uint64_t previous)const{
  if(!enabled)return {};
  std::lock_guard<std::mutex> lock(mutex);
  if(serial==previous)return {};
  return {serial,dropped,display,events};
 }
private:
 mutable std::mutex mutex;
 std::deque<Event> events;
 std::set<std::pair<std::string,std::string>> seen;
 std::set<std::string> ready,blocked;
 uint64_t serial=0,dropped=0,lastOffsetUs=0,lastAccepted=0,lastRejected=0;
 float lastY=0,lastFace=0;
 bool latestRejected=false;
 bool haveInputs=false;
 std::array<bool,7> lastInputs{};
 std::string display,lastState,lastSample,lastRole;
 void append(std::string kind,std::string detail){
  if(events.size()==capacity){events.pop_front();++dropped;}
  if(detail.size()>512){
   size_t n=512;
   while(n&&(static_cast<unsigned char>(detail[n])&0xc0)==0x80)--n;
   detail.resize(n);
  }
  events.push_back({++serial,nowUs(),std::move(kind),std::move(detail)});
 }
 static std::string names(const std::set<std::string>& entries){
  std::string result,last;
  for(const auto& key:entries){
   const auto name=key.substr(0,key.find(':'));
   if(name==last)continue;
   if(result.size()+name.size()>44){result+=" ...";break;}
   if(!result.empty())result+=' ';
   result+=name;last=name;
  }
  return result.empty()?"-":result;
 }
};
} // namespace ms::vkcap
