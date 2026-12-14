#pragma once
// Headless Vulkan Compute offline ASTC 4x4 / 6x6 encoder.
// Dynamically loads libvulkan.so (Android) / libvulkan.so.1 (Linux) with zero link dependency.
// Falls back cleanly to CPU astcenc if Vulkan is unavailable or any GPU error occurs.

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <vector>

#if __has_include(<vulkan/vulkan_core.h>)
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan_core.h>
#include <dlfcn.h>
#define GIBOX_HAS_VULKAN_ASTC 1
#else
#define GIBOX_HAS_VULKAN_ASTC 0
#endif

namespace ms {

struct GpuAstcResult {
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
 };

 struct PushParams {
  uint32_t width;
  uint32_t height;
  uint32_t blocksX;
  uint32_t blocksY;
  uint32_t blockSize;
  uint32_t isSrgb;
  uint32_t exactAlpha;
  uint32_t maxAlphaErr;
 };

 std::mutex mu_;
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
 }

 bool ensureBuffer(Buffer& b,VkDeviceSize needed){
  if(b.handle&&b.size>=needed)return true;
  destroyBuffer(b);
  VkDeviceSize allocSize=needed<65536u?65536u:needed;
  // Round up to 64 KiB boundary to avoid repeated reallocations across mip levels.
  allocSize=(allocSize+65535ull)&~65535ull;
  VkBufferCreateInfo bci{};
  bci.sType=VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
  bci.size=allocSize;
  bci.usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
  bci.sharingMode=VK_SHARING_MODE_EXCLUSIVE;
  if(createBuffer_(device_,&bci,nullptr,&b.handle)!=VK_SUCCESS)return false;
  VkMemoryRequirements req{};
  getBufMemReq_(device_,b.handle,&req);
  const VkMemoryPropertyFlags want=VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
  uint32_t memIdx=findMemoryType(req.memoryTypeBits,want);
  if(memIdx==UINT32_MAX){destroyBuffer(b);return false;}
  VkMemoryAllocateInfo mai{};
  mai.sType=VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
  mai.allocationSize=req.size;
  mai.memoryTypeIndex=memIdx;
  if(allocMem_(device_,&mai,nullptr,&b.memory)!=VK_SUCCESS){destroyBuffer(b);return false;}
  if(bindBufMem_(device_,b.handle,b.memory,0)!=VK_SUCCESS){destroyBuffer(b);return false;}
  if(mapMem_(device_,b.memory,0,allocSize,0,&b.mapped)!=VK_SUCCESS){destroyBuffer(b);return false;}
  b.size=allocSize;
  descDirty_=true;
  return true;
 }

 void cleanup(){
  if(device_){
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
  available_=false;
 }

 bool init(){
  if(initialized_)return available_;
  initialized_=true;
  if(const char* env=std::getenv("GIBOX_DISABLE_GPU_ASTC");env&&env[0]=='1')return false;
  lib_=dlopen("libvulkan.so",RTLD_NOW|RTLD_LOCAL);
  if(!lib_)lib_=dlopen("libvulkan.so.1",RTLD_NOW|RTLD_LOCAL);
  if(!lib_)return false;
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
  if(createInstance_(&ici,nullptr,&instance_)!=VK_SUCCESS){cleanup();return false;}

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

  int bestScore=-1;
  for(VkPhysicalDevice pd:devs){
   uint32_t qCount=0;
   getQueueProps_(pd,&qCount,nullptr);
   if(qCount==0)continue;
   std::vector<VkQueueFamilyProperties> qps(qCount);
   getQueueProps_(pd,&qCount,qps.data());
   uint32_t chosenQ=UINT32_MAX;
   for(uint32_t i=0;i<qCount;i++){
    if(qps[i].queueFlags&VK_QUEUE_COMPUTE_BIT){chosenQ=i;break;}
   }
   if(chosenQ==UINT32_MAX)continue;
   VkPhysicalDeviceProperties props{};
   getPhysProps_(pd,&props);
   int score=1;
   if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU)score=4;
   else if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)score=3;
   else if(props.deviceType==VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU)score=2;
   if(score>bestScore){
    bestScore=score;
    phys_=pd;
    queueFamily_=chosenQ;
   }
  }
  if(bestScore<0){cleanup();return false;}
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
  if(createDevice_(phys_,&dci,nullptr,&device_)!=VK_SUCCESS){cleanup();return false;}

  if(!loadDev(destroyDevice_,"vkDestroyDevice")||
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

  getDeviceQueue_(device_,queueFamily_,0,&queue_);

  VkCommandPoolCreateInfo cpci{};
  cpci.sType=VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
  cpci.flags=VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
  cpci.queueFamilyIndex=queueFamily_;
  if(createCmdPool_(device_,&cpci,nullptr,&cmdPool_)!=VK_SUCCESS){cleanup();return false;}

  VkCommandBufferAllocateInfo cbai{};
  cbai.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
  cbai.commandPool=cmdPool_;
  cbai.level=VK_COMMAND_BUFFER_LEVEL_PRIMARY;
  cbai.commandBufferCount=1;
  if(allocCmdBufs_(device_,&cbai,&cmdBuf_)!=VK_SUCCESS){cleanup();return false;}

  VkFenceCreateInfo fci{};
  fci.sType=VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
  if(createFence_(device_,&fci,nullptr,&fence_)!=VK_SUCCESS){cleanup();return false;}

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
  if(createDescLayout_(device_,&dslci,nullptr,&descLayout_)!=VK_SUCCESS){cleanup();return false;}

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
  if(createPipeLayout_(device_,&plci,nullptr,&pipeLayout_)!=VK_SUCCESS){cleanup();return false;}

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
  if(pipeRes!=VK_SUCCESS){cleanup();return false;}

  VkDescriptorPoolSize poolSize{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,3};
  VkDescriptorPoolCreateInfo dpci{};
  dpci.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
  dpci.maxSets=1;
  dpci.poolSizeCount=1;
  dpci.pPoolSizes=&poolSize;
  if(createDescPool_(device_,&dpci,nullptr,&descPool_)!=VK_SUCCESS){cleanup();return false;}

  VkDescriptorSetAllocateInfo dsai{};
  dsai.sType=VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
  dsai.descriptorPool=descPool_;
  dsai.descriptorSetCount=1;
  dsai.pSetLayouts=&descLayout_;
  if(allocDescSets_(device_,&dsai,&descSet_)!=VK_SUCCESS){cleanup();return false;}

  available_=true;
  return true;
 }

public:
 ~VulkanAstcEncoder(){cleanup();}

 GpuAstcResult encodeLevel(const uint8_t* rgba,unsigned width,unsigned height,
                           unsigned blockSize,bool isSrgb,bool exactAlpha,unsigned maxAlphaErr,
                           uint8_t* dstBlocks,size_t dstBytes,uint32_t maxRejectCap){
  GpuAstcResult res;
  if(blockSize!=4u&&blockSize!=6u)return res;
  const uint32_t blocksX=(width+blockSize-1u)/blockSize;
  const uint32_t blocksY=(height+blockSize-1u)/blockSize;
  const size_t rawBytes=size_t(width)*size_t(height)*4u;
  if(dstBytes<size_t(blocksX)*size_t(blocksY)*16u)return res;

  std::lock_guard<std::mutex> lock(mu_);
  if(!init())return res;

  const VkDeviceSize rejBytes=VkDeviceSize(4u+maxRejectCap)*4u;
  if(!ensureBuffer(srcBuf_,rawBytes)||!ensureBuffer(dstBuf_,dstBytes)||!ensureBuffer(rejBuf_,rejBytes)){
   return res;
  }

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

  std::memcpy(srcBuf_.mapped,rgba,rawBytes);
  auto* rejHeader=static_cast<uint32_t*>(rejBuf_.mapped);
  rejHeader[0]=0u;
  rejHeader[1]=0u;
  rejHeader[2]=0u;
  rejHeader[3]=maxRejectCap;

  if(resetFences_(device_,1,&fence_)!=VK_SUCCESS)return res;
  if(resetCmdBuf_(cmdBuf_,0)!=VK_SUCCESS)return res;

  VkCommandBufferBeginInfo cbbi{};
  cbbi.sType=VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
  cbbi.flags=VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
  if(beginCmdBuf_(cmdBuf_,&cbbi)!=VK_SUCCESS)return res;

  cmdBindPipe_(cmdBuf_,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline_);
  cmdBindDesc_(cmdBuf_,VK_PIPELINE_BIND_POINT_COMPUTE,pipeLayout_,0,1,&descSet_,0,nullptr);
  PushParams push{width,height,blocksX,blocksY,blockSize,isSrgb?1u:0u,exactAlpha?1u:0u,maxAlphaErr};
  cmdPushConst_(cmdBuf_,pipeLayout_,VK_SHADER_STAGE_COMPUTE_BIT,0,sizeof(push),&push);
  cmdDispatch_(cmdBuf_,(blocksX+7u)/8u,(blocksY+7u)/8u,1u);

  VkMemoryBarrier barrier{};
  barrier.sType=VK_STRUCTURE_TYPE_MEMORY_BARRIER;
  barrier.srcAccessMask=VK_ACCESS_SHADER_WRITE_BIT;
  barrier.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
  cmdBarrier_(cmdBuf_,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,1,&barrier,0,nullptr,0,nullptr);

  if(endCmdBuf_(cmdBuf_)!=VK_SUCCESS)return res;

  VkSubmitInfo si{};
  si.sType=VK_STRUCTURE_TYPE_SUBMIT_INFO;
  si.commandBufferCount=1;
  si.pCommandBuffers=&cmdBuf_;
  if(queueSubmit_(queue_,1,&si,fence_)!=VK_SUCCESS){
   available_=false;
   return res;
  }
  // 5-second safety timeout so a buggy driver can never hang conversion.
  if(waitForFences_(device_,1,&fence_,VK_TRUE,5000000000ull)!=VK_SUCCESS){
   available_=false;
   return res;
  }

  std::memcpy(dstBlocks,dstBuf_.mapped,dstBytes);
  res.rejectedCount=rejHeader[0];
  res.acceptedColorError=(uint64_t(rejHeader[2])<<32)|uint64_t(rejHeader[1]);
  const uint32_t take=res.rejectedCount<maxRejectCap?res.rejectedCount:maxRejectCap;
  res.rejected.assign(rejHeader+4,rejHeader+4+take);
  res.ok=true;
  return res;
 }
};

inline VulkanAstcEncoder& vulkanAstcEncoder(){
 static VulkanAstcEncoder enc;
 return enc;
}

} // namespace detail

inline GpuAstcResult gpuEncodeAstcLevel(const uint8_t* rgba,unsigned width,unsigned height,
                                        unsigned blockSize,bool isSrgb,bool exactAlpha,unsigned maxAlphaErr,
                                        uint8_t* dstBlocks,size_t dstBytes,uint32_t maxRejectCap){
 return detail::vulkanAstcEncoder().encodeLevel(rgba,width,height,blockSize,isSrgb,exactAlpha,maxAlphaErr,
                                                dstBlocks,dstBytes,maxRejectCap);
}

#else

inline GpuAstcResult gpuEncodeAstcLevel(const uint8_t*,unsigned,unsigned,unsigned,bool,bool,unsigned,
                                        uint8_t*,size_t,uint32_t){
 return {};
}

#endif

} // namespace ms
