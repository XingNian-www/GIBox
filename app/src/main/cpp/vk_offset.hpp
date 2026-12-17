#pragma once
#include "vk_public_shader.hpp"
#include <algorithm>
#include <array>
#include <initializer_list>
#include <map>
#include <optional>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

// The DX patterns operate at a translation, before camera/view projection.
// This pass never edits gl_Position, bone data or a shared game uniform.
namespace ms::vkshader::offset {
inline constexpr uint32_t binding=122;
inline constexpr std::array<std::string_view,14> rules{
 "Mesh","MeshNatlanFace","Weapon","Outline","OutlineNatlan","OutlineWeapon","AA","AAnew","AASkirk",
 "AASecondPass","AASecondPassnew","Reflections","ShadowLOD","ShadowBangs"
};
inline unsigned centerSlot(std::string_view pc){
 if(pc=="MeshNatlanFace"||pc=="Weapon"||pc=="AA"||pc=="AAnew")return 12;
 if(pc=="Outline"||pc=="OutlineNatlan"||pc=="OutlineWeapon"||pc=="AASecondPassnew")return 13;
 return 0;
}
struct Matrix {
 uint32_t set=0,binding=0,member=0;
 bool operator==(const Matrix& b)const{return set==b.set&&binding==b.binding&&member==b.member;}
};
struct Transform {
 Matrix model,view;
 uint32_t input=0;
 std::optional<uint32_t> historyOutput{};
};
struct Spec {
 evidence::Identity module;
 std::string pc;
 std::vector<Transform> transforms;
};
struct Family {std::string name;std::vector<Spec> passes;};

struct Patch : evidence::Flow {
 using Inst=regex::Instruction;
 struct Site {size_t index;uint32_t center;bool matrix;};
 std::map<uint32_t,uint32_t> source;
 static bool chain(const Inst& x){return opcode(x)==SpvOpAccessChain||opcode(x)==SpvOpInBoundsAccessChain;}
 explicit Patch(const std::vector<uint32_t>& code,std::string_view entry):Flow(code,entry,SpvExecutionModelVertex){
  // Resolve only single-block temporary variables, invalidating on component writes.
  std::map<uint32_t,uint32_t> local;
  for(size_t i=begin;i<end;i++){
   const auto& x=instructions[i];
   if(opcode(x)==SpvOpLabel||opcode(x)==SpvOpFunctionCall||opcode(x)==SpvOpCopyMemory){local.clear();continue;}
   if(opcode(x)==SpvOpStore&&definitions.count(x[1])){
    const auto& p=def(x[1]);
    if(opcode(p)==SpvOpVariable&&(p[3]==SpvStorageClassFunction||p[3]==SpvStorageClassPrivate))local[x[1]]=x[2];
    else if(chain(p))local.erase(p[3]);
   }
   if(opcode(x)==SpvOpLoad&&local.count(x[3]))source[x[2]]=local.at(x[3]);
   if(opcode(x)==SpvOpCopyObject)source[x[2]]=x[3];
  }
 }
 uint32_t root(uint32_t id)const{
  for(unsigned i=0;i<64&&source.count(id);i++)id=source.at(id);
  return id;
 }
 bool lanes(uint32_t type,unsigned n)const{
  const auto& t=def(type);
  return t.is(SpvOpTypeVector,4)&&t[3]==n&&def(t[2]).is(SpvOpTypeFloat,3)&&def(t[2])[2]==32;
 }
 bool uniform(uint32_t pointer,const Matrix& field,int column=-1)const{
  const auto& a=def(pointer);
  if(!chain(a)||a.length!=(column<0?5u:6u))return false;
  const auto& base=def(a[3]);
  if(opcode(base)!=SpvOpVariable||base[3]!=SpvStorageClassUniform||
     decoration(a[3],SpvDecorationDescriptorSet)!=field.set||decoration(a[3],SpvDecorationBinding)!=field.binding||
     !definitions.count(a[4])||opcode(def(a[4]))!=SpvOpConstant||literal(a[4])!=field.member)return false;
  const auto& block=def(def(base[1])[3]);
  if(opcode(block)!=SpvOpTypeStruct||field.member+2>=block.length)return false;
  const auto& type=def(block[field.member+2]);
  if(!(type.is(SpvOpTypeMatrix,4)&&type[3]==4)&&
     !(type.is(SpvOpTypeArray,4)&&literal(type[3])==4&&column>=0))return false;
  if(!lanes(type[2],4))return false;
  return column<0||(definitions.count(a[5])&&opcode(def(a[5]))==SpvOpConstant&&literal(a[5])==unsigned(column));
 }
 bool input(uint32_t id,uint32_t location)const{
  const auto& x=def(root(id));
  if(opcode(x)!=SpvOpLoad||!definitions.count(x[3]))return false;
  const auto& var=def(x[3]);
  return opcode(var)==SpvOpVariable&&var[3]==SpvStorageClassInput&&
         decoration(x[3],SpvDecorationLocation)==location&&(lanes(x[1],3)||lanes(x[1],4));
 }
 bool component(uint32_t id,uint32_t location,unsigned index)const{
  const auto& x=def(root(id));
  if(x.is(SpvOpCompositeExtract,5))return x[4]==index&&input(x[3],location);
  if(opcode(x)==SpvOpLoad){
   const auto& a=def(x[3]);
   if(!chain(a)||a.length!=5||!definitions.count(a[4])||opcode(def(a[4]))!=SpvOpConstant||literal(a[4])!=index)return false;
   const auto& var=def(a[3]);
   return opcode(var)==SpvOpVariable&&var[3]==SpvStorageClassInput&&decoration(a[3],SpvDecorationLocation)==location;
  }
  return (x.is(SpvOpVectorShuffle,8)||(x.is(SpvOpVectorShuffle,9)&&x[8]==index))&&x[5]==index&&x[6]==index&&x[7]==index&&input(x[3],location);
 }
 bool homogeneous(uint32_t id,uint32_t location)const{
  const auto& x=def(root(id));
  if(!x.is(SpvOpCompositeConstruct,7)||!lanes(x[1],4))return false;
  const auto& w=def(root(x[6]));
  return w.is(SpvOpConstant,4)&&w[3]==0x3f800000&&component(x[3],location,0)&&component(x[4],location,1)&&component(x[5],location,2);
 }
 uint32_t column(uint32_t id,const Matrix& m,int index)const{
  const auto& x=def(root(id));
  if(opcode(x)==SpvOpLoad&&uniform(x[3],m,index))return x[2];
  if(!x.is(SpvOpVectorShuffle,8)||x[5]||x[6]!=1||x[7]!=2)return 0;
  const auto& v=def(root(x[3]));
  return opcode(v)==SpvOpLoad&&uniform(v[3],m,index)?v[2]:0;
 }
 // Accept sum(column[i].xyz * POSITION[i]) in any associative order, once per axis.
 unsigned basis(uint32_t id,const Transform& tr,unsigned depth=0)const{
  if(depth>3)return 0;
  const auto& x=def(root(id));
  if(x.is(SpvOpFAdd,5)){
   auto a=basis(x[3],tr,depth+1),b=basis(x[4],tr,depth+1);
   return a&&b&&!(a&b)?a|b:0;
  }
  if(!x.is(SpvOpFMul,5)&&!x.is(SpvOpVectorTimesScalar,5))return 0;
  for(int i=0;i<3;i++)for(int side=0;side<2;side++){
   if(column(x[3+side],tr.model,i)&&component(x[4-side],tr.input,i))return 1u<<i;
  }
  return 0;
 }
 // A view constant used as a colour, bias or condition is not a projection.
 // Require a matrix product of the relocated position, or all three matching
 // column/component products in the expanded HLSLcc form.
 bool coordinate(uint32_t id,uint32_t position,unsigned axis)const{
  const auto& x=def(root(id));
  if(x.is(SpvOpCompositeExtract,5))return root(x[3])==position&&x[4]==axis;
  return (x.is(SpvOpVectorShuffle,8)||(x.is(SpvOpVectorShuffle,9)&&x[8]==axis))&&
         root(x[3])==position&&x[5]==axis&&x[6]==axis&&x[7]==axis;
 }
 bool point(uint32_t id,uint32_t position)const{
  if(root(id)==position)return true;
  const auto& x=def(root(id));
  if(!x.is(SpvOpCompositeConstruct,7)||!lanes(x[1],4))return false;
  const auto& w=def(root(x[6]));
  return w.is(SpvOpConstant,4)&&w[3]==0x3f800000&&coordinate(x[3],position,0)&&
         coordinate(x[4],position,1)&&coordinate(x[5],position,2);
 }
 bool projected(uint32_t id,uint32_t position,const Matrix& view)const{
  std::vector<uint32_t> stack{id};
  std::set<uint32_t> visited;
  unsigned columns=0;
  while(!stack.empty()&&visited.size()<4096){
   auto value=root(stack.back());stack.pop_back();
   if(value==position||!visited.insert(value).second||!definitions.count(value))continue;
   const auto& x=def(value);const auto op=opcode(x);
   if(x.is(SpvOpMatrixTimesVector,5)){
    const auto& matrix=def(root(x[3]));
    if(opcode(matrix)==SpvOpLoad&&uniform(matrix[3],view)&&point(x[4],position))return true;
   }
   if(x.is(SpvOpFMul,5)||x.is(SpvOpVectorTimesScalar,5)){
    for(unsigned side=0;side<2;side++)for(unsigned j=0;j<3;j++)
     if(column(x[3+side],view,j)&&coordinate(x[4-side],position,j))columns|=1u<<j;
   }
   unsigned first=3,last=x.length;
   if(op==SpvOpCompositeExtract||op==SpvOpCopyObject)last=4;
   else if(op==SpvOpVectorShuffle||op==SpvOpCompositeInsert)last=5;
   else if(op==SpvOpExtInst)first=5;
   else if(op!=SpvOpCompositeConstruct&&!(op>=SpvOpConvertFToU&&op<=SpvOpFwidthCoarse))continue;
   for(auto j=first;j<last;j++)stack.push_back(x[j]);
  }
  return columns==7;
 }
 Site find(const Transform& tr)const{
  if(tr.model==tr.view)throw std::runtime_error("Offset 模型和投影矩阵重合");
  std::vector<Site> found;
  auto outputs=builtinStores(SpvBuiltInPosition);
  if(tr.historyOutput){
   outputs.clear();
   for(auto i:stores){
    const auto& dst=def(instructions[i][1]);
    if(opcode(dst)==SpvOpVariable&&dst[3]==SpvStorageClassOutput&&
       decoration(dst[2],SpvDecorationLocation)==*tr.historyOutput)outputs.push_back(i);
   }
  }
  if(outputs.size()!=1||!unconditional(outputs.front()))throw std::runtime_error("Offset 无法确认唯一的位置输出");
  for(size_t i=begin;i<outputs.front();i++){
   const auto& x=instructions[i];
   uint32_t center=0;
   const bool matrix=x.is(SpvOpMatrixTimesVector,5);
   if(matrix&&lanes(x[1],4)){
    const auto& m=def(root(x[3]));
    if(opcode(m)==SpvOpLoad&&uniform(m[3],tr.model)&&homogeneous(x[4],tr.input))center=m[2];
   }else if(x.is(SpvOpFAdd,5)&&(lanes(x[1],3)||lanes(x[1],4))){
    for(unsigned side=0;side<2;side++){
     auto c=column(x[3+side],tr.model,3);
     if(c&&basis(x[4-side],tr)==7)center=c;
    }
   }
   if(center&&unconditional(i)&&projected(instructions[outputs.front()][2],x[2],tr.view))
    found.push_back({i,center,matrix});
  }
  if(found.size()!=1)throw std::runtime_error("Offset 缺少唯一可验证的世界坐标变换");
  return found[0];
 }
 std::vector<uint32_t> build(const Spec& recipe,unsigned set){
  if(recipe.transforms.empty()||recipe.transforms.size()>2||recipe.transforms[0].historyOutput||
     (recipe.transforms.size()==2&&!recipe.transforms[1].historyOutput)||
     std::find(rules.begin(),rules.end(),recipe.pc)==rules.end())throw std::runtime_error("Offset 通道声明不完整");
  std::vector<Site> sites;
  for(const auto& transform:recipe.transforms)sites.push_back(find(transform));
  if(sites.size()==2&&sites[0].index==sites[1].index)throw std::runtime_error("Offset 当前和历史位置重叠");
  for(const auto& [key,value]:decorations)if(key.second==SpvDecorationDescriptorSet&&value==set)
   throw std::runtime_error("Offset 需要独立描述符集合");
  return inject(sites,set,centerSlot(recipe.pc));
 }
 std::vector<uint32_t> inject(const std::vector<Site>& sites,uint32_t set,unsigned face){
  std::vector<uint32_t> annotations,declarations;
  Insertions after;Replacements edits;
  const auto word=[](std::vector<uint32_t>& out,SpvOp op,std::initializer_list<uint32_t> args){
   out.push_back((uint32_t(1+args.size())<<16)|uint32_t(op));out.insert(out.end(),args);
  };
  uint32_t f=def(instructions[sites[0].index][1])[2],v4=0,u=0,b=0;
  for(size_t i=types;i<function;i++){
   const auto& t=instructions[i];
   if(t.is(SpvOpTypeBool,2))b=t[1];
   if(t.is(SpvOpTypeInt,4)&&t[2]==32&&!t[3])u=t[1];
   if(t.is(SpvOpTypeVector,4)&&t[2]==f&&t[3]==4)v4=t[1];
  }
  if(!v4)throw std::runtime_error("Offset 缺少 FP32 变换");
  if(!u){u=bounds++;word(declarations,SpvOpTypeInt,{u,32,0});}
  if(!b){b=bounds++;word(declarations,SpvOpTypeBool,{b});}
  const uint32_t row0=bounds++,row1=bounds++,row2=bounds++,zero=bounds++,block=bounds++,base=bounds++,ptr=bounds++,param=bounds++;
  word(declarations,SpvOpConstant,{u,row0,0});word(declarations,SpvOpConstant,{u,row1,1});
  word(declarations,SpvOpConstant,{u,row2,2});word(declarations,SpvOpConstant,{f,zero,0});
  word(annotations,SpvOpDecorate,{block,SpvDecorationBlock});
  word(annotations,SpvOpMemberDecorate,{block,0,SpvDecorationOffset,0});
  word(annotations,SpvOpMemberDecorate,{block,1,SpvDecorationOffset,16});
  word(annotations,SpvOpMemberDecorate,{block,2,SpvDecorationOffset,32});
  word(annotations,SpvOpDecorate,{param,SpvDecorationDescriptorSet,set});
  word(annotations,SpvOpDecorate,{param,SpvDecorationBinding,binding});
  word(declarations,SpvOpTypeStruct,{block,v4,v4,v4});
  word(declarations,SpvOpTypePointer,{base,SpvStorageClassUniform,block});
  word(declarations,SpvOpTypePointer,{ptr,SpvStorageClassUniform,v4});
  word(declarations,SpvOpVariable,{base,param,SpvStorageClassUniform});
  for(const auto& site:sites){
   const auto& old=instructions[site.index];
   auto& out=after[site.index];
   const uint32_t saved=bounds++;
   edits[{site.index,2}]=saved;
   const auto scalar=[&](uint32_t vector,uint32_t channel){
    uint32_t id=bounds++;word(out,SpvOpCompositeExtract,{f,id,vector,channel});return id;
   };
   const auto load=[&](uint32_t member){
    uint32_t address=bounds++,id=bounds++;
    word(out,SpvOpAccessChain,{ptr,address,param,member});word(out,SpvOpLoad,{v4,id,address});return id;
   };
   const auto gains=load(row0),vertical=scalar(gains,0);
   std::array<uint32_t,3> xyz{scalar(saved,0),scalar(saved,1),scalar(saved,2)};
   if(face){
    auto center=site.center;
    if(site.matrix){center=bounds++;word(out,SpvOpCompositeExtract,{v4,center,site.center,3});}
    const auto linked=load(face==13?row2:row1),factor=scalar(gains,1),height=scalar(linked,1);
    const uint32_t valid=bounds++;
    word(out,SpvOpFOrdNotEqual,{b,valid,height,zero});
    // At the world-space site the original translation is already present.
    // O - camera - (linked - O) * y169 is thus a delta, also for AA's second pass.
    for(uint32_t k=0;k<3;k++){
     const auto origin=scalar(center,k),other=scalar(linked,k);
     const uint32_t delta=bounds++,distance=bounds++,moved=bounds++,selected=bounds++;
     word(out,SpvOpFSub,{f,delta,other,origin});
     word(out,SpvOpFMul,{f,distance,delta,factor});
     word(out,SpvOpFSub,{f,moved,xyz[k],distance});
     word(out,SpvOpSelect,{f,selected,valid,moved,xyz[k]});xyz[k]=selected;
    }
   }
   auto y=bounds++;word(out,SpvOpFAdd,{f,y,xyz[1],vertical});
   if(lanes(old[1],4)){auto w=scalar(saved,3);word(out,SpvOpCompositeConstruct,{old[1],old[2],xyz[0],y,xyz[2],w});}
   else word(out,SpvOpCompositeConstruct,{old[1],old[2],xyz[0],y,xyz[2]});
  }
  return rewrite(annotations,declarations,{},after,edits);
 }
};
} // namespace ms::vkshader::offset
