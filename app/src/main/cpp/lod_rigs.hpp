#pragma once
#include "model.hpp"
#include "pc_hashes.hpp"
#include <cstdint>
#include <optional>
#include <fstream>
#include <memory>
#include <deque>
namespace ms {
 struct OfflineRigs {
  std::ifstream in;std::vector<std::streampos> offsets;
  std::map<std::string,std::vector<std::pair<std::string,size_t>>> owners;
  OfflineRigs(const std::string& path,const std::set<std::string>& wanted):in(path){
   std::string line;require(std::getline(in,line)&&line.find("\"format\":\"gibox-offline-skeletons\"")!=line.npos,"离线骨骼表不可读");
   auto at=in.tellg();while(std::getline(in,line)&&line!="],\"prefabs\":["){offsets.push_back(at);at=in.tellg();}
   require(!offsets.empty(),"离线骨骼表没有网格");
   while(std::getline(in,line)&&line!="]}"){
    if(line.empty())continue;
    if(line.back()==',')line.pop_back();
    auto q=JsonParser(line).parse();const auto owner=pcdb::lower(q.at("owner").string);if(!wanted.count(owner))continue;
    auto& out=owners[owner];for(const auto& r:q.at("renderers").array)if(r.type==Json::Array&&r.array.size()==2)out.emplace_back(r.array[0].string,size_t(jnum(r.array[1],0,offsets.size()-1,"离线骨骼索引")));
   }
  }
  Json read(size_t i){std::string line;in.clear();in.seekg(offsets.at(i));require(bool(std::getline(in,line)),"离线骨骼表无法读取网格");if(!line.empty()&&line.back()==',')line.pop_back();return JsonParser(line).parse();}
 };

inline std::vector<SkeletonRenderer> fullRig(const std::string& file,const std::string& owner){
 std::set<std::string> wanted{owner};
 const std::string npcFallback=owner.rfind("avatar_",0)==0?("npc_"+owner):std::string();
 if(!npcFallback.empty())wanted.insert(npcFallback);
 OfflineRigs db(file,wanted);std::vector<SkeletonRenderer> out;
 const auto& rows=!db.owners[owner].empty()?db.owners[owner]:db.owners[npcFallback];
 for(const auto& row:rows){
  auto q=db.read(row.second);auto& bones=q.at("bones").array;auto& binds=q.at("bindposes").array;
  if(bones.empty()||bones.size()>512||binds.size()!=16*bones.size()||lowerLod(q.at("mesh").string))continue;
  SkeletonRenderer r;r.name=row.first;
  r.target={r.name,q.at("mesh").string,unsigned(jnum(q.at("vertices"),1,1<<24,"顶点")),
            unsigned(jnum(q.at("submeshes"),1,64,"子网格")),unsigned(bones.size())};
  for(const auto& b:bones)r.bones.push_back(b.string);
  r.bindposes.resize(4*binds.size());
  for(size_t i=0;i<binds.size();++i){
   float v=float(binds[i].number);require(binds[i].type==Json::Number&&std::isfinite(v),"离线矩阵无效");
   std::memcpy(r.bindposes.data()+4*i,&v,4);
  }
  out.push_back(std::move(r));
 }
 return out;
}
// Protected by the runtime mutex. Never cache live Unity objects, routes or palette checks.
struct LodRigCache {
 using Snapshot=std::shared_ptr<const std::vector<SkeletonRenderer>>;
 std::deque<std::pair<std::string,Snapshot>> recent;
 std::set<std::string> pending;
 Snapshot lookup(const std::string& owner){
  auto it=std::find_if(recent.begin(),recent.end(),[&](const auto& row){return row.first==owner;});
  if(it==recent.end())return {};
  std::rotate(recent.begin(),it,it+1);return recent.front().second;
 }
 bool begin(const std::string& owner){return pending.insert(owner).second;}
 void finish(const std::string& owner,Snapshot data){
  if(!pending.erase(owner)||!data)return;
  recent.emplace_front(owner,std::move(data));if(recent.size()>8)recent.pop_back();
 }
};
// Reuse already packed weights only if every active index retains its meaning.
// Extra trailing bones are safe; omitted trailing bones are safe when skinFits verifies requiredBones <= source.bones.
// Reordering needs a separately packed variant.
inline bool lodPalette(const SkeletonRenderer& full,const std::vector<std::string>& names,const Bytes& binds){
 if(full.bones.empty()||full.bones.size()!=full.target.bones||names.empty()||
    full.bindposes.size()!=64*full.bones.size()||binds.size()!=64*names.size())return false;
 const size_t common=std::min(names.size(),full.bones.size());
 for(size_t i=0;i<common;i++)if(names[i].empty()||names[i]!=full.bones[i])return false;
 for(size_t i=0;i<64*common;i+=4){
  float a,b;std::memcpy(&a,full.bindposes.data()+i,4);std::memcpy(&b,binds.data()+i,4);
  if(!std::isfinite(a)||!std::isfinite(b)||std::abs(a-b)>1e-3f)return false;
 }
 return true;
}
// Build a full->live bone index map for LOD meshes whose palette is reordered, inserts extra bones,
// or drops non-body chain bones (e.g. skirt tips) whose ancestor bone is still present with matching bindpose.
// Returns empty vector when identity prefix matches (lodPalette), non-empty vector of size full.bones.size()
// when remapping is required, or std::nullopt when incompatible.
inline std::optional<std::vector<uint16_t>> lodBoneMap(const SkeletonRenderer& full,
                                                       const std::vector<std::string>& names,
                                                       const Bytes& binds){
 if(lodPalette(full,names,binds))return std::vector<uint16_t>{};
 if(full.bones.empty()||full.bones.size()!=full.target.bones||names.empty()||names.size()>512||
    full.bindposes.size()!=64*full.bones.size()||binds.size()!=64*names.size())return {};
 auto bindposeOk=[&](size_t fi,size_t li){
  for(size_t k=0;k<64;k+=4){
   float a,b;std::memcpy(&a,full.bindposes.data()+64*fi+k,4);std::memcpy(&b,binds.data()+64*li+k,4);
   if(!std::isfinite(a)||!std::isfinite(b)||std::abs(a-b)>1e-3f)return false;
  }
  return true;
 };
 std::map<std::string,int> liveByName;
 for(size_t j=0;j<names.size();++j){
  if(names[j].empty())return {};
  auto [it,inserted]=liveByName.emplace(names[j],int(j));
  if(!inserted)it->second=-2;
 }
 auto splitChain=[](const std::string& s,std::string& prefix,int& num,std::string& suffix)->bool{
  size_t end=s.size();
  while(end>0&&!std::isdigit(static_cast<unsigned char>(s[end-1])))--end;
  if(end==0)return false;
  size_t start=end;
  while(start>0&&std::isdigit(static_cast<unsigned char>(s[start-1])))--start;
  if(end-start>6)return false;
  prefix=s.substr(0,start);suffix=s.substr(end);num=std::stoi(s.substr(start,end-start));
  return true;
 };
 std::vector<uint16_t> out(full.bones.size());
 for(size_t i=0;i<full.bones.size();++i){
  const auto& bone=full.bones[i];
  if(bone.empty())return {};
  auto it=liveByName.find(bone);
  if(it!=liveByName.end()&&it->second>=0&&bindposeOk(i,size_t(it->second))){
   out[i]=uint16_t(it->second);continue;
  }
  if(bodyBone(bone))return {};
  std::string pfx,sfx;int num=0;
  if(!splitChain(bone,pfx,num,sfx))return {};
  int bestNum=-1,bestLive=-1;
  for(size_t k=0;k<full.bones.size();++k){
   if(k==i)continue;
   std::string cp,cs;int cn=0;
   if(!splitChain(full.bones[k],cp,cn,cs)||cp!=pfx||cs!=sfx||cn>=num||cn<=bestNum)continue;
   auto cit=liveByName.find(full.bones[k]);
   if(cit==liveByName.end()||cit->second<0||!bindposeOk(k,size_t(cit->second)))continue;
   bestNum=cn;bestLive=cit->second;
  }
  if(bestLive<0)return {};
  out[i]=uint16_t(bestLive);
 }
 return out;
}
inline std::string lodPaletteDiff(const SkeletonRenderer& full,const std::vector<std::string>& names,const Bytes& binds){
 if(lodPalette(full,names,binds)){
  return names.size()<full.bones.size()
   ?"ok(prefix "+std::to_string(names.size())+"/"+std::to_string(full.bones.size())+")"
   :"ok";
 }
 if(auto map=lodBoneMap(full,names,binds)){
  size_t fallback=0;
  for(size_t i=0;i<map->size();++i)if(names[(*map)[i]]!=full.bones[i])++fallback;
  return "ok(remapped "+std::to_string(full.bones.size())+"->"+std::to_string(names.size())
         +(fallback?",fallback="+std::to_string(fallback):"")+")";
 }
 if(full.bones.empty()||full.bones.size()!=full.target.bones)return "full-rig-invalid";
 if(binds.size()!=64*names.size())return "binds-size-mismatch";
 std::set<std::string> liveSet(names.begin(),names.end()),fullSet(full.bones.begin(),full.bones.end());
 std::string missing,extra;
 size_t missingCount=0,extraCount=0;
 for(const auto& b:full.bones)if(!liveSet.count(b)){if(missingCount<6)missing+=(missing.empty()?"":",")+b;++missingCount;}
 for(const auto& b:names)if(!fullSet.count(b)){if(extraCount<6)extra+=(extra.empty()?"":",")+b;++extraCount;}
 std::string out="bones="+std::to_string(names.size())+"/"+std::to_string(full.bones.size());
 if(missingCount)out+=" missing("+std::to_string(missingCount)+")=["+missing+"]";
 if(extraCount)out+=" extra("+std::to_string(extraCount)+")=["+extra+"]";
 size_t firstDiff=full.bones.size();
 const size_t common=std::min(names.size(),full.bones.size());
 for(size_t i=0;i<common;i++)if(names[i]!=full.bones[i]){firstDiff=i;break;}
 if(firstDiff<common)out+=" order-diff@"+std::to_string(firstDiff)+"("+names[firstDiff]+"!="+full.bones[firstDiff]+")";
 else if(common>0){
  size_t bindDiffs=0,worstBone=0;float worstDelta=0;
  for(size_t i=0;i<common;i++){
   bool bad=false;
   for(size_t j=0;j<16;j++){
    float a,b;std::memcpy(&a,full.bindposes.data()+64*i+4*j,4);std::memcpy(&b,binds.data()+64*i+4*j,4);
    float d=(!std::isfinite(a)||!std::isfinite(b))?1e9f:std::abs(a-b);
    if(d>1e-3f){bad=true;if(d>worstDelta){worstDelta=d;worstBone=i;}}
   }
   if(bad)++bindDiffs;
  }
  if(bindDiffs)out+=" bind-diff="+std::to_string(bindDiffs)+"(max="+std::to_string(worstDelta)+"@"+std::to_string(worstBone)+":"+names[worstBone]+")";
 }
 return out;
}
}
