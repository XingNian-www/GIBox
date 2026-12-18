// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/** Worker-thread state for the in-game panel. No dependency on Compose or Android UI. */
final class GameMenuSession {
    static final long RIGHT_MS=500;
    static String touchButton(long duration,boolean left,boolean right){
        if(right && duration>=RIGHT_MS)return "right";
        return left?"left":null;
    }
    static final int WIDTH=2560, HEIGHT=1440;
    final File dir;
    final boolean guide;
    final Map<String,Object> resources;
    final Map<String,Object> request = Json.of("width",WIDTH,"height",HEIGHT,"forceActive",true);
    final KeyBinds.KeySet keys;
    final Variants variants;
    private final List<String> namespaces=new ArrayList<>();
    private KeyBinds.KeySet menuKeys;
    final Map<String,Integer> choices = new LinkedHashMap<>();
    Map<String,Object> previous;
    private File morphInput;
    private long crc;
    private final Set<String> controls=new LinkedHashSet<>();
    private final Map<String,Object> snapshot=new LinkedHashMap<>();
    // After one successful request with the INI files, the native worker keeps the engine under
    // keyboardSession; later preview calls can omit the multi-megabyte files field.
    private boolean sessionLoaded, omitFiles=true;
    private List<Object> filesField=Collections.emptyList();

    GameMenuSession(File model,KeyBinds.KeySet keys,Variants variants,Map<String,Integer> values) throws Exception {
        this.keys=keys; this.variants=variants; choices.putAll(values);
        dir=new File(model,"menu2d").getCanonicalFile();
        Json.check(dir.getParentFile().equals(model.getCanonicalFile()),"菜单路径无效");
        Map<String,Object> doc=Json.obj(Json.read(file("menu2d/menu.json"),4<<20),"menu");
        guide=Boolean.TRUE.equals(doc.get("staticGuide"));
        resources=guide?Collections.emptyMap():Json.obj(doc.get("resources"),"resources");
        if(guide)return;
        List<String> texts=new ArrayList<>();
        List<Object> files=new ArrayList<>(); long total=0;
        for(Object item:Json.arr(doc.get("files"),"files",1,64)){
            Map<String,Object> f=Json.obj(item,"ini");File path=file(Json.str(f.get("file"),"file",512));
            total+=path.length();Json.check(total<=8L<<20,"菜单脚本过大");
            String body=new String(Files.readAllBytes(path.toPath()),StandardCharsets.UTF_8);
            texts.add(body);namespaces.add((String)f.get("namespace"));
            files.add(Json.of("namespace",f.get("namespace"),"text",body));
        }
        menuKeys=KeyBinds.extractFromTexts(texts,null,null);
        filesField=files;
        request.put("files",files);request.put("main",doc.get("main"));
        File spec=new File(model,"morph.json");
        if(spec.isFile())try{
            Map<String,Object> morph=Json.obj(Json.read(spec,256<<10),"morph");
            crc=Json.integer(morph.get("crc32"),"crc32",0,0xffffffffL);
            controls.addAll(Json.obj(morph.get("defaults"),"defaults").keySet());
            Json.check(controls.size()<=256,"形变参数过多");
            morphInput=new File(model,"morph-input.json");
            if(morphInput.isFile()){
                Map<String,Object> old=Json.obj(Json.read(morphInput,32768),"input");
                if(crc==Json.integer(old.get("crc32"),"crc32",0,0xffffffffL))snapshot.putAll(filtered(Json.obj(old.get("values"),"values")));
            }
        }catch(Exception ignored){/* Optional data must not prevent using the original menu. */}
    }
    private Map<String,Object> filtered(Map<String,Object> values){
        Map<String,Object> out=new LinkedHashMap<>();
        for(String key:controls){
            Object v=values.get(key);
            if(v instanceof Number && Math.abs(((Number)v).doubleValue())<=1e6)out.put(key,v);
        }
        return out;
    }
    // These values are not integer model variants. Keep them out of control.json and
    // publish all changes in one rename so the renderer never sees a partial drag.
    void publish(Map<String,Object> result) throws Exception {
        if(morphInput==null)return;
        Map<String,Object> next=filtered(Json.obj(result.get("vars"),"vars"));
        if(next.isEmpty()||next.equals(snapshot))return;
        byte[] data=Json.write(Json.of("crc32",crc,"values",next)).getBytes(StandardCharsets.UTF_8);
        Json.check(data.length<=32768,"形变参数过大");
        File tmp=File.createTempFile(".morph-",".tmp",morphInput.getParentFile());
        try{
            Files.write(tmp.toPath(),data);
            Files.move(tmp.toPath(),morphInput.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            snapshot.clear();snapshot.putAll(next);
        }finally{Files.deleteIfExists(tmp.toPath());}
    }
    File file(String relative) throws Exception {
        File f=new File(dir.getParentFile(),relative).getCanonicalFile();
        Json.check(f.getPath().startsWith(dir.getPath()+File.separator)&&f.isFile(),"菜单缺少文件："+relative);
        return f;
    }
    File texture(String key) throws Exception {
        if(guide)return file("menu2d/guide.dds");
        String low=key.toLowerCase(Locale.ROOT);Object path=resources.get(low);
        if(path==null && low.contains("\\"))path=resources.get("resource"+low.substring(low.lastIndexOf('\\')+1));
        if(path==null)return null; // Optional artwork can be absent from the source archive.
        return file(Json.str(path,key,512));
    }
    interface Engine { String run(String input) throws Exception; }
    Map<String,Object> frame(Map<String,Object> action,Map<String,Integer> external,Engine engine) throws Exception {
        return execute(action==null?Collections.emptyList():Collections.singletonList(action),external,engine);
    }
    Map<String,Object> press(String code,int mods,Engine engine) throws Exception {
        // Use the menu package's file order, not the separate model/logic table's indices.
        List<Object> actions=new ArrayList<>();
        for(KeyBinds.Match m:menuKeys.match(code,mods)){
            KeyBinds.Entry entry=m.entry;
            String ns=namespaces.get(entry.file);
            String section=entry.section;
            if(ns!=null&&!ns.isEmpty())section="Key\\"+ns+"\\"+section.substring(3);
            String kind=m.back?"back":"hold".equals(entry.type)?"hold_switch":"press";
            actions.add(Json.of("type","key","section",section,"kind",kind));
        }
        return execute(actions,null,engine);
    }
    private Map<String,Object> execute(List<Object> actions,Map<String,Integer> external,Engine engine) throws Exception {
        boolean first=previous==null;
        if(first)request.put("keyboardSession",UUID.randomUUID().toString());
        if(external!=null)choices.putAll(external);
        Map<String,Object> seed=new LinkedHashMap<>();
        if(first)seed.putAll(snapshot);
        if(first||external!=null){
            Map<String,Integer> raw=KeyBinds.buildRawState(keys,choices,null);
            for(String name:choices.keySet()){
                KeyBinds.Bundle b=keys.bundles.get(name);
                if(b==null)seed.put(name,choices.get(name));
                else for(String k:b.members)if(raw.containsKey(k))seed.put(k,raw.get(k));
            }
        }
        request.put("vars",seed);request.put("autoOpen",first && actions.isEmpty() && openFromPanel);
        request.put("actions",actions);
        request.put("settle",morphInput!=null && !actions.isEmpty() &&
            Arrays.asList("click","release").contains(Json.obj(actions.get(0),"action").get("type")));
        if(!actions.isEmpty()){
            Map<String,Object> action=Json.obj(actions.get(0),"action");
            if(action.containsKey("x"))request.put("cursor",Json.of("x",action.get("x"),"y",action.get("y")));
        }
        boolean includeFiles=!sessionLoaded||!omitFiles;
        if(includeFiles)request.put("files",filesField);
        else request.remove("files");
        String input=Json.write(request);
        Map<String,Object> result=Json.obj(Json.parse(engine.run(input)),"menu");
        boolean sentFiles=includeFiles;
        if(!includeFiles){
            boolean sessionMissing=Boolean.TRUE.equals(result.get("sessionMissing"));
            String reason=String.valueOf(result.get("reason"));
            boolean retry=sessionMissing||(!Boolean.TRUE.equals(result.get("ok"))&&reason.toLowerCase(Locale.ROOT).contains("files"));
            if(retry){
                // A stateless/old native worker rejected the omission: send files again once.
                if(!sessionMissing)omitFiles=false;
                request.put("files",filesField);
                sentFiles=true;
                result=Json.obj(Json.parse(engine.run(Json.write(request))),"menu");
            }
        }
        boolean ok=Boolean.TRUE.equals(result.get("ok"));
        if(ok){
            sessionLoaded=true;
            if(omitFiles)request.remove("files");
        }
        else if(sentFiles)sessionLoaded=false;
        Json.check(ok,String.valueOf(result.get("reason")));
        return result;
    }
    boolean openFromPanel;
    // Never apply unrelated changes caused by an automatic Present or by opening a guide.
    Map<String,Integer> accept(Map<String,Object> result,boolean click){
        Map<String,Object> raw=Json.obj(result.get("vars"),"vars");
        Map<String,Integer> changes=new LinkedHashMap<>();
        if(click && previous!=null && variants!=null)for(Map.Entry<String,List<Integer>> entry:variants.values.entrySet()){
            String name=entry.getKey();KeyBinds.Bundle b=keys.bundles.get(name);
            Integer value=null;
            if(b==null){
                if(!Objects.equals(previous.get(name),raw.get(name)))value=integer(raw.get(name));
            }else{
                boolean changed=false;
                for(String k:b.members)if(!Objects.equals(previous.get(k),raw.get(k)))changed=true;
                if(changed)for(int i=0;i<b.presets.size();i++){
                    List<Integer> row=b.presets.get(i);boolean match=row.size()==b.members.size();
                    for(int j=0;match&&j<row.size();j++)match=row.get(j).equals(integer(raw.get(b.members.get(j))));
                    if(match){value=i;break;}
                }
            }
            if(value!=null && entry.getValue().contains(value) && !value.equals(choices.get(name)))changes.put(name,value);
        }
        if(click && previous!=null && (variants==null || variants.values.isEmpty())){
            Collection<String> candidates=raw.keySet();
            if(result.get("persistVars") instanceof List){
                List<String> persist=new ArrayList<>();
                for(Object item:(List<?>)result.get("persistVars"))if(item instanceof String)persist.add((String)item);
                if(!persist.isEmpty())candidates=persist;
            }
            for(String name:candidates){
                if(!name.startsWith("$") || name.length()<=1)continue;
                Integer next=integer(raw.get(name));
                if(next==null || Math.abs(next)>1000000)continue;
                Integer prev=integer(previous.get(name));
                if(!next.equals(prev))changes.put(name,next);
            }
        }
        previous=raw;request.put("allVars",result.get("allVars"));choices.putAll(changes);return changes;
    }
    private static Integer integer(Object x){
        if(!(x instanceof Number))return null;
        double d=((Number)x).doubleValue();int n=(int)Math.round(d);return Math.abs(d-n)<0.0001?n:null;
    }
    // Bounds in virtual pixels. Drawing and hit testing share this transform.
    static final class Bounds {
        float left=Float.POSITIVE_INFINITY,top=Float.POSITIVE_INFINITY,right=Float.NEGATIVE_INFINITY,bottom=Float.NEGATIVE_INFINITY;
        void include(float x,float y,float w,float h){
            left=Math.min(left,x);top=Math.min(top,y);right=Math.max(right,x+w);bottom=Math.max(bottom,y+h);
        }
        float width(){return right-left;}
        float height(){return bottom-top;}
        Map<String,Object> click(float u,float v,boolean rightButton){
            return Json.of("type","click","button",rightButton?"right":"left","x",(left+u*width())/WIDTH,"y",(top+v*height())/HEIGHT);
        }
    }
}
