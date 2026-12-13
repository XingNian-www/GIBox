// SPDX-License-Identifier: GPL-3.0-only
#include "migoto/ini.hpp"
#include "json.hpp"
#include <iostream>

// Test-only JSONL interface matching IniDump.java. No Windows or game dependencies.
int main() {
    using ms::quote;
    using std::cout;
    std::string row;
    while (std::getline(std::cin,row)) {
        auto request=ms::JsonParser(row).parse();
        migoto::Diagnostics diag;
        migoto::IniSet ini;
        ini.diag=&diag;
        for (const auto& f:request.array) ini.add({f.array.at(0).string,f.array.at(1).string});
        cout<<"{\"sections\":[";
        const char* sep="";
        for (const auto& id:ini.order) {
            const auto& s=ini.sections.at(id);
            cout<<sep<<"{\"name\":"<<quote(s.name)<<",\"ns\":"<<quote(s.ns)<<",\"path\":"<<quote(s.path)<<",\"lines\":[";
            sep=",";
            const char* comma="";
            for (const auto& l:s.lines) {
                cout<<comma<<'['<<l.number<<','<<quote(l.file)<<','<<quote(l.ns)<<','<<quote(l.raw)<<','
                    <<(l.hasEquals?"true":"false")<<','<<quote(l.key)<<','<<quote(l.val)<<']';
                comma=",";
            }
            cout<<"]}";
        }
        cout<<"],\"warnings\":[";
        sep="";
        for (const auto& d:diag.list) {
            cout<<sep<<'['<<quote(d.where)<<','<<quote(d.message)<<']';
            sep=",";
        }
        cout<<"]}\n";
    }
}
