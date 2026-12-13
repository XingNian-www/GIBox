// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.util.*;

/** Structural counterpart of migoto/ini.hpp (XXMI a7847eae). Like IniSet.add without
 * an evaluator this accepts preamble conditions; execution belongs to the engine. */
final class MigotoIni {
    private static final String[] COMMAND = {"TextureOverride","CommandList","ShaderOverride","CustomShader",
        "ShaderRegex","BuiltInCommandList","BuiltInCustomShader"};
    private static final String[] REGULAR = {"Pool","Resource","Key","Include","Preset"};
    private static final List<String> GLOBAL_COMMAND = Arrays.asList("constants","present","clearrendertargetview",
        "cleardepthstencilview","clearunorderedaccessviewuint","clearunorderedaccessviewfloat");
    private static final List<String> GLOBAL = Arrays.asList("hunting","logging","system","input","device",
        "rendering","loader","profile","stereo","convergencemap");

    static String lower(String s) {
        StringBuilder b = null;
        for (int i=0;i<s.length();i++) {
            char c=s.charAt(i);
            if (c>='A' && c<='Z') {
                if (b==null) b=new StringBuilder(s);
                b.setCharAt(i,(char)(c+32));
            }
        }
        return b==null?s:b.toString();
    }
    private static String prefix(String low,String[] names) {
        for (String name:names) if (low.startsWith(name.toLowerCase(Locale.ROOT))) return name;
        return null;
    }
    private static String trim(String s,String ws) {
        int a=0,b=s.length();
        while (a<b && ws.indexOf(s.charAt(a))>=0) a++;
        while (b>a && ws.indexOf(s.charAt(b-1))>=0) b--;
        return s.substring(a,b);
    }
    static final class Line {
        final String raw,key,val,ns,file;
        final int number;
        final boolean hasEquals;
        Line(String raw,String ns,String file,int number) {
            this.raw=raw; this.ns=ns; this.file=file; this.number=number;
            int eq=raw.indexOf('='); hasEquals=eq>=0;
            // At column zero XXMI searches backwards from npos, yielding the whole line.
            key=eq==0?raw:hasEquals?trim(raw.substring(0,eq)," \t"):"";
            val=hasEquals?trim(raw.substring(eq+1)," \t"):"";
        }
    }
    static final class Section {
        final String local,name,ns,path;
        final List<Line> lines=new ArrayList<>();
        Section(String local,String name,String ns,String path) {
            this.local=local; this.name=name; this.ns=ns; this.path=path;
        }
        boolean isKey() {
            return lower(local).startsWith("key") && local.length()>3 && local.length()<=256
                && local.indexOf('\\')<0 && local.indexOf('[')<0 && local.indexOf(']')<0;
        }
    }
    final Map<String,Section> sections=new LinkedHashMap<>();
    final Set<List<String>> warnings=new LinkedHashSet<>();
    final Set<String> ignored=new LinkedHashSet<>(), merged=new LinkedHashSet<>();
    // Conversion-only extension for legacy conditional filenames. Never enabled for strict parsing.
    private boolean legacyResources;
    boolean usedLegacyResources;
    static MigotoIni forConversion(String text) {
        MigotoIni ini=new MigotoIni(false);
        ini.legacyResources=true;
        ini.add("mod.ini",text);
        return ini;
    }
    private final boolean diagnostics;
    MigotoIni(boolean diagnostics) { this.diagnostics=diagnostics; }
    private void warn(String path,String message) { if (diagnostics) warnings.add(Arrays.asList(path,message)); }
    static MigotoIni mod(String text) {
        MigotoIni ini=new MigotoIni(false);
        ini.add("mod.ini",text);
        return ini;
    }
    // Keep original file indices for controls, even when two files share a namespace.
    static List<Section> fileKeys(String text,int index,Set<String> seen) {
        MigotoIni ini=new MigotoIni(false);
        ini.add("Mods\\"+index+".ini",text);
        List<Section> result=new ArrayList<>();
        for (Section s:ini.sections.values()) {
            if (lower(s.local).equals("constants") || (s.isKey() && seen.add(lower(s.name)))) result.add(s);
        }
        return result;
    }
    String add(String path,String text) {
        String ns=path;
        boolean preamble=true,noEquals=false,unknown=false;
        Section current=null;
        int number=0;
        for (int start=text.startsWith("\uFEFF")?1:0;start<text.length();) {
            int end=text.indexOf('\n',start);
            if (end<0) end=text.length();
            int stop=end<text.length() && end>start && text.charAt(end-1)=='\r'?end-1:end;
            String raw=trim(text.substring(start,stop)," \t");
            start=end+1; number++;
            if (raw.isEmpty() || raw.startsWith(";")) continue;
            if (raw.startsWith("[")) {
                preamble=false;
                int close=raw.indexOf(']');
                if(close<0)warn(path+":"+number,"段头缺少 ]，按原文读到行末，请核对命令归属："+raw);
                String local=trim(raw.substring(1,close<0?raw.length():close)," \t");
                String low=lower(local), p=prefix(low,COMMAND);
                boolean command=p!=null || GLOBAL_COMMAND.contains(low);
                if (p==null) p=prefix(low,REGULAR);
                boolean scoped=!ns.isEmpty() && p!=null;
                String full=scoped?p+"\\"+ns+"\\"+local.substring(p.length()):local;
                String id=lower(full);
                current=sections.get(id);
                if (current==null) {
                    current=new Section(local,full,scoped?ns:"",path);
                    sections.put(id,current);
                } else if (ns.isEmpty() || scoped) {
                    ignored.add(local); warn(path+":"+number,"重复段，仅使用首次定义：["+full+"]"); current=null; continue;
                } else merged.add(low);
                unknown=!command && p==null && !GLOBAL.contains(low);
                if (unknown) warn(path+":"+number,"未知的段类型，请检查段名：["+local+"]");
                noEquals=command || low.startsWith("shaderregex") || low.equals("profile");
                continue;
            }
            if (!preamble && (current==null || current.name.isEmpty())) continue;
            Line line=new Line(raw,ns,path,number);
            if (!preamble && unknown) {
                if (!line.hasEquals && raw.endsWith("]")) warn(path+":"+number,"疑似缺少 [ 的段头："+raw);
                else if (current.lines.isEmpty()) warn(path+":"+number,"此行归入未知段 ["+current.name+"]："+raw);
                if (!line.hasEquals) continue;
            }
            if (preamble) {
                String key=lower(line.key);
                if (key.equals("namespace")) ns=line.val;
                else if (!key.equals("condition")) warn(path,"条目不在任何段内："+raw);
            } else if (line.hasEquals && line.val.isEmpty()) {
                warn(path,"条目没有值：\""+raw+"\"（["+current.name+"]）");
            } else if (!line.hasEquals && !noEquals) {
                if (legacyResources && lower(current.local).startsWith("resource") &&
                        lower(raw).matches("(?:if|elif|else|endif)(?:[ \\t].*)?")) {
                    usedLegacyResources=true;
                    current.lines.add(line);
                } else warn(path,"格式错误的行：\""+raw+"\"（["+current.name+"]）");
            }
            else current.lines.add(line);
        }
        return ns;
    }
}
