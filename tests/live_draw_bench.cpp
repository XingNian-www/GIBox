// Run with a converted model directory. No device or GPU needed.
#include "logic_game.hpp"
#include <iostream>
#include <cstdlib>
#include <new>

static size_t allocations,allocationBytes;
void* operator new(std::size_t n){
 ++allocations;
 allocationBytes+=n;
 if(auto* p=std::malloc(n?n:1))return p;
 throw std::bad_alloc();
}
void operator delete(void* p)noexcept{std::free(p);}
void operator delete(void* p,std::size_t)noexcept{std::free(p);}

int main(int argc,char** argv){
 if(argc!=2)return 2;
 auto model=ms::loadModelFile(argv[1],true,true,-1,{},false,true);
 auto& spec=model->logic;
 ms::LogicDriver driver(spec,{},ms::LogicDriver::Source::VulkanModel);
 std::vector<migoto::DrawInfo> draws;
 for(const auto& pass:spec.passes){
  migoto::DrawInfo d;d.live=true;d.packedMaterials=true;d.checks=pass.checks;d.call=pass.call;
  for(const auto& [slot,h]:pass.bindings)d.bindings.emplace(slot,migoto::Ref::game(h));
  draws.push_back(std::move(d));
 }
 using Clock=std::chrono::steady_clock;
 std::vector<long long> ns;ns.reserve(50000);
 size_t count=0,packed=0,alloc=0,bytes=0;uint64_t digest=1;
 for(int frame=0;frame<2100;frame++){
  for(const auto& [var,choices]:model->variants.vars)if(!choices.empty())driver.set(var,choices[frame%choices.size()]);
  for(size_t i=0;i<draws.size();i++){
   auto& d=draws[i];auto& name=spec.passes[i].name;
   if(!spec.parts.count(name)){driver.useRelated(name,driver.observe(d));continue;}
   auto before=allocations,bytesBefore=allocationBytes;auto start=Clock::now();
   auto plan=driver.drawLive(name,d);
   auto elapsed=std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now()-start).count();
   if(frame>=100){alloc+=allocations-before;bytes+=allocationBytes-bytesBefore;ns.push_back(elapsed);count++;packed+=plan.packed;}
   for(unsigned char c:plan.signature)digest=digest*131+c;
   for(auto end:plan.packedSignatureEnds)digest=digest*131+end;
   digest=digest*131+plan.original+plan.total*2;
  }
  driver.present(frame/60.0);
 }
 if(!count||!packed)return 1;
 std::sort(ns.begin(),ns.end());
 std::cout<<"calls="<<count<<" packed="<<packed<<" digest="<<digest<<" allocations/call="<<double(alloc)/count
          <<" allocated_bytes/call="<<double(bytes)/count<<" median_ns="<<ns[count/2]<<" p99_ns="<<ns[count*99/100]<<'\n';
}
