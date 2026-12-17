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
 for(const std::string owner:{"avatar_girl_sword_odette","avatar_girl_catalyst_vodyanitsa","avatar_girl_sword_vesna"}){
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
}
