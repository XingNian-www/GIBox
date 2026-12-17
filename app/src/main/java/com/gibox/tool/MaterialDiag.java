package com.gibox.tool;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

final class MaterialDiag {
    static final class Part {
        final String id, label;
        Part(String id, String label) { this.id=id; this.label=label; }
    }
    static final class State {
        final List<Part> parts;
        final String report, status;
        final boolean pending;
        State(List<Part> parts,String report,String status) {
            this(parts,report,status,false);
        }
        State(List<Part> parts,String report,String status,boolean pending) {
            this.parts=parts; this.report=report; this.status=status; this.pending=pending;
        }
    }
    private static final String[] MODES={"正常绘制","原版法线","原版光照","原版法线和光照","隐藏分段","原版颜色","三张原版贴图"};
    static State read(String pkg) { return read(Control.shared(pkg),System.currentTimeMillis()); }
    static State read(File dir,long now) {
        try {
            Map<String,Object> data=Json.obj(Json.read(new File(dir,"material-status.json"),1<<20),"材质诊断");
            long at=Json.integer(data.get("at"),"时间",1,Long.MAX_VALUE);
            if (at>now+1000 || now-at>6000) return new State(Collections.emptyList(),"","采样已过期，请回到游戏刷新");
            int mode=(int)Json.integer(data.get("mode"),"模式",0,MODES.length-1);
            long count=Json.integer(data.get("applied"),"应用次数",0,Long.MAX_VALUE);
            long matched=Json.integer(data.get("matched"),"目标命中",0,Long.MAX_VALUE);
            long until=Json.integer(data.get("until"),"请求时间",0,Long.MAX_VALUE);
            File request=new File(dir,"material-request.json");
            if(request.isFile()) {
                Map<String,Object> req=Json.obj(Json.read(request,2048),"材质请求");
                long expected=Json.integer(req.get("until"),"请求时间",0,Long.MAX_VALUE);
                if(expected>now && expected!=until)
                    return new State(Collections.emptyList(),"","等待游戏接收请求",true);
            }
            List<Part> list=new ArrayList<>();
            StringBuilder rows=new StringBuilder();
            String target="";
            for(Object item:Json.arr(data.get("parts"),"分段",0,256)) {
                Map<String,Object> row=Json.obj(item,"部件");
                String id=Json.str(row.get("id"),"标识",128);
                String mod=Json.str(row.get("mod"),"模组",1024);
                long profile=Json.integer(row.get("profile"),"编号",0,Integer.MAX_VALUE);
                long slot=Json.integer(row.get("slot"),"槽位",0,Integer.MAX_VALUE);
                String pass=String.valueOf(row.get("pass"));
                String label=(pass.isEmpty()?"分段":pass)+" · "+profile+"/"+slot+" · "+mod;
                list.add(new Part(id,label));
                boolean selected=id.equals(data.get("target"));
                if(selected)target=label;
                rows.append(selected?"▶ ":"  ").append(label).append('\n');
            }
            if(mode!=0 && until<=now)return new State(list,"","对照已过期，请刷新");
            String status=list.isEmpty()?"暂无部件，请显示角色后刷新":MODES[mode];
            if(mode!=0)status+=matched==0?" · 等待目标绘制":count==0?" · 命中 "+matched+" 次，尚未应用":
                " · 命中 "+matched+" 次 · 已应用 "+count+" 次";
            StringBuilder detail=new StringBuilder();
            if(mode!=0 && mode!=4 && data.containsKey("channels")) {
                String[] names={"颜色","光照","法线"};
                List<Object> channels=Json.arr(data.get("channels"),"通道",3,3);
                for(int i=0;i<3;i++) {
                    List<Object> c=Json.arr(channels.get(i),"通道",3,3);
                    long plans=Json.integer(c.get(0),"计划",0,Long.MAX_VALUE), restored=Json.integer(c.get(1),"回退",0,Long.MAX_VALUE);
                    long slots=Json.integer(c.get(2),"槽位",0,0xffffffffL);
                    detail.append(names[i]).append(" · 原图回退 ").append(restored).append(" / ").append(plans);
                    if(plans==0)detail.append("（无可对照计划）");
                    else for(int b=0;b<32;b++)if((slots&(1L<<b))!=0)detail.append(" B").append(b);
                    detail.append('\n');
                }
                detail.append("含间接绘制计划 ").append(Json.integer(data.get("indirect"),"间接",0,Long.MAX_VALUE))
                    .append(" · 按计划计数，沿用 MOD 顶点和 UV\n");
            }
            return new State(list,"GIBox · 材质诊断\n"+status+"\n"+(target.isEmpty()?"":"目标 · "+target+"\n")+detail+
                "近期分段（编号/槽位）\n"+rows,status,mode!=0&&count==0);
        } catch(Exception e) { return new State(Collections.emptyList(),"","暂无采样，请重启游戏后刷新"); }
    }
    static void apply(String pkg,String id,int mode) throws Exception {
        if(!Control.supported(pkg))throw new IllegalArgumentException("客户端无效");
        write(Control.shared(pkg),id,mode);
    }
    static void write(File dir,String id,int mode) throws Exception {
        if(mode<0||mode>=MODES.length||mode!=0&&!id.matches("[0-9]+-[0-9]+-[0-9]+-[0-9]+"))throw new IllegalArgumentException("请重新选择部件");
        Path tmp=Files.createTempFile(dir.toPath(),".material-",".tmp");
        try {
            Files.write(tmp,Json.write(Json.of("mode",mode,"id",id,"until",System.currentTimeMillis()+60000L)).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp,new File(dir,"material-request.json").toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }
}
