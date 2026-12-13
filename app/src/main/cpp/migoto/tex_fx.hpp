// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "ini.hpp"
#include <algorithm>
#include <optional>
#include <string_view>

namespace migoto::texFx {

// Geometry shared by the importer and the Vulkan projection of the bundled TexFx
// driver. The latter supplies its native layer planner around this indexed draw.
inline std::string componentLists(bool vulkan){
 std::string ini="[CommandListComponent]\n";
 if(vulkan){
  ini+=R"ini(if $_1 != 0
    local $saved_layer_intent = $gibox_transparency
    local $saved_alpha = w69
    local $layer_requested = (ps-t69 !== null || $alpha)
    $gibox_transparency = $saved_layer_intent || $layer_requested
    if $layer_requested
        run = CommandListSetFlags
        w69 = $alpha
    endif
    run = CommandListDrawFromVars
    $gibox_transparency = $saved_layer_intent
    w69 = $saved_alpha
    if $layer_requested
        $alpha = 0
        $back_render_supercide = 0
        $outline_mode_supercide = 0
        run = CommandListSetFlags
    endif
endif
)ini";
 }else{ini+="run = CommandListDrawFromVars\n";}
 ini+=R"ini(run = CommandListClearDrawArgs
[CommandListDrawFromVars]
local $_4 = INSTANCE_COUNT
$_4 = ($_4 == 0) + $_4
drawindexedinstanced = $_1, $_4, $_2, $_3, FIRST_INSTANCE
[CommandListClearDrawArgs]
$_1 = 0
$_2 = 0
$_3 = 0
)ini";
 for(const auto* name:{"C","Component","CN","CNat","ComponentNatlan"}){
  for(const auto* version:{"",".0",".1"}){
   if(std::string_view(name)=="Component"&&!*version)continue;
   const auto* target=std::string_view(name)=="C"&&std::string_view(version)==".1"?"Component.1":"Component";
   ini+="[CommandList"+std::string(name)+version+"]\nrun = CommandList"+target+'\n';
  }
 }
 return ini;
}

inline void addComponentGeometry(std::vector<IniFile>& files){
 const bool needed=std::any_of(files.begin(),files.end(),[](const IniFile& file){
  return lower(file.text).find("commandlist\\texfx\\")!=std::string::npos;
 });
 if(needed){
  files.push_back({"GIBox\\TexFxGeometry.ini","namespace = TexFx\n[Constants]\nglobal $_1\nglobal $_2\nglobal $_3\n"+componentLists(false),true});
 }
}

// The same public command projection is used while converting geometry and at draw time.
inline std::optional<IniFile> project(const IniSet& ini,bool geometryOnly=false){
 const auto* diffuse=ini.find("ShaderRegex\\TexFx\\DiffuseTransparency");
 const auto* outline=ini.find("ShaderRegex\\TexFx\\OutlineTransparency");
 if(!diffuse||!outline)return {};
 std::string source="namespace = TexFx\n[Constants]\n";
 if(const auto* constants=ini.find("Constants")){
  for(const auto& line:constants->lines){if(lower(line.ns)=="texfx"){source+=line.raw+'\n';}}
 }
 source+="global $gibox_transparency = 0\n";
 for(const auto* name:{"SetFlags","SetIV","SetInstanceValues","ClearIV","ClearInstanceValues",
                      "FO.E","FO.Enable","ForceOutline.Enable","FO.D","FO.Disable","ForceOutline.Disable"}){
  const auto* section=ini.find(std::string("CommandList\\TexFx\\")+name);
  if(!section)return {};
  source+="[CommandList"+std::string(name)+"]\n";
  for(const auto& line:section->lines){source+=line.raw+'\n';}
  if(startsWith(name,"FO.")||startsWith(name,"ForceOutline.")){source+="pre run = CommandListSetFlags\n";}
 }
 for(const auto* name:{"BFT.E","BFT.Enable","BackFaceTransparency.Enable","BFT.D","BFT.Disable","BackFaceTransparency.Disable"}){
  if(const auto* section=ini.find(std::string("CommandList\\TexFx\\")+name)){
   source+="[CommandList"+std::string(name)+"]\n";
   for(const auto& line:section->lines){source+=line.raw+'\n';}
  }
 }
 auto regexLists=[&](const char* name,const Section& shader){
  source+="[CommandList"+std::string(name)+"]\n";
  for(const auto& line:shader.lines){
   const auto key=lower(line.key);
   if(line.hasEquals&&key!="shader_model"&&key!="temps"){source+=line.raw+'\n';}
  }
 };
 regexLists("GIBoxMaterialDraw",*diffuse);
 // The PC diffuse regex clears at the next matching draw. Also end its
 // instance here so the next Android draw can use a different shader family.
 source+="post run = CommandListClearInstanceValues\n";
 regexLists("GIBoxOutlineDraw",*outline);
 source+="[CommandListGIBoxEndDraw]\npost $gibox_transparency = 0\npost $back_render_supercide = 0\npost run = CommandListSetFlags\n";
 source+=R"ini([CommandListTransparecny_new]
run = CommandListSetIV
if (ps-t69 !== null || $alpha)
    $gibox_transparency = 1
    run = CommandListGIBoxCaptureTransparency
    $gibox_transparency = 0
    $alpha = 0
    $back_render_supercide = 0
    $outline_mode_supercide = 0
endif
)ini";
 const auto* layerDraw=ini.find("CommandList\\TexFx\\DrawIndexedAutoOrArgs");
 if(!layerDraw)return {};
 source+="[CommandListGIBoxCaptureTransparency]\n";
 for(const auto& line:layerDraw->lines){source+=line.raw+'\n';}
 for(const auto* name:{"T","Transparency","T.0","T.1","Transparency.0","Transparency.1",
                      "TN","TN.0","TN.1","TNat","TNat.0","TNat.1",
                      "TransparencyNatlan","TransparencyNatlan.0","TransparencyNatlan.1"}){
  if(const auto* section=ini.find(std::string("CommandList\\TexFx\\")+name)){
   source+="[CommandList"+std::string(name)+"]\n";
   for(const auto& line:section->lines){source+=line.raw+'\n';}
  }
 }
 source+=componentLists(!geometryOnly);
 return IniFile{"GIBox\\TexFxEffects.ini",std::move(source),true,true};
}

} // namespace migoto::texFx
