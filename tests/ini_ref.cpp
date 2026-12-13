// SPDX-License-Identifier: GPL-3.0-only
// Linux adapter for the pinned XXMI parser. The extracted code lives only in build/host.
#include "json.hpp"
#include <codecvt>
#include <cwchar>
#include <iostream>
#include <locale>
#include <sstream>
#include <unordered_map>
#include <unordered_set>
using namespace std;
#define ARRAYSIZE(x) (sizeof(x)/sizeof((x)[0]))
#define _wcsicmp wcscasecmp
#define _wcsnicmp wcsncasecmp
#define IniWarningW(...) ((void)0)
#define LogInfo(...) ((void)0)
static bool check_include_condition(wstring*,const wstring*) { return true; }
struct IniLine {
    wstring key,val,raw,ns;
    IniLine(const wstring& k,const wstring& v,const wstring& r,const wstring& n):key(k),val(v),raw(r),ns(n) {}
};
using IniSectionVector=vector<IniLine>;
#include "xxmi_parser.inc"

int main() {
    wstring_convert<codecvt_utf8<wchar_t>> utf;
    auto q=[&](const wstring& text){return ms::quote(utf.to_bytes(text));};
    string row;
    while (getline(cin,row)) {
        ini_sections.clear();
        auto request=ms::JsonParser(row).parse();
        for (auto& f:request.array) {
            auto path=utf.from_bytes(f.array.at(0).string);
            auto text=utf.from_bytes(f.array.at(1).string);
            // Supply decoded text, like a Windows text stream, not a test of file encodings.
            if (!text.empty() && text.front()==0xfeff) text.erase(0,1);
            wstring decoded;
            for (size_t i=0;i<text.size();i++) {
                if (text[i]=='\r' && i+1<text.size() && text[i+1]=='\n') continue;
                decoded+=text[i];
            }
            wistringstream stream(decoded);
            ParseIniStream(&stream,&path);
        }
        cout<<'{';
        const char* sep="";
        for (auto& item:ini_sections) {
            auto& s=item.second;
            cout<<sep<<q(item.first)<<":["<<q(s.ini_namespace)<<','<<q(s.ini_path.empty()?s.ini_namespace:s.ini_path)<<",[";
            sep=",";
            const char* comma="";
            for (auto& l:s.kv_vec) {
                cout<<comma<<'['<<q(l.ns)<<','<<q(l.raw)<<','<<q(l.key)<<','<<q(l.val)<<']';
                comma=",";
            }
            cout<<"]]";
        }
        cout<<"}\n";
    }
}
