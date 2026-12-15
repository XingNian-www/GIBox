// SPDX-License-Identifier: GPL-3.0-only
// Each converted input pass starts with an independent engine.
#include "logic_game.hpp"
#include <iostream>

static void viewport(migoto::Engine& e){
 e.host["res_width"]=e.host["window_width"]=2400;
 e.host["res_height"]=e.host["window_height"]=1080;
}
static void probe(const ms::LogicSpec& spec,const ms::LogicSpec::Pass& pass){
 ms::LogicDriver driver(spec,{},ms::LogicDriver::Source::VulkanModel);
 auto& engine=driver.core();viewport(engine);
 migoto::DrawInfo draw;draw.live=true;draw.checks=pass.checks;draw.call=pass.call;
 for(const auto& [slot,hash]:pass.bindings)draw.bindings[slot]=migoto::Ref::game(hash);
 migoto::DrawUndo undo;
 const bool indexed=spec.parts.count(pass.name)!=0;
 if(indexed){
  auto result=engine.draw(draw,&undo);
  if(!result.draws.empty()){
   std::cout<<pass.name<<" ranges:";
   for(const auto& issued:result.draws){
    if(issued.args.size()>=2)std::cout<<" "<<issued.args[0]<<"@"<<issued.args[1];
    else std::cout<<" "<<issued.kind;
   }
   std::cout<<std::endl;
  }
  for(const auto& reason:result.unsupportedCommands)std::cout<<pass.name<<" unsupported: "<<reason<<std::endl;
 }else{
  auto result=driver.observe(draw,&undo);
  if(!result.unsupported.empty())throw std::runtime_error(pass.name+": "+result.unsupported.front());
 }
 auto writes=driver.frameWrites(undo,true);
 undo.commit();
 if(indexed&&writes.values.empty())return;
 engine.frame(0.01);
 writes.apply();
 std::cout<<pass.name<<" writes="<<writes.values.size();
 for(const auto& [var,value]:writes.values)std::cout<<" "<<var->name<<"="<<value;
 engine.sampleKeyGuards=true;
 engine.frame(0.02);
 auto states=engine.keyStates();
 std::map<std::string,std::map<int,int>> counts;
 for(size_t i=0;i<states.size();++i)++counts[engine.keys.at(i).ns][states[i].available];
 for(const auto& [ns,byState]:counts){
  std::cout<<" "<<ns;
  for(const auto& [state,n]:byState)std::cout<<" ["<<state<<"]="<<n;
 }
 std::cout<<std::endl;
 for(const auto& [var,value]:writes.values){
  if(var->value!=0)throw std::runtime_error("missing post reset: "+var->name);
 }
 for(size_t i=0;i<states.size();++i){
  if(states[i].available!=1)continue;
  ms::LogicDriver fresh(spec,{},ms::LogicDriver::Source::VulkanModel);
  auto& core=fresh.core();viewport(core);core.frame(.01);
  auto& key=core.keys.at(i);
  if(key.type!="cycle"&&key.type!="toggle")continue;
  auto activate=[&](){
   if(indexed)core.draw(draw);
   else fresh.observe(draw);
  };
  for(int seq=1;seq<=3;++seq){
  activate();
  if(!core.appKey(key,migoto::Engine::KeyInput::Press,-1,seq))throw std::runtime_error(key.section());
  core.frame(.02*seq+.01);
  if(core.appResult!=migoto::Engine::KeyResult::Applied)throw std::runtime_error("blocked: "+key.section());
  activate();
  core.sampleKeyGuards=true;
  core.frame(.02*seq+.02);
  const auto after=core.keyStates();
  size_t changed=0;
  for(size_t j=0;j<after.size();++j)changed+=after[j].available!=states[j].available;
  if(changed||key.section()=="KeyLock")std::cout<<pass.name<<" "<<key.section()<<" press="<<seq<<" changed guards="<<changed<<std::endl;
  for(const auto& [var,value]:core.persistent())if(!std::isfinite(value))throw std::runtime_error(var);
  }
 }
}

int main(int argc,char** argv){
 if(argc<2)return 2;
 for(int i=1;i<argc;++i){
  auto m=ms::JsonParser(ms::manifestText(argv[i])).parse();
  auto spec=ms::logicOf(m,argv[i],ms::animationOf(m),ms::summaryOf(m).variants);
  std::cout<<spec.mainNs<<std::endl;
  for(const auto& pass:spec.passes)probe(spec,pass);
 }
 return 0;
}
