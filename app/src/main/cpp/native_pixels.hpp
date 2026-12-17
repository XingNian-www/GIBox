#pragma once
#include "core.hpp"
#include <jni.h>
#include <atomic>
#include <limits>
#include <memory>
#include <mutex>
#include <unordered_map>

// Internal JNI bridge. A handle has a single Java owner; it can move between
// worker threads, but all borrowed views must be retired before encode/free.
namespace ms::nativepixels {
struct Payload {
 std::mutex lock;
 Texture image{};
 unsigned limit;
 explicit Payload(unsigned maxSide):limit(maxSide){}
 void validate(){
  const auto& bytes=image.pixels;
  require(bytes.size()>=20,"模型贴图头不完整");
  const auto w=u32(bytes.data()),h=u32(bytes.data()+4),mips=u32(bytes.data()+8),color=u32(bytes.data()+12);
  require(w&&h&&w<=limit&&h<=limit&&color<=2&&mips==textureMipCount(w,h)&&
          bytes.size()==16+textureBytes(w,h,mips),"模型贴图尺寸或 Mipmap 无效");
  image.w=w;image.h=h;image.mips=mips;image.color=TextureColor(color);
 }
};
inline std::mutex registryLock;
inline std::unordered_map<jlong,std::shared_ptr<Payload>> entries;
inline jlong insert(std::shared_ptr<Payload> payload){
 static jlong cursor=0;
 std::lock_guard<std::mutex> guard(registryLock);
 require(cursor<std::numeric_limits<jlong>::max(),"贴图句柄不足");
 entries.emplace(++cursor,std::move(payload));
 return cursor;
}
inline std::shared_ptr<Payload> get(jlong id,bool consume=false){
 std::lock_guard<std::mutex> guard(registryLock);
 auto it=entries.find(id);require(it!=entries.end(),"贴图句柄已释放");
 auto entry=it->second;
 if(consume)entries.erase(it);
 return entry;
}
}

extern "C" JNIEXPORT jlong JNICALL Java_com_gibox_tool_NativeBridge_createPixels(
 JNIEnv* env,jclass,jbyteArray dds,jboolean linear,jint color,jint limit,jint capacity){try{
 ms::require((limit==1024||limit==2048||limit==4096)&&color>=0&&color<=2,"原生贴图参数无效");
 auto payload=std::make_shared<ms::nativepixels::Payload>(limit);
 if(dds){
  const auto n=env->GetArrayLength(dds);ms::require(n>=128&&n<=(256<<20),"DDS 输入大小无效");
  ms::Bytes source(n);env->GetByteArrayRegion(dds,0,n,reinterpret_cast<jbyte*>(source.data()));
  if(env->ExceptionCheck())return 0;
  payload->image=ms::decodeModelPayload(source,linear,ms::TextureColor(color),limit);
 }else{
  ms::require(capacity>=20&&capacity%4==0&&uint64_t(capacity)<=16+ms::textureBytes(limit,limit,ms::textureMipCount(limit,limit)),"贴图缓存长度无效");
  payload->image.pixels.resize(capacity);
 }
 return ms::nativepixels::insert(std::move(payload));
 }catch(const std::bad_alloc&){return 0;}catch(const std::exception& e){exception(env,e);return 0;}}

extern "C" JNIEXPORT jobject JNICALL Java_com_gibox_tool_NativeBridge_viewPixels(JNIEnv* env,jclass,jlong id){try{
 auto payload=ms::nativepixels::get(id);
 std::lock_guard<std::mutex> guard(payload->lock);
 auto& data=payload->image.pixels;
 ms::require(!data.empty(),"贴图句柄已消耗");
 return env->NewDirectByteBuffer(data.data(),jlong(data.size()));
 }catch(const std::exception& e){exception(env,e);return nullptr;}}

extern "C" JNIEXPORT void JNICALL Java_com_gibox_tool_NativeBridge_flipPixels(JNIEnv* env,jclass,jlong id){try{
 auto payload=ms::nativepixels::get(id);
 std::lock_guard<std::mutex> guard(payload->lock);
 payload->validate();ms::flipPixelRows(payload->image,16);
 }catch(const std::exception& e){exception(env,e);}}

extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_encodePixels(
 JNIEnv* env,jclass,jlong id,jboolean linear,jint role,jint quality){try{
 ms::require(quality>=0&&quality<=3&&role>=0&&role<=3,"GPU 贴图转换参数无效");
 auto payload=ms::nativepixels::get(id,true);
 if(started.load(std::memory_order_acquire))return nullptr;
 ms::Texture image{};
 {
  std::lock_guard<std::mutex> guard(payload->lock);
  payload->validate();image=std::move(payload->image);
 }
 // Removing the header compacts the existing allocation; the encoder takes ownership.
 image.pixels.erase(image.pixels.begin(),image.pixels.begin()+16);
 auto result=ms::encodeAstc(std::move(image),linear,ms::TextureUse(role),false,false,0,-1,ms::AstcQuality(quality),true);
 return result?gpuTexturePayload(env,*result,true):nullptr;
 }catch(const std::exception& e){exception(env,e);return nullptr;}}

extern "C" JNIEXPORT void JNICALL Java_com_gibox_tool_NativeBridge_freePixels(JNIEnv*,jclass,jlong id){
 std::lock_guard<std::mutex> guard(ms::nativepixels::registryLock);
 ms::nativepixels::entries.erase(id);
}
