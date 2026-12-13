// SPDX-License-Identifier: GPL-3.0-only
#include "morph.hpp"
#include <cassert>
#include <filesystem>
#include <iostream>
using namespace ms;
namespace fs=std::filesystem;
// Optional argument: a converted sample with the five-layer reference layout.
// Use a private test directory for all synthetic controls, never edit a MOD.
int main(int argc,char** argv){
 const auto dir=fs::absolute("build/morph-tests");fs::create_directories(dir);
 const bool sample=argc>1;
 ModelFile model;std::string spec;std::vector<float> blob;unsigned n=3;
 if(sample){
  model=std::move(*loadModelFile(argv[1],false));
  auto src=fs::path(argv[1]);spec=manifestText(src.string());
  std::ifstream f(src/"morph.bin",std::ios::binary);n=model.parts.at(1).geo.n;
  blob.resize(n*60);assert(f.read(reinterpret_cast<char*>(blob.data()),std::streamsize(blob.size()*4)));
  std::ifstream meta(src/"morph.json");spec.assign(std::istreambuf_iterator<char>(meta),{});
 }else{
  model.parts.resize(2);model.parts[1].spec.name="Part1";model.parts[1].geo.n=n;
  blob.resize(60*n);for(size_t i=0;i<blob.size();i++)blob[i]=float(i+1)/100;
 }
 auto crc=std::to_string(crc32(reinterpret_cast<const uint8_t*>(blob.data()),blob.size()*4));
 if(!sample)spec=R"({"version":1,"crc32":)"+crc+R"(,"defaults":{"$a":0,"$b":0,"$c":0,"$mode":0,"$off":1,"$speed":0.2},"parts":[{"name":"Part1","vertices":3,"base":0,"targets":[{"offset":120,"when":"1","weight":"$a"},{"offset":240,"when":"1","weight":"$b"},{"offset":360,"when":"1","weight":"$c"},{"offset":480,"when":"$mode && !$off","weight":"1"},{"offset":600,"when":"$mode == 2 && !$off","speed":"$speed","frequency":30}]}]})";
 std::ofstream(dir/"morph.json")<<spec;
 std::ofstream(dir/"morph.bin",std::ios::binary).write(reinterpret_cast<const char*>(blob.data()),std::streamsize(blob.size()*4));
 auto input=[&](int mode,int off,double speed){
  auto tmp=dir/"write.tmp";
  std::ofstream(tmp)<<"{\"crc32\":"<<crc<<",\"values\":{"<<(sample?"\"$boobssize\":0.375,\"$buttsize\":0.25,\"$thighssize\":0.5,\"$dildo\":" : "\"$a\":0.375,\"$b\":0.25,\"$c\":0.5,\"$mode\":")<<mode<<(sample?",\"$suit\":" : ",\"$off\":")<<off<<(sample?",\"$animspeed\":" : ",\"$speed\":")<<speed<<"}}";
  fs::rename(tmp,dir/"morph-input.json");
 };
 MorphRun run;input(0,1,.2);assert(run.load(dir.string(),model));
 auto verify=[&](float conditional,float animation){
  const auto& f=run.frames().at(0);assert(f.part==1);const float weights[]={.375f,.25f,.5f,conditional,animation};
  for(size_t i=0;i<n*10;i++){
   float expected=blob[i];for(int j=0;j<5;j++)expected+=blob[(j+1)*10*n+i]*weights[j];
   size_t k=i%10,v=i/10;float x=k<3?f32(f.positions.data()+v*12+k*4):k<6?f32(f.normals.data()+v*12+(k-3)*4):f32(f.tangents.data()+v*16+(k-6)*4);
   assert(std::abs(expected-x)<1.e-5);
  }
 };
 assert(run.update(0));verify(0,0);assert(!run.update(100));
 input(1,0,.2);assert(run.update(200));verify(1,0);
 input(2,0,.2);assert(run.update(300));verify(1,float(.5*(1+std::sin(.6))));
 input(2,0,0);assert(!run.update(400));assert(!run.update(500));
 input(2,1,.4);assert(run.update(600));verify(0,0);
 input(2,0,.4);assert(run.update(700));verify(1,float(.5*(1+std::sin(1.8))));
 std::ofstream(dir/"morph.bin",std::ios::binary|std::ios::app).write("test",4);
 bool rejected=false;try{run.load(dir.string(),model);}catch(const std::exception&){rejected=true;}assert(rejected);
 std::cout<<"Morph PASS: "<<n<<" vertices, 10 channels, stacked deltas, gates, freeze/resume, speed, CRC\n";
}
