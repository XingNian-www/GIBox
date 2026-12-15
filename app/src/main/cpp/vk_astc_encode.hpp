#pragma once
// Headless Vulkan Compute offline ASTC 4x4 / 6x6 encoder (batched multi-mip + cached readback).
// Dynamically loads libvulkan.so (Android) / libvulkan.so.1 (Linux) with zero link dependency.
// Falls back cleanly to CPU astcenc if Vulkan is unavailable or any GPU error occurs.

#include <algorithm>
#include <chrono>
#include <utility>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#define GIBOX_ASTC_LOG(...) __android_log_print(ANDROID_LOG_INFO, "GIBoxAstc", __VA_ARGS__)
#else
#define GIBOX_ASTC_LOG(...) ((void)0)
#endif

#if __has_include(<vulkan/vulkan_core.h>)
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan_core.h>
#include <dlfcn.h>
#define GIBOX_HAS_VULKAN_ASTC 1
#else
#define GIBOX_HAS_VULKAN_ASTC 0
#endif

namespace ms {

struct GpuAstcMipJob {
 uint32_t width=0;
 uint32_t height=0;
 uint32_t blockSize=6;
 bool isSrgb=true;
 uint32_t maxAlphaErr=0;
 uint32_t maxChannelErr=64;
 size_t srcByteOffset=0;
 size_t dstByteOffset=0;
 uint32_t maxRejectCap=0;
 uint32_t quality=0; // 0 high, 1 balanced, 2 fast; disabled jobs never reach Vulkan.
};

struct GpuAstcResult {
 // ok indicates valid statistics. On overflow (rejectedCount > maxRejectCap), the
 // destination is untouched and rejected contains up to 64 complete blocks for probing.
 bool ok=false;
 uint32_t rejectedCount=0;
 uint64_t acceptedColorError=0;
 std::vector<uint32_t> rejected;
};

#if GIBOX_HAS_VULKAN_ASTC

namespace detail {

class VulkanAstcEncoder {
 struct Buffer {
  VkBuffer handle=VK_NULL_HANDLE;
  VkDeviceMemory memory=VK_NULL_HANDLE;
  void* mapped=nullptr;
  VkDeviceSize size=0;
  bool coherent=true;
 };

 struct PushParams {
  uint32_t width;
  uint32_t height;
  uint32_t blocksX;
  uint32_t blocksY;
  uint32_t blockSize;
  uint32_t flags;         // bit0: isSrgb, bits[1..2]: quality, bits[8..15]: maxAlphaErr, bits[16..23]: maxChannelErr
  uint32_t srcWordOffset;
  uint32_t dstBlockOffset;
  uint32_t rejWordOffset;
 };

 static_assert(sizeof(PushParams)==9*sizeof(uint32_t),"ASTC shader push constant layout");
 std::mutex mu_;
 VkPhysicalDeviceLimits limits_{};
 bool inFlight_=false;
 bool initialized_=false;
 bool available_=false;

 void* lib_=nullptr;
 PFN_vkGetInstanceProcAddr getInstProc_=nullptr;
 PFN_vkCreateInstance createInstance_=nullptr;
 PFN_vkDestroyInstance destroyInstance_=nullptr;
 PFN_vkEnumeratePhysicalDevices enumPhys_=nullptr;
 PFN_vkGetPhysicalDeviceProperties getPhysProps_=nullptr;
 PFN_vkGetPhysicalDeviceQueueFamilyProperties getQueueProps_=nullptr;
 PFN_vkGetPhysicalDeviceMemoryProperties getMemProps_=nullptr;
 PFN_vkCreateDevice createDevice_=nullptr;
 PFN_vkGetDeviceProcAddr getDevProc_=nullptr;

 PFN_vkDestroyDevice destroyDevice_=nullptr;
 PFN_vkGetDeviceQueue getDeviceQueue_=nullptr;
 PFN_vkCreateCommandPool createCmdPool_=nullptr;
 PFN_vkDestroyCommandPool destroyCmdPool_=nullptr;
 PFN_vkAllocateCommandBuffers allocCmdBufs_=nullptr;
 PFN_vkCreateFence createFence_=nullptr;
 PFN_vkDestroyFence destroyFence_=nullptr;
 PFN_vkResetFences resetFences_=nullptr;
 PFN_vkWaitForFences waitForFences_=nullptr;
 PFN_vkCreateShaderModule createShader_=nullptr;
 PFN_vkDestroyShaderModule destroyShader_=nullptr;
 PFN_vkCreateDescriptorSetLayout createDescLayout_=nullptr;
 PFN_vkDestroyDescriptorSetLayout destroyDescLayout_=nullptr;
 PFN_vkCreatePipelineLayout createPipeLayout_=nullptr;
 PFN_vkDestroyPipelineLayout destroyPipeLayout_=nullptr;
 PFN_vkCreateComputePipelines createComputePipes_=nullptr;
 PFN_vkDestroyPipeline destroyPipe_=nullptr;
 PFN_vkCreateDescriptorPool createDescPool_=nullptr;
 PFN_vkDestroyDescriptorPool destroyDescPool_=nullptr;
 PFN_vkAllocateDescriptorSets allocDescSets_=nullptr;
 PFN_vkUpdateDescriptorSets updateDescSets_=nullptr;
 PFN_vkCreateBuffer createBuffer_=nullptr;
 PFN_vkDestroyBuffer destroyBuffer_=nullptr;
 PFN_vkGetBufferMemoryRequirements getBufMemReq_=nullptr;
 PFN_vkAllocateMemory allocMem_=nullptr;
 PFN_vkFreeMemory freeMem_=nullptr;
 PFN_vkBindBufferMemory bindBufMem_=nullptr;
 PFN_vkMapMemory mapMem_=nullptr;
 PFN_vkUnmapMemory unmapMem_=nullptr;
 PFN_vkFlushMappedMemoryRanges flushMem_=nullptr;
 PFN_vkInvalidateMappedMemoryRanges invalidateMem_=nullptr;
 PFN_vkResetCommandBuffer resetCmdBuf_=nullptr;
 PFN_vkBeginCommandBuffer beginCmdBuf_=nullptr;
 PFN_vkEndCommandBuffer endCmdBuf_=nullptr;
 PFN_vkCmdBindPipeline cmdBindPipe_=nullptr;
 PFN_vkCmdBindDescriptorSets cmdBindDesc_=nullptr;
 PFN_vkCmdPushConstants cmdPushConst_=nullptr;
 PFN_vkCmdDispatch cmdDispatch_=nullptr;
 PFN_vkCmdPipelineBarrier cmdBarrier_=nullptr;
 PFN_vkQueueSubmit queueSubmit_=nullptr;

 VkInstance instance_=VK_NULL_HANDLE;
 VkPhysicalDevice phys_=VK_NULL_HANDLE;
 VkPhysicalDeviceMemoryProperties memProps_{};
 VkDeviceSize nonCoherentAtomSize_=1;
 uint32_t queueFamily_=0;
 VkDevice device_=VK_NULL_HANDLE;
 VkQueue queue_=VK_NULL_HANDLE;
 VkCommandPool cmdPool_=VK_NULL_HANDLE;
 VkCommandBuffer cmdBuf_=VK_NULL_HANDLE;
 VkFence fence_=VK_NULL_HANDLE;
 VkDescriptorSetLayout descLayout_=VK_NULL_HANDLE;
 VkPipelineLayout pipeLayout_=VK_NULL_HANDLE;
 VkPipeline pipeline_=VK_NULL_HANDLE;
 VkDescriptorPool descPool_=VK_NULL_HANDLE;
 VkDescriptorSet descSet_=VK_NULL_HANDLE;

 Buffer srcBuf_{}, dstBuf_{}, rejBuf_{};
 bool descDirty_=true;

 template<typename Fn>
 bool loadInst(Fn& dst,const char* name){
  dst=reinterpret_cast<Fn>(getInstProc_(instance_,name));
  return dst!=nullptr;
 }
 template<typename Fn>
 bool loadDev(Fn& dst,const char* name){
  dst=reinterpret_cast<Fn>(getDevProc_(device_,name));
  return dst!=nullptr;
 }

 uint32_t findMemoryType(uint32_t typeBits,VkMemoryPropertyFlags required)const{
  for(uint32_t i=0;i<memProps_.memoryTypeCount;i++){
   if((typeBits&(1u<<i))&&(memProps_.memoryTypes[i].propertyFlags&required)==required)return i;
  }
  return UINT32_MAX;
 }

 void destroyBuffer(Buffer& b){
  if(!device_)return;
  if(b.mapped){unmapMem_(device_,b.memory);b.mapped=nullptr;}
  if(b.handle){destroyBuffer_(device_,b.handle,nullptr);b.handle=VK_NULL_HANDLE;}
  if(b.memory){freeMem_(device_,b.memory,nullptr);b.memory=VK_NULL_HANDLE;}
  b.size=0;
  b.coherent=true;
 }

 bool ensureBuffer(Buffer& b,VkDeviceSize needed,bool preferCached){
  if(b.handle&&b.size>=needed)return true;
  destroyBuffer(b);
  const VkDeviceSize allocSize=std::min<VkDeviceSize>((needed+65535ull)&~65535ull,limits_.maxStorageBufferRange);
  VkBufferCreateInfo bci{};
  bci.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
  bci.size=allocSize;
  bci.usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
  bci.sharingMode=VK_SHARING_MODE_EXCLUSIVE;
  VkBuffer handle=VK_NULL_HANDLE;
  auto status=createBuffer_(device_,&bci,nullptr,&handle);
  if(status!=VK_SUCCESS){
   GIBOX_ASTC_LOG("create buffer bytes=%zu status=%d",size_t(allocSize),int(status));
   return false;
  }
  b.handle=handle;
  VkMemoryRequirements req{};
  getBufMemReq_(device_,b.handle,&req);

  uint32_t memIdx=UINT32_MAX;
  if(preferCached){
   // Prefer HOST_VISIBLE | HOST_CACHED | HOST_COHERENT, then HOST_VISIBLE | HOST_CACHED.
   memIdx=findMemoryType(req.memoryTypeBits,
                         VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_CACHED_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
   if(memIdx==UINT32_MAX&&invalidateMem_&&flushMem_){
    memIdx=findMemoryType(req.memoryTypeBits,
                          VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_CACHED_BIT);
   }
  }
  if(memIdx==UINT32_MAX){
   memIdx=findMemoryType(req.memoryTypeBits,
                         VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
  }
  if(memIdx==UINT32_MAX){destroyBuffer(b);return false;}

  VkMemoryAllocateInfo mai{};
  mai.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
  mai.allocationSize=req.size;
  mai.memoryTypeIndex=memIdx;
  VkDeviceMemory memory=VK_NULL_HANDLE;
  status=allocMem_(device_,&mai,nullptr,&memory);
  if(status==VK_SUCCESS){
   b.memory=memory;
   status=bindBufMem_(device_,b.handle,b.memory,0);
  }
  // Map the entire allocation so the final non-coherent atom can use VK_WHOLE_SIZE.
  void* mapped=nullptr;
  if(status==VK_SUCCESS)status=mapMem_(device_,b.memory,0,VK_WHOLE_SIZE,0,&mapped);
  if(status!=VK_SUCCESS){
   GIBOX_ASTC_LOG("buffer memory bytes=%zu status=%d",size_t(allocSize),int(status));
   destroyBuffer(b);
   if(status==VK_ERROR_DEVICE_LOST)cleanup();
   return false;
  }
  b.mapped=mapped;
  b.size=allocSize;
  b.coherent=(memProps_.memoryTypes[memIdx].propertyFlags&VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)!=0;
  descDirty_=true;
  return true;
 }

 VkResult syncMapped(const Buffer& b,VkDeviceSize offset,VkDeviceSize bytes,bool flush)const{
  if(b.coherent||!bytes)return VK_SUCCESS;
  const auto atom=nonCoherentAtomSize_;
  VkMappedMemoryRange r{};
  r.sType=VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
  r.memory=b.memory;
  r.offset=offset-offset%atom;
  const auto end=((offset+bytes+atom-1)/atom)*atom;
  r.size=end>b.size?VK_WHOLE_SIZE:end-r.offset;
  return flush?flushMem_(device_,1,&r):invalidateMem_(device_,1,&r);
 }

 void cleanup(){
  available_=false;
  if(inFlight_){
   // A timeout doesn't cancel queued work. Keep the device, mapping and loader alive
   // until a later call (or teardown) observes completion, without blocking fallback.
   const auto status=waitForFences_(device_,1,&fence_,VK_TRUE,0);
   if(status!=VK_SUCCESS&&status!=VK_ERROR_DEVICE_LOST)return;
   inFlight_=false;
  }
  if(device_){
   if(!destroyDevice_)return;
   destroyBuffer(srcBuf_);
   destroyBuffer(dstBuf_);
   destroyBuffer(rejBuf_);
   if(descPool_){destroyDescPool_(device_,descPool_,nullptr);descPool_=VK_NULL_HANDLE;}
   if(pipeline_){destroyPipe_(device_,pipeline_,nullptr);pipeline_=VK_NULL_HANDLE;}
   if(pipeLayout_){destroyPipeLayout_(device_,pipeLayout_,nullptr);pipeLayout_=VK_NULL_HANDLE;}
   if(descLayout_){destroyDescLayout_(device_,descLayout_,nullptr);descLayout_=VK_NULL_HANDLE;}
   if(fence_){destroyFence_(device_,fence_,nullptr);fence_=VK_NULL_HANDLE;}
   if(cmdPool_){destroyCmdPool_(device_,cmdPool_,nullptr);cmdPool_=VK_NULL_HANDLE;}
   destroyDevice_(device_,nullptr);
   device_=VK_NULL_HANDLE;
  }
  if(instance_&&destroyInstance_){
   destroyInstance_(instance_,nullptr);
   instance_=VK_NULL_HANDLE;
  }
  if(lib_){
   dlclose(lib_);
   lib_=nullptr;
  }
 }

 bool failed([[maybe_unused]] const char* stage,[[maybe_unused]] VkResult status){
  GIBOX_ASTC_LOG("batch failure stage=%s status=%d pending=%d",stage,int(status),int(inFlight_));
  cleanup();
  return false;
 }

 // A failed vkCreate* call may leave its output undefined. Never pass it to cleanup.
 template<typename Handle>
 bool created(Handle& handle,VkResult status,const char* stage){
  if(status==VK_SUCCESS)return true;
  handle=VK_NULL_HANDLE;
  return failed(stage,status);
 }

 bool init(){
  if(inFlight_)cleanup();
  if(initialized_)return available_;
  initialized_=true;
  if(const char* env=std::getenv("GIBOX_DISABLE_GPU_ASTC");env&&env[0]=='1')return false;
  lib_=dlopen("libvulkan.so",RTLD_NOW|RTLD_LOCAL);
  if(!lib_)lib_=dlopen("libvulkan.so.1",RTLD_NOW|RTLD_LOCAL);
  if(!lib_){GIBOX_ASTC_LOG("Vulkan unavailable: dlopen failed");return false;}
  getInstProc_=reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(lib_,"vkGetInstanceProcAddr"));
  if(!getInstProc_){cleanup();return false;}
  createInstance_=reinterpret_cast<PFN_vkCreateInstance>(getInstProc_(VK_NULL_HANDLE,"vkCreateInstance"));
  if(!createInstance_){cleanup();return false;}

  VkApplicationInfo app{};
  app.sType=VK_STRUCTURE_TYPE_APPLICATION_INFO;
  app.pApplicationName="GIBoxAstcEncoder";
  app.apiVersion=VK_MAKE_VERSION(1,0,0);
  VkInstanceCreateInfo ici{};
  ici.sType=VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
  ici.pApplicationInfo=&app;
  if(!created(instance_,createInstance_(&ici,nullptr,&instance_),"create instance"))return false;

  if(!loadInst(destroyInstance_,"vkDestroyInstance")||
     !loadInst(enumPhys_,"vkEnumeratePhysicalDevices")||
     !loadInst(getPhysProps_,"vkGetPhysicalDeviceProperties")||
     !loadInst(getQueueProps_,"vkGetPhysicalDeviceQueueFamilyProperties")||
     !loadInst(getMemProps_,"vkGetPhysicalDeviceMemoryProperties")||
     !loadInst(createDevice_,"vkCreateDevice")||
     !loadInst(getDevProc_,"vkGetDeviceProcAddr")){
   cleanup();return false;
  }

  uint32_t devCount=0;
  if(enumPhys_(instance_,&devCount,nullptr)!=VK_SUCCESS||devCount==0){cleanup();return false;}
  std::vector<VkPhysicalDevice> devs(devCount);
  if(enumPhys_(instance_,&devCount,devs.data())!=VK_SUCCESS){cleanup();return false;}

  devs.resize(devCount);
  int bestScore=-1;
  VkPhysicalDeviceProperties bestProps{};
  for(VkPhysicalDevice pd:devs){
   uint32_t qCount=0;
   getQueueProps_(pd,&qCount,nullptr);
   if(qCount==0)continue;
   std::vector<VkQueueFamilyProperties> qps(qCount);
   getQueueProps_(pd,&qCount,qps.data());
   uint32_t chosenQ=UINT32_MAX;
   for(uint32_t i=0;i<qCount;i++){
    if(qps[i].queueCount&&(qps[i].queueFlags&VK_QUEUE_COMPUTE_BIT)){chosenQ=i;break;}
   }
   if(chosenQ==UINT32_MAX)continue;
   VkPhysicalDeviceProperties props{};
   getPhysProps_(pd,&props);
   const auto& l=props.limits;
   if(l.maxComputeWorkGroupSize[0]<8||l.maxComputeWorkGroupSize[1]<8||l.maxComputeWorkGroupInvocations<64||
      l.maxPushConstantsSize<sizeof(PushParams)||l.maxPerStageDescriptorStorageBuffers<3||
      l.maxDescriptorSetStorageBuffers<3)continue;
   int score=1;
   if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU)score=4;
   else if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)score=3;
   else if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU)score=2;
   if(score>bestScore){
    bestScore=score;
    phys_=pd;
    queueFamily_=chosenQ;
    bestProps=props;
   }
  }
  if(bestScore<0){cleanup();return false;}
  limits_=bestProps.limits;
  nonCoherentAtomSize_=std::max<VkDeviceSize>(limits_.nonCoherentAtomSize,1);
  getMemProps_(phys_,&memProps_);

  float prio=1.0f;
  VkDeviceQueueCreateInfo qci{};
  qci.sType=VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
  qci.queueFamilyIndex=queueFamily_;
  qci.queueCount=1;
  qci.pQueuePriorities=&prio;
  VkDeviceCreateInfo dci{};
  dci.sType=VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
  dci.queueCreateInfoCount=1;
  dci.pQueueCreateInfos=&qci;
  if(!created(device_,createDevice_(phys_,&dci,nullptr,&device_),"create device"))return false;

  if((!loadDev(destroyDevice_,"vkDestroyDevice")&&!loadInst(destroyDevice_,"vkDestroyDevice"))||
     !loadDev(getDeviceQueue_,"vkGetDeviceQueue")||
     !loadDev(createCmdPool_,"vkCreateCommandPool")||
     !loadDev(destroyCmdPool_,"vkDestroyCommandPool")||
     !loadDev(allocCmdBufs_,"vkAllocateCommandBuffers")||
     !loadDev(createFence_,"vkCreateFence")||
     !loadDev(destroyFence_,"vkDestroyFence")||
     !loadDev(resetFences_,"vkResetFences")||
     !loadDev(waitForFences_,"vkWaitForFences")||
     !loadDev(createShader_,"vkCreateShaderModule")||
     !loadDev(destroyShader_,"vkDestroyShaderModule")||
     !loadDev(createDescLayout_,"vkCreateDescriptorSetLayout")||
     !loadDev(destroyDescLayout_,"vkDestroyDescriptorSetLayout")||
     !loadDev(createPipeLayout_,"vkCreatePipelineLayout")||
     !loadDev(destroyPipeLayout_,"vkDestroyPipelineLayout")||
     !loadDev(createComputePipes_,"vkCreateComputePipelines")||
     !loadDev(destroyPipe_,"vkDestroyPipeline")||
     !loadDev(createDescPool_,"vkCreateDescriptorPool")||
     !loadDev(destroyDescPool_,"vkDestroyDescriptorPool")||
     !loadDev(allocDescSets_,"vkAllocateDescriptorSets")||
     !loadDev(updateDescSets_,"vkUpdateDescriptorSets")||
     !loadDev(createBuffer_,"vkCreateBuffer")||
     !loadDev(destroyBuffer_,"vkDestroyBuffer")||
     !loadDev(getBufMemReq_,"vkGetBufferMemoryRequirements")||
     !loadDev(allocMem_,"vkAllocateMemory")||
     !loadDev(freeMem_,"vkFreeMemory")||
     !loadDev(bindBufMem_,"vkBindBufferMemory")||
     !loadDev(mapMem_,"vkMapMemory")||
     !loadDev(unmapMem_,"vkUnmapMemory")||
     !loadDev(resetCmdBuf_,"vkResetCommandBuffer")||
     !loadDev(beginCmdBuf_,"vkBeginCommandBuffer")||
     !loadDev(endCmdBuf_,"vkEndCommandBuffer")||
     !loadDev(cmdBindPipe_,"vkCmdBindPipeline")||
     !loadDev(cmdBindDesc_,"vkCmdBindDescriptorSets")||
     !loadDev(cmdPushConst_,"vkCmdPushConstants")||
     !loadDev(cmdDispatch_,"vkCmdDispatch")||
     !loadDev(cmdBarrier_,"vkCmdPipelineBarrier")||
     !loadDev(queueSubmit_,"vkQueueSubmit")){
   cleanup();return false;
  }
  loadDev(flushMem_,"vkFlushMappedMemoryRanges");
  loadDev(invalidateMem_,"vkInvalidateMappedMemoryRanges");

  getDeviceQueue_(device_,queueFamily_,0,&queue_);

  VkCommandPoolCreateInfo cpci{};
  cpci.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
  cpci.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
  cpci.queueFamilyIndex=queueFamily_;
  if(!created(cmdPool_,createCmdPool_(device_,&cpci,nullptr,&cmdPool_),"create command pool"))return false;

  VkCommandBufferAllocateInfo cbai{};
  cbai.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
  cbai.commandPool=cmdPool_;
  cbai.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY;
  cbai.commandBufferCount=1;
  if(allocCmdBufs_(device_,&cbai,&cmdBuf_)!=VK_SUCCESS){cleanup();return false;}

  VkFenceCreateInfo fci{};
  fci.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
  if(!created(fence_,createFence_(device_,&fci,nullptr,&fence_),"create fence"))return false;

  VkDescriptorSetLayoutBinding bindings[3]{};
  for(uint32_t i=0;i<3;i++){
   bindings[i].binding=i;
   bindings[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
   bindings[i].descriptorCount=1;
   bindings[i].stageFlags=VK_SHADER_STAGE_COMPUTE_BIT;
  }
  VkDescriptorSetLayoutCreateInfo dslci{};
  dslci.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
  dslci.bindingCount=3;
  dslci.pBindings=bindings;
  if(!created(descLayout_,createDescLayout_(device_,&dslci,nullptr,&descLayout_),"create descriptor layout"))return false;

  VkPushConstantRange pcr{};
  pcr.stageFlags=VK_SHADER_STAGE_COMPUTE_BIT;
  pcr.offset=0;
  pcr.size=sizeof(PushParams);
  VkPipelineLayoutCreateInfo plci{};
  plci.sType=VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
  plci.setLayoutCount=1;
  plci.pSetLayouts=&descLayout_;
  plci.pushConstantRangeCount=1;
  plci.pPushConstantRanges=&pcr;
  if(!created(pipeLayout_,createPipeLayout_(device_,&plci,nullptr,&pipeLayout_),"create pipeline layout"))return false;

  static const uint32_t kAstcSpirv[]={
#include "vk_astc.inc"
  };
  VkShaderModuleCreateInfo smci{};
  smci.sType=VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
  smci.codeSize=sizeof(kAstcSpirv);
  smci.pCode=kAstcSpirv;
  VkShaderModule shader=VK_NULL_HANDLE;
  if(createShader_(device_,&smci,nullptr,&shader)!=VK_SUCCESS){cleanup();return false;}

  VkComputePipelineCreateInfo pipeInfo{};
  pipeInfo.sType=VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
  pipeInfo.stage.sType=VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
  pipeInfo.stage.stage=VK_SHADER_STAGE_COMPUTE_BIT;
  pipeInfo.stage.module=shader;
  pipeInfo.stage.pName="main";
  pipeInfo.layout=pipeLayout_;
  VkResult pipeRes=createComputePipes_(device_,VK_NULL_HANDLE,1,&pipeInfo,nullptr,&pipeline_);
  destroyShader_(device_,shader,nullptr);
  if(pipeRes!=VK_SUCCESS){
   GIBOX_ASTC_LOG("Vulkan ASTC pipeline creation failed: %d",int(pipeRes));
   cleanup();return false;
  }

  VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,3};
  VkDescriptorPoolCreateInfo dpci{};
  dpci.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
  dpci.maxSets=1;
  dpci.poolSizeCount=1;
  dpci.pPoolSizes=&poolSize;
  if(!created(descPool_,createDescPool_(device_,&dpci,nullptr,&descPool_),"create descriptor pool"))return false;

  VkDescriptorSetAllocateInfo dsai{};
  dsai.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
  dsai.descriptorPool=descPool_;
  dsai.descriptorSetCount=1;
  dsai.pSetLayouts=&descLayout_;
  if(allocDescSets_(device_,&dsai,&descSet_)!=VK_SUCCESS){cleanup();return false;}

  available_=true;
  GIBOX_ASTC_LOG("Vulkan ASTC encoder ready on %s (type=%u)",bestProps.deviceName,bestProps.deviceType);
  return true;
 }

public:
 ~VulkanAstcEncoder(){cleanup();}

 bool encodeBatch(const uint8_t* srcBase,size_t srcTotalBytes,
                  uint8_t* dstBase,size_t dstTotalBytes,
                  const std::vector<GpuAstcMipJob>& jobs,
                  std::vector<GpuAstcResult>& results){
  using Clock=std::chrono::steady_clock;
  [[maybe_unused]] const auto started=Clock::now();
  results.assign(jobs.size(),GpuAstcResult{});
  if(jobs.empty()||!srcBase||!dstBase||srcTotalBytes>UINT32_MAX||dstTotalBytes>UINT32_MAX)return false;

  // Validate in 64 bits before narrowing to shader indices. Packed coordinates use 16 bits per axis.
  std::vector<PushParams> params;
  params.reserve(jobs.size());
  uint64_t totalRejWords=0;
  for(const auto& j:jobs){
   if(!j.width||!j.height||(j.blockSize!=4u&&j.blockSize!=6u)||j.maxAlphaErr>255||j.maxChannelErr>255||
      (j.srcByteOffset&3u)||(j.dstByteOffset&15u)||j.srcByteOffset>srcTotalBytes||j.dstByteOffset>dstTotalBytes||
      uint64_t(j.width)*j.height>(srcTotalBytes-j.srcByteOffset)/4)return false;
   const uint32_t bx=(j.width-1)/j.blockSize+1,by=(j.height-1)/j.blockSize+1;
   if(bx>65536||by>65536||uint64_t(bx)*by>(dstTotalBytes-j.dstByteOffset)/16)return false;
   // Separate dispatches may run concurrently. Output ranges must be disjoint.
   for(const auto& p:params){
    if(j.dstByteOffset/16<p.dstBlockOffset+p.blocksX*p.blocksY&&p.dstBlockOffset<j.dstByteOffset/16+bx*by)return false;
   }
   if(j.quality>2u)return false;
   const uint32_t flags=(j.isSrgb?1u:0u)|(j.quality<<1)|(j.maxAlphaErr<<8)|(j.maxChannelErr<<16);
   params.push_back({j.width,j.height,bx,by,j.blockSize,flags,uint32_t(j.srcByteOffset/4),
                     uint32_t(j.dstByteOffset/16),uint32_t(totalRejWords)});
   totalRejWords+=4ull+j.maxRejectCap;
   if(totalRejWords>UINT32_MAX/4u)return false;
  }
  const VkDeviceSize rejTotalBytes=totalRejWords*4;

  std::lock_guard<std::mutex> lock(mu_);
  [[maybe_unused]] const auto locked=Clock::now();
  if(!init())return false;
  const auto limit=limits_.maxStorageBufferRange;
  if(srcTotalBytes>limit||dstTotalBytes>limit||rejTotalBytes>limit){
   GIBOX_ASTC_LOG("batch exceeds storage range src=%zu dst=%zu rej=%zu limit=%u",srcTotalBytes,dstTotalBytes,size_t(rejTotalBytes),limit);
   return false;
  }
  for(const auto& p:params){
   if((p.blocksX+7)/8>limits_.maxComputeWorkGroupCount[0]||(p.blocksY+7)/8>limits_.maxComputeWorkGroupCount[1])return false;
  }

  if(!ensureBuffer(srcBuf_,srcTotalBytes,false)||
     !ensureBuffer(dstBuf_,dstTotalBytes,true)||
     !ensureBuffer(rejBuf_,rejTotalBytes,true)){
   return false;
  }
  [[maybe_unused]] const auto mapped=Clock::now();

  if(descDirty_){
   VkDescriptorBufferInfo infos[3]={
    {srcBuf_.handle,0,srcBuf_.size},
    {dstBuf_.handle,0,dstBuf_.size},
    {rejBuf_.handle,0,rejBuf_.size},
   };
   VkWriteDescriptorSet writes[3]{};
   for(uint32_t i=0;i<3;i++){
    writes[i].sType=VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
    writes[i].dstSet=descSet_;
    writes[i].dstBinding=i;
    writes[i].descriptorCount=1;
    writes[i].descriptorType=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    writes[i].pBufferInfo=&infos[i];
   }
   updateDescSets_(device_,3,writes,0,nullptr);
   descDirty_=false;
  }

  std::memcpy(srcBuf_.mapped,srcBase,srcTotalBytes);
  auto status=syncMapped(srcBuf_,0,srcTotalBytes,true);
  if(status!=VK_SUCCESS)return failed("flush source",status);

  auto* rejPtr=static_cast<uint32_t*>(rejBuf_.mapped);
  for(size_t i=0;i<jobs.size();i++){
   uint32_t* hdr=rejPtr+params[i].rejWordOffset;
   hdr[0]=0u;
   hdr[1]=0u;
   hdr[2]=0u;
   hdr[3]=jobs[i].maxRejectCap;
  }
  status=syncMapped(rejBuf_,0,rejTotalBytes,true);
  if(status!=VK_SUCCESS)return failed("flush statistics",status);
  [[maybe_unused]] const auto uploaded=Clock::now();

  if((status=resetFences_(device_,1,&fence_))!=VK_SUCCESS)return failed("reset fence",status);
  if((status=resetCmdBuf_(cmdBuf_,0))!=VK_SUCCESS)return failed("reset command buffer",status);

  VkCommandBufferBeginInfo cbbi{};
  cbbi.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
  cbbi.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
  if((status=beginCmdBuf_(cmdBuf_,&cbbi))!=VK_SUCCESS)return failed("begin command buffer",status);

  cmdBindPipe_(cmdBuf_,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline_);
  cmdBindDesc_(cmdBuf_,VK_PIPELINE_BIND_POINT_COMPUTE,pipeLayout_,0,1,&descSet_,0,nullptr);

  for(const auto& push:params){
   cmdPushConst_(cmdBuf_,pipeLayout_,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(push),&push);
   cmdDispatch_(cmdBuf_,(push.blocksX+7u)/8u,(push.blocksY+7u)/8u,1u);
  }

  VkMemoryBarrier barrier{};
  barrier.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER;
  barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
  barrier.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
  cmdBarrier_(cmdBuf_,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,1,&barrier,0,nullptr,0,nullptr);

  if((status=endCmdBuf_(cmdBuf_))!=VK_SUCCESS)return failed("end command buffer",status);

  VkSubmitInfo si{};
  si.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO;
  si.commandBufferCount=1;
  si.pCommandBuffers=&cmdBuf_;
  if((status=queueSubmit_(queue_,1,&si,fence_))!=VK_SUCCESS)return failed("submit",status);
  inFlight_=true;
  [[maybe_unused]] const auto submitted=Clock::now();
  status=waitForFences_(device_,1,&fence_,VK_TRUE,5000000000ull);
  if(status!=VK_SUCCESS)return failed("wait fence",status);
  inFlight_=false;
  [[maybe_unused]] const auto completed=Clock::now();

  status=syncMapped(rejBuf_,0,rejTotalBytes,false);
  if(status!=VK_SUCCESS)return failed("invalidate statistics",status);
  [[maybe_unused]] size_t rejected=0,overflow=0,copied=0;
  for(size_t i=0;i<jobs.size();i++){
   const auto& p=params[i];
   const uint32_t* hdr=rejPtr+p.rejWordOffset;
   const uint32_t cap=jobs[i].maxRejectCap;
   auto& r=results[i];
   r.rejectedCount=hdr[0];
   r.acceptedColorError=(uint64_t(hdr[2])<<32)|uint64_t(hdr[1]);
   if(hdr[3]!=cap||r.rejectedCount>p.blocksX*p.blocksY||r.acceptedColorError>uint64_t(p.width)*p.height*3*255*255)
    return failed("invalid statistics",VK_ERROR_UNKNOWN);
   rejected+=r.rejectedCount;
   const bool over=r.rejectedCount>cap;
   overflow+=over;
   r.rejected.reserve(over?std::min(64u,cap):r.rejectedCount);
   // Overflow needs only fully covered blocks for the CPU probe. An edge block
   // may occur before a usable block, so scan past the first 64 entries if needed.
   for(uint32_t k=0;k<std::min(cap,r.rejectedCount);k++){
    const auto packed=hdr[4+k];
    const uint32_t x=packed&0xffffu,y=packed>>16;
    if(x>=p.blocksX||y>=p.blocksY)return failed("invalid block coordinate",VK_ERROR_UNKNOWN);
    if(over&&(x>=p.width/p.blockSize||y>=p.height/p.blockSize))continue;
    r.rejected.push_back(packed);
    if(over&&r.rejected.size()==64)break;
   }
  }
  [[maybe_unused]] const auto checked=Clock::now();
  for(size_t i=0;i<jobs.size();i++){
   if(results[i].rejectedCount>jobs[i].maxRejectCap)continue;
   const size_t offset=jobs[i].dstByteOffset,bytes=size_t(params[i].blocksX)*params[i].blocksY*16;
   status=syncMapped(dstBuf_,offset,bytes,false);
   if(status!=VK_SUCCESS)return failed("invalidate blocks",status);
   std::memcpy(dstBase+offset,static_cast<const uint8_t*>(dstBuf_.mapped)+offset,bytes);
   copied+=bytes;
  }
  for(auto& result:results)result.ok=true;
  [[maybe_unused]] const auto us=[](auto a,auto b){return static_cast<long long>(std::chrono::duration_cast<std::chrono::microseconds>(b-a).count());};
  GIBOX_ASTC_LOG("batch %ux%u block=%u mips=%zu rejected=%zu overflowMips=%zu readBytes=%zu/%zu "
                 "hostUs validateLock=%lld setup=%lld upload=%lld recordSubmit=%lld wait=%lld stats=%lld read=%lld",
                 jobs[0].width,jobs[0].height,jobs[0].blockSize,jobs.size(),rejected,overflow,copied,dstTotalBytes,
                 us(started,locked),us(locked,mapped),us(mapped,uploaded),us(uploaded,submitted),us(submitted,completed),
                 us(completed,checked),us(checked,Clock::now()));
  return true;
 }
};

inline VulkanAstcEncoder& vulkanAstcEncoder(){
 static VulkanAstcEncoder enc;
 return enc;
}

} // namespace detail

inline bool gpuEncodeAstcBatch(const uint8_t* srcBase,size_t srcTotalBytes,
                               uint8_t* dstBase,size_t dstTotalBytes,
                               const std::vector<GpuAstcMipJob>& jobs,
                               std::vector<GpuAstcResult>& results){
 return detail::vulkanAstcEncoder().encodeBatch(srcBase,srcTotalBytes,dstBase,dstTotalBytes,jobs,results);
}

inline GpuAstcResult gpuEncodeAstcLevel(const uint8_t* rgba,unsigned width,unsigned height,
                                        unsigned blockSize,bool isSrgb,unsigned maxAlphaErr,unsigned maxChannelErr,
                                        uint8_t* dstBlocks,size_t dstBytes,uint32_t maxRejectCap){
 std::vector<GpuAstcMipJob> jobs(1);
 jobs[0]={width,height,blockSize,isSrgb,maxAlphaErr,maxChannelErr,0,0,maxRejectCap};
 std::vector<GpuAstcResult> results;
 if(!gpuEncodeAstcBatch(rgba,size_t(width)*size_t(height)*4u,dstBlocks,dstBytes,jobs,results)||results.empty()){
  return {};
 }
 return std::move(results[0]);
}

#else

inline bool gpuEncodeAstcBatch(const uint8_t*,size_t,uint8_t*,size_t,
                               const std::vector<GpuAstcMipJob>&,std::vector<GpuAstcResult>&){
 return false;
}

inline GpuAstcResult gpuEncodeAstcLevel(const uint8_t*,unsigned,unsigned,unsigned,bool,unsigned,unsigned,
                                        uint8_t*,size_t,uint32_t){
 return {};
}

#endif

} // namespace ms
