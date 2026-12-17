// SPDX-License-Identifier: GPL-3.0-only
#pragma once
// What the PC game's 3DMigoto shows for each character (0.7.82), and what this device's index uploads were tied to.
//
// GIBox/pc-hashes.json (the App installs it; tools/make_pc_hashes.py compacts GI-Model-Importer-Assets
// PlayerCharacterData/*/hash.json, GPL-3.0): per PC character (an outfit is its own one) and component its index-buffer
// hash, the index where each draw starts (= match_first_index), the counts where the source has them, and the
// textures each draw binds by slot (Diffuse, LightMap, NormalMap ...). A texture-only mod's hash is looked up here:
// an index-buffer hash names the component and all its draw starts, a texture hash the component, the draw and the
// slot it is in. Texture hashes cannot be recomputed on Android (its textures are other files), so this table is the
// only way to tell what one is.
//
// GIBox/hash-map.json (written by the Runtime): an index-buffer hash this device's upload reproduced, tied to the one
// mesh read with that upload's index and vertex counts, so a later session finds the mesh without the capture.
#include "core.hpp"
#include "json.hpp"
#include <algorithm>
#include <array>
#include <cctype>
#include <map>
#include <set>
#include <string>
#include <utility>
#include <vector>

namespace ms::pcdb {

inline std::string lower(std::string s){for(auto& c:s)c=char(std::tolower(static_cast<unsigned char>(c)));return s;}
inline bool hex8(const std::string& s){return s.size()==8&&s.find_first_not_of("0123456789abcdef")==std::string::npos;}
// The material property a PC slot is on Android: "" when GIBox writes no such property.
inline std::string role(const std::string& slot){auto s=lower(slot);if(s=="diffuse")return "diffuse";if(s=="lightmap")return "lightmap";if(s=="normalmap")return "normal";
 if(s=="shadowramp"){return "ramp";}return s;}

struct Component {std::string character,name,ib;unsigned avatar=0;std::vector<uint64_t> indexes,counts;std::vector<std::vector<std::pair<std::string,std::string>>> textures;};
struct Use {size_t component=0;size_t submesh=0;std::string slot;};
struct StreamLayout {
 std::string ib;
 std::array<std::string,4> vb{};
 unsigned vertices=0;
 std::vector<std::pair<unsigned,unsigned>> ranges;
};
struct Db {std::map<std::string,std::vector<StreamLayout>> streams;std::string commit,date,source;std::vector<Component> comps;std::map<std::string,std::vector<size_t>> byIb;std::map<std::string,std::vector<Use>> byTexture;
 std::map<std::string,unsigned> characters;   // PC character -> AvatarId (0: not tied)
 bool empty()const{return comps.empty();}};

inline uint64_t count(const Json& v,const char* what){require(v.type==Json::Number&&v.number>=0&&v.number<4294967296.0&&v.number==double(uint64_t(v.number)),std::string("pc-hashes：")+what+" 无效");return uint64_t(v.number);}
inline Db parse(const std::string& text){Json j=JsonParser(text).parse();Db d;
 require(j.type==Json::Object&&j.at("format").string=="gibox-pc-hashes","不是 GIBox 的 PC hash 数据库");require(j.at("version").type==Json::Number&&j.at("version").number==1,"PC hash 数据库版本不受支持");
 d.commit=j.at("commit").string;d.date=j.at("date").string;d.source=j.at("source").string;
 auto streams=[&](const Json& row){
  StreamLayout layout;layout.ib=lower(row.at("ib").string);
  if(!hex8(layout.ib))return;
  unsigned i=0;
  for(const auto* key:{"position_vb","blend_vb","texcoord_vb","draw_vb"}){
   const auto value=lower(row.at(key).string);
   if(hex8(value)&&value!="00000000")layout.vb[i]=value;
   ++i;
  }
  if(row.at("vertices").type==Json::Number)layout.vertices=count(row.at("vertices"),"vertices");
  const auto& starts=row.at("indexes").array;const auto& sizes=row.at("counts").array;
  if(starts.empty()||starts.size()>64||(!sizes.empty()&&sizes.size()!=starts.size()))return;
  for(size_t k=0;k<starts.size();++k)layout.ranges.emplace_back(count(starts[k],"first"),sizes.empty()?0:count(sizes[k],"count"));
  d.streams[layout.ib].push_back(std::move(layout));
 };
 for(const auto& row:j.at("verifiedStreams").array)streams(row);
 const auto& cs=j.at("characters");require(cs.type==Json::Array&&cs.array.size()<=1024,"pc-hashes：characters 无效");
 for(auto& c:cs.array){require(c.type==Json::Object&&!c.at("name").string.empty(),"pc-hashes：character 无效");auto name=c.at("name").string;unsigned avatar=0;
  if(c.at("avatar").type==Json::Number){auto a=count(c.at("avatar"),"avatar");require(a==0||(a>=10000000&&a<=10001999),"pc-hashes：avatar 无效："+name);avatar=unsigned(a);}
  d.characters[name]=avatar;const auto& ps=c.at("components");require(ps.type==Json::Array&&ps.array.size()<=64,"pc-hashes：components 无效："+name);
  for(auto& p:ps.array){require(p.type==Json::Object,"pc-hashes：component 无效："+name);streams(p);Component x;x.character=name;x.avatar=avatar;x.name=p.at("name").string;x.ib=lower(p.at("ib").string);
   require(x.ib.empty()||hex8(x.ib),"pc-hashes：ib 无效："+name+" "+x.name);
   for(auto* k:{"indexes","counts"}){const auto& a=p.at(k);if(a.type!=Json::Array)continue;require(a.array.size()<=64,"pc-hashes："+std::string(k)+" 无效");for(auto& v:a.array)(std::string(k)=="indexes"?x.indexes:x.counts).push_back(count(v,k));}
   const auto& t=p.at("textures");if(t.type==Json::Array){require(t.array.size()<=64,"pc-hashes：textures 无效");for(auto& sub:t.array){std::vector<std::pair<std::string,std::string>> s;
     if(sub.type==Json::Array)for(auto& b:sub.array)if(b.type==Json::Array&&b.array.size()==2&&b.array[0].type==Json::String&&hex8(lower(b.array[1].string)))s.push_back({b.array[0].string,lower(b.array[1].string)});
     x.textures.push_back(std::move(s));}}
   size_t at=d.comps.size();if(!x.ib.empty())d.byIb[x.ib].push_back(at);
   for(size_t k=0;k<x.textures.size();k++)for(auto& b:x.textures[k])d.byTexture[b.second].push_back({at,k,b.first});
   d.comps.push_back(std::move(x));}}
 return d;}

// The PC characters a mod is for: those whose index buffers its rules name (an outfit is its own PC character);
// without such a hash, those tied to its AvatarId (every outfit of it).
inline std::set<std::string> charactersFor(const Db& d,unsigned avatar,const std::vector<std::string>& hashes,std::string* how=nullptr){std::set<std::string> out;
 for(auto& h:hashes){auto it=d.byIb.find(lower(h));if(it!=d.byIb.end())for(size_t i:it->second)out.insert(d.comps[i].character);}
 if(!out.empty()){if(how)*how="依据规则中的索引缓冲 hash";return out;}
 if(avatar){for(auto& c:d.characters)if(c.second==avatar)out.insert(c.first);}if(how)*how=out.empty()?"无：规则中没有 PC 角色的索引缓冲 hash，AvatarId "+std::to_string(avatar)+" 也对应不到":"依据 AvatarId "+std::to_string(avatar);
 return out;}

// ---------------------------------------------------------------- this device's index uploads (hash-map.json)
// owner (1.0.3): for a mesh of no avatar (an NPC, a monster), the name at the top of its skeleton, for reading only.
struct Mesh {std::string ib,variant,character,component,renderer,mesh,avatar,build,owner;unsigned vertices=0,bones=0;std::vector<std::pair<uint32_t,uint32_t>> subs;};
// base (1.0.3): a table this one overlays (the bundled one under this device's), looked up when byIb has no entry, so
// that the ~30000 bundled entries are not copied each time a capture adds one.
struct DeviceMap {std::map<std::string,Mesh> byIb;const DeviceMap* base=nullptr;
 const Mesh* find(const std::string& ib)const{auto it=byIb.find(ib);if(it!=byIb.end())return &it->second;return base?base->find(ib):nullptr;}
 template<class F> void each(F f)const{for(auto& kv:byIb)f(kv.second);
  for(const DeviceMap* b=base;b;b=b->base)for(auto& kv:b->byIb){bool over=false;for(const DeviceMap* u=this;u!=b;u=u->base)over=over||u->byIb.count(kv.first);if(!over)f(kv.second);}}
 bool empty()const{return byIb.empty()&&(!base||base->empty());}};
// One mesh entry of a hash map.
inline Mesh parseMesh(const Json& x){require(x.type==Json::Object,"设备 hash 表：mesh 无效");Mesh e;e.ib=lower(x.at("ib").string);require(hex8(e.ib),"设备 hash 表：ib 无效");
 e.variant=x.at("variant").string;e.character=x.at("character").string;e.component=x.at("component").string;e.renderer=x.at("renderer").string;e.mesh=x.at("mesh").string;e.avatar=x.at("avatar").string;e.build=x.at("build").string;e.owner=x.at("owner").type==Json::String?x.at("owner").string:std::string();
 e.vertices=unsigned(count(x.at("vertices"),"vertices"));e.bones=x.at("bones").type==Json::Number?unsigned(count(x.at("bones"),"bones")):0;require(!e.mesh.empty()&&e.vertices>0,"设备 hash 表：网格信息无效："+e.ib);
 const auto& s=x.at("submeshes");require(s.type==Json::Array&&!s.array.empty()&&s.array.size()<=64,"设备 hash 表：submeshes 无效");
 for(auto& p:s.array){require(p.type==Json::Array&&p.array.size()==2,"设备 hash 表：submesh 无效");e.subs.push_back({uint32_t(count(p.array[0],"start")),uint32_t(count(p.array[1],"count"))});}
 return e;}
// The tools and the runtime write one mesh per line after the header line (1.0.3): read so, one small document at a
// time (the bundled table of characters, NPCs and monsters is ~30000 entries; a whole document of it took ~120 MiB);
// any other layout as one document.
inline DeviceMap parseMap(const std::string& text){DeviceMap m;
 static const std::string head="{\"format\":\"gibox-hash-map\",\"version\":1,\"meshes\":[";
 if(text.compare(0,head.size(),head)==0&&text.size()>head.size()&&text[head.size()]=='\n'){size_t at=head.size()+1;bool closed=false;
  while(at<text.size()){size_t nl=text.find('\n',at);if(nl==std::string::npos)nl=text.size();std::string line=text.substr(at,nl-at);at=nl+1;
   while(!line.empty()&&(line.back()=='\r'||line.back()==' ')){line.pop_back();}if(line.empty())continue;
   if(line=="]}"){closed=true;break;}if(line.back()==',')line.pop_back();
   require(m.byIb.size()<262144,"设备 hash 表：meshes 过多");Mesh e=parseMesh(JsonParser(line).parse());m.byIb[e.ib]=std::move(e);}
  require(closed,"设备 hash 表：没有结尾");return m;}
 Json j=JsonParser(text).parse();
 require(j.type==Json::Object&&j.at("format").string=="gibox-hash-map"&&j.at("version").type==Json::Number&&j.at("version").number==1,"不是 GIBox 的设备 hash 表");
 const auto& a=j.at("meshes");require(a.type==Json::Array&&a.array.size()<=262144,"设备 hash 表：meshes 无效");
 for(auto& x:a.array){Mesh e=parseMesh(x);m.byIb[e.ib]=std::move(e);}
 return m;}
inline std::string writeMap(const DeviceMap& m){std::string o="{\"format\":\"gibox-hash-map\",\"version\":1,\"meshes\":[";bool first=true;
 for(auto& kv:m.byIb){auto& e=kv.second;o+=std::string(first?"":",")+"\n{\"ib\":"+quote(e.ib)+",\"variant\":"+quote(e.variant)+",\"character\":"+quote(e.character)+",\"component\":"+quote(e.component)+",\"renderer\":"+quote(e.renderer)
   +",\"mesh\":"+quote(e.mesh)+",\"avatar\":"+quote(e.avatar)+(e.owner.empty()?std::string():",\"owner\":"+quote(e.owner))+",\"build\":"+quote(e.build)+",\"vertices\":"+std::to_string(e.vertices)+",\"bones\":"+std::to_string(e.bones)+",\"submeshes\":[";
  for(size_t i=0;i<e.subs.size();i++){o+=std::string(i?",":"")+"["+std::to_string(e.subs[i].first)+","+std::to_string(e.subs[i].second)+"]";}o+="]}";first=false;}
 return o+"\n]}\n";}
inline uint64_t indices(const std::vector<std::pair<uint32_t,uint32_t>>& subs){uint64_t n=0;for(auto& s:subs)n=std::max<uint64_t>(n,uint64_t(s.first)+s.second);return n;}
// Do these submesh starts carry the PC draw starts? equal: the same set; else every PC start is one of them.
inline bool startsEqual(const std::vector<std::pair<uint32_t,uint32_t>>& subs,const std::vector<uint64_t>& pc){if(subs.size()!=pc.size())return false;
 std::vector<uint64_t> a;for(auto& s:subs)a.push_back(s.first);std::sort(a.begin(),a.end());auto b=pc;std::sort(b.begin(),b.end());return a==b;}
}  // namespace ms::pcdb
