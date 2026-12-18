// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "ini.hpp"
#include <algorithm>
#include <array>
#include <bitset>
#include <charconv>
#include <map>
#include <sstream>
#include <string>
#include <vector>

namespace migoto {

using Buttons = std::bitset<256>;

// Windows virtual-key identities are the interface used by 3DMigoto INIs.
inline unsigned virtualKey(std::string name){
 name=lower(name);
 if(startsWith(name,"vk_"))name.erase(0,3);
 if(name.size()==1){
  if(name[0]>='a'&&name[0]<='z')return unsigned(name[0]-'a'+65);
  if(name[0]>='0'&&name[0]<='9')return unsigned(name[0]);
 }
 const auto number=[&](size_t prefix,int radix)->unsigned{
  unsigned value=0;
  const auto end=name.data()+name.size();
  const auto r=std::from_chars(name.data()+prefix,end,value,radix);
  return r.ec==std::errc{}&&r.ptr==end?value:0;
 };
 if(startsWith(name,"0x")){const auto code=number(2,16);return code<256?code:0;}
 if(name.size()>1&&name[0]=='f'){const auto n=number(1,10);if(n>=1&&n<=24)return n+111;}
 if(name.size()==7&&startsWith(name,"numpad")&&name.back()>='0'&&name.back()<='9')return unsigned(name.back()-'0'+96);
 static const std::map<std::string,unsigned> names={
  {"lbutton",1},{"rbutton",2},{"cancel",3},{"mbutton",4},{"xbutton1",5},{"xbutton2",6},
  {"back",8},{"backspace",8},{"tab",9},{"clear",12},{"return",13},{"enter",13},
  {"shift",16},{"control",17},{"ctrl",17},{"menu",18},{"alt",18},{"pause",19},{"capital",20},{"capslock",20},
  {"escape",27},{"esc",27},{"space",32},{"prior",33},{"pageup",33},{"next",34},{"pagedown",34},
  {"end",35},{"home",36},{"left",37},{"up",38},{"right",39},{"down",40},
  {"select",41},{"print",42},{"execute",43},{"snapshot",44},{"printscreen",44},{"prtsc",44},
  {"insert",45},{"delete",46},{"help",47},{"win",91},{"lwin",91},{"rwin",92},{"apps",93},{"sleep",95},
  {"multiply",106},{"add",107},{"separator",108},{"subtract",109},{"decimal",110},{"divide",111},
  {"numlock",144},{"scroll",145},{"scrolllock",145},{"lshift",160},{"rshift",161},{"lcontrol",162},{"rcontrol",163},
  {"lctrl",162},{"rctrl",163},{"lmenu",164},{"rmenu",165},{"lalt",164},{"ralt",165},
  {"browser_back",166},{"browser_forward",167},{"browser_refresh",168},{"browser_stop",169},
  {"browser_search",170},{"browser_favorites",171},{"browser_home",172},
  {"volume_mute",173},{"volume_down",174},{"volume_up",175},
  {"media_next_track",176},{"media_prev_track",177},{"media_stop",178},{"media_play_pause",179},
  {"oem_1",186},{"oem_plus",187},{"oem_comma",188},{"oem_minus",189},{"minus",189},
  {"oem_period",190},{"oem_2",191},{"oem_3",192},{"oem_4",219},{"oem_5",220},{"oem_6",221},{"oem_7",222},
  {"oem_8",223},{"oem_102",226}
 };
 const auto at=names.find(name);
 return at==names.end()?0:at->second;
}
struct KeyChord {
 std::vector<unsigned> down,up;
 bool matches(const Buttons& buttons)const{
  const auto held=[&](unsigned key){
   if(key>=16&&key<=18)return buttons[key]||buttons[160+(key-16)*2]||buttons[161+(key-16)*2];
   return bool(buttons[key]);
  };
  return std::all_of(down.begin(),down.end(),held)&&std::none_of(up.begin(),up.end(),held);
 }
 bool pointer()const{
  return std::any_of(down.begin(),down.end(),[](unsigned button){return button==1||button==2||(button>=4&&button<=6);});
 }
};
inline std::vector<KeyChord> keyChords(const std::vector<std::string>& bindings,std::vector<std::string>* unknownTokens=nullptr){
 std::vector<KeyChord> result;
 for(const auto& bind:bindings){
  std::istringstream words(lower(bind));
  std::string part;
  KeyChord chord;
  bool valid=true;
  while(words>>part){
   if(part=="no_modifiers"){
    chord.up.insert(chord.up.end(),{16,17,18,91,92});continue;
   }
   const bool excluded=startsWith(part,"no_");
   const auto key=virtualKey(excluded?part.substr(3):part);
   if(!key){if(unknownTokens)unknownTokens->push_back(part);valid=false;break;}
   (excluded?chord.up:chord.down).push_back(key);
  }
  if(valid&&!chord.down.empty()){
   for(auto* codes:{&chord.down,&chord.up}){
    std::sort(codes->begin(),codes->end());
    codes->erase(std::unique(codes->begin(),codes->end()),codes->end());
   }
   result.push_back(std::move(chord));
  }
 }
 return result;
}

} // namespace migoto
