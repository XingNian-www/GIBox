// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "model.hpp"
#include "migoto/expr.hpp"
#include <sys/stat.h>
#include <fstream>
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif

namespace ms {
// CPU backend for the converter's restricted, declarative shape programs. No source
// code from the MOD is compiled or run as native code. Only converted arrays are used.
struct MorphFrame {size_t part=0; Bytes rest;uint64_t revision=0;};
class MorphRun {
 struct Context final : migoto::Context {
  float keywordValue(const migoto::Keyword&) override {throw std::runtime_error("形变不支持上下文关键词");}
  float slotFilter(const std::string&) override {throw std::runtime_error("形变不支持槽位过滤");}
  float resourceProperty(const std::string&,migoto::ResourceProperty) override {throw std::runtime_error("形变不支持资源属性");}
  float param(int,char) override {throw std::runtime_error("形变缺少参数绑定");}
  float randomValue(float) override {throw std::runtime_error("形变不支持随机操作数");}
 } ctx;
 struct Target {
  size_t offset=0; migoto::Expression when,value;
  double phase=0,frequency=0;float last=0;
 };
 struct Program {size_t base=0,n=0;std::vector<Target> targets;};
 std::vector<Program> programs;
 std::vector<MorphFrame> output;
 std::vector<float> blob;
 std::map<std::string,migoto::Var> vars;
 std::map<std::string,float> defaults,inputs;
 std::string inputFile;
 uint64_t inputInode=0,lastPoll=0,lastTime=0;timespec inputStamp{};
 bool started=false;
 uint32_t crc=0;
 static std::string text(const std::string& path,size_t limit){
  std::ifstream f(path,std::ios::binary|std::ios::ate);auto n=f.tellg();
  require(n>0&&uint64_t(n)<=limit,"形变数据大小无效");std::string data(size_t(n),'\0');
  f.seekg(0);require(bool(f.read(data.data(),n)),"读取形变数据失败");return data;
 }
 static float number(const Json& v){require(v.type==Json::Number&&std::isfinite(v.number)&&std::abs(v.number)<=1000000,"形变参数无效");return float(v.number);}
 migoto::Expression expr(const Json& j,const char* key){
  return migoto::parseExpression(migoto::lower(jstr(j,key,512)),[this](const std::string& s)->migoto::Var*{
   auto it=vars.find(s);return it==vars.end()?nullptr:&it->second;
  },false);
 }
 void poll(uint64_t now){
  if(started&&now>=lastPoll&&now-lastPoll<60)return;
  lastPoll=now;struct stat s{};
  // The menu publishes by atomic rename. Don't parse a file every render tick.
  if(stat(inputFile.c_str(),&s)!=0){if(errno==ENOENT){inputs.clear();inputInode=0;}return;}
  if(!S_ISREG(s.st_mode)||(uint64_t(s.st_ino)==inputInode&&s.st_mtim.tv_sec==inputStamp.tv_sec&&s.st_mtim.tv_nsec==inputStamp.tv_nsec))return;
  try{
   auto doc=JsonParser(text(inputFile,32768)).parse();
   if(juint(doc,"crc32",0,0xffffffffull)!=crc)return;
   const auto& values=jfield(doc,"values");require(values.type==Json::Object,"形变参数表无效");
   std::map<std::string,float> next;
   for(auto& e:values.object)if(vars.count(e.first))next[e.first]=number(e.second);
   inputs.swap(next);inputInode=s.st_ino;inputStamp=s.st_mtim;
  }catch(const std::exception&){/* A bad control snapshot cannot invalidate the last good mesh. */}
 }
 void blend(const Program& p,MorphFrame& frame){
  // Always start at the immutable base: no drift, even after repeated on/off cycles.
  std::memcpy(frame.rest.data(),blob.data()+p.base,p.n*40);
  const float* active[32];float weights[32];size_t count=0;
  for(const auto& t:p.targets)if(t.last!=0){active[count]=blob.data()+t.offset;weights[count++]=t.last;}
  if(!count)return;
  // Target-outer keeps the exact per-component addition order of the original
  // vertex loop while blending every vertex with one pass over each target.
  for(size_t j=0;j<count;j++){
   const float weight=weights[j];
   const float* source=active[j];
#ifdef __ARM_NEON
   // frame.rest is a byte buffer; each vertex starts only 4-byte aligned, so use the
   // unaligned-capable NEON loads/stores for the 4+4+2 component layout.
   const float32x4_t w4=vdupq_n_f32(weight);
   const float32x2_t w2=vdup_n_f32(weight);
   for(size_t i=0;i<p.n;i++){
    auto* dst=reinterpret_cast<float*>(frame.rest.data()+40*i);
    const auto* delta=source+i*10;
    float32x4_t a0=vld1q_f32(dst),a1=vld1q_f32(dst+4);
    float32x2_t a2=vld1_f32(dst+8);
    a0=vfmaq_f32(a0,vld1q_f32(delta),w4);
    a1=vfmaq_f32(a1,vld1q_f32(delta+4),w4);
    a2=vfma_f32(a2,vld1_f32(delta+8),w2);
    vst1q_f32(dst,a0);vst1q_f32(dst+4,a1);vst1_f32(dst+8,a2);
   }
#else
   const float* __restrict delta=source;
   float* __restrict dst=reinterpret_cast<float*>(frame.rest.data());
   const size_t total=10*p.n;
   for(size_t i=0;i<total;i++)dst[i]+=delta[i]*weight;
#endif
  }
 }
public:
 MorphRun()=default;
 MorphRun(const MorphRun&)=delete;MorphRun& operator=(const MorphRun&)=delete;
 MorphRun(MorphRun&&)=default;MorphRun& operator=(MorphRun&&)=default;
 bool load(const std::string& dir,const ModelFile& modelFile){
  *this=MorphRun{};struct stat st{};auto manifest=dir+"/morph.json";
  if(stat(manifest.c_str(),&st)!=0&&errno==ENOENT)return false;
  auto doc=JsonParser(text(manifest,256*1024)).parse();juint(doc,"version",1,1);
  inputFile=dir+"/morph-input.json";crc=uint32_t(juint(doc,"crc32",0,0xffffffffull));
  const auto& d=jfield(doc,"defaults");require(d.type==Json::Object&&d.object.size()<=256,"形变变量表无效");
  for(auto& e:d.object){require(!e.first.empty()&&e.first[0]=='$'&&e.first.size()<=128,"形变变量名无效");
   defaults[e.first]=number(e.second);vars[e.first]={e.first,defaults[e.first],0};}
  std::ifstream f(dir+"/morph.bin",std::ios::binary|std::ios::ate);auto len=f.tellg();
  require(len>0&&uint64_t(len)<=64u*1024*1024&&uint64_t(len)%4==0,"形变缓冲区大小无效");
  blob.resize(size_t(len)/4);f.seekg(0);require(bool(f.read(reinterpret_cast<char*>(blob.data()),len)),"形变缓冲区读取失败");
  require(crc32(reinterpret_cast<const uint8_t*>(blob.data()),size_t(len))==crc,"形变缓冲区校验失败");
  for(float x:blob)if(!std::isfinite(x)||std::abs(x)>1000000)throw std::runtime_error("形变顶点数值异常");
  std::set<size_t> seen;size_t total=0;
  for(auto& item:jarr(doc,"parts",1,64)){
   auto name=jstr(item,"name",64);size_t part=0;while(part<modelFile.parts.size()&&modelFile.parts[part].spec.name!=name)part++;
   require(part<modelFile.parts.size()&&seen.insert(part).second,"形变部件无效或重复");
   Program p;p.n=juint(item,"vertices",1,model::maxVertices);require(p.n==modelFile.parts[part].geo.n,"形变顶点布局不匹配");
   auto offset=[&](const Json& obj,const char* key){size_t off=juint(obj,key,0,blob.size()*4);
    require(off%4==0&&off/4+p.n*10<=blob.size(),"形变区间越界");total+=p.n*10;require(total<=blob.size(),"重复的形变数据范围");return off/4;};
   p.base=offset(item,"base");
   for(auto& spec:jarr(item,"targets",1,32)){
    Target t;t.offset=offset(spec,"offset");t.when=expr(spec,"when");
    if(spec.at("speed").type!=Json::Null){t.value=expr(spec,"speed");t.frequency=number(jfield(spec,"frequency"));require(t.frequency!=0,"形变频率为零");}
    else t.value=expr(spec,"weight");
    p.targets.push_back(std::move(t));
   }
   output.push_back({part,Bytes(p.n*40)});programs.push_back(std::move(p));
  }
  return true;
 }
 // Evaluate the whole model once per render frame. Each dispatch still records its
 // own snapshot because another command buffer may be discarded or resubmitted.
 template<class Lookup> bool update(uint64_t now,const Assignment& choices,Lookup live){
  if(programs.empty())return false;
  poll(now);
  bool inputsChanged=!started;
  for(auto& e:vars){
   const auto choice=choices.find(e.first);
   float v=choice==choices.end()?defaults.at(e.first):float(choice->second);
   if(auto current=live(e.first);current&&std::isfinite(*current))v=*current;
   const auto it=inputs.find(e.first);
   const float next=it==inputs.end()?v:it->second;
   uint32_t oldBits=0,newBits=0;
   std::memcpy(&oldBits,&e.second.value,sizeof oldBits);
   std::memcpy(&newBits,&next,sizeof newBits);
   if(oldBits!=newBits)inputsChanged=true;
   e.second.value=next;
  }
  const double dt=started&&now>=lastTime?std::min(0.25,double(now-lastTime)/1000):0;lastTime=now;bool changed=false;
  for(size_t i=0;i<programs.size();i++){
   auto& p=programs[i];bool dirty=!started;
   bool animated=false;
   for(const auto& t:p.targets)if(t.frequency!=0){animated=true;break;}
   // Expression inputs (and the animated phases) are unchanged in this case, so every
   // target would evaluate to its previous weight and the mesh cannot change.
   if(!dirty&&!inputsChanged&&!(animated&&dt!=0))continue;
   for(auto& t:p.targets){float w=0;float condition=t.when(ctx);
    if(std::isfinite(condition)&&condition!=0){float value=t.value(ctx);
     if(std::isfinite(value)&&std::abs(value)<=1000000){
      if(t.frequency!=0){t.phase=std::fmod(t.phase+dt*value*t.frequency,6.283185307179586);w=float(0.5*(std::sin(t.phase)+1));}
      else if(std::abs(value)<=32)w=value;
     }
    }
    dirty|=w!=t.last;t.last=w;
   }
   if(dirty){blend(p,output[i]);++output[i].revision;changed=true;}
  }
  started=true;return changed;
 }
 bool update(uint64_t now){return update(now,{},[](const auto&){return std::optional<float>{};});}
 const std::vector<MorphFrame>& frames() const{return output;}
 uint64_t bytes() const{uint64_t n=blob.capacity()*sizeof(float);for(auto& f:output)n+=f.rest.capacity();return n;}
};
} // namespace ms
