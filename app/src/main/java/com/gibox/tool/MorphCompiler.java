// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import com.gibox.tool.ModelConverter.*;

/** A recognizer, not an HLSL interpreter. Only the two complete additive kernels below
 * are translated. Never run code from the MOD or change its source or static geometry. */
final class MorphCompiler {
    private static final int MAX_BYTES=64<<20, MAX_TARGETS=16;
    private static final Pattern VAR=Pattern.compile("\\$[a-z_][a-z0-9_]*");
    private static final Pattern ADVANCE=Pattern.compile("(\\$\\w+)\\s*\\+\\s*(\\$\\w+)\\s*\\*\\s*(\\$\\w+)");
    private static void require(boolean value,String why){if(!value)throw new IllegalArgumentException(why);}
    private static String lower(String s){return s.trim().toLowerCase(Locale.ROOT);}
    private static String and(String a,String b){return a.equals("1")?b:b.equals("1")?a:"("+a+") && ("+b+")";}
    private static String negate(String a){return "!("+a+")";}

    /** Parse a closed grammar including declarations, slots, all ten output components,
     * and the exact expression on every write. Identifiers and file names are not fixed. */
    static final class Kernel {
        private static final Pattern TOKEN=Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]*|[0-9]+(?:\\.[0-9]+)?|\\+=|\\S");
        private final List<String> tokens=new ArrayList<>();
        private int at;
        final String base,target,out,param;
        final float frequency;
        private String next(){require(at<tokens.size(),"HLSL 提前结束");return tokens.get(at++);}
        private String id(){String name=next();require(name.matches("[a-zA-Z_]\\w*"),"HLSL 标识符");return name;}
        private void eat(String... seq){for(String expected:seq)require(next().equals(expected),"HLSL 公式不匹配：需要 "+expected);}
        private String slot(String prefix){eat(":","register","(");String s=next();require(s.matches(prefix+"[0-9]{1,3}"),"HLSL 寄存器");eat(")",";");return "cs-"+s;}
        Kernel(String source){
            require(source.length()<=32768,"HLSL 大小超限");
            // Strip comments without joining tokens. No includes, further macros or extra statements.
            String clean=source.replace("\ufeff","").replaceAll("(?s)/\\*.*?\\*/|//[^\\r\\n]*"," ");
            require(clean.matches("(?s).*#\\s*define[ \\t]+\\w+[ \\t]+\\w+[ \\t]*\\[[ \\t]*[0-9]+[ \\t]*\\][ \\t]*\\.[xyzw][ \\t]*[\\r\\n].*"),"HLSL 参数宏");
            Matcher m=TOKEN.matcher(clean);while(m.find()){require(tokens.size()<512,"HLSL 指令过多");tokens.add(m.group());}
            eat("struct");String type=id();eat("{","float3");String p=id();eat(";","float3");String n=id();eat(";","float4");String t=id();eat(";","}",";");
            eat("RWStructuredBuffer","<",type,">");String output=id();out=slot("u");
            eat("StructuredBuffer","<",type,">");String input=id();base=slot("t");
            eat("StructuredBuffer","<",type,">");String shape=id();target=slot("t");
            require(!base.equals(target)&&!base.equals("cs-t120")&&!target.equals("cs-t120"),"HLSL 资源槽重叠");
            eat("Texture1D","<","float4",">");String params=id();eat(":","register","(","t120",")",";","#","define");
            String key=id();eat(params,"[");String index=next();eat("]",".");String axis=next();
            require(index.matches("[0-9]{1,3}")&&axis.matches("[xyzw]"),"HLSL 参数槽");param=axis+index;
            eat("[","numthreads","(","1",",","1",",","1",")","]","void","main","(","uint3");String thread=id();
            eat(":","SV_DispatchThreadID",")","{","uint");String i=id();eat("=",thread,".","x",";",type);String diff=id();eat(";");
            List<String> fields=Arrays.asList(p,n,t);require(new HashSet<>(fields).size()==3,"HLSL 重复字段");
            for(String f:fields)eat(diff,".",f,"=",shape,"[",i,"]",".",f,"-",input,"[",i,"]",".",f,";");
            float mode=-1;
            for(String f:fields){
                eat(output,"[",i,"]",".",f,"+=",diff,".",f,"*");float value=0;
                if(tokens.get(at).equals(key))eat(key);
                else{eat("(","0.5","*","(","sin","(",key,"*");value=Float.parseFloat(next());require(value>0&&value<=1000,"动画频率");eat(")","+","1",")",")");}
                require(mode<0||mode==value,"HLSL 分量公式不一致");mode=value;eat(";");
            }
            eat("}");require(at==tokens.size(),"HLSL 含额外代码");frequency=mode;tokens.clear();
        }
    }

    private static final class Target {
        File file;String weight,when,speed;float frequency;
    }
    private static final class Plan {
        File output,base;int count;final List<Target> targets=new ArrayList<>();
    }
    private final Ini ini;
    private final File root;
    private final Map<String,Resource> files;
    private final Map<String,Double> defaults=new LinkedHashMap<>();
    private final Map<File,Plan> plans=new LinkedHashMap<>();
    private final Map<String,Kernel> kernels=new HashMap<>();
    private final Set<String> computeSections=new LinkedHashSet<>();
    private final Set<String> deltaTime=new HashSet<>(),visited=new HashSet<>();
    private int statements;
    private MorphCompiler(Ini ini,File root)throws Exception{
        this.ini=ini;this.root=root;files=ModelConverter.resources(ini,root,ini.vars);
        for(Map.Entry<String,Section> e:ini.sections.entrySet())if(e.getKey().startsWith("resource"))
            for(String line:e.getValue().lines)require(!lower(line).startsWith("if "),"条件资源不支持");
    }
    private String expression(String text){
        String s=lower(text);require(s.length()<=256,"表达式过长");
        Map<String,Integer> values=new HashMap<>();Matcher m=VAR.matcher(s);
        while(m.find()){
            String name=m.group();Double value=ini.numbers.get(name);
            require(value!=null&&Float.isFinite(value.floatValue()),"未声明变量："+name);
            defaults.put(name,value);values.put(name,value.intValue());
        }
        require(defaults.size()<=64&&m.replaceAll("0").matches("[0-9. +*/%()<>=!&|\\t-]+"),"不支持的形变表达式");
        new MigotoExpr(s,values,0,false).eval();return s;
    }
    private File buffer(String name){
        Resource r=files.get(name);require(name.startsWith("resource")&&r!=null&&r.stride==40&&r.file.isFile(),"需要 stride=40 的静态资源："+name);return r.file;
    }
    private Kernel kernel(String name,Section sec)throws Exception{
        Kernel k=kernels.get(name);if(k!=null)return k;
        for(String line:sec.lines){String[] a=ModelConverter.kv(line);if(a==null||!a[0].equals("cs"))continue;
            require(k==null&&kernels.size()<16,"重复或过多的计算着色器");
            File base=ini.resourceOnly?ModConfig.switchedOn(root,ini.file):root;
            File f=ModelConverter.inside(root,ModelConverter.resourcePrefix(root,base)+a[1]);
            require(f.isFile()&&f.length()<=32768,"缺少或过大的计算着色器");
            k=new Kernel(new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8));
        }
        require(k!=null,"缺少 cs 指令："+name);kernels.put(name,k);return k;
    }
    private static final class Binding {
        final Map<String,File> slots=new HashMap<>();String value,guard="1",phase,speed;
    }
    private void dispatch(Plan plan,Binding b,Kernel k,String dimensions,String when){
        require(dimensions.matches("[1-9][0-9]{0,5}\\s*,\\s*1\\s*,\\s*1"),"不支持的 Dispatch 维度");
        int count=Integer.parseInt(dimensions.split(",")[0].trim());
        File base=b.slots.get(k.base),target=b.slots.get(k.target);
        require(base!=null&&target!=null&&base.equals(b.slots.get(k.out))&&b.value!=null,"Dispatch 绑定不完整");
        require(count<=500000&&base.length()==count*40L&&target.length()==count*40L,"Dispatch 与顶点流长度不匹配");
        require(plan.base==null||plan.base.equals(base),"多次 Dispatch 基准流不一致");
        plan.base=base;plan.count=count;
        Target t=new Target();t.file=target;t.when=expression(and(when,b.guard));t.frequency=k.frequency;
        if(k.frequency==0){require(b.phase==null,"线性权重不能使用动画时钟");t.weight=expression(b.value);}
        else{require(b.value.equals(b.phase)&&b.speed!=null,"不支持的正弦动画时钟");t.speed=expression(b.speed);}
        require(plan.targets.size()<MAX_TARGETS,"形变目标过多");plan.targets.add(t);
    }
    private void run(String name,Plan plan,Binding b,String inherited,int depth)throws Exception{
        Section sec=ini.sections.get(name);require(depth<=1&&sec!=null&&visited.add(name),"未知、循环或重复的形变段："+name);
        Kernel k=kernel(name,sec);String guard="1";boolean dispatched=false,called=false;
        if(depth>0)require(b.slots.containsKey(k.out)&&b.slots.containsKey(k.base)&&k.frequency>0,"嵌套计算需沿用父级输入输出");
        for(int j=0;j<sec.lines.size();j++){
            require(++statements<=2048,"计算指令过多");String line=lower(sec.lines.get(j));
            if(line.startsWith("if ")){
                // A conditional weight assignment is equivalent to a gated additive dispatch
                // only when the opposite branch explicitly assigns zero.
                String cond=expression(line.substring(3));
                if(j+4<sec.lines.size()&&lower(sec.lines.get(j+2)).equals("else")&&lower(sec.lines.get(j+4)).equals("endif")){
                    String[] yes=ModelConverter.kv(sec.lines.get(j+1)),no=ModelConverter.kv(sec.lines.get(j+3));
                    require(yes!=null&&no!=null&&yes[0].equals(k.param)&&no[0].equals(k.param)&&guard.equals("1"),"不支持的条件赋值");
                    if(no[1].equals("0")){b.value=lower(yes[1]);b.guard=cond;}
                    else{require(yes[1].equals("0"),"条件权重需有一个零分支");b.value=lower(no[1]);b.guard=negate(cond);}
                    j+=4;continue;
                }
                require(guard.equals("1"),"不支持嵌套 if");guard=cond;continue;
            }
            if(line.equals("endif")){require(!guard.equals("1"),"未配对 endif");guard="1";continue;}
            String[] a=ModelConverter.kv(line);require(a!=null,"不支持的计算指令："+line);
            String key=a[0],v=a[1];if(key.equals("cs")){require(guard.equals("1"),"条件 cs");continue;}
            if(key.equals("run")){
                require(!called&&depth==0&&dispatched&&plan.output==null&&v.startsWith("customshader"),"不支持的嵌套计算调用");
                Binding child=new Binding();child.slots.putAll(b.slots);
                run(v,plan,child,and(inherited,guard),depth+1);called=true;continue;
            }
            if(key.equals("dispatch")){
                require(!called&&plan.output==null&&(!dispatched||depth==0&&k.frequency==0),"输出后的 Dispatch 或重复时钟");
                dispatch(plan,b,k,v,and(inherited,guard));dispatched=true;continue;
            }
            require(guard.equals("1"),"条件资源绑定不支持");
            if(key.startsWith("resource")&&v.equals("ref "+k.out)){
                require(depth==0&&plan.output==null&&dispatched,"输出绑定不唯一");plan.output=buffer(key);continue;
            }
            if(key.equals(k.out)||key.equals(k.base)||key.equals(k.target)){
                if(v.equals("null")){require(plan.output!=null,"过早释放计算资源");continue;}
                require(v.startsWith("copy ")&&plan.output==null,"计算资源需使用 copy");
                if(!key.equals(k.target))require(!b.slots.containsKey(key),"重置计算基准或输出");
                b.slots.put(key,buffer(v.substring(5).trim()));continue;
            }
            if(key.equals(k.param)){b.value=v;b.guard="1";continue;}
            Matcher m=ADVANCE.matcher(v);
            require(VAR.matcher(key).matches()&&m.matches()&&key.equals(m.group(1))&&b.phase==null&&k.frequency>0
                    &&Double.valueOf(0).equals(ini.numbers.get(key)),"不支持的计算指令："+line);
            b.phase=key;b.speed=deltaTime.contains(m.group(3))?m.group(2):deltaTime.contains(m.group(2))?m.group(3):null;
        }
        require(guard.equals("1")&&dispatched,"缺少 Dispatch 或 endif");
    }
    // Only a single gated entry or an unconditional initialization followed by refreshes
    // is representable. Do not mistake [Present] UI/timer conditions for target weights.
    private Map<String,String> entries(Section present){
        Map<String,String> roots=new LinkedHashMap<>();Deque<String> conditions=new ArrayDeque<>();
        for(int i=0;i<present.lines.size();i++){
            String line=lower(present.lines.get(i));
            if(line.startsWith("if ")){require(conditions.size()<16,"Present 嵌套过深");conditions.addLast(line.substring(3).trim());continue;}
            if(line.equals("endif")){require(!conditions.isEmpty(),"Present endif");conditions.removeLast();continue;}
            if(line.equals("else")||line.startsWith("elif ")||line.startsWith("else if ")){
                require(!conditions.isEmpty(),"Present else");conditions.removeLast();conditions.addLast("unsupported branch");continue;}
            String[] a=ModelConverter.kv(line);if(a==null||!a[0].equals("run")||!computeSections.contains(a[1]))continue;
            String guard="1";
            for(String condition:conditions){
                if(condition.equals("$active")||condition.equals("$active == 1"))continue;
                // Recognize only a one-shot flag cleared immediately after the initial run.
                if(condition.equals(conditions.peekLast())&&Double.valueOf(1).equals(ini.numbers.get(condition))&&i+2<present.lines.size()){
                    String[] reset=ModelConverter.kv(lower(present.lines.get(i+1)));
                    if(reset!=null&&reset[0].equals(condition)&&reset[1].equals("0")&&lower(present.lines.get(i+2)).equals("endif"))continue;
                }
                require(!condition.equals("unsupported branch"),"不支持的 Present 分支");
                require(condition.length()+guard.length()<250,"Present 条件过长");guard=and(guard,condition);
            }
            String prior=roots.get(a[1]);
            if(prior!=null&&!prior.equals(guard))require(prior.equals("1")||guard.equals("1"),"多个不同的计算入口条件");
            roots.put(a[1],prior!=null&&prior.equals("1")?prior:guard);
        }
        require(conditions.isEmpty(),"Present 缺少 endif");return roots;
    }
    private void parse()throws Exception{
        Section present=ini.sections.get("present");require(present!=null,"缺少 Present");
        for(Map.Entry<String,Section> e:ini.sections.entrySet())if(e.getKey().startsWith("customshader"))
            for(String line:e.getValue().lines){String[] a=ModelConverter.kv(line);if(a!=null&&a[0].equals("cs"))computeSections.add(e.getKey());}
        Map<String,String> deltas=new HashMap<>();
        for(String l:present.lines){String[] a=ModelConverter.kv(lower(l));if(a==null)continue;
            String v=a[1].replaceAll("\\s+","");if(v.startsWith("time-"))deltas.put(v.substring(5),a[0]);
            if(v.equals("time")&&deltas.containsKey(a[0]))deltaTime.add(deltas.get(a[0]));
        }
        for(Map.Entry<String,String> entry:entries(present).entrySet()){
            Plan plan=new Plan();run(entry.getKey(),plan,new Binding(),expression(entry.getValue()),0);
            require(plan.output!=null&&plan.output.length()==plan.count*40L&&plans.put(plan.output,plan)==null,"形变输出未绑定或重复");
        }
        require(!plans.isEmpty()&&visited.equals(computeSections),"存在无法识别的计算调用");
    }

    private static ByteBuffer data(File f,int n)throws IOException{
        require(f.length()==40L*n,"顶点流长度改变");byte[] bytes=Files.readAllBytes(f.toPath());
        require(bytes.length==40*n,"顶点流长度改变");return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
    /** Invert each stream's sparse old -> (final+1) compact map. A part can contain
     * unaffected streams as well; those keep the emitted base and a zero delta. */
    private static int[] order(Group g,Plan plan){
        int[] old=new int[g.vertices.size()];Arrays.fill(old,-1);
        for(int[] map:g.compact.values()){
            Resource pos=g.positionStreams.get(map);if(!plan.output.equals(pos.file))continue;
            require(pos.stride==40&&map.length<=plan.count,"不匹配的顶点布局");
            for(int i=0;i<map.length;i++)if(map[i]!=0){int index=map[i]-1;require(old[index]<0,"顶点映射重叠");old[index]=i;}
        }
        return old;
    }
    private static void block(OutputStream out,PackedVertices v,int[] old,ByteBuffer base,ByteBuffer target)throws IOException{
        ByteBuffer buf=ByteBuffer.allocate(40960).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<old.length;i++){
            if(old[i]<0){
                if(target==null)buf.put(v.chunk(i),v.offset(i),24).put(v.chunk(i),v.offset(i)+68,16);
                else for(int j=0;j<10;j++)buf.putFloat(0);
            }else for(int j=0;j<40;j+=4){int offset=old[i]*40+j;float x=base.getFloat(offset);
                if(target!=null)x=target.getFloat(offset)-x;
                require(Float.isFinite(x),"非法形变数值");buf.putFloat(x);
            }
            if(!buf.hasRemaining()){out.write(buf.array());buf.clear();}
        }
        out.write(buf.array(),0,buf.position());
    }
    private void emit(Build build,File binary,File json,StringBuilder log)throws IOException{
        CRC32 crc=new CRC32();List<Object> parts=new ArrayList<>();Set<Plan> used=new HashSet<>();int bytes=0,targets=0;
        try(OutputStream out=new CheckedOutputStream(new BufferedOutputStream(new FileOutputStream(binary)),crc)){
            for(Group g:build.groups.values()){
                Plan plan=null;for(Resource pos:g.positionStreams.values()){
                    Plan match=plans.get(pos.file);if(match==null)continue;
                    require(plan==null||plan==match,"同部件多套计算源");plan=match;
                }
                if(plan==null)continue;used.add(plan);
                int n=g.vertices.size();require(parts.size()<64&&bytes+40L*n*(1+plan.targets.size())<=MAX_BYTES,"形变数据过大");
                int[] old=order(g,plan);ByteBuffer base=data(plan.base,plan.count);List<Object> list=new ArrayList<>();
                parts.add(Json.of("name",g.name,"vertices",n,"base",bytes,"targets",list));block(out,g.vertices,old,base,null);bytes+=40*n;
                for(Target t:plan.targets){Map<String,Object> entry=Json.of("offset",bytes,"when",t.when);
                    if(t.speed==null)entry.put("weight",t.weight);else{entry.put("speed",t.speed);entry.put("frequency",t.frequency);}
                    list.add(entry);block(out,g.vertices,old,base,data(t.file,plan.count));bytes+=40*n;targets++;
                }
            }
        }
        require(used.size()==plans.size(),"无法对应输出模型部件");
        Files.write(json.toPath(),Json.write(Json.of("version",1,"crc32",crc.getValue(),"defaults",defaults,"parts",parts)).getBytes(StandardCharsets.UTF_8));
        log.append("实时形变：").append(parts.size()).append(" 个部件，").append(targets).append(" 个目标，").append(bytes).append(" 字节\n");
    }
    static boolean hasCompute(Ini ini){
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("customshader"))for(String line:s.lines){
            String[] a=ModelConverter.kv(line);if(a!=null&&a[0].equals("cs"))return true;
        }
        return false;
    }
    static void compile(Ini ini,File src,Build build,File tmp,StringBuilder log){
        if(!hasCompute(ini))return;
        File binary=new File(tmp,"morph.bin"),json=new File(tmp,"morph.json");
        try{MorphCompiler compiler=new MorphCompiler(ini,src);compiler.parse();compiler.emit(build,binary,json,log);}
        catch(Exception ex){
            // Both names belong exclusively to the new private conversion directory.
            if(json.exists())json.delete();if(binary.exists())binary.delete();
            log.append("实时形变未启用，保留静态模型：").append(ex.getMessage()).append('\n');
        }
    }
}
