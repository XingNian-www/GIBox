package com.gibox.tool;

import java.io.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import static com.gibox.tool.ModelConverter.*;

/** Optional menu sidecar. Never change upstream geometry selection or enumerate menu combinations. */
final class MenuPackage {
    private static String lower(String s){return s.toLowerCase(Locale.ROOT);}
    private static byte[] text(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static void write(File dir,String name,byte[] bytes)throws IOException{Files.write(new File(dir,name).toPath(),bytes);}
    private static void check(boolean ok,String msg)throws IOException{if(!ok)throw new IOException(msg);}
    static Map<String,TreeSet<Integer>> controls(Ini ini){
        Map<String,Section> sections=ini.sections;
        Map<String,Integer> vars=ini.vars;
        Map<String,TreeSet<Integer>> choices=new LinkedHashMap<>();
        for(String key:vars.keySet())choices.put(key,new TreeSet<>(ini.choices.get(key)));
        // Mouse-driven menus often write variables in CommandLists, not in Key
        // presets. A bare `if $v` alone provides no second value to enumerate.
        Set<Section> handlers=new LinkedHashSet<>();
        Deque<Section> queue=new ArrayDeque<>();
        for(Section s:sections.values())if(lower(s.name).startsWith("key")){handlers.add(s);queue.add(s);}
        while(!queue.isEmpty())for(String line:queue.removeFirst().lines){
            String[] a=kv(line);if(a==null||!a[0].equals("run"))continue;
            String name=lower(a[1]);Section target=sections.get(name);
            if(name.startsWith("commandlist")&&target!=null&&handlers.add(target))queue.add(target);
        }
        for(Section s:handlers){
            for(int i=0;i<s.lines.size();i++){
                String[] a=kv(s.lines.get(i));if(a==null||!vars.containsKey(a[0]))continue;
                String v=a[0],rhs=lower(a[1]).replaceAll("\\s+","");
                if(rhs.equals("1-"+v)||rhs.equals("!"+v)){
                    if(vars.get(v)==0||vars.get(v)==1)choices.get(v).addAll(Arrays.asList(0,1));
                }else if(rhs.equals(v+"+1")&&i+3<s.lines.size()){
                    String test=lower(s.lines.get(i+1)).replaceAll("\\s+","");
                    String reset=lower(s.lines.get(i+2)).replaceAll("\\s+","");
                    String prefix="if"+v+">";
                    if(!test.startsWith(prefix)||!reset.equals(v+"=0")||!lower(s.lines.get(i+3)).equals("endif"))continue;
                    String limit=test.substring(prefix.length());if(!limit.matches("[0-9]{1,2}"))continue;
                    int max=Integer.parseInt(limit);if(max<=63)for(int j=0;j<=max;j++)choices.get(v).add(j);
                }
            }
        }
        Set<String> written=new HashSet<>();
        for(Section section:handlers)for(String line:section.lines){
            String[] pair=kv(line);
            if(pair!=null)written.add(pair[0]);
        }
        written.retainAll(conditionVars(ini));
        choices.keySet().retainAll(written);
        return choices;
    }
    @SuppressWarnings("unchecked")
    static void attach(Ini ini,File src,File tmp,Map<String,Object> manifest,boolean live,StringBuilder log){
        if(!packageMenu2d(ini,src,tmp,log)||!live||manifest.containsKey("variants"))return;
        if(new File(tmp,"menu2d/guide.dds").exists())return;
        try{
            Map<String,Object> logic=(Map<String,Object>)manifest.get("logic");
            if(logic==null||!Boolean.TRUE.equals(logic.get("static")))return;
            List<Map<String,Object>> rows=(List<Map<String,Object>>)logic.get("variants");
            if(rows==null||rows.size()!=1)return;
            List<Object> vars=new ArrayList<>();Map<String,Object> defaults=new LinkedHashMap<>();
            for(Map.Entry<String,TreeSet<Integer>> entry:controls(ini).entrySet()){
                String name=entry.getKey();TreeSet<Integer> options=entry.getValue();
                if(name.length()>64||options.size()<2||options.size()>64||options.first() < -1000000||options.last()>1000000)continue;
                vars.add(Json.of("name",name,"values",new ArrayList<>(options)));
                defaults.put(name,ini.vars.get(name));
                if(vars.size()==16)break;
            }
            if(vars.isEmpty())return;
            rows.get(0).put("assignment",defaults);
            logic.remove("static");
            manifest.put("variants",Json.of("vars",vars,"default",defaults));
        }catch(RuntimeException e){log.append("菜单变量解析跳过：").append(e.getMessage()).append('\n');}
    }
    /** Detect and package 2D menus ([CustomShader*] drawing screen quads with x87/y87/z87/w87 + ps-t100/ps-t127)
     *  into menu2d/ inside the converted model directory, so the Android UI can render and interact with them. */
    private static boolean hasMenu2dShader(String text){
        for(MigotoIni.Section block:MigotoIni.mod(text).sections.values()){
            boolean custom=lower(block.local).startsWith("customshader");
            for(MigotoIni.Line line:block.lines){
                String key=lower(line.key);
                if(custom&&key.equals("draw")&&line.val.replace(" ","").startsWith("4,"))return true;
                if(key.matches("[xyzw](?:87|88)"))return true;
            }
        }
        return false;
    }
    private static boolean isMenuImageExt(String name){
        String l=lower(name);
        return l.endsWith(".dds")||l.endsWith(".png")||l.endsWith(".jpg")||l.endsWith(".jpeg")||l.endsWith(".webp")||l.endsWith(".bmp");
    }
    static boolean packageMenu2d(Ini ini,File src,File outDir,StringBuilder log){
        try{
            List<File> allInis=ModConfig.allInis(src);
            List<File> menuInis=new ArrayList<>();
            boolean found=false;
            Set<File> seenCanon=new LinkedHashSet<>();
            // Include main INI first, then any sibling/companion INIs (such as RenderImage.ini).
            File mainCanon=ini.file.getCanonicalFile();
            List<File> ordered=new ArrayList<>();
            ordered.add(ini.file);
            for(File f:allInis)if(!f.getCanonicalFile().equals(mainCanon))ordered.add(f);
            for(File f:ordered){
                File c=f.getCanonicalFile();if(!seenCanon.add(c))continue;
                String body=ModConfig.source(f);
                boolean isMenu=hasMenu2dShader(body);
                if(isMenu)found=true;
                // Include main INI plus any menu INI (and non-geometry helper INIs) so cross-INI variables & keys work.
                if(c.equals(mainCanon)||isMenu||!ModConfig.geometry(f))menuInis.add(f);
            }
            // A disabled RenderImage helper is not executable. Package only the standalone guide image.
            if(!found){
                File guide=inside(src,"menu.dds");
                if(!guide.isFile()||guide.length()<128||guide.length()>64L*1024*1024)return false;
                File dir=new File(outDir,"menu2d");check(dir.mkdirs(),"无法创建菜单预览目录");
                Files.copy(guide.toPath(),new File(dir,"guide.dds").toPath());
                write(dir,"menu.json",text(Json.write(Json.of("format","gibox-menu2d","version",1,"staticGuide",true))));
                log.append("2D 菜单：仅预览 menu.dds，未启用禁用的菜单脚本\n");
                return true;
            }
            if(menuInis.isEmpty()||menuInis.size()>64)return false;
            File menuDir=new File(outDir,"menu2d"),iniDir=new File(menuDir,"ini"),assetDir=new File(menuDir,"assets");
            check(iniDir.mkdirs()&&assetDir.mkdirs(),"无法创建 menu2d 目录");
            List<Object> fileEntries=new ArrayList<>();
            Map<String,Object> resMap=new LinkedHashMap<>();
            Map<File,String> copiedAssets=new LinkedHashMap<>();
            String mainNs="";long totalIni=0,totalAssets=0;
            Map<String,File> candidates=new LinkedHashMap<>();
            Set<String> priority=new HashSet<>();
            for(int idx=0;idx<menuInis.size();idx++){
                File f=menuInis.get(idx);String body=ModConfig.source(f);
                totalIni+=body.length();if(totalIni>8L*1024*1024)break;
                String ns=logicNamespace(src,placed(ini,src,f),body);
                if(f.getCanonicalFile().equals(mainCanon))mainNs=ns;
                String relIni="menu2d/ini/"+idx+".ini";
                write(iniDir,idx+".ini",text(body));
                fileEntries.add(Json.of("namespace",ns,"file",relIni));
                // Scan [Resource*] sections for image assets inside src.
                File baseDir=f.getParentFile();
                for(MigotoIni.Section block:MigotoIni.mod(body).sections.values()){
                    String curSec=block.local;
                    for(MigotoIni.Line line:block.lines){
                        String slot=lower(line.key);
                        if(slot.matches("(?:pre |post )?ps-t(?:100|101|126|127)")){
                            String ref=lower(line.val).replaceFirst("^ref +","");
                            if(ref.startsWith("resource"))priority.add(ref);
                        }
                    }
                    if(!lower(curSec).startsWith("resource"))continue;
                    String filename=null;
                    for(MigotoIni.Line line:block.lines)if(lower(line.key).equals("filename")){filename=line.val;break;}
                    if(filename==null)continue;
                    if(!isMenuImageExt(filename))continue;
                    File asset;
                    try{asset=inside(baseDir,filename);}catch(Exception ex){try{asset=inside(src,filename);}catch(Exception ex2){continue;}}
                    if(!asset.isFile())continue;
                    String suffix=lower(curSec.substring(8));
                    String fullKey=ns.isEmpty()?("resource"+suffix):("resource\\"+lower(ns)+"\\"+suffix);
                    candidates.putIfAbsent(fullKey,asset.getCanonicalFile());
                }
            }
            // Large character textures must not exhaust the budget before a later menu INI.
            for(int pass=0;pass<2;pass++)for(Map.Entry<String,File> item:candidates.entrySet()){
                String key=item.getKey();int slash=key.lastIndexOf('\\');
                String shortKey=slash<0?key:"resource"+key.substring(slash+1);
                boolean first=priority.contains(key)||priority.contains(shortKey);
                if(first!=(pass==0))continue;
                File assetCanon=item.getValue();String relAsset=copiedAssets.get(assetCanon);
                if(relAsset==null){
                    long len=assetCanon.length();if(totalAssets+len>64L*1024*1024)continue;
                    String name=assetCanon.getName();String ext=lower(name.substring(name.lastIndexOf('.')));
                    relAsset="menu2d/assets/"+copiedAssets.size()+ext;
                    Files.copy(assetCanon.toPath(),new File(outDir,relAsset).toPath(),StandardCopyOption.REPLACE_EXISTING);
                    copiedAssets.put(assetCanon,relAsset);totalAssets+=len;
                }
                resMap.put(key,relAsset);resMap.putIfAbsent(shortKey,relAsset);
            }
            if(fileEntries.isEmpty()||resMap.isEmpty()){remove(menuDir);return false;}
            Map<String,Object> doc=Json.of("format","gibox-menu2d","version",1,"main",mainNs,"files",fileEntries,"resources",resMap);
            // Menu2DScreen expands collapsed KeyBundles (manifest variable -> raw INI members) from menu.json.
            Map<String,Object> bundles=menuBundles(outDir);
            if(bundles!=null)doc.put("bundles",bundles);
            write(menuDir,"menu.json",text(Json.write(doc)));
            log.append("2D 菜单：已打包 ").append(fileEntries.size()).append(" 个 INI、").append(copiedAssets.size()).append(" 张菜单贴图（可在详情页打开交互式 2D 菜单）\n");
            return true;
        }catch(Exception ex){
            log.append("2D 菜单打包跳过：").append(ex.getMessage()).append('\n');
            try{remove(new File(outDir,"menu2d"));}catch(Exception ignored){}
            return false;
        }
    }
    /** The "bundles" object read by Menu2DScreen.kt: {name: {members: [...], presets: [[...]]}}, the same shape as
     *  KeyBinds.writeJson. Empty (and omitted) when the package has no KeyBundles. */
    private static Map<String,Object> menuBundles(File outDir){
        Map<String,KeyBinds.Bundle> bundles=null;
        try{
            File keys=new File(outDir,KeyBinds.FILE);
            if(keys.isFile())bundles=KeyBinds.readJson(keys).bundles;
        }catch(Exception ignored){}
        if(bundles==null||bundles.isEmpty())return null;
        Map<String,Object> out=new LinkedHashMap<>();
        for(KeyBinds.Bundle bundle:bundles.values()){
            List<Object> presets=new ArrayList<>(bundle.presets.size());
            for(List<Integer> row:bundle.presets)presets.add(new ArrayList<Object>(row));
            out.put(bundle.name,Json.of("members",new ArrayList<Object>(bundle.members),"presets",presets));
        }
        return out;
    }
}
