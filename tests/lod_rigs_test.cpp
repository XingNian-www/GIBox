#include "lod_rigs.hpp"
#include <cassert>
#include <iostream>
int main(){
 using namespace ms;
 LodRigCache cache;
 auto a=std::make_shared<std::vector<SkeletonRenderer>>();
 auto b=std::make_shared<std::vector<SkeletonRenderer>>();
 assert(cache.begin("A")&&cache.begin("B")&&!cache.begin("A"));
 cache.finish("A",a);cache.finish("B",b);
 assert(cache.lookup("A")==a&&cache.lookup("B")==b);
 assert(cache.begin("retry"));cache.finish("retry",{});assert(cache.begin("retry"));
 for(int i=0;i<8;++i){
  assert(cache.lookup("A")==a);
  auto owner=std::to_string(i);assert(cache.begin(owner));cache.finish(owner,b);
 }
 assert(!cache.lookup("B")&&cache.lookup("A")==a&&cache.recent.size()==8);
 for(const std::string owner:{"avatar_girl_sword_odette","avatar_girl_catalyst_vodyanitsa","avatar_girl_sword_vesna","avatar_lady_bow_anastasya"}){
  auto rigs=fullRig("app/src/main/assets/offline-skeletons.json",owner);
  auto body=std::find_if(rigs.begin(),rigs.end(),[](auto& r){return r.name=="Body";});
  assert(body!=rigs.end());auto names=body->bones;auto binds=body->bindposes;
  assert(lodPalette(*body,names,binds));
  std::swap(names.at(0),names.at(1));assert(!lodPalette(*body,names,binds));
  names=body->bones;names.push_back("Extra");binds.resize(binds.size()+64);assert(lodPalette(*body,names,binds));
  names=body->bones;binds=body->bindposes;names.pop_back();binds.resize(binds.size()-64);assert(lodPalette(*body,names,binds));
  names=body->bones;binds=body->bindposes;float jitter=0;std::memcpy(&jitter,binds.data(),4);jitter+=2e-4f;std::memcpy(binds.data(),&jitter,4);assert(lodPalette(*body,names,binds));
  float invalid=1000;std::memcpy(binds.data(),&invalid,4);assert(!lodPalette(*body,names,binds));
  std::cout<<owner<<" full vertices="<<body->target.vertices<<" bones="<<body->target.bones<<" slots="<<body->target.submeshes<<" PASS\n";
 }
 // Reordered/inserted bones (Gauze01_LOD1-style) and dropped non-body chain tips (Body_LOD1-style).
 {
  auto rigs=fullRig("app/src/main/assets/offline-skeletons.json","avatar_lady_bow_anastasya");
  auto body=std::find_if(rigs.begin(),rigs.end(),[](auto& r){return r.name=="Body";});
  assert(body!=rigs.end()&&body->bones.size()==86);
  // Drop Bone_SkirtA11_L (76) and Bone_SkirtA11_R (77) -> remaining 84 bones shifted.
  std::vector<std::string> liveNames;Bytes liveBinds;
  for(size_t i=0;i<body->bones.size();++i){
   if(body->bones[i]=="Bone_SkirtA11_L"||body->bones[i]=="Bone_SkirtA11_R")continue;
   liveNames.push_back(body->bones[i]);
   liveBinds.insert(liveBinds.end(),body->bindposes.begin()+64*i,body->bindposes.begin()+64*(i+1));
  }
  auto map=lodBoneMap(*body,liveNames,liveBinds);
  assert(map&&map->size()==86);
  assert(liveNames[(*map)[76]]=="Bone_SkirtA01_L"&&liveNames[(*map)[77]]=="Bone_SkirtA01_R");
  assert(liveNames[(*map)[84]]=="Bone_ThighTwist01_L"&&(*map)[84]==82);
  assert(liveNames[(*map)[85]]=="Bone_ThighTwist01_R"&&(*map)[85]==83);
  assert(lodPaletteDiff(*body,liveNames,liveBinds).find("ok(remapped 86->84,fallback=2)")!=std::string::npos);
  // Dropping a core body bone must still be rejected.
  std::vector<std::string> noBody;Bytes noBodyBinds;
  for(size_t i=0;i<body->bones.size();++i){
   if(body->bones[i].find("Pelvis")!=std::string::npos)continue;
   noBody.push_back(body->bones[i]);
   noBodyBinds.insert(noBodyBinds.end(),body->bindposes.begin()+64*i,body->bindposes.begin()+64*(i+1));
  }
  assert(noBody.size()<body->bones.size()&&!lodBoneMap(*body,noBody,noBodyBinds));
  // Inserting extra bones in the middle (Gauze01_LOD1-style) maps every full bone cleanly.
  auto gauze=std::find_if(rigs.begin(),rigs.end(),[](auto& r){return r.name=="Gauze01";});
  assert(gauze!=rigs.end()&&gauze->bones.size()==47);
  std::vector<std::string> gNames=gauze->bones;Bytes gBinds=gauze->bindposes;
  gNames.insert(gNames.begin()+11,{"Bone_SkirtA06_L","Bone_SkirtA06_R"});
  gBinds.insert(gBinds.begin()+64*11,128,0);
  auto gMap=lodBoneMap(*gauze,gNames,gBinds);
  assert(gMap&&gMap->size()==47&&(*gMap)[10]==10&&(*gMap)[11]==13);
  assert(lodPaletteDiff(*gauze,gNames,gBinds)=="ok(remapped 47->49)");
 }
}
