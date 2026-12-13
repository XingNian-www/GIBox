#pragma once
#include "core.hpp"
#include "json.hpp"

namespace ms {
struct GpuTextureVariant {
 std::string file;
 unsigned width,height,mips;
 TextureColor color;
 TextureStorage format;
 int fit=-1;
};

inline std::vector<GpuTextureVariant> gpuTextureVariants(const Json& row){
 std::vector<GpuTextureVariant> result;
 const auto& gpu=row.at("gpu");
 if(gpu.type!=Json::Array||gpu.array.size()>8)return result;
 for(const auto& entry:gpu.array){
  auto number=[&](const char* name,unsigned lo,unsigned hi){
   const auto& value=entry.at(name);
   require(value.type==Json::Number&&value.number>=lo&&value.number<=hi&&value.number==std::floor(value.number),
           "GPU 贴图元数据无效");
   return unsigned(value.number);
  };
  try{
   const auto& path=entry.at("file").string;
   require(path.size()>8&&path.size()<96&&path.compare(0,4,"gpu/")==0&&
           path.compare(path.size()-4,4,".bin")==0&&
           path.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-",4)==path.size()-4,"GPU 贴图路径无效");
   const auto w=number("width",1,8192),h=number("height",1,8192);
   result.push_back({path,w,h,number("mips",1,textureMipCount(w,h)),TextureColor(number("colorSpace",0,2)),
                    TextureStorage(number("format",0,unsigned(TextureStorage::Astc6x6))),
                    entry.at("fit").type==Json::Null?-1:int(number("fit",0,2))});
  }catch(const std::exception&){}
 }
 return result;
}
}
