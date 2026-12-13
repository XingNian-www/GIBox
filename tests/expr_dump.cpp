// SPDX-License-Identifier: GPL-3.0-only
#include "migoto/engine.hpp"
#include <iostream>

// Exercise the actual INI loader, expression parser, Present, run, conditional and pre/post dispatch.
int main(){
    for(std::string expr;std::getline(std::cin,expr);){
        std::string ini="[Constants]\nglobal $a = 3\nglobal $v = 0\nglobal $pre = 0\nglobal $post = 0\n"
            "[Present]\n$v = "+expr+"\nrun = CommandListProbe\n[CommandListProbe]\nif $v\n"
            "$pre = 11\npost $post = 12\nelse\n$pre = 21\npost $post = 22\nendif\n"
            "[TextureOverrideProbe]\nhash = 12345678\ndrawindexed = 3, 0, $v\n";
        migoto::Engine e;
        e.load({{"",ini}});e.start();e.frame(0);
        for(const auto& d:e.diag.list)if(d.level!=migoto::Diagnostic::Notice){
            std::cerr<<expr<<": "<<d.message<<'\n';return 1;
        }
        float value=e.globals.at("$v").value;
        std::cout<<migoto::bitsOf(value)<<' '<<e.globals.at("$pre").value<<' '<<e.globals.at("$post").value;
        if(std::isfinite(value) && value>=-2147483648.0f && value<2147483648.0f){
            migoto::DrawInfo info;info.bindings={{"ib",migoto::Ref::game(0x12345678)}};info.checks={"ib"};
            auto r=e.draw(info);
            if(r.draws.size()!=1 || r.draws[0].args.size()!=3)return 2;
            float arg=r.draws[0].args[2];
            if(arg!=std::trunc(arg))return 3;
            std::cout<<' '<<int32_t(arg);
        }
        std::cout<<'\n';
    }
}
