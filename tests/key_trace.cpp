// SPDX-License-Identifier: GPL-3.0-only
#include "migoto/engine.hpp"
#include <iostream>
#include <stdexcept>
using namespace std;
#ifdef WITH_XXMI
// Host adapters: keep upstream cycle cursor, column scanner and recursive dispatch.
struct HackerDevice {int x,y;};
struct KeyOverride {int x,y,allow;
 bool MatchesCurrent(HackerDevice* d){return x==d->x&&y==d->y;}
 void Activate(HackerDevice* d,bool){if(allow)*d={x,y};}
};
struct KeyOverrideCycle {
 vector<KeyOverride> presets; bool smart,wrap; int current=-1;
 void UpdateCurrent(HackerDevice*);void DownEvent(HackerDevice*);void BackEvent(HackerDevice*);
};
struct CommandListState {bool post=false,aborted=false;int recursion=0;string trace;};
struct Command {virtual ~Command()=default;virtual void run(CommandListState*)=0;};
struct CommandList {using Commands=vector<shared_ptr<Command>>;Commands commands;CommandList* ResolveCommandList(){return this;}};
struct Section {CommandList command_list,post_command_list;};
struct RunExplicitCommandList:Command {bool run_pre_and_post_together=false;Section* command_list_section;void run(CommandListState*) override;};
struct Marker:Command {char c;explicit Marker(char v):c(v){}void run(CommandListState* s)override{if(c=='!')s->aborted=true;else s->trace+=c;}};
#define LogInfo(...)
#define LogOverlayW(...)
#define COMMAND_LIST_LOG(...)
#define MAX_COMMAND_LIST_RECURSION 256
#define profile_command_list_start(...)
#define profile_command_list_end(...)
#define profile_command_list_cmd_start(...)
#define profile_command_list_cmd_end(...)
struct command_list_profiling_state {};
#include "xxmi_key.inc"
#endif
static void cycles(){
 for(int f=0;f<4;f++)for(int init:{0,1,9})for(string seq:{"AAABBBAB","BBBAAABA"}){
  migoto::Engine e;
  e.load({{"","[Constants]\nglobal $x = "+to_string(init)+"\nglobal $y = 3\n[KeyPick]\nkey = A\nback = B\ntype = cycle\nsmart = "+to_string(f&1)+"\nwrap = "+to_string(f>>1)+"\n$x = 0,1,2,\n$y = 3,4\ncondition = 1,0,1\n"}});e.start();
#ifdef WITH_XXMI
  HackerDevice device{init,3};KeyOverrideCycle ref;ref.smart=f&1;ref.wrap=f>>1;
  KeyOverrideCycleParam x,y,c;x.buf="0,1,2,";y.buf="3,4";c.buf="1,0,1";
  for(;;){bool a=x.next(),b=y.next(),d=c.next();if(!a&&!b&&!d)break;ref.presets.push_back({stoi(x.cur),stoi(y.cur),stoi(c.cur)});}
#endif
  int frame=0;
  for(char k:seq){
   if(k=='A')e.keyDown("KeyPick");else e.keyBack("KeyPick");e.frame(++frame);
   int pos=e.keys.at(0).current;float a=e.globals.at("$x").value,b=e.globals.at("$y").value;
#ifdef WITH_XXMI
   if(k=='A')ref.DownEvent(&device);else ref.BackEvent(&device);
   if(pos!=ref.current||a!=device.x||b!=device.y)throw runtime_error("XXMI cycle mismatch: "+seq+" step "+to_string(frame));
#endif
   cout<<pos<<' '<<a<<' '<<b<<'\n';
  }
 }
 migoto::Engine h;h.load({{"","[Constants]\nglobal $x = 0\n[KeyHold]\nkey = H\ntype = hold\ncondition = $x == 7\n$x = 1\n[KeyToggle]\nkey = T\ntype = toggle\n$x = 3\n"}});h.start();h.globals.at("$x").value=7;
 int frame=0;for(char k:string("HThTTT")){if(k=='H')h.keyDown("KeyHold");else if(k=='h')h.keyUp("KeyHold");else h.keyDown("KeyToggle");h.frame(++frame);cout<<h.globals.at("$x").value<<'\n';}
}
static void lists(){
 // A key calls a chain. Each list marks pre and post. One edge is explicit pre/post or normal.
 for(int depth:{2,3,8,16,32,64})for(int mode=0;mode<3;mode++)for(bool abort:{false,true}){
  string ini="[Constants]\nglobal $trace = 0\n[KeyStart]\nkey = Z\nrun = CommandList0\n";
#ifdef WITH_XXMI
  vector<Section> sections(depth);
#endif
  for(int i=0;i<depth;i++){
   int edge=i==depth/2-1?mode:0;
   ini+="[CommandList"+to_string(i)+"]\n$trace = 1\npost $trace = 2\n";
   if(i+1<depth)ini+=string(edge==1?"pre ":edge==2?"post ":"")+"run = CommandList"+to_string(i+1)+"\n";
   if(abort&&i==depth-1)ini+="pre handling = abort\n";
   ini+="$trace = 3\npost $trace = 4\n";
#ifdef WITH_XXMI
   auto& pre=sections[i].command_list.commands;auto& post=sections[i].post_command_list.commands;
   pre.push_back(make_shared<Marker>('1'));post.push_back(make_shared<Marker>('2'));
   if(i+1<depth){auto r=make_shared<RunExplicitCommandList>();r->command_list_section=&sections[i+1];r->run_pre_and_post_together=edge!=0;
    if(edge!=2)pre.push_back(r);if(edge!=1)post.push_back(r);}
   if(abort&&i==depth-1)pre.push_back(make_shared<Marker>('!'));
   pre.push_back(make_shared<Marker>('3'));post.push_back(make_shared<Marker>('4'));
#endif
  }
  migoto::Engine e;e.load({{"",ini}});e.start();vector<migoto::Event> events;e.trace=&events;e.keyDown("KeyStart");e.frame(1);
  string got;for(auto& event:events)if(event.kind==migoto::Event::Assign)got+=char('0'+int(event.after));
  int half=depth/2;
  string expected=string(depth,'1')+(abort?"":string(depth,'3'))+string(depth,'2')+string(depth,'4');
  if(mode==1)expected=string(depth,'1')+(abort?"":string(depth-half,'3')+string(depth-half,'2')+string(depth-half,'4')+string(half,'3'))+string(half,'2')+string(half,'4');
  if(mode==2)expected=string(half,'1')+string(half,'3')+string(half,'2')+string(depth-half,'1')+(abort?"":string(depth-half,'3')+string(depth-half,'2')+string(depth,'4'));
#ifdef WITH_XXMI
  CommandListState a,b;b.post=true;_RunCommandList(&sections[0].command_list,&a);_RunCommandList(&sections[0].post_command_list,&b);
  if(a.trace+b.trace!=expected)throw runtime_error("upstream order: "+a.trace+b.trace+" vs "+expected);
#endif
  if(got!=expected)throw runtime_error("native order: "+got+" vs "+expected);
 }
}
static void prefixes(){
 migoto::Engine e;
 e.load({{"","[Constants]\nglobal $x = 0\nglobal $guard = 0\nglobal $pre = 0\nglobal $post = 0\n"
  "[KeyPick]\nkey = K\ntype = cycle\nsmart = false\n$x = 1,2,3\ncondition = $guard\nrun = CommandListA,CommandListB\n"
  "[CommandListA]\n$pre = $pre*10+1\npost $post = $post*10+3\n"
  "[CommandListB]\n$pre = $pre*10+2\npost $post = $post*10+4\n"}});
 e.start();e.keyDown("KeyPick");e.frame(1);e.keyDown("KeyPick");e.frame(2);
 if(e.globals.at("$x").value!=0||e.globals.at("$pre").value!=0)throw runtime_error("guard lost on short column");
 e.globals.at("$guard").value=1;e.keyDown("KeyPick");e.frame(3);
 if(e.globals.at("$x").value!=3||e.globals.at("$pre").value!=122||e.globals.at("$post").value!=344)throw runtime_error("cycle run prefix");
}
int main(){cycles();lists();prefixes();}
