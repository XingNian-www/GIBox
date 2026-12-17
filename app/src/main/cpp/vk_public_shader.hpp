#pragma once
#include "model.hpp"
#include "vk_capture.hpp"
#include "vk_shader_regex.hpp"
#include <array>
#include <cmath>
#include <cstdint>
#include <map>
#include <optional>
#include <set>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

// Trusted library metadata connects two different shader languages. A PC hash
// alone is never a Vulkan selector. Check the recorded module AND the use of
// each declared slot, once when the pipeline or the shared library changes.
namespace ms::vkshader::evidence {
using regex::Instruction;
struct Identity {
 uint32_t crc32c=0,crc32=0,bytes=0;
 std::string entry;
 bool matches(const std::vector<uint32_t>& code,std::string_view name,uint32_t hash)const{
  return crc32c==hash&&bytes==code.size()*4&&name==entry&&
         ms::crc32(reinterpret_cast<const uint8_t*>(code.data()),bytes)==crc32;
 }
};
struct Sample {
 std::string pc;
 vkcap::ResourceSlot slot;
 std::set<uint32_t> observedHashes{};
};
struct Field {
 std::string pc;
 uint32_t element=0;
 vkcap::ResourceSlot slot{};
 uint32_t byte=0;
 // Optional public variables are part of the audited, ordered UI contract.
 // The original INI still chooses if/when store runs and its destination.
 std::string active,count,total,adjust;
};
// A scoped pair of mask passes can represent a single visible HUD bar.
// Layout units are mask-relative, independent of the swapchain resolution.
struct HorizontalMask {
 Identity vertex;
 vkcap::ResourceSlot slot{};
 uint32_t byte=0;
 float aspect=0,translationY=0;
 bool accepts(const std::array<float,16>& matrix,const std::array<float,4>& fill)const{
  return fill[0]==1&&fill[2]==0&&fill[3]==1&&fill[1]>=0&&fill[1]<=1&&
   matrix[0]>0&&matrix[5]>0&&std::abs(matrix[1])<1e-6f&&std::abs(matrix[4])<1e-6f&&
   std::abs(matrix[12])<0.001f&&std::abs(matrix[13]-translationY)<0.001f&&
   std::abs(matrix[5]/matrix[0]-aspect)<0.001f&&matrix[15]==1;
 }
};
struct Fragment {
 Identity module;
 std::string pc;
 std::vector<Sample> textures;
 std::vector<Field> fields;
 std::optional<HorizontalMask> mask{};
};

struct Flow : regex::Module {
 std::map<uint32_t,size_t> definitions;
 std::map<std::pair<uint32_t,uint32_t>,uint32_t> decorations;
 std::map<std::tuple<uint32_t,uint32_t,uint32_t>,uint32_t> members;
 std::vector<size_t> stores;
 std::vector<uint32_t> exits;
 size_t begin=0,end=0;
 static unsigned opcode(const Instruction& x){return x[0]&0xffff;}
 Flow(const std::vector<uint32_t>& code,std::string_view entry,SpvExecutionModel stage):Module(code,entry,stage){
  if(entries!=1)throw std::runtime_error("公共着色器入口存在歧义");
  bool inside=false;
  uint32_t block=0;
  for(size_t i=0;i<instructions.size();++i){
   const auto& x=instructions[i];
   const auto op=opcode(x);
   if(x.is(SpvOpDecorate,4))decorations[{x[1],x[2]}]=x[3];
   if(x.is(SpvOpMemberDecorate,5))members[{x[1],x[2],x[3]}]=x[4];
   if(x.is(SpvOpFunction,5)){inside=x[2]==main;if(inside)begin=i;}
   if(!inside&&i>=function)continue;
   if(x.is(SpvOpFunctionEnd,1)){end=i;break;}
   if(x.is(SpvOpLabel,2))block=x[1];
   if(x.is(SpvOpReturn,1)||x.is(SpvOpKill,1)||x.is(SpvOpReturnValue,2))exits.push_back(block);
   if(op==SpvOpStore&&x.length>=3)stores.push_back(i);
   if(op>=SpvOpTypeVoid&&op<=SpvOpTypeFunction)definitions.emplace(x[1],i);
   else if(op==SpvOpConstant||op==SpvOpConstantComposite||op==SpvOpConstantNull||op==SpvOpVariable||op==SpvOpLoad||op==SpvOpAccessChain||
           op==SpvOpInBoundsAccessChain||op==SpvOpExtInst||op==SpvOpPhi||
           (op>=SpvOpVectorExtractDynamic&&op<=SpvOpImageRead)||
           (op>=SpvOpConvertFToU&&op<=SpvOpFwidthCoarse))definitions.emplace(x[2],i);
  }
  if(!begin||!end||exits.empty())throw std::runtime_error("公共着色器控制流不完整");
 }
 const Instruction& def(uint32_t id)const{
  const auto at=definitions.find(id);
  if(at==definitions.end())throw std::runtime_error("未证实的 SPIR-V 值来源");
  return instructions[at->second];
 }
 std::optional<uint32_t> decoration(uint32_t id,unsigned tag)const{
  const auto at=decorations.find({id,tag});
  if(at==decorations.end())return {};
  return at->second;
 }
 uint32_t literal(uint32_t id)const{
  const auto& value=def(id);
  if(!value.is(SpvOpConstant,4)||!def(value[1]).is(SpvOpTypeInt,4)||def(value[1])[2]!=32)
   throw std::runtime_error("公共资源索引不是静态 32 位整数");
  return value[3];
 }
 bool unconditional(size_t index)const{
  for(auto target:exits){
   bool local=false;
   for(auto i=index;i>begin;--i)if(instructions[i].is(SpvOpLabel,2)){local=instructions[i][1]==target;break;}
   if(!local&&!dominates(index,target))return false;
  }
  return true;
 }
 // Follow only value operands. Literals such as lanes, opcodes, and shuffle
 // masks must never be mistaken for result IDs.
 bool reaches(uint32_t value,uint32_t source)const{
  std::set<uint32_t> seen;
  std::vector<uint32_t> pending{value};
  while(!pending.empty()&&seen.size()<4096){
   const auto id=pending.back();pending.pop_back();
   if(id==source)return true;
   if(!seen.insert(id).second||!definitions.count(id))continue;
   const auto& x=def(id);
   const auto op=opcode(x);
   unsigned first=3,last=x.length;
   if(op==SpvOpCompositeExtract||op==SpvOpCopyObject)last=4;
   else if(op==SpvOpVectorShuffle||op==SpvOpCompositeInsert)last=5;
   else if(op==SpvOpExtInst)first=5;
   else if(op!=SpvOpCompositeConstruct&&!(op>=SpvOpConvertFToU&&op<=SpvOpFwidthCoarse))continue;
   for(auto i=first;i<last&&i<x.length;++i)pending.push_back(x[i]);
  }
  return false;
 }
 bool outputs(uint32_t value)const{
  for(auto i:stores){
   const auto& x=instructions[i];
   const auto it=definitions.find(x[1]);
   if(it==definitions.end())continue;
   const auto& ptr=instructions[it->second];
   if(opcode(ptr)==SpvOpVariable&&ptr[3]==SpvStorageClassOutput&&
      decoration(ptr[2],SpvDecorationLocation)&&unconditional(i)&&reaches(x[2],value))return true;
  }
  return false;
 }
 uint32_t descriptor(const vkcap::ResourceSlot& slot,SpvStorageClass storage)const{
  uint32_t result=0;
  for(size_t i=types;i<function;++i){
   const auto& x=instructions[i];
   if(opcode(x)!=SpvOpVariable||x[3]!=unsigned(storage)||
      decoration(x[2],SpvDecorationDescriptorSet)!=slot.set||decoration(x[2],SpvDecorationBinding)!=slot.binding)continue;
   if(result)return 0;
   result=x[2];
  }
  return result;
 }
 // Derive the byte address from the actual SPIR-V member decorations,
 // not the DX register number. Only fixed-index 32-bit scalar loads qualify.
 std::optional<uint32_t> fieldOffset(uint32_t address,uint32_t block)const{
  const auto& chain=def(address);
  if((opcode(chain)!=SpvOpAccessChain&&opcode(chain)!=SpvOpInBoundsAccessChain)||chain[3]!=block)return {};
  const auto& pointer=def(def(block)[1]);
  if(!pointer.is(SpvOpTypePointer,4)||pointer[2]!=SpvStorageClassUniform)return {};
  uint32_t type=pointer[3];
  uint64_t offset=0;
  for(unsigned i=4;i<chain.length;++i){
   const auto part=literal(chain[i]);
   const auto& layout=def(type);
   if(opcode(layout)==SpvOpTypeStruct){
    const auto at=members.find({type,part,SpvDecorationOffset});
    if(at==members.end()||part>=layout.length-2)return {};
    offset+=at->second;type=layout[2+part];
   }else if(layout.is(SpvOpTypeVector,4)){
    if(part>=layout[3]||!def(layout[2]).is(SpvOpTypeFloat,3)||def(layout[2])[2]!=32)return {};
    offset+=4*part;type=layout[2];
   }else if(layout.is(SpvOpTypeArray,4)){
    const auto stride=decoration(type,SpvDecorationArrayStride);
    if(!stride||part>=literal(layout[3]))return {};
    offset+=uint64_t(*stride)*part;type=layout[2];
   }else return {};
   if(offset>UINT32_MAX)return {};
  }
  if(offset%4||!def(type).is(SpvOpTypeFloat,3)||def(type)[2]!=32)return {};
  return uint32_t(offset);
 }
 // Audit only. A declaration alone is insufficient. Require a direct,
 // scalar load from an unambiguous uniform descriptor in this entry point.
 std::optional<vkcap::EvidenceField> loadedFloat(std::string_view name)const{
  std::optional<vkcap::EvidenceField> result;
  for(size_t i=0;i<types;i++){
   const auto& member=instructions[i];
   if(opcode(member)!=SpvOpMemberName||member.name(3)!=name)continue;
   for(size_t j=begin+1;j<end;++j){
    const auto& load=instructions[j];
    if(!load.is(SpvOpLoad,4)||!definitions.count(load[3]))continue;
    const auto& chain=def(load[3]);
    if(!chain.is(SpvOpAccessChain,5)&&!chain.is(SpvOpInBoundsAccessChain,5))continue;
    if(!definitions.count(chain[3]))continue;
    const auto& var=def(chain[3]);
    if(opcode(var)!=SpvOpVariable||var[3]!=SpvStorageClassUniform||
       def(var[1])[3]!=member[1]||literal(chain[4])!=member[2])continue;
    const auto offset=fieldOffset(load[3],chain[3]);
    const auto set=decoration(chain[3],SpvDecorationDescriptorSet),binding=decoration(chain[3],SpvDecorationBinding);
    if(!offset||!set||!binding||*set>=8||*binding>65535)return {};
    const vkcap::ResourceSlot slot{vkcap::ResourceKind::Constant,*set,*binding};
    if(descriptor(slot,SpvStorageClassUniform)!=chain[3]||
       (result&&(!(result->slot==slot)||result->byte!=*offset)))return {};
    result=vkcap::EvidenceField{slot,*offset};
   }
  }
  return result;
 }
 bool namedUniform(uint32_t block,std::string_view suffix,uint32_t offset)const{
  if(!block)return false;
  const auto type=def(def(block)[1])[3];
  for(size_t i=0;i<types;i++){
   const auto& x=instructions[i];
   if(opcode(x)!=SpvOpMemberName||x[1]!=type)continue;
   const auto name=x.name(3);
   if(name.size()<suffix.size()||name.substr(name.size()-suffix.size())!=suffix)continue;
   const auto member=members.find({type,x[2],SpvDecorationOffset});
   if(member!=members.end()&&member->second==offset)return true;
  }
  return false;
 }
 bool maskTransform(const HorizontalMask& mask)const{
  const auto block=descriptor(mask.slot,SpvStorageClassUniform);
  if(!namedUniform(block,"_SmoothMaskTransform",mask.byte))return false;
  unsigned columns=0;
  for(size_t i=begin+1;i<end;++i){
   const auto& x=instructions[i];
   if(!x.is(SpvOpLoad,4)||!definitions.count(x[3]))continue;
   const auto& path=def(x[3]);
   if(!path.is(SpvOpAccessChain,6)||path[3]!=block)continue;
   const auto type=def(def(block)[1])[3],member=literal(path[4]);
   const auto offset=members.find({type,member,SpvDecorationOffset});
   if(offset==members.end()||offset->second!=mask.byte)continue;
   const auto array=def(type)[2+member],column=literal(path[5]);
   if(column<4&&decoration(array,SpvDecorationArrayStride)==16&&
      def(x[1]).is(SpvOpTypeVector,4)&&def(x[1])[3]==4&&def(def(x[1])[2]).is(SpvOpTypeFloat,3)&&
      def(def(x[1])[2])[2]==32)columns|=1u<<column;
  }
  return columns==15;
 }
 // Only for a reviewed VS/PS pair with measured output. The translated PS
 // spills a comparison to a private bool before the conditional 1/0 mask.
 // Keep the stricter, unconditional threshold proof for ordinary mappings.
 bool maskedThreshold(const Field& field)const{
  const auto block=descriptor(field.slot,SpvStorageClassUniform);
  if(field.byte%16!=4||!namedUniform(block,"_SmoothMaskFillParams",field.byte-4))return false;
  for(size_t i=begin+1;i+11<end;++i){
   const auto* x=&instructions[i];
   if(!x[0].is(SpvOpFOrdGreaterThanEqual,5)||!definitions.count(x[0][3]))continue;
   const auto& load=def(x[0][3]);
   if(!load.is(SpvOpLoad,4)||fieldOffset(load[3],block)!=field.byte)continue;
   if(!x[1].is(SpvOpStore,3)||x[1][2]!=x[0][2]||!x[2].is(SpvOpLoad,4)||x[2][3]!=x[1][1]||
      !x[3].is(SpvOpSelectionMerge,3)||!x[4].is(SpvOpBranchConditional,4)||x[4][1]!=x[2][2]||
      !x[5].is(SpvOpLabel,2)||x[5][1]!=x[4][2]||!x[8].is(SpvOpLabel,2)||x[8][1]!=x[4][3]||
      !x[6].is(SpvOpStore,3)||!x[9].is(SpvOpStore,3)||x[6][1]!=x[9][1]||
      !x[7].is(SpvOpBranch,2)||!x[10].is(SpvOpBranch,2)||x[7][1]!=x[3][1]||x[10][1]!=x[3][1]||
      !x[11].is(SpvOpLabel,2)||x[11][1]!=x[3][1])continue;
   const auto& yes=def(x[6][2]);const auto& no=def(x[9][2]);
   if(yes.is(SpvOpConstant,4)&&yes[3]==0x3f800000u&&no.is(SpvOpConstant,4)&&!no[3])return true;
  }
  return false;
 }
 bool threshold(const Field& field)const{
  const auto block=descriptor(field.slot,SpvStorageClassUniform);
  if(!block||field.slot.element)return false;
  std::set<uint32_t> loads,inputs;
  for(size_t i=begin+1;i<end;++i){
   const auto& x=instructions[i];const auto op=opcode(x);
   if(op==SpvOpLoad&&definitions.count(x[3])){
    const auto& ptr=def(x[3]);
    if(fieldOffset(x[3],block)==field.byte){loads.insert(x[2]);continue;}
    const auto origin=opcode(ptr)==SpvOpAccessChain||opcode(ptr)==SpvOpInBoundsAccessChain?ptr[3]:x[3];
    if(definitions.count(origin)&&opcode(def(origin))==SpvOpVariable&&def(origin)[3]==SpvStorageClassInput)inputs.insert(x[2]);
   }
   if(op!=SpvOpFOrdLessThan&&op!=SpvOpFOrdLessThanEqual&&op!=SpvOpFOrdGreaterThan&&op!=SpvOpFOrdGreaterThanEqual)continue;
   if(!unconditional(i)||!outputs(x[2]))continue;
   for(unsigned operand:{3u,4u}){
    if(!loads.count(x[operand]))continue;
    for(auto source:inputs)if(reaches(x[7-operand],source))return true;
   }
  }
  return false;
 }
 // Unity's translated shaders spill both whole vectors and individual lanes
 // to Private temporaries. Follow the sampled lanes to the final color, not
 // to the first store (which may be overwritten). At a join keep only lanes
 // carrying this sample on every incoming path. Discarded paths emit no color.
 bool sampleColor(uint32_t value)const{
  using Lanes=std::map<uint32_t,unsigned>;
  Lanes values,memory;
  std::map<uint32_t,Lanes> incoming;
  std::set<uint32_t> visited;
  uint32_t glsl=0;
  for(size_t i=0;i<types;i++){
   const auto& x=instructions[i];
   if(opcode(x)==SpvOpExtInstImport&&x.name(2)=="GLSL.std.450")glsl=x[1];
  }
  const auto bits=[](const Lanes& table,uint32_t id){
   const auto at=table.find(id);
   return at==table.end()?0u:at->second;
  };
  const auto lanes=[&](uint32_t id)->unsigned{
   if(!definitions.count(id))return 0;
   const auto& t=def(id);
   if(opcode(t)==SpvOpTypeVector)return t[3]<=4?t[3]:0;
   return opcode(t)==SpvOpTypeFloat||opcode(t)==SpvOpTypeInt||opcode(t)==SpvOpTypeBool;
  };
  const auto forward=[&](uint32_t label){
   if(visited.count(label)||incoming.size()>256)return false;
   auto [it,added]=incoming.try_emplace(label,memory);
   if(!added)for(auto& [var,mask]:it->second)mask&=bits(memory,var);
   return true;
  };
  bool started=false,returned=false;
  for(size_t i=begin+1;i<end;i++){
   const auto& x=instructions[i];
   const auto op=opcode(x);
   if(op==SpvOpLabel){
    if(started){
     const auto in=incoming.find(x[1]);
     if(in==incoming.end())return false;
     memory=std::move(in->second);incoming.erase(in);
    }
    started=true;
    visited.insert(x[1]);continue;
   }
   if(op==SpvOpBranch){if(!forward(x[1]))return false;continue;}
   if(op==SpvOpBranchConditional){if(!forward(x[2])||!forward(x[3]))return false;continue;}
   if(op==SpvOpSwitch||op==SpvOpLoopMerge||op==SpvOpFunctionCall||
      op==SpvOpCopyMemory||op==SpvOpCopyMemorySized)return false;
   if(op==SpvOpReturn){
    bool color=false;
    for(const auto& [var,mask]:memory){
     if(mask&&def(var)[3]==SpvStorageClassOutput&&decoration(var,SpvDecorationLocation))color=true;
    }
    if(!color)return false;
    returned=true;continue;
   }
   if(op==SpvOpLoad||op==SpvOpStore){
    const bool store=op==SpvOpStore;
    auto var=x[store?1:3];
    if(!definitions.count(var)){if(store)return false;continue;}
    const auto& ptr=def(var);
    unsigned component=4;
    if(opcode(ptr)==SpvOpAccessChain||opcode(ptr)==SpvOpInBoundsAccessChain){
     var=ptr[3];
     if(!definitions.count(var)||opcode(def(var))!=SpvOpVariable){if(store)return false;continue;}
     const auto storage=def(var)[3];
     if(storage!=SpvStorageClassPrivate&&storage!=SpvStorageClassFunction&&storage!=SpvStorageClassOutput)continue;
     if(ptr.length!=5||!definitions.count(ptr[4])||opcode(def(ptr[4]))!=SpvOpConstant||
        (component=literal(ptr[4]))>=4||lanes(def(def(var)[1])[3])<=component)return false;
    }else if(opcode(ptr)!=SpvOpVariable){if(store)return false;continue;}
    if(store){
     const auto src=bits(values,x[2]);
     auto& dest=memory[var];
     if(component==4)dest=src;
     else dest=(dest&~(1u<<component))|((src&1u)<<component);
    }else{
     const auto src=bits(memory,var);
     values[x[2]]=component==4?src:(src>>component)&1u;
    }
    continue;
   }
   if(x.length<3||!definitions.count(x[2])||definitions.at(x[2])!=i)continue;
   const unsigned width=lanes(x[1]);
   if(!width)continue;
   const unsigned all=(1u<<width)-1;
   auto read=[&](unsigned n){return bits(values,x[n]);};
   unsigned result=0;
   if(x[2]==value)result=all;
   else if(op==SpvOpVectorShuffle){
    const auto count=lanes(def(x[3])[1]);
    if(!count)continue;
    for(unsigned j=0;j<width;j++){
     const unsigned lane=x[5+j];
     if(lane<count)result|=((read(3)>>lane)&1)<<j;
     else if(lane<count+4)result|=((read(4)>>(lane-count))&1)<<j;
    }
   }else if(op==SpvOpCompositeExtract&&x.length==5&&x[4]<4)result=read(3)>>x[4];
   else if(op==SpvOpCompositeInsert&&x.length==6&&x[5]<4)
    result=(read(4)&~(1u<<x[5]))|((read(3)&1)<<x[5]);
   else if(op==SpvOpCompositeConstruct){
    unsigned n=0;
    for(unsigned j=3;j<x.length&&n<width;j++){
     const auto count=definitions.count(x[j])?lanes(def(x[j])[1]):0u;
     if(!count){result=0;break;}
     result|=read(j)<<n;n+=count;
    }
   }else if(op==SpvOpSelect)result=read(4)&read(5);
   else if(op==SpvOpDot)result=(read(3)|read(4))?1:0;
   else if(op==SpvOpVectorTimesScalar)result=read(3)|(read(4)?all:0);
   else if(op==SpvOpCopyObject||op==SpvOpFNegate||(op>=SpvOpConvertFToU&&op<=SpvOpBitcast))result=read(3);
   else if(op>=SpvOpIAdd&&op<=SpvOpFMod)result=read(3)|read(4);
   // GLSL.std.450 InverseSqrt, FMin/FMax and FClamp are component-wise.
   else if(op==SpvOpExtInst&&glsl&&x[3]==glsl&&(x[4]==32||x[4]==37||x[4]==40||x[4]==43)){
    for(unsigned j=5;j<x.length;j++)result|=read(j);
   }
   if(result)values[x[2]]=result&all;
  }
  return returned&&incoming.empty();
 }
 bool sampled(const vkcap::ResourceSlot& slot)const{
  const auto variable=descriptor(slot,SpvStorageClassUniformConstant);
  if(!variable)return false;
  const auto& ptr=def(def(variable)[1]);
  if(!ptr.is(SpvOpTypePointer,4))return false;
  const auto& type=def(ptr[3]);
  const bool array=type.is(SpvOpTypeArray,4);
  if(array?slot.element>=literal(type[3]):slot.element!=0)return false;
  const auto& object=array?def(type[2]):type;
  const auto& image=object.is(SpvOpTypeSampledImage,3)?def(object[2]):object;
  // No implicit atlas, 2D array, multisampled, or depth comparisons.
  if(opcode(image)!=SpvOpTypeImage||image[3]!=SpvDim2D||image[4]||image[5]||image[6]||image[7]!=1)return false;
  for(size_t i=begin+1;i<end;++i){
   const auto& x=instructions[i];
   if(opcode(x)!=SpvOpImageSampleImplicitLod&&opcode(x)!=SpvOpImageSampleExplicitLod)continue;
   const auto& sampled=def(x[3]);
   const auto& load=sampled.is(SpvOpSampledImage,5)?def(sampled[3]):sampled;
   if(opcode(load)!=SpvOpLoad)continue;
   if(!array){if(load[3]==variable&&sampleColor(x[2]))return true;continue;}
   const auto& path=def(load[3]);
   if((path.is(SpvOpAccessChain,5)||path.is(SpvOpInBoundsAccessChain,5))&&
      path[3]==variable&&literal(path[4])==slot.element&&sampleColor(x[2]))return true;
  }
  return false;
 }
};
inline bool verified(const Fragment& mapping,const std::vector<uint32_t>& code,std::string_view entry,uint32_t hash){
 if(!mapping.module.matches(code,entry,hash))return false;
 try{
  Flow flow(code,entry,SpvExecutionModelFragment);
  if(mapping.mask)return mapping.fields.size()==1&&mapping.textures.empty()&&flow.maskedThreshold(mapping.fields.front());
  for(const auto& sample:mapping.textures)if(!flow.sampled(sample.slot))return false;
  for(const auto& field:mapping.fields)if(!flow.threshold(field))return false;
  return !mapping.textures.empty()||!mapping.fields.empty();
 }catch(const std::exception&){return false;}
}
}
