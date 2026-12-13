// SPDX-License-Identifier: GPL-3.0-only
// Pure operator/branch adapter for the pinned CommandList.cpp, not its tokenizer or D3D runtime.
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <iostream>
#include <map>
#include <memory>
#include <sstream>
#include <vector>
using namespace std;
using Fn=float(*)(float,float);
static map<string,Fn> ops;
static int popcount(uint32_t n){return __builtin_popcount(n);}
// Expose each original DEFINE_OPERATOR expression as a standalone function. Prefix unary signs.
#define DEFINE_OPERATOR(name,pattern,fn) static const auto name=ops.emplace( \
    string(#name).find("unary_")==0 ? string("u")+pattern : string(pattern), \
    +[](float lhs,float rhs)->float {return (fn);})
#define COMMAND_LIST_LOG(...) ((void)0)
struct CommandListState {bool post=false;int extra_indent=0;};
struct Expression {float v; float evaluate(CommandListState*)const{return v;}};
struct VariableFlags {enum {PERSIST=1};};
struct Variable {float fval=0;int flags=0;};
struct Config {bool user_config_dirty=false;} config;
static Config* G=&config;
struct VariableAssignment {Variable* var;Expression expression;void run(CommandListState*);};
using Commands=shared_ptr<VariableAssignment>;
static void _RunCommandList(VariableAssignment* a,CommandListState* state,bool){a->run(state);}
struct IfCommand {
    Expression expression;
    Commands true_commands_pre,true_commands_post,false_commands_pre,false_commands_post;
    bool has_nested_else_if=false;
    void run(CommandListState*);
};
using INT=int32_t;
struct DrawCommand { Expression args[5]; void eval_args(int,INT[5],CommandListState*); };
#include "xxmi_expr.inc"

// The test generator supplies postfix order independently of the GIBox parser.
static float calculate(const string& input){
    istringstream in(input);vector<float> stack;
    auto pop=[&](){if(stack.empty())throw runtime_error(input);float v=stack.back();stack.pop_back();return v;};
    for(string t;in>>t;){
        if(t=="$a"){stack.push_back(3);continue;}
        if(!ops.count(t)){size_t n;float v=stof(t,&n);if(n!=t.size())throw runtime_error(t);stack.push_back(v);continue;}
        float rhs=pop(),lhs=0;
        if(t!="~" && ispunct(t.front()))lhs=pop();
        stack.push_back(ops.at(t)(lhs,rhs));
    }
    if(stack.size()!=1)throw runtime_error(input);
    return pop();
}
static uint32_t bits(float v){uint32_t n;memcpy(&n,&v,4);return n;}
int main(){
    for(string row;getline(cin,row);){
        float value=calculate(row);
        Variable pre,post;
        auto assign=[](Variable& out,float f){return make_shared<VariableAssignment>(VariableAssignment{&out,{f}});};
        IfCommand branch{{value},assign(pre,11),assign(post,12),assign(pre,21),assign(post,22)};
        CommandListState state;
        branch.run(&state);state.post=true;branch.run(&state);
        cout<<bits(value)<<' '<<pre.fval<<' '<<post.fval;
        if(isfinite(value) && value>=-2147483648.0f && value<2147483648.0f){
            DrawCommand draw{};draw.args[0].v=value;INT args[5];draw.eval_args(1,args,&state);
            cout<<' '<<args[0];
        }
        cout<<'\n';
    }
}
