// SPDX-License-Identifier: GPL-3.0-only
// Standalone integration test. Reuse the fake Unity runtime without altering its test driver.
#include "model_fixture.hpp"
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wreturn-type"
#define main unused_runtime_test_driver
#include "runtime_test.cpp"
#undef main
#pragma GCC diagnostic pop

namespace {
Ptr originalMesh=0,animatedMesh=0;
std::array<Ptr,3> channels{};
unsigned uploads=0;
void dynamicMesh(Ptr mesh,Ptr){assert(mesh!=originalMesh);animatedMesh=mesh;}
void capture(unsigned slot,Ptr mesh,Ptr array){
 assert(mesh!=originalMesh);
 if(mesh==animatedMesh){assert(!channels[slot]||channels[slot]==array);channels[slot]=array;if(!slot)++uploads;}
}
void positions(Ptr m,Ptr a,Ptr meta){capture(0,m,a);setPos(m,a,meta);}
void normals(Ptr m,Ptr a,Ptr){capture(1,m,a);}
void tangents(Ptr m,Ptr a,Ptr){capture(2,m,a);}
Ptr morphResolve(abi::Offset o){switch(o){
 case abi::meshDynamic:return reinterpret_cast<Ptr>(&dynamicMesh);
 case abi::setPositions:return reinterpret_cast<Ptr>(&positions);
 case abi::setNormals:return reinterpret_cast<Ptr>(&normals);
 case abi::setTangents:return reinterpret_cast<Ptr>(&tangents);
 default:return resolve(o);
}}
void checkChannels(float weight){for(unsigned k=0;k<3;++k){assert(channels[k]);assert(load<float>(channels[k]+0x20)==float(k+1)*weight);}}
}
int main(){
 Fake fake;f=&fake;abi::allocVerified=true;
 std::string root=std::string(std::getenv("TMPDIR")?std::getenv("TMPDIR"):"/tmp")+"/morph-runtime-XXXXXX";
 assert(mkdtemp(root.data()));const auto temp=std::filesystem::canonical(root);
 std::string pkg="com.miHoYo.Yuanshen",media=root+"/media",shared=media+"/"+pkg+"/GIBox",dir=shared+"/models/M";
 Spec spec;spec.channels=true;spec.withTarget(fixture::target("Body"));writeModel(dir,spec);
 std::vector<float> data(60,0);data[30]=1;data[33]=2;data[36]=3;
 auto bytes=fixture::floats(data);std::string crc=std::to_string(crc32(bytes.data(),bytes.size()));
 write(dir+"/morph.bin",bytes.data(),bytes.size());
 write(dir+"/morph.json",R"({"version":1,"crc32":)"+crc+R"(,"defaults":{"$a":1},"parts":[{"name":"Part0","vertices":3,"base":0,"targets":[{"offset":120,"when":"1","weight":"$a"}]}]})");
 auto weight=[&](float value){write(dir+"/value.tmp",R"({"crc32":)"+crc+R"(,"values":{"$a":)"+std::to_string(value)+"}}");std::filesystem::rename(dir+"/value.tmp",dir+"/morph-input.json");};
 auto control=[&](bool active){write(shared+"/ctl.tmp",active?R"({"enabled":true,"selected":["M"]})":R"({"enabled":false,"selected":[]})");std::filesystem::rename(shared+"/ctl.tmp",shared+"/control.json");};
 originalMesh=f->mesh();Ptr world=f->renderer(originalMesh),ui=f->renderer(originalMesh);f->world(world);f->scene={world,ui};
 Engine e(f->base);e.resolver=morphResolve;
 Ptr manager=f->alloc(0x2950);store<uint8_t>(manager+abi::managerActive,1);store<Ptr>(f->base+abi::nativeAllocator,manager);
 Runtime runtime(e,pkg,root+"/private",media,false);
 control(true);for(unsigned t=10000;t<=12000;t+=200)runtime.tick(t);
 assert(animatedMesh&&animatedMesh==f->obj[world].mesh&&animatedMesh==f->obj[ui].mesh);assert(uploads==1);checkChannels(1);
 Ptr skin=f->lastWeights;weight(.5f);runtime.tick(12080);assert(uploads==2);checkChannels(.5f);
 runtime.tick(12100);assert(uploads==2&&f->lastWeights==skin);weight(0);runtime.tick(12180);assert(uploads==3);checkChannels(0);
 control(false);runtime.tick(13000);assert(f->obj[world].mesh==originalMesh&&f->obj[ui].mesh==originalMesh);
 weight(.75f);runtime.tick(14000);assert(uploads==3&&!alive(animatedMesh));
 for(auto& entry:f->handles)for(Ptr array:channels)assert(entry.second!=array);
 channels={};animatedMesh=0; // disabling released the whole set; enabling builds a fresh clone
 control(true);runtime.tick(15000);assert(uploads==4);checkChannels(.75f);
 runtime.shutdown();assert(f->obj[world].mesh==originalMesh&&f->handles.empty());
 assert(std::filesystem::canonical(root)==temp&&temp.filename().string().find("morph-runtime-")==0);std::filesystem::remove_all(temp);
 std::cout<<"Morph runtime PASS: shared clone, channel reuse, idle suppression, restored skin, disable/resume, GC release\n";
}
