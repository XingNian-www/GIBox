#include "core.hpp"
#include "vertex_pack.hpp"
#include <atomic>
#include <jni.h>
static std::atomic<bool> started{false};
static void exception(JNIEnv* env,const std::exception& e){env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),e.what());}
// Host-only probe: quality High exposes the uncompressed encoder input, Balanced
// exercises the 20-byte fallback receipt. This does not emulate ASTC compression.
namespace ms {
std::optional<Texture> encodeAstc(Texture image,bool,TextureUse,bool flip,bool circle,float aspect,int fit,AstcQuality quality,bool model){
 require(!flip&&!circle&&aspect==0&&fit==-1&&model,"unexpected encode arguments");
 if(quality==AstcQuality::Off)return {};
 if(quality==AstcQuality::High)image.storage=TextureStorage::Astc4x4;
 return image;
}
}
static jbyteArray gpuTexturePayload(JNIEnv* env,const ms::Texture& packed,bool model){
 unsigned header[]={packed.w,packed.h,packed.mips,unsigned(packed.color),unsigned(packed.storage)};
 auto size=model&&packed.storage==ms::TextureStorage::Rgba8?0:packed.pixels.size();
 auto out=env->NewByteArray(jsize(sizeof header+size));if(!out)return nullptr;
 env->SetByteArrayRegion(out,0,sizeof header,reinterpret_cast<jbyte*>(header));
 if(size&&!env->ExceptionCheck())env->SetByteArrayRegion(out,sizeof header,jsize(size),reinterpret_cast<const jbyte*>(packed.pixels.data()));
 return out;
}
#include "native_pixels.hpp"
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_decodeModelDdsLimited(
 JNIEnv* env,jclass,jbyteArray input,jboolean linear,jint color,jint limit){try{
 ms::Bytes buf(env->GetArrayLength(input));env->GetByteArrayRegion(input,0,buf.size(),reinterpret_cast<jbyte*>(buf.data()));
 if(env->ExceptionCheck())return nullptr;
 auto image=ms::decodeModelDds(buf,linear,ms::TextureColor(color),limit);
 unsigned header[]={image.w,image.h,image.mips,unsigned(image.color)};
 auto out=env->NewByteArray(jsize(sizeof header+image.pixels.size()));if(!out)return nullptr;
 env->SetByteArrayRegion(out,0,sizeof header,reinterpret_cast<jbyte*>(header));
 if(!env->ExceptionCheck())env->SetByteArrayRegion(out,sizeof header,jsize(image.pixels.size()),reinterpret_cast<jbyte*>(image.pixels.data()));
 return out;
 }catch(const std::exception& e){exception(env,e);return nullptr;}}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_gibox_tool_NativeBridge_decodeModelDds(
 JNIEnv* env,jclass cls,jbyteArray input,jboolean linear,jint color){return Java_com_gibox_tool_NativeBridge_decodeModelDdsLimited(env,cls,input,linear,color,1024);}
