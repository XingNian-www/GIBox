#ifndef GIBOX_VERTEX_PACK_HPP
#define GIBOX_VERTEX_PACK_HPP

#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

namespace ms::vertex_pack {
constexpr int maxBatch=4096, stride=112;
template<class T> inline T load(const jbyte* src) noexcept {
 T value;
 std::memcpy(&value,src,sizeof value);
 return value;
}

// Only the exact, little-endian indexed layout. Never normalize weights or
// repair invalid vertices here. Java owns diagnostics and BoneReview updates.
inline int pack(JNIEnv* env,jbyteArray positions,jbyteArray blends,jbyteArray texcoords,
                ::jint texStride,jboolean flip,::jint limit,jintArray order,::jint count,
                jbyteArray chunk,::jint offset) noexcept {
 if(!positions||!blends||!texcoords||!order||!chunk||count<=0||count>maxBatch||
    (texStride!=8&&texStride!=12&&texStride!=20&&texStride!=28&&texStride!=36)||
    limit<0||limit>512||offset<0||offset%stride||offset>env->GetArrayLength(chunk)-count*stride||
    env->GetArrayLength(order)<count)return 0;
 const auto capacity=std::min({env->GetArrayLength(positions)/40,env->GetArrayLength(blends)/32,
                              env->GetArrayLength(texcoords)/texStride});
 ::jint indices[maxBatch];
 env->GetIntArrayRegion(order,0,count,indices);
 if(env->ExceptionCheck())return 0;
 const auto bounds=std::minmax_element(indices,indices+count);
 const int start=*bounds.first,last=*bounds.second;
 if(start<0||last>=capacity)return 0;
 const int span=last-start+1;
 // A strided sparse gather should not copy three entire input streams.
 if(span>count*2)return 0;
 std::unique_ptr<jbyte[]> scratch(new(std::nothrow) jbyte[span*(72+texStride)+stride*count]);
 if(!scratch)return 0;
 jbyte* pos=scratch.get();jbyte* blend=pos+span*40;jbyte* tex=blend+span*32;
 jbyte* output=tex+span*texStride;
 env->GetByteArrayRegion(positions,start*40,span*40,pos);
 if(env->ExceptionCheck())return 0;
 env->GetByteArrayRegion(blends,start*32,span*32,blend);
 if(env->ExceptionCheck())return 0;
 env->GetByteArrayRegion(texcoords,start*texStride,span*texStride,tex);
 if(env->ExceptionCheck())return 0;
 int required=1;
 for(int j=0;j<count;j++){
  const auto index=indices[j]-start;
  const auto* p=pos+index*40;const auto* b=blend+index*32;const auto* t=tex+index*texStride;
  auto* dst=output+j*stride;
  for(int k=0;k<40;k+=4)if(!std::isfinite(load<float>(p+k)))return 0;
  std::memcpy(dst,p,24);std::memcpy(dst+68,p+24,16);
  if(texStride==8)std::memset(dst+64,255,4);
  else{std::memcpy(dst+64,t,4);t+=4;}
  std::memset(dst+84,0,stride-84);
  for(int k=0;k<texStride/8;k++){
   const float u=load<float>(t+8*k),v=load<float>(t+8*k+4);
   if(!std::isfinite(u)||!std::isfinite(v))return 0;
   const float transformed=flip?1.f-v:v;
   auto* uv=dst+(k==0?24:76+8*k);
   std::memcpy(uv,&u,4);std::memcpy(uv+4,&transformed,4);
  }
  float sum=0;
  for(int k=0;k<4;k++){
   const float weight=load<float>(b+4*k);
   if(!std::isfinite(weight)||weight<0)return 0;
   sum+=weight;
   if(weight>0){
    const auto joint=load<uint32_t>(b+16+4*k);
    if(limit&&joint>=uint32_t(limit))return 0;
    required=std::max(required,int(std::min(joint,512u))+1);
   }
  }
  if(!std::isfinite(sum))return 0;
  std::memcpy(dst+32,b,32);
 }
 // No partially packed vertices become visible on validation failure.
 env->SetByteArrayRegion(chunk,offset,count*stride,output);
 return env->ExceptionCheck()?0:required;
}
}

extern "C" JNIEXPORT jint JNICALL Java_com_gibox_tool_NativeBridge_packIndexedVertices(
 JNIEnv* env,jclass,jbyteArray positions,jbyteArray blends,jbyteArray texcoords,jint texStride,
 jboolean flip,jint limit,jintArray order,jint count,jbyteArray chunk,jint offset){
 return ms::vertex_pack::pack(env,positions,blends,texcoords,texStride,flip,limit,order,count,chunk,offset);
}
#endif
