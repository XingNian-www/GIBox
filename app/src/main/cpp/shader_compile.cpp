#include <jni.h>
#include <glslang/Public/ShaderLang.h>
#include <glslang/Public/ResourceLimits.h>
#include <SPIRV/GlslangToSpv.h>
#include <SPIRV/spirv.hpp>
#include <spirv-tools/libspirv.hpp>
#include <algorithm>
#include <array>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <memory>
#include <regex>
#include <stdexcept>
#include <vector>

namespace {
namespace fs=std::filesystem;
constexpr size_t maxSource=2u<<20,maxCode=4u<<20;
std::string readShader(const fs::path& path,size_t limit){
 const auto bytes=fs::file_size(path);
 if(!bytes||bytes>limit)throw std::runtime_error("Shader 文件为空或超过大小上限");
 std::string contents(bytes,'\0');
 std::ifstream in(path,std::ios::binary);
 if(!in.read(contents.data(),contents.size()))throw std::runtime_error("Shader 文件不完整");
 return contents;
}
bool inside(const fs::path& root,const fs::path& file){
 const auto path=file.lexically_relative(root);
 return !path.empty()&&*path.begin()!=".."&&!path.is_absolute();
}
std::string normalizeHlslSystemValues(const std::string& contents){
 // D3D accepts the explicit zero index for SV_Position. glslang otherwise maps it to a user location.
 static const std::regex position("(:[ \\t\\r\\n]*)sv_position0\\b",std::regex::icase);
 return std::regex_replace(contents,position,"$1SV_Position");
}
class ModIncludes final : public glslang::TShader::Includer {
 const fs::path root;
 const std::array<fs::path,3> libraries;
 size_t total=0;
 struct Include {
  std::string text;
  IncludeResult result;
  Include(const fs::path& path,std::string contents):
   text(std::move(contents)),result(path.string(),text.data(),text.size(),this){}
 };
 IncludeResult* include(const char* name,const fs::path& dir,size_t depth){
  if(depth>24||total>=maxSource)return nullptr;
  try{
   std::string normalized=name;
   for(auto& ch:normalized){if(ch=='\\'){ch='/';}}
   if(fs::path(normalized).is_absolute())return nullptr;
   const fs::path entry(normalized);
   const auto first=entry.begin();
   fs::path asset;
   if(first!=entry.end()&&(*first=="Mods"||*first=="Libraries")){
    const auto relative=entry.lexically_relative(*first);
    const auto probe=[&](const fs::path& base,const fs::path& candidate){
     std::error_code error;
     auto file=fs::canonical(candidate,error);
     if(error||!inside(base,file)||!fs::is_regular_file(file))return;
     if(!asset.empty()&&asset!=file)throw std::runtime_error("Shader Include 路径有多个提供者");
     asset=std::move(file);
    };
    if(relative.empty()||std::any_of(relative.begin(),relative.end(),[](const auto& part){return part=="..";}))return nullptr;
    const auto find=[&](const fs::path& base,bool packages){
     probe(base,base/entry);
     if(asset.empty())probe(base,base/relative);
     if(!asset.empty()||!packages)return;
     for(const auto& package:fs::directory_iterator(base)){
      if(!package.is_directory())continue;
      probe(base,package.path()/entry);
      probe(base,package.path()/relative);
     }
    };
    if(*first=="Mods"){find(root,true);}
    for(size_t i=0;asset.empty()&&i<libraries.size();++i){
     if(!libraries[i].empty()){find(libraries[i],i==1);}
    }
    if(asset.empty()&&*first=="Libraries"){find(root,true);}
   }
   if(asset.empty()){
    auto candidate=fs::canonical(dir/entry);
    if(inside(root,candidate)||std::any_of(libraries.begin(),libraries.end(),[&](const auto& library){
     return !library.empty()&&inside(library,candidate);
    })){asset=std::move(candidate);}
   }
   if(asset.empty()||!fs::is_regular_file(asset))return nullptr;
   auto contents=readShader(asset,maxSource-total);
   total+=contents.size();
   return &(new Include(asset,normalizeHlslSystemValues(contents)))->result;
  }catch(const std::exception&){return nullptr;}
 }
public:
 explicit ModIncludes(fs::path dir,std::array<fs::path,3> shared):root(std::move(dir)),libraries(std::move(shared)){}
 IncludeResult* includeLocal(const char* name,const char* from,size_t depth)override{
  return include(name,fs::path(from).parent_path(),depth);
 }
 IncludeResult* includeSystem(const char* name,const char*,size_t depth)override{return include(name,root,depth);}
 void releaseInclude(IncludeResult* value)override{if(value){delete static_cast<Include*>(value->userData);}}
};
std::vector<uint32_t> shaderCode(const fs::path& root,const fs::path& entry,int stage,const std::array<fs::path,3>& libraries){
 if(!inside(root,entry)||!fs::is_regular_file(entry))throw std::runtime_error("Shader 路径超出 MOD 目录");
 if(stage<0||stage>2)throw std::runtime_error("只接受 VS、PS 和 CS");
 auto contents=readShader(entry,maxCode);
 if(contents.compare(0,4,"DXBC")==0||contents.compare(0,4,"DXIL")==0)
  throw std::runtime_error("DXBC / DXIL 无法直接转换，请提供 HLSL 源码或 Vulkan SPIR-V");
 std::vector<uint32_t> code;
 constexpr char spvMagic[]={3,2,0x23,7};
 if(contents.size()%4==0&&contents.size()>=20&&!std::memcmp(contents.data(),spvMagic,4)){
  code.resize(contents.size()/4);
  std::memcpy(code.data(),contents.data(),contents.size());
 }else{
  if(contents.size()>maxSource||contents.find('\0')!=std::string::npos||entry.extension()==".spv")
   throw std::runtime_error("无效的 HLSL 或 SPIR-V 文件");
  static const bool initialized=glslang::InitializeProcess();
  if(!initialized)throw std::runtime_error("无法初始化 HLSL 编译器");
  contents=normalizeHlslSystemValues(contents);
  constexpr EShLanguage languages[]{EShLangVertex,EShLangFragment,EShLangCompute};
  const auto language=languages[stage];
  glslang::TShader shader(language);
  const auto path=entry.string();
  const char* name=path.c_str();
  const char* data=contents.data();
  const int bytes=int(contents.size());
  shader.setStringsWithLengthsAndNames(&data,&bytes,&name,1);
  shader.setEntryPoint("main");
  shader.setSourceEntryPoint("main");
  constexpr const char* macros[]{"#define VERTEX_SHADER 1\n","#define PIXEL_SHADER 1\n","#define COMPUTE_SHADER 1\n"};
  shader.setPreamble(macros[stage]);
  shader.setEnvInput(glslang::EShSourceHlsl,language,glslang::EShClientVulkan,100);
  shader.setEnvClient(glslang::EShClientVulkan,glslang::EShTargetVulkan_1_1);
  shader.setEnvTarget(glslang::EShTargetSpv,glslang::EShTargetSpv_1_3);
  shader.setAutoMapLocations(true);
  shader.setHlslIoMapping(true);
  if(stage==0){shader.setInvertY(true);}
  if(stage==2){
   // D3D uses separate register spaces for SRV, UAV, constant buffers and samplers.
   shader.setShiftBinding(glslang::EResUav,256);
   shader.setShiftBinding(glslang::EResUbo,512);
   shader.setShiftBinding(glslang::EResSampler,768);
  }
  ModIncludes includes(root,libraries);
  const auto messages=EShMessages(EShMsgReadHlsl|EShMsgSpvRules|EShMsgVulkanRules);
  if(!shader.parse(GetDefaultResources(),100,false,messages,includes))throw std::runtime_error(shader.getInfoLog());
  glslang::TProgram program;
  program.addShader(&shader);
  if(!program.link(messages)||!program.mapIO())throw std::runtime_error(program.getInfoLog());
  glslang::GlslangToSpv(*program.getIntermediate(language),code);
 }
 if(code.empty()||code.size()>maxCode/4)throw std::runtime_error("SPIR-V 超出大小上限");
 spvtools::SpirvTools validator(SPV_ENV_VULKAN_1_1);
 std::string error;
 validator.SetMessageConsumer([&](auto,const char*,const spv_position_t&,const char* message){if(error.empty()){error=message;}});
 if(!validator.Validate(code))throw std::runtime_error("SPIR-V 校验失败："+error);
 constexpr uint32_t models[]{spv::ExecutionModelVertex,spv::ExecutionModelFragment,spv::ExecutionModelGLCompute};
 for(size_t i=5;i<code.size();i+=code[i]>>16){
  if((code[i]&0xffff)==spv::OpEntryPoint&&(code[i]>>16)>=5&&code[i+1]==models[stage]&&
     std::memcmp(code.data()+i+3,"main",5)==0)return code;
 }
 throw std::runtime_error("缺少对应 Shader 阶段的 main 入口点");
}
std::string stringOf(JNIEnv* env,jstring value){
 if(!value)throw std::runtime_error("Shader 路径缺失");
 const auto data=env->GetStringUTFChars(value,nullptr);
 if(!data)throw std::bad_alloc();
 const std::string out(data);
 env->ReleaseStringUTFChars(value,data);
 return out;
}
jbyteArray compile(JNIEnv* env,jstring root,jstring entry,jstring bundled,jstring managed,jstring libraries,jint stage){
 try{
  const auto dir=[&](jstring path){return path?fs::canonical(stringOf(env,path)):fs::path{};};
  const std::array<fs::path,3> shared{dir(bundled),dir(managed),dir(libraries)};
  const auto code=shaderCode(fs::canonical(stringOf(env,root)),fs::canonical(stringOf(env,entry)),stage,shared);
  const auto size=jsize(code.size()*sizeof(uint32_t));
  const auto result=env->NewByteArray(size);
  if(result){env->SetByteArrayRegion(result,0,size,reinterpret_cast<const jbyte*>(code.data()));}
  return result;
 }catch(const std::exception& ex){
  if(!env->ExceptionCheck()){
   if(const auto type=env->FindClass("java/lang/IllegalArgumentException"))env->ThrowNew(type,ex.what());
  }
  return nullptr;
 }
}
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_compileGraphicsSpirv(
  JNIEnv* env,jclass,jstring root,jstring entry,jint stage){
 return compile(env,root,entry,nullptr,nullptr,nullptr,stage);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_compileSharedGraphicsSpirv(
  JNIEnv* env,jclass,jstring root,jstring entry,jstring bundled,jstring libraries,jint stage){
 return compile(env,root,entry,bundled,nullptr,libraries,stage);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_compileManagedGraphicsSpirv(
  JNIEnv* env,jclass,jstring root,jstring entry,jstring bundled,jstring managed,jstring libraries,jint stage){
 return compile(env,root,entry,bundled,managed,libraries,stage);
}
