// Standalone Vulkan regression. Supply the compiled structured compute, vertex and fragment modules.
#include <vulkan/vulkan_core.h>
#include <cstdio>
#include <cstdlib>
#include <cassert>
#include <cstring>
#include <vector>
#include <fstream>

#define VK(f) do{auto r=(f);if(r!=VK_SUCCESS){printf("line %d Vulkan result %d\n",__LINE__,r);abort();}}while(0)
int main(int argc,char** argv){
 // Compute fixture (compile with the importer): an array of {float3 p, float3 n, float4 t}
 // at u1, two read-only arrays of the same record at t0/t1, one thread per group.
 // Each thread adds t1[id].p - t0[id].p to u1[id].p. Vertex stage passes location 0
 // to clip position with w=1, pixel stage outputs opaque red.
 if(argc!=4){std::fputs("expected compute.spv vertex.spv fragment.spv\n",stderr);return 2;}
 // Typed variant uses Buffer<float>/RWBuffer<float> with the same ten-word records.
 bool typed=false;
 std::ifstream input(argv[1],std::ios::binary|std::ios::ate);assert(input);
 std::vector<uint32_t> csWords(input.tellg()/4);input.seekg(0);input.read((char*)csWords.data(),csWords.size()*4);
 for(size_t i=5;i<csWords.size();){
  const auto count=csWords[i]>>16;
  assert(count&&count<=csWords.size()-i);
  if((csWords[i]&65535)==17&&count==2&&csWords[i+1]==47)typed=true; // OpCapability ImageBuffer
  i+=count;
 }
 VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO,nullptr,"compute draw",0,nullptr,0,VK_API_VERSION_1_1};
 VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,nullptr,0,&app,0,nullptr,0,nullptr};
 VkInstance ins;VK(vkCreateInstance(&info,nullptr,&ins));
 uint32_t n=0;VK(vkEnumeratePhysicalDevices(ins,&n,nullptr));assert(n);
 std::vector<VkPhysicalDevice> devices(n);VK(vkEnumeratePhysicalDevices(ins,&n,devices.data()));
 const auto p=devices.front();
 VkPhysicalDeviceProperties props;vkGetPhysicalDeviceProperties(p,&props);puts(props.deviceName);
 vkGetPhysicalDeviceQueueFamilyProperties(p,&n,nullptr);std::vector<VkQueueFamilyProperties> q(n);
 vkGetPhysicalDeviceQueueFamilyProperties(p,&n,q.data());
 constexpr auto required=VK_QUEUE_GRAPHICS_BIT|VK_QUEUE_COMPUTE_BIT;
 uint32_t family=0;while(family<n&&(q[family].queueFlags&required)!=required)++family;
 assert(family<n);
 const float pr=1;
 VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,nullptr,0,family,1,&pr};
 VkDeviceCreateInfo di{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,nullptr,0,1,&qi,0,nullptr,0,nullptr,nullptr};
 VkDevice d;VK(vkCreateDevice(p,&di,nullptr,&d));
 VkQueue queue;vkGetDeviceQueue(d,family,0,&queue);
 VkPhysicalDeviceMemoryProperties mem;vkGetPhysicalDeviceMemoryProperties(p,&mem);
 size_t bytes=0;
 auto alloc=[&](VkMemoryRequirements req,uint32_t flags){
  for(uint32_t i=0;i<mem.memoryTypeCount;i++)if((req.memoryTypeBits&(1u<<i))&&(mem.memoryTypes[i].propertyFlags&flags)==flags){
   VkMemoryAllocateInfo a{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,nullptr,req.size,i};
   VkDeviceMemory m;VK(vkAllocateMemory(d,&a,nullptr,&m));bytes+=req.size;return m;
  }
  abort();
 };
 VkCommandPoolCreateInfo ci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,nullptr,0,family};
 VkCommandPool cp;VK(vkCreateCommandPool(d,&ci,nullptr,&cp));
 VkCommandBufferAllocateInfo ca{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,nullptr,cp,VK_COMMAND_BUFFER_LEVEL_PRIMARY,2};
 VkCommandBuffer cb[2];VK(vkAllocateCommandBuffers(d,&ca,cb));
 VkBufferUsageFlags texelUses=0;
 if(typed){
  VkFormatProperties support;vkGetPhysicalDeviceFormatProperties(p,VK_FORMAT_R32_SFLOAT,&support);
  const auto need=VK_FORMAT_FEATURE_UNIFORM_TEXEL_BUFFER_BIT|VK_FORMAT_FEATURE_STORAGE_TEXEL_BUFFER_BIT;
  assert((support.bufferFeatures&need)==need);
  texelUses=VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT|VK_BUFFER_USAGE_STORAGE_TEXEL_BUFFER_BIT;
 }
 VkBuffer b[6];VkDeviceMemory m[6];float* data[6];
 for(int i=0;i<6;i++){
  VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,nullptr,0,256,
   VK_BUFFER_USAGE_TRANSFER_SRC_BIT|VK_BUFFER_USAGE_TRANSFER_DST_BIT|VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|VK_BUFFER_USAGE_VERTEX_BUFFER_BIT|texelUses,VK_SHARING_MODE_EXCLUSIVE,0,nullptr};
  VK(vkCreateBuffer(d,&bi,nullptr,&b[i]));
  VkMemoryRequirements req;vkGetBufferMemoryRequirements(d,b[i],&req);m[i]=alloc(req,VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
  VK(vkBindBufferMemory(d,b[i],m[i],0));VK(vkMapMemory(d,m[i],0,256,0,(void**)&data[i]));
  memset(data[i],0,256);
 }
 VkImageCreateInfo im{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,nullptr,0,VK_IMAGE_TYPE_2D,VK_FORMAT_R8G8B8A8_UNORM,{8,8,1},1,1,
    VK_SAMPLE_COUNT_1_BIT,VK_IMAGE_TILING_OPTIMAL,VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT|VK_IMAGE_USAGE_TRANSFER_SRC_BIT,VK_SHARING_MODE_EXCLUSIVE,0,nullptr,VK_IMAGE_LAYOUT_UNDEFINED};
 VkImage target;VK(vkCreateImage(d,&im,nullptr,&target));VkMemoryRequirements req;
 vkGetImageMemoryRequirements(d,target,&req);auto imageMem=alloc(req,0);VK(vkBindImageMemory(d,target,imageMem,0));
 VkImageViewCreateInfo iv{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,nullptr,0,target,VK_IMAGE_VIEW_TYPE_2D,im.format,{},{1,0,1,0,1}};
 VkImageView view;VK(vkCreateImageView(d,&iv,nullptr,&view));
 VkAttachmentDescription color{0,im.format,VK_SAMPLE_COUNT_1_BIT,VK_ATTACHMENT_LOAD_OP_CLEAR,VK_ATTACHMENT_STORE_OP_STORE,
 VK_ATTACHMENT_LOAD_OP_DONT_CARE,VK_ATTACHMENT_STORE_OP_DONT_CARE,VK_IMAGE_LAYOUT_UNDEFINED,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL};
 VkAttachmentReference cr{0,VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
 VkSubpassDescription sub{0,VK_PIPELINE_BIND_POINT_GRAPHICS,0,nullptr,1,&cr,nullptr,nullptr,0,nullptr};
 VkRenderPassCreateInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,nullptr,0,1,&color,1,&sub,0,nullptr};
 VkRenderPass pass;VK(vkCreateRenderPass(d,&rp,nullptr,&pass));
 VkFramebufferCreateInfo fi{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO,nullptr,0,pass,1,&view,8,8,1};
 VkFramebuffer fb;VK(vkCreateFramebuffer(d,&fi,nullptr,&fb));
 VkDescriptorSetLayoutBinding bindings[3]{};
 VkBufferView views[3]{};
 for(int i=0;i<3;i++){
  auto type=typed?(i==2?VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER):VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
  bindings[i]={i==2?257u:unsigned(i),type,1,VK_SHADER_STAGE_COMPUTE_BIT,nullptr};
  if(typed){
   VkBufferViewCreateInfo bv{VK_STRUCTURE_TYPE_BUFFER_VIEW_CREATE_INFO,nullptr,0,b[i+1],VK_FORMAT_R32_SFLOAT,0,120};
   VK(vkCreateBufferView(d,&bv,nullptr,&views[i]));
  }
 }
 VkDescriptorSetLayoutCreateInfo li{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,nullptr,0,3,bindings};
 VkDescriptorSetLayout layout;VK(vkCreateDescriptorSetLayout(d,&li,nullptr,&layout));
 VkPipelineLayoutCreateInfo pl{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,nullptr,0,1,&layout,0,nullptr};
 VkPipelineLayout pipe;VK(vkCreatePipelineLayout(d,&pl,nullptr,&pipe));
 VkDescriptorPoolSize sizes[]={{bindings[0].descriptorType,typed?2u:3u},{bindings[2].descriptorType,1}};
 VkDescriptorPoolCreateInfo dpi{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,nullptr,0,1,typed?2u:1u,sizes};
 VkDescriptorPool pool;VK(vkCreateDescriptorPool(d,&dpi,nullptr,&pool));
 VkDescriptorSetAllocateInfo ai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,nullptr,pool,1,&layout};
 VkDescriptorSet set;VK(vkAllocateDescriptorSets(d,&ai,&set));
 for(int i=0;i<3;i++){
  VkDescriptorBufferInfo db{b[i+1],0,120};
  VkWriteDescriptorSet wr{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,nullptr,set,bindings[i].binding,0,1,bindings[i].descriptorType,nullptr,typed?nullptr:&db,typed?&views[i]:nullptr};
  vkUpdateDescriptorSets(d,1,&wr,0,nullptr);
 }
 auto stage=[&](const char* file,VkShaderStageFlagBits flag){
  std::ifstream f(file,std::ios::binary|std::ios::ate);assert(f);
  std::vector<uint32_t> words(f.tellg()/4);f.seekg(0);f.read((char*)words.data(),words.size()*4);
  VkShaderModuleCreateInfo sm{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,nullptr,0,words.size()*4,words.data()};
  VkShaderModule module;VK(vkCreateShaderModule(d,&sm,nullptr,&module));
  return VkPipelineShaderStageCreateInfo{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,nullptr,0,flag,module,"main",nullptr};
 };
 VkComputePipelineCreateInfo cs{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,nullptr,0,stage(argv[1],VK_SHADER_STAGE_COMPUTE_BIT),pipe,{},-1};
 VkPipeline compute;VK(vkCreateComputePipelines(d,{},1,&cs,nullptr,&compute));
 VkPipelineShaderStageCreateInfo stages[]{stage(argv[2],VK_SHADER_STAGE_VERTEX_BIT),stage(argv[3],VK_SHADER_STAGE_FRAGMENT_BIT)};
 VkVertexInputBindingDescription vb{0,40,VK_VERTEX_INPUT_RATE_VERTEX};VkVertexInputAttributeDescription attr{0,0,VK_FORMAT_R32G32B32_SFLOAT,0};
 VkPipelineVertexInputStateCreateInfo vi{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO,nullptr,0,1,&vb,1,&attr};
 VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO,nullptr,0,VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,0};
 VkViewport vp{0,0,8,8,0,1};VkRect2D sc{{0,0},{8,8}};
 VkPipelineViewportStateCreateInfo vs{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO,nullptr,0,1,&vp,1,&sc};
 VkPipelineRasterizationStateCreateInfo rs{};rs.sType=VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;rs.lineWidth=1;
 VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO,nullptr,0,VK_SAMPLE_COUNT_1_BIT,0,0,nullptr,0,0};
 VkPipelineColorBlendAttachmentState blend{};blend.colorWriteMask=15;
 VkPipelineColorBlendStateCreateInfo bs{};bs.sType=VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;bs.attachmentCount=1;bs.pAttachments=&blend;
 VkGraphicsPipelineCreateInfo gc{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,nullptr,0,2,stages,&vi,&ia,nullptr,&vs,&rs,&ms,nullptr,&bs,nullptr,pipe,pass,0,{},-1};
 VkPipeline graphics;VK(vkCreateGraphicsPipelines(d,{},1,&gc,nullptr,&graphics));
 auto barrier=[](VkCommandBuffer cmd){
  VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER,nullptr,VK_ACCESS_MEMORY_WRITE_BIT,VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT};
  vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,0,1,&mb,0,nullptr,0,nullptr);
 };
 VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,nullptr,0,nullptr};
 VK(vkBeginCommandBuffer(cb[0],&begin));
 VkBufferCopy copy{0,0,120};
 vkCmdCopyBuffer(cb[0],b[0],b[3],1,&copy);barrier(cb[0]);
 vkCmdBindPipeline(cb[0],VK_PIPELINE_BIND_POINT_COMPUTE,compute);
 vkCmdBindDescriptorSets(cb[0],VK_PIPELINE_BIND_POINT_COMPUTE,pipe,0,1,&set,0,nullptr);
 vkCmdDispatch(cb[0],3,1,1);barrier(cb[0]);vkCmdCopyBuffer(cb[0],b[3],b[4],1,&copy);
 VK(vkEndCommandBuffer(cb[0]));VK(vkBeginCommandBuffer(cb[1],&begin));barrier(cb[1]);
 VkClearValue clear{};VkRenderPassBeginInfo rb{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO,nullptr,pass,fb,sc,1,&clear};
 vkCmdBeginRenderPass(cb[1],&rb,VK_SUBPASS_CONTENTS_INLINE);
 vkCmdBindPipeline(cb[1],VK_PIPELINE_BIND_POINT_GRAPHICS,graphics);VkDeviceSize offset=0;
 vkCmdBindVertexBuffers(cb[1],0,1,&b[4],&offset);vkCmdDraw(cb[1],3,1,0,0);
 vkCmdEndRenderPass(cb[1]);barrier(cb[1]);
 VkBufferImageCopy readback{0,0,0,{1,0,0,1},{},{8,8,1}};
 vkCmdCopyImageToBuffer(cb[1],target,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,b[5],1,&readback);barrier(cb[1]);VK(vkEndCommandBuffer(cb[1]));
 for(int frame=0;frame<4;frame++){
  float expected[30];
  for(int i=0;i<3;i++){
   auto a=data[0]+10*i;a[0]=(i==1?3.f:-1.f)+4;a[1]=(i==2?3.f:-1.f);a[2]=.5f;
   for(int j=3;j<10;j++)a[j]=float(i*10+j);
   data[1][10*i]=4;data[2][10*i]=frame%2?0:4;
   memcpy(expected+i*10,a,40);if(frame%2)expected[i*10]-=4;
  }
  VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO,nullptr,0,nullptr,nullptr,2,cb,0,nullptr};
  VK(vkQueueSubmit(queue,1,&submit,{}));VK(vkQueueWaitIdle(queue));
  assert(!memcmp(data[3],expected,120)&&!memcmp(data[4],expected,120));
  for(int i=0;i<64;i++){
   uint32_t pixel;memcpy(&pixel,data[5]+i,4);assert(pixel==(frame%2?0xff0000ffu:0));
  }
  printf("frame %d: 120 bytes exact; 64 pixels %s; allocated %zu bytes\n",frame,frame%2?"red":"clear",bytes);
 }
 vkDestroyCommandPool(d,cp,nullptr);vkDestroyPipeline(d,graphics,nullptr);vkDestroyPipeline(d,compute,nullptr);
 for(auto s:stages)vkDestroyShaderModule(d,s.module,nullptr);
 vkDestroyShaderModule(d,cs.stage.module,nullptr);vkDestroyPipelineLayout(d,pipe,nullptr);
 vkDestroyDescriptorPool(d,pool,nullptr);vkDestroyDescriptorSetLayout(d,layout,nullptr);
 vkDestroyFramebuffer(d,fb,nullptr);vkDestroyRenderPass(d,pass,nullptr);vkDestroyImageView(d,view,nullptr);
 vkDestroyImage(d,target,nullptr);vkFreeMemory(d,imageMem,nullptr);
 for(auto v:views)if(v)vkDestroyBufferView(d,v,nullptr);
 for(int i=0;i<6;i++){vkUnmapMemory(d,m[i]);vkDestroyBuffer(d,b[i],nullptr);vkFreeMemory(d,m[i],nullptr);}
 vkDestroyDevice(d,nullptr);vkDestroyInstance(ins,nullptr);
}
