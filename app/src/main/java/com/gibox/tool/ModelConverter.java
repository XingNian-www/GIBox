package com.gibox.tool;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * INI/vertex-buffer converter. Output: one GIBox model folder
 * (format versions 2–4, read by model.hpp): model.json (manifest) + model.bin (every array on a 16-byte boundary, CRC-32 in
 * the manifest) + conversion.log. The runtime adds learned.json and bonemap-<part>.tsv.
 */
public final class ModelConverter {
    public interface TextureDecoder { byte[] decode(byte[] image) throws Exception; }
    /** Optional TextureDecoder that downsizes in native memory up to maxSide before copying RGBA into the Java heap. */
    public interface SizedTextureDecoder extends TextureDecoder {
        byte[] decode(byte[] image, int maxSide) throws Exception;
        @Override default byte[] decode(byte[] image) throws Exception { return decode(image, 2048); }
    }
    static byte[] decodeWithLimit(TextureDecoder decoder, byte[] image, int maxSide) throws Exception {
        if (decoder instanceof SizedTextureDecoder) return ((SizedTextureDecoder) decoder).decode(image, maxSide);
        return decoder.decode(image);
    }
    private static void check(boolean ok,String message) { if(!ok) throw new IllegalArgumentException(message); }
    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
    private static byte[] read(File f) throws Exception { check(f.length()<=256L*1024*1024,"文件过大："+f); return Files.readAllBytes(f.toPath()); }
    private static ByteBuffer buf(byte[] a) { return ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN); }
    private static byte[] text(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static void write(File d,String n,byte[] b)throws Exception { Files.write(new File(d,n).toPath(),b); }
    private static String safe(String s) { check(s.matches("[A-Za-z0-9_-]+"),"不支持的部件文件名："+s);return s; }
    /** inside() results of the conversion running (0.7.107: every assignment resolved every [Resource] again through
     *  canonical paths on disk, 4096 times over for Varka). Cleared when a conversion starts. */
    private static final Map<String,File> insideCache=new HashMap<>();
    static File inside(File root,String path)throws Exception {
        String key=root.getPath()+"\0"+path;synchronized(insideCache){File hit=insideCache.get(key);if(hit!=null)return hit;}
        File f=insideUncached(root,path);synchronized(insideCache){if(insideCache.size()>8192)insideCache.clear();insideCache.put(key,f);}return f;}
    private static File insideUncached(File root,String path)throws Exception {
        path=path.replace('\\','/').replace("\"","");File f=new File(root,path).getCanonicalFile();String r=root.getCanonicalPath()+File.separator;
        check(f.getPath().startsWith(r),"资源超出 MOD 目录："+path);
        // PC archives commonly differ only in casing (TexCoord / Texcoord, Resources / resources). Resolve each
        // missing component uniquely; retain the canonical containment check, including after following symlinks.
        if(!f.exists()){File cursor=root;String relative=f.getPath().substring(r.length());for(String part:relative.split("/")){
            File exact=new File(cursor,part);if(exact.exists()){cursor=exact;continue;}File[] hits=cursor.listFiles(x->x.getName().equalsIgnoreCase(part));
            check(hits==null||hits.length<=1,"资源大小写有歧义："+path);cursor=hits!=null&&hits.length==1?hits[0]:exact;
        }f=cursor.getCanonicalFile();check(f.getPath().startsWith(r),"资源超出 MOD 目录："+path);}
        return f;
    }

    static final class Section { final String name;final List<String> lines=new ArrayList<>(); Section(String n){name=n;} }
    static final class Ini {
        final Set<String> rigidHashes=new HashSet<>();
        /** The 3DMigoto backend's draws per assignment (coreDraws); resolve uses them instead of the converter's own. */
        Map<Map<String,Integer>,List<Draw>> coreDraws=null;
        final LinkedHashMap<String,Section> sections=new LinkedHashMap<>();
        final LinkedHashMap<String,Integer> vars=new LinkedHashMap<>();
        final LinkedHashMap<String,Double> numbers=new LinkedHashMap<>();
        final LinkedHashMap<String,TreeSet<Integer>> choices=new LinkedHashMap<>();
        final LinkedHashMap<String,TreeSet<Integer>> excludedChoices=new LinkedHashMap<>();
        final LinkedHashSet<String> compatibility=new LinkedHashSet<>();
        /** TextureOverride scope -> filter_index (e.g. VertexLimitRaise filter_index = 3000) and its hash. */
        final Map<String,Integer> filterIndexes=new LinkedHashMap<>();
        final Map<String,String> filterHashes=new LinkedHashMap<>();
        /** [Resource*] sections declared in this INI without a filename (custom/placeholder slots). */
        final Set<String> emptyResources=new HashSet<>();
        /** Cached unmatched if/endif line indices and compiled jump tables per section, plus static [Resource*] cache. */
        final Map<Section,Set<Integer>> unmatchedCache=new IdentityHashMap<>();
        final Map<Section,SectionPlan> planCache=new IdentityHashMap<>();
        boolean dynamicResources;
        Map<String,Resource> cachedStaticResources;
        File cachedStaticResourcesRoot;
        static final class SectionPlan {
            static final byte STMT=0,SKIP=1,IF=2,ELIF=3,ELSE=4,ENDIF=5;
            final byte[] kind;
            final String[] expr;
            final int[] nextBranch,endOfIf;
            SectionPlan(int n){kind=new byte[n];expr=new String[n];nextBranch=new int[n];endOfIf=new int[n];}
        }
        /** PC texture hash -> {IB hash, match_first_index, role} of the draws that bind it (pc-hashes.json; Options.pcTextures). */
        Map<String,List<String[]>> pcTextures=new HashMap<>();
        final File file;
        Ini(File root)throws Exception {this(root,null);}
        /** chosen: the INI scheme picked for a package with several model INIs; null picks the only one in root. */
        Ini(File root,File chosen)throws Exception {
            file=chosen!=null?chosen:ModConfig.mainIni(root);
            MigotoIni parsed=MigotoIni.forConversion(ModConfig.source(file));
            if(parsed.usedLegacyResources)compatibility.add("GIBox 兼容扩展：保留 Resource 段的条件分支，可能与 XXMI 不同");
            for(MigotoIni.Section block:parsed.sections.values()){
                Section section=new Section(block.local);
                for(MigotoIni.Line line:block.lines)section.lines.add(line.raw);
                sections.put(MigotoIni.lower(block.local),section);
            }
            for(String key:parsed.merged)compatibility.add("已合并重复 "+sections.get(key).name+" 段");
            for(String name:parsed.ignored)compatibility.add(lower(name).startsWith("key")?"已忽略重复按键段："+name:
                "重复的 INI 段 ["+name+"]：与 3DMigoto 一样只用第一个，后面的忽略");
            for(Section s:sections.values()){String key=lower(s.name);
                if(key.startsWith("textureoverride")){String h="";Integer fi=null;
                    for(String l:s.lines){String[] a=kv(l);if(a==null)continue;
                        if(a[0].equals("hash"))h=lower(a[1]);
                        else if(a[0].equals("filter_index")&&a[1].matches("-?\\d+"))fi=Integer.parseInt(a[1]);}
                    if(fi!=null){String sc=scopeOf(s.name.substring(15));filterIndexes.put(sc,fi);if(!h.isEmpty())filterHashes.put(sc,h);}}
                else if(key.startsWith("resource")){boolean hasFile=false;
                    for(String l:s.lines){String al=lower(l);if(al.startsWith("if "))dynamicResources=true;String[] a=kv(l);if(a!=null&&a[0].equals("filename"))hasFile=true;}
                    if(!hasFile)emptyResources.add(key);}
            }
            Pattern decl=Pattern.compile("(?i)^(?:global\\s+)?(?:persist\\s+)?(\\$[a-z_][a-z0-9_]*)(?:\\s*=\\s*([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?))?\\s*$");
            Pattern cmp=Pattern.compile("(\\$[A-Za-z_][A-Za-z0-9_]*)\\s*(?:===|!==|==|!=|<=|>=|<|>)\\s*(-?\\d+)");
            for(Section section:sections.values())if(lower(section.name).equals("constants")||lower(section.name).equals("persist"))for(String l:section.lines){Matcher m=decl.matcher(l);
                if(m.matches()){String v=lower(m.group(1));double n=m.group(2)==null?0:Double.parseDouble(m.group(2));check(Double.isFinite(n),"变量初始值无效："+v);numbers.put(v,n);
                    if(n==Math.rint(n)&&n>=Integer.MIN_VALUE&&n<=Integer.MAX_VALUE){vars.put(v,(int)n);choices.computeIfAbsent(v,k->new TreeSet<>()).add((int)n);}}}
            // Only drawing/resource sections (not Present, CustomShader, or UI-only CommandLists) determine model variant comparisons.
            Set<Section> drawSecs=conversionSections(this);
            for(Section section:drawSecs)if(!controlSection(section.name))for(String l:section.lines){
                Matcher c=cmp.matcher(l);while(c.find())choices.computeIfAbsent(lower(c.group(1)),k->new TreeSet<>()).add(Integer.parseInt(c.group(2)));}
            for(Section section:sections.values())if(lower(section.name).startsWith("key"))for(String l:section.lines){
                int eq=l.indexOf('=');if(eq>0&&l.substring(0,eq).trim().startsWith("$")){String v=lower(l.substring(0,eq).trim());
                    if(vars.containsKey(v))for(String v0:l.substring(eq+1).split(","))if(v0.trim().matches("-?\\d+"))choices.computeIfAbsent(v,k->new TreeSet<>()).add(Integer.parseInt(v0.trim()));}}
            for(String v:choices.keySet()){check(!numbers.containsKey(v)||vars.containsKey(v),"模型款式使用非整数变量："+v);check(vars.containsKey(v),"条件变量缺少初始值："+v);}
            // A variable a key sets can only take the values the keys list (cycle, toggle, hold or activate), the value it
            // starts with, and literal values other sections assign to it. Constants that only appear in comparisons may
            // be old, disabled states or bounds; they must not add variants (Ayaka's key cycles $dress = 0,1,2, while old
            // ifs still test 3..7). A variable no key sets keeps the values its comparisons name.
            Map<String,TreeSet<Integer>> cycles=new LinkedHashMap<>();
            for(Section s:sections.values())if(lower(s.name).startsWith("key"))
                for(String l:s.lines){String[] a=kv(l);if(a==null||!vars.containsKey(a[0])||!a[1].matches("-?\\d+(?:\\s*,\\s*-?\\d+)*"))continue;
                    TreeSet<Integer> values=cycles.computeIfAbsent(a[0],k->new TreeSet<>());for(String n:a[1].split(","))values.add(Integer.parseInt(n.trim()));}
            for(Section s:sections.values()){String n=lower(s.name);if(n.startsWith("key")||n.equals("constants"))continue;
                for(String l:s.lines){String[] a=kv(l);if(a!=null&&cycles.containsKey(a[0])&&a[1].matches("-?\\d+"))cycles.get(a[0]).add(Integer.parseInt(a[1]));}}
            for(Map.Entry<String,TreeSet<Integer>> e:cycles.entrySet()){
                e.getValue().add(vars.get(e.getKey())); // The declared initial state is reachable even outside the cycle.
                TreeSet<Integer> excluded=new TreeSet<>(choices.get(e.getKey()));excluded.removeAll(e.getValue());
                if(!excluded.isEmpty())excludedChoices.put(e.getKey(),excluded);
                choices.put(e.getKey(),e.getValue());
            }
            // Mouse-driven menus often write variables in CommandLists, not in Key
            // presets. A bare `if $v` alone provides no second value to enumerate.
            Set<Section> handlers=new LinkedHashSet<>();
            Deque<Section> queue=new ArrayDeque<>();
            for(Section s:sections.values())if(lower(s.name).startsWith("key"))queue.add(s);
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
        }
        Section section(String n) { Section s=sections.get(lower(n));check(s!=null,"缺少段："+n);return s; }
        final LinkedHashSet<String> external=new LinkedHashSet<>();
        /** External calls cannot bind this mod's buffers. Known texture-reference conventions are handled below. */
        Section run(String n) { Section s=sections.get(lower(n.trim()));if(s==null){check(lower(n.trim()).startsWith("commandlist"),"缺少段："+n);external.add(n.trim());}return s; }
        /** if / else / endif lines 3DMigoto does not act on (CommandList.cpp): an endif, else or else if with no open
         *  if ("endif missing if": the line is dropped), and an if that never gets its endif with its else lines ("if
         *  missing endif": a no-op, the lines after it stay in the list and always run). */
        int slotFilter(Section s){
            if(filterIndexes.isEmpty())return 0;
            if(filterIndexes.size()==1)return filterIndexes.values().iterator().next();
            String low=lower(s.name),part=low.startsWith("textureoverride")?s.name.substring(15):s.name,sc=scopeOf(part);
            if(filterIndexes.containsKey(sc))return filterIndexes.get(sc);
            int bestLen=-1,bestVal=0;
            for(Map.Entry<String,Integer> e:filterIndexes.entrySet()){String k=e.getKey();
                if(!k.isEmpty()&&(low.contains(k)||sc.equals(k))&&k.length()>bestLen){bestLen=k.length();bestVal=e.getValue();}}
            return bestVal;
        }
        Set<Integer> unmatched(Section s){
            Set<Integer> cached=unmatchedCache.get(s);if(cached!=null)return cached;
            Set<Integer> out=new HashSet<>();Deque<List<Integer>> open=new ArrayDeque<>();
            for(int i=0;i<s.lines.size();i++){String a=lower(s.lines.get(i));
                if(a.startsWith("if ")){List<Integer> f=new ArrayList<>();f.add(i);open.push(f);}
                else if(a.startsWith("else if ")||a.startsWith("elseif ")||a.startsWith("elif ")||a.equals("else")){if(open.isEmpty())out.add(i);else open.peek().add(i);}
                else if(a.equals("endif")){if(open.isEmpty())out.add(i);else open.pop();}}
            for(List<Integer> f:open)out.addAll(f);
            if(!out.isEmpty())compatibility.add("["+s.name+"] 的 if / endif 不成对：与 3DMigoto 一样，多余的 endif / else 忽略，缺 endif 的 if 不起作用（其后的行总是执行）");
            Set<Integer> res=out.isEmpty()?Collections.emptySet():out;
            unmatchedCache.put(s,res);return res;}
        List<String> active(Section s,Map<String,Integer> v){return active(s,v,slotFilter(s));}
        List<String> active(Section s,Map<String,Integer> v,int filter){
            List<String> out=new ArrayList<>();for(IndexedLine il:activeIndexed(s,v,filter))out.add(il.line);return out;
        }
        static final class IndexedLine {final int index;final String line;IndexedLine(int i,String l){index=i;line=l;}}
        SectionPlan plan(Section s){
            SectionPlan p=planCache.get(s);if(p!=null)return p;
            int n=s.lines.size();p=new SectionPlan(n);
            Set<Integer> skip=unmatched(s);
            class Frame {int last;boolean hasElse;final List<Integer> headers=new ArrayList<>();Frame(int i){last=i;headers.add(i);}}
            Deque<Frame> stack=new ArrayDeque<>();
            for(int i=0;i<n;i++){
                if(skip.contains(i)){p.kind[i]=SectionPlan.SKIP;continue;}
                String l=s.lines.get(i),a=lower(l);
                if(a.startsWith("if ")){p.kind[i]=SectionPlan.IF;p.expr[i]=l.substring(3);stack.push(new Frame(i));}
                else if(a.startsWith("else if ")||a.startsWith("elseif ")||a.startsWith("elif ")){
                    check(!stack.isEmpty(),"elseif 缺少 if");Frame f=stack.peek();check(!f.hasElse,"elseif 位于 else 后");
                    int cut=a.startsWith("else if ")?8:a.startsWith("elseif ")?7:5;
                    p.kind[i]=SectionPlan.ELIF;p.expr[i]=l.substring(cut);
                    p.nextBranch[f.last]=i;f.last=i;f.headers.add(i);
                }else if(a.equals("else")){
                    check(!stack.isEmpty(),"else 缺少 if");Frame f=stack.peek();check(!f.hasElse,"重复 else");
                    p.kind[i]=SectionPlan.ELSE;f.hasElse=true;
                    p.nextBranch[f.last]=i;f.last=i;f.headers.add(i);
                }else if(a.equals("endif")){
                    check(!stack.isEmpty(),"endif 缺少 if");Frame f=stack.pop();
                    p.kind[i]=SectionPlan.ENDIF;p.nextBranch[f.last]=i;
                    for(int h:f.headers)p.endOfIf[h]=i;
                }
            }
            check(stack.isEmpty(),"if 未结束："+s.name);
            planCache.put(s,p);return p;
        }
        List<IndexedLine> activeIndexed(Section s,Map<String,Integer> v,int filter){
            SectionPlan p=plan(s);int n=s.lines.size();
            List<IndexedLine> out=new ArrayList<>();
            int[] takenEnds=new int[32];int sp=0;
            for(int i=0;i<n;i++){
                switch(p.kind[i]){
                    case SectionPlan.STMT:
                        out.add(new IndexedLine(i,s.lines.get(i)));break;
                    case SectionPlan.SKIP:
                        break;
                    case SectionPlan.IF:{
                        boolean yes;
                        try{yes=new Expr(p.expr[i],v,filter).eval()!=0;}
                        catch(IllegalArgumentException ex){int end=onlyAssigns(s.lines,i);if(end<0)throw ex;i=end;break;}
                        if(yes){if(sp==takenEnds.length)takenEnds=Arrays.copyOf(takenEnds,sp*2);takenEnds[sp++]=p.endOfIf[i];}
                        else i=p.nextBranch[i]-1;
                        break;
                    }
                    case SectionPlan.ELIF:{
                        if(sp>0&&takenEnds[sp-1]==p.endOfIf[i]){sp--;i=p.endOfIf[i];break;}
                        boolean yes=new Expr(p.expr[i],v,filter).eval()!=0;
                        if(yes){if(sp==takenEnds.length)takenEnds=Arrays.copyOf(takenEnds,sp*2);takenEnds[sp++]=p.endOfIf[i];}
                        else i=p.nextBranch[i]-1;
                        break;
                    }
                    case SectionPlan.ELSE:{
                        if(sp>0&&takenEnds[sp-1]==p.endOfIf[i]){sp--;i=p.endOfIf[i];break;}
                        if(sp==takenEnds.length)takenEnds=Arrays.copyOf(takenEnds,sp*2);takenEnds[sp++]=p.endOfIf[i];
                        break;
                    }
                    case SectionPlan.ENDIF:
                        if(sp>0&&takenEnds[sp-1]==i)sp--;
                        break;
                }
            }
            return out;
        }
        /** The endif of the if at line i when every line of its block sets a variable or is an if / else / endif of
         *  the same kind; -1 otherwise. */
        static int onlyAssigns(List<String> lines,int i){int depth=0;
            for(int k=i;k<lines.size();k++){String a=lower(lines.get(k)).trim();
                if(a.startsWith("if ")){depth++;continue;}if(a.equals("endif")){if(--depth==0)return k;continue;}
                if(a.equals("else")||a.startsWith("else if ")||a.startsWith("elseif ")||a.startsWith("elif "))continue;
                if(!a.replaceFirst("^(pre|post)\\s+","").startsWith("$"))return -1;}
            return -1;}
        List<Map<String,Integer>> variants(boolean all){List<Map<String,Integer>> o=new ArrayList<>();o.add(new LinkedHashMap<>(vars));if(!all)return o;
            for(String k:vars.keySet()){List<Map<String,Integer>> next=new ArrayList<>();TreeSet<Integer> values=choices.get(k);if(values==null)continue;for(Map<String,Integer> a:o)for(int n:values){Map<String,Integer>b=new LinkedHashMap<>(a);b.put(k,n);next.add(b);check(next.size()<=32,"款式组合超过 32；请关闭枚举或简化变量");}o=next;}return o;
        }
    }
    /** Float conditions; DrawCommand::eval_args truncates only after evaluating each argument. */
    static final class Expr {
        private final MigotoExpr expr;
        Expr(String s,Map<String,Integer> v){this(s,v,0);}
        Expr(String s,Map<String,Integer> v,int filter){expr=new MigotoExpr(s,v,filter,false);}
        float eval(){return expr.eval();}
        int drawInt(){
            float value=eval();
            check(value>=Integer.MIN_VALUE && value<2147483648f,"绘制参数越界："+value);
            return (int)value;
        }
    }
    static final class Resource {File file;int stride;String format;Resource(File f,int s,String t){file=f;stride=s;format=t;} }
    static final class Draw {String part,hash="",issuer="",site="";Map<String,String> bindings;int count,start;Draw(String p,Map<String,String>b,int c,int s){part=p;bindings=new LinkedHashMap<>(b);count=c;start=s;} }
    static String[] kv(String l){int p=l.indexOf('=');return p<0?null:new String[]{lower(l.substring(0,p).trim()),l.substring(p+1).trim()};}
    /** "this" is 3DMigoto's texture the override's hash names (GIMI's FaceHeadDiffuse writes "this = Resource..."). */
    private static boolean binding(String k){return k.equals("ib")||k.matches("vb[0-9]+")||k.matches("ps-t[0-9]+")||k.equals("this");}
    private static boolean unbound(String name){return name==null||name.equalsIgnoreCase("null");}
    private static boolean nnFix(String name){return lower(name.trim()).equals("commandlist\\global\\orfix\\nnfix");}
    private static boolean orFix(String name){return lower(name.trim()).equals("commandlist\\global\\orfix\\orfix");}
    private static boolean texFxComponent(String name){return lower(name.trim()).matches("commandlist\\\\texfx\\\\(?:component|c)(?:\\.[01])?");}
    private static boolean texFxArgument(String key){return key.matches("\\$\\\\texfx\\\\_[123]");}
    private static void componentDraw(Map<String,String> bindings,List<Draw> draws,String part){
        String prefix="$\\texfx\\"; // Namespace-qualified INI arguments, not local variant names.
        check(bindings.containsKey(prefix+"_1"),"TexFx Component 缺少绘制数量："+part);
        int count=Integer.parseInt(bindings.get(prefix+"_1")),start=Integer.parseInt(bindings.getOrDefault(prefix+"_2","0"));
        int base=Integer.parseInt(bindings.getOrDefault(prefix+"_3","0"));
        check(count>=0&&start>=0&&base==0,"TexFx Component 绘制参数无效（仅支持 baseVertex=0）："+part);
        if(count>0){Draw d=new Draw(part,bindings,count,start);d.bindings.put("compat:texfx-component","true");draws.add(d);}
        for(int i=1;i<=3;i++)bindings.remove(prefix+"_"+i);
    }
    /** ORFix's ReferenceNoNormal captures ps-t0 as Diffuse and ps-t1 as Lightmap, regardless of filenames.
     * Keep the resources at the call site: later bindings and other draws must not change this snapshot. */
    private static void referenceNoNormal(Map<String,String> bindings){
        bindings.put("texture-role:layout","nnfix");
        bindings.put("texture-role:diffuse",bindings.getOrDefault("ps-t0","null"));
        bindings.put("texture-role:lightmap",bindings.getOrDefault("ps-t1","null"));
    }
    /** ORFix captures ps-t0 (NormalMap), ps-t1 (Diffuse), ps-t2 (LightMap) as a fallback when filenames have no role hint. */
    private static void referenceOrFix(Map<String,String> bindings){
        if("nnfix".equals(bindings.get("texture-role:layout")))return;
        bindings.put("texture-role:layout","orfix");
        bindings.put("texture-role:normal",bindings.getOrDefault("ps-t0","null"));
        bindings.put("texture-role:diffuse",bindings.getOrDefault("ps-t1","null"));
        bindings.put("texture-role:lightmap",bindings.getOrDefault("ps-t2","null"));
    }
    /** Multi-level ResourceA = ref ResourceB resolution within a draw's command execution. */
    private static String resolveCustomRef(Ini ini,Map<String,String> bindings,String value){
        if(unbound(value))return value;
        String cur=value.trim();
        for(int hop=0;hop<8;hop++){
            String clean=cur.replaceFirst("(?i)^(?:ref|reference|copy|copy_desc)\\s+","").trim();
            String mapped=bindings.get("custom-res:"+lower(clean));
            if(mapped==null||mapped.equalsIgnoreCase(cur))break;
            cur=mapped;
            if(unbound(cur))return cur;
        }
        String clean=cur.replaceFirst("(?i)^(?:ref|reference|copy|copy_desc)\\s+","").trim();
        if(ini.emptyResources.contains(lower(clean)))return "null";
        return cur;
    }
    private static String streamKey(int kind){return "vertex-stream:"+kind;}
    private static String streamName(int kind){return new String[]{"Position","Blend","Texcoord","Packed28"}[kind];}
    private static int streamKind(Resource r){
        String n=lower(r.file.getName());
        if(n.contains("texcoord"))return 2;
        if(n.contains("blend"))return 1;
        if(n.contains("position"))return 0;
        if(r.stride>=40)return 0;
        if(r.stride==32)return 1;
        if(r.stride==28)return 3;
        if(r.stride>=12&&r.stride<=36&&(r.stride-4)%8==0)return 2;
        return -1;
    }
    private static void assign(Map<String,Resource> rs,Map<String,String> bindings,String key,String value){
        if(key.matches("vb[0-9]+")){
            String previous=bindings.get(key);
            if(unbound(value)){
                if(!unbound(previous)){int kind=streamKind(resource(rs,previous));if(kind>=0&&previous.equals(bindings.get(streamKey(kind))))bindings.remove(streamKey(kind));}
            }else{
                int kind=streamKind(resource(rs,value));
                // One physical slot can carry different logical data in separate stages.
                if(kind>=0)bindings.put(streamKey(kind),value);
            }
        }
        bindings.put(key,value);
    }
    /** A drawindexed argument: a number or an expression of the variables, as 3DMigoto takes them. */
    private static int drawArgument(String text,Map<String,Integer> vars){return new Expr(text.trim(),vars).drawInt();}
    private static void commands(Ini ini,Section s,Map<String,Integer> vars,Map<String,Resource> rs,Map<String,String> bindings,List<Draw> draws,String part,String sitePrefix,int depth,int slotFilter){
        check(depth<16,"CommandList 递归过深");String secKey=lower(s.name);
        for(Ini.IndexedLine il:ini.activeIndexed(s,vars,slotFilter)){String[] a=kv(il.line);if(a==null)continue;String k=a[0],v=a[1];
            if(binding(k))assign(rs,bindings,k,resolveCustomRef(ini,bindings,v));
            else if(k.startsWith("resource")&&!k.startsWith("resource\\"))bindings.put("custom-res:"+k,resolveCustomRef(ini,bindings,v));
            else if(k.equals("handling"))bindings.put(k,lower(v));
            else if(texFxArgument(k)){long n=new Expr(v,vars,slotFilter).drawInt();check(n>=0&&n<=Integer.MAX_VALUE,"TexFx 绘制参数越界");bindings.put(k,Long.toString(n));}
            else if(k.equals("run")){Section target=ini.run(v);if(target!=null)commands(ini,target,vars,rs,bindings,draws,part,sitePrefix+">"+secKey+":"+il.index,depth+1,slotFilter);else if(nnFix(v))referenceNoNormal(bindings);else if(orFix(v))referenceOrFix(bindings);
                else if(texFxComponent(v)){int before=draws.size();componentDraw(bindings,draws,part);if(draws.size()>before)draws.get(draws.size()-1).site=sitePrefix+"|"+secKey+":"+il.index;ini.compatibility.add("已还原 TexFx Component 的条件绘制区间；透明、发光和自定义描边使用手机原材质，未复刻 PC 着色器");}}
            else if(k.equals("drawindexed")){String[] f=v.split(",");check(f.length<=3,"drawindexed 参数");int count=f[0].trim().equalsIgnoreCase("auto")?-1:drawArgument(f[0],vars);int start=f.length>1?drawArgument(f[1],vars):0;check(f.length<3||drawArgument(f[2],vars)==0,"仅支持 baseVertex=0");check(count>=-1,"drawindexed 数量");check(start>=0,"drawindexed 起始");if(count!=0){Draw d=new Draw(part,bindings,count,start);d.issuer=part;d.site=sitePrefix+"|"+secKey+":"+il.index;draws.add(d);}}
        }
    }
    static Map<String,Resource> resources(Ini ini,File root,Map<String,Integer> vars)throws Exception {
        if(!ini.dynamicResources&&ini.cachedStaticResources!=null&&root.equals(ini.cachedStaticResourcesRoot))return ini.cachedStaticResources;
        Map<String,Resource> out=new HashMap<>();for(Section s:ini.sections.values())if(lower(s.name).startsWith("resource")){String file=null,format="";int stride=0;for(String l:ini.active(s,vars)){String[] a=kv(l);if(a==null)continue;if(a[0].equals("filename"))file=a[1];if(a[0].equals("stride"))stride=Integer.parseInt(a[1]);if(a[0].equals("format"))format=a[1];}if(file!=null)out.put(lower(s.name),new Resource(inside(root,file),stride,format));}
        if(!ini.dynamicResources){ini.cachedStaticResources=out;ini.cachedStaticResourcesRoot=root;}
        return out;
    }
    private static Resource resource(Map<String,Resource> resources,String name){if(name==null)return null;String n=name.replaceFirst("(?i)^ref\\s+","").trim();Resource r=resources.get(lower(n));check(r!=null,"缺少资源定义："+name);return r;}
    private static String identity(Resource r){return r.file.getPath()+"|"+r.stride;}
    private static Resource localStream(Map<String,Resource> rs,Map<String,String> bindings,int kind){
        LinkedHashMap<String,Resource> hits=new LinkedHashMap<>();
        for(Map.Entry<String,String> a:bindings.entrySet())if((a.getKey().matches("vb[0-9]+")||a.getKey().equals(streamKey(kind)))&&!unbound(a.getValue())){
            Resource r=resource(rs,a.getValue());if(streamKind(r)==kind)hits.put(identity(r),r);
        }
        check(hits.size()<=1,"局部 "+streamName(kind)+" 顶点流有歧义："+hits.keySet());
        return hits.isEmpty()?null:hits.values().iterator().next();
    }
    private static Resource stream(Map<String,Resource> rs,Map<String,String> bindings,int kind){Resource r=localStream(rs,bindings,kind);if(r==null&&(kind==0||kind==2))r=localStream(rs,bindings,3);check(r!=null,"缺少 "+streamName(kind)+" 顶点流");return r;}
    private static boolean declaresDraw(Ini ini,Section s,Set<String> visited){
        if(!visited.add(lower(s.name)))return false;
        for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("drawindexed"))return true;if(a[0].equals("run")){Section target=ini.run(a[1]);if(target!=null&&declaresDraw(ini,target,visited))return true;if(target==null&&texFxComponent(a[1]))return true;}}
        return false;
    }
    private static String scopeOf(String name){
        return lower(name)
            .replaceFirst("^[_-]*(?:vb|ib)[_-]*","")
            .replaceFirst("[_-]*(?:position|blend|texcoords?|vertexlimitraise)(?:[_-]?[0-9]+)?$","")
            .replaceFirst("^[_-]+","").replaceFirst("[_-]+$","");
    }
    static final class Evaluated {
        final String name,scope,hash;final Map<String,String> bindings=new LinkedHashMap<>();final List<Draw> draws=new ArrayList<>();final boolean declaresDraw;
        Evaluated(Ini ini,Section s,Map<String,Integer> vars,Map<String,Resource> rs){
            name=s.name.substring(15);scope=scopeOf(name);int filter=ini.slotFilter(s);
            String h="";for(String l:ini.active(s,vars,filter)){String[] a=kv(l);if(a!=null&&a[0].equals("hash"))h=lower(a[1]);}hash=h;
            declaresDraw=declaresDraw(ini,s,new HashSet<>());commands(ini,s,vars,rs,bindings,draws,name,lower(name),0,filter);
        }
    }
    private static int scopeScore(String scope,Draw d,Map<String,Resource> rs){
        if(scope.isEmpty())return 0;
        String partLow=lower(d.part);
        if(partLow.startsWith(scope))return scope.length()+100;
        String ib=d.bindings.get("ib");String r="",fn="";
        if(!unbound(ib)){
            r=lower(ib.replaceFirst("(?i)^ref\\s+","").replaceFirst("(?i)^resource", ""));
            fn=lower(resource(rs,ib).file.getName());
            if(r.startsWith(scope)||fn.startsWith(scope))return scope.length()+100;
        }
        if(scope.equals(d.hash)||partLow.contains(scope)||(!r.isEmpty()&&(r.contains(scope)||fn.contains(scope))))return scope.length();
        return -1;
    }
    private static void resolveStreams(Draw d,List<Evaluated> providers,Map<String,Resource> rs,boolean rigid){
        Set<String> scopes=new HashSet<>();for(Evaluated p:providers)if(!p.scope.isEmpty())scopes.add(p.scope);
        if(rigid){
            if(localStream(rs,d.bindings,3)!=null)return;
            int best=-1;LinkedHashMap<String,String> packed=new LinkedHashMap<>();
            for(Evaluated p:providers){String value=p.bindings.get(streamKey(3));if(value==null)continue;int score=scopeScore(p.scope,d,rs);if(score<0&&scopes.size()<=1)score=0;if(score<0)continue;if(score>best){packed.clear();best=score;}if(score==best)packed.put(identity(resource(rs,value)),value);}
            check(packed.size()<=1,"部件 "+d.part+" 的 Packed28 顶点流有歧义");
            if(!packed.isEmpty()){d.bindings.put(streamKey(3),packed.values().iterator().next());return;}
        }
        for(int kind=0;kind<3;kind++){
            if(rigid&&kind==1)continue;
            // Explicit draw/CommandList bindings take precedence over defaults.
            if(localStream(rs,d.bindings,kind)!=null)continue;
            int best=-1;List<Evaluated> candidates=new ArrayList<>();
            for(Evaluated p:providers){if(!p.bindings.containsKey(streamKey(kind)))continue;int score=scopeScore(p.scope,d,rs);if(score<0)continue;if(score>best){candidates.clear();best=score;}if(score==best)candidates.add(p);}
            if(candidates.isEmpty()&&scopes.size()<=1)for(Evaluated p:providers)if(p.bindings.containsKey(streamKey(kind)))candidates.add(p);
            LinkedHashMap<String,String> unique=new LinkedHashMap<>();List<String> details=new ArrayList<>();
            for(Evaluated p:candidates){String value=p.bindings.get(streamKey(kind));Resource r=resource(rs,value);unique.put(identity(r),value);details.add("TextureOverride"+p.name+" -> "+value);}
            check(unique.size()==1,"部件 "+d.part+" 的 "+streamName(kind)+" 顶点流"+(unique.isEmpty()?"缺失":"有歧义")+"："+details);
            d.bindings.put(streamKey(kind),unique.values().iterator().next());
        }
    }
    private static List<Draw> drawCalls(Ini ini,Map<String,Integer> vars,Map<String,Resource> rs,Map<String,String> mapping){
        List<Evaluated> sections=new ArrayList<>(),providers=new ArrayList<>();List<Draw> draws=new ArrayList<>();Set<String> autoHashes=new HashSet<>(),usedHashes=new HashSet<>();Map<String,String> autoIssuer=new HashMap<>();
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){
            Evaluated e=new Evaluated(ini,s,vars,rs);sections.add(e);
            if(!e.declaresDraw&&!e.bindings.containsKey("ib")&&(e.bindings.containsKey(streamKey(0))||e.bindings.containsKey(streamKey(1))||e.bindings.containsKey(streamKey(2))||e.bindings.containsKey(streamKey(3))))providers.add(e);
            for(Draw d:e.draws){d.hash=e.hash;
                if(d.bindings.containsKey("ib")){if(!unbound(d.bindings.get("ib"))){draws.add(d);usedHashes.add(e.hash);}continue;}
                // Standard GIMI: a hash-level auto draw uses the IB of its
                // match_first_index child section, whose resource is already split.
                if(d.count==-1&&d.start==0&&!e.hash.isEmpty()){autoHashes.add(e.hash);autoIssuer.putIfAbsent(e.hash,e.name);}
                else throw new IllegalArgumentException("绘制区段 "+e.name+" 缺少 ib 资源");
            }
        }
        for(Evaluated e:sections)if(!e.declaresDraw&&autoHashes.contains(e.hash)&&!unbound(e.bindings.get("ib"))){{Draw d=new Draw(e.name,e.bindings,-1,0);d.hash=e.hash;d.issuer=autoIssuer.get(e.hash);d.site=lower(e.name)+"|auto:"+e.hash;draws.add(d);}usedHashes.add(e.hash);}
        // drawindexed = auto under a hash no section gives a mod IB: 3DMigoto draws the game's own geometry there, which
        // is nothing to convert (ModFix deleted such sections by hand).
        for(String hash:autoHashes)if(!usedHashes.contains(hash))ini.compatibility.add("hash "+hash+" 上的 drawindexed = auto 没有 MOD 自己的索引缓冲：在游戏里画的是游戏原有的几何，不转换");
        for(Draw d:draws)if(!"skip".equalsIgnoreCase(mapping.get(lower(d.part))))resolveStreams(d,providers,rs,ini.rigidHashes.contains(d.hash));
        return draws;
    }
    /** No replacement draw can mean the mod's geometry switch is off, or a deliberate hide. Active vertex/index
     * bindings or handling=skip retain the hide behavior; no active geometry override leaves the game's model alone. */
    private static boolean geometryOverride(Ini ini,Map<String,Integer> vars,Map<String,Resource> rs){
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){
            Evaluated e=new Evaluated(ini,s,vars,rs);
            if("skip".equals(e.bindings.get("handling")))return true;
            for(Map.Entry<String,String> b:e.bindings.entrySet())if((b.getKey().equals("ib")||b.getKey().matches("vb[0-9]+"))&&!unbound(b.getValue()))return true;
        }
        return false;
    }
    /** The face diffuse a texture-only override puts on (GIMI's FaceHeadDiffuse: hash = the game's face texture, ps-t0 =
     *  the mod's, or "this = " the mod's as XXMI's exporters write it; no draw and no buffers): on PC the game's own face
     *  mesh draws with it. The section or its resource must be named as a face diffuse; null when there is none. Two
     *  different files in one assignment are refused. */
    private static Resource faceTexture(Ini ini,Map<String,Integer> vars,Map<String,Resource> rs){Resource found=null;
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){Evaluated e=new Evaluated(ini,s,vars,rs);String t=e.bindings.get("ps-t0");if(unbound(t))t=e.bindings.get("this");
            if(e.declaresDraw||!e.draws.isEmpty()||unbound(t))continue;boolean buffers=false;for(String k:e.bindings.keySet())buffers|=k.equals("ib")||k.matches("vb[0-9]+")||k.startsWith("vertex-stream:");
            if(buffers||!faceDiffuse(e.name)&&!faceDiffuse(t))continue;Resource r=resource(rs,t);
            if(found!=null&&!found.file.equals(r.file))check(false,"脸部贴图有多个来源："+found.file.getName()+"、"+r.file.getName());found=r;}
        return found;}
    /** Named as a face diffuse, or binding one to ps-t0 itself or in a CommandList it runs. */
    private static boolean faceSection(Ini ini,Section s,Set<String> visited){if(faceDiffuse(s.name))return true;if(!visited.add(lower(s.name)))return false;
        for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if((a[0].equals("ps-t0")||a[0].equals("this"))&&faceDiffuse(a[1]))return true;if(a[0].equals("run")){Section t=ini.sections.get(lower(a[1].trim()));if(t!=null&&faceSection(ini,t,visited))return true;}}
        return false;}
    private static boolean faceDiffuse(String name){String n=lower(name).replaceAll("[^a-z]","");return n.contains("face")&&n.contains("diffuse");}
    /** The face texture of every assignment converted (variants or frames), each also with every listed value of the
     *  variables the texture-only sections read themselves (they need not be variants of the geometry): kept only when it
     *  is one file in all of them. */
    private static Resource faceTexture(Ini ini,File src,List<Map<String,Integer>> converted,StringBuilder log)throws Exception{Resource face=null;boolean varies=false;
        Set<String> own=new TreeSet<>();for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")&&faceSection(ini,s,new HashSet<>()))own.addAll(sectionVars(ini,s,new HashSet<>()));
        List<Map<String,Integer>> assignments=new ArrayList<>(converted);
        for(String k:own){TreeSet<Integer> values=ini.choices.get(k);if(values==null)continue;List<Map<String,Integer>> more=new ArrayList<>();
            for(Map<String,Integer> a:assignments)for(int v:values){Map<String,Integer> b=new LinkedHashMap<>(a);b.put(k,v);more.add(b);}
            check(more.size()<=MAX_ASSIGNMENTS,"脸部贴图条件的取值组合过多");assignments=more;}
        for(int i=0;i<assignments.size();i++){Map<String,Integer> a=assignments.get(i);Resource f=faceTexture(ini,a,resources(ini,src,a));
            if(i==0)face=f;else varies|=(face==null)!=(f==null)||face!=null&&!face.file.equals(f.file);}
        if(varies){log.append("脸部贴图随款式或动画帧变化，暂不导入，脸部保持游戏原版\n");return null;}
        if(face!=null)log.append("脸部贴图：").append(face.file.getName()).append(" -> 游戏的 ").append(FACE_RENDERER).append(" 渲染器（只换贴图，不换脸部网格）\n");
        return face;}
    /** The texture swap entry of model.json, its material added to the build. */
    private static List<Object> faceSwap(Resource face,Build b){MaterialDef m=new MaterialDef();m.name="FaceTexture";m.diffuse=face;b.materials.put("face|"+path(face),m);
        return Collections.singletonList(Json.of("renderer",FACE_RENDERER,"material",m.name));}
    static final String FACE_RENDERER="Face";
    /** A texture-only mod: no section binds an IB or a vertex buffer of its own, and some section sets textures for the
     *  game's draws (ps-t slots, or GIMI's Resource\GIMI\... = ref ... with CommandList\GIMI\SetTextures). */
    /** The hashes the INI's TextureOverride sections name (lower case): which outfit the mod is for (Outfits.guess). */
    static Set<String> overrideHashes(File src,File chosen)throws Exception{Ini ini=new Ini(src,chosen);Set<String> out=new TreeSet<>();
        for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride"))continue;for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].equals("hash")){String h=lower(a[1]).trim();if(h.matches("[0-9a-f]{8}"))out.add(h);}}}
        return out;}
    static boolean textureOnly(Ini ini){boolean textures=false;
        for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride")&&!lower(s.name).startsWith("commandlist"))continue;
            for(String l:s.lines){String[] a=kv(l);if(a==null)continue;
                if((a[0].equals("ib")||a[0].matches("vb[0-9]+"))&&!unbound(a[1])&&lower(a[1]).replaceFirst("^ref\\s+","").startsWith("resource"))return false;
                if(a[0].matches("ps-t[0-9]+")||a[0].startsWith("resource\\gimi\\")||(a[0].equals("run")&&lower(a[1]).contains("settextures")))textures=true;}}
        return textures;}
    static final int MAX_ASSIGNMENTS=4096;
    private static final Pattern CONDITION_VAR=Pattern.compile("\\$[a-z_][a-z0-9_]*");
    private static boolean controlSection(String name){String n=lower(name);return n.startsWith("key")||n.equals("present")||n.equals("constants");}
    /** Only commands reached by model overrides/resources affect imported geometry. PC mouse/menu helpers do not. */
    private static Set<Section> conversionSections(Ini ini){Set<Section> out=new LinkedHashSet<>();
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")||lower(s.name).startsWith("resource"))conversionSections(ini,s,out);
        return out;}
    private static void conversionSections(Ini ini,Section s,Set<Section> out){if(!out.add(s))return;
        for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].equals("run")){Section t=ini.sections.get(lower(a[1].trim()));if(t!=null)conversionSections(ini,t,out);}}}
    private static String condition(String line){String a=lower(line);return a.startsWith("if ")?a.substring(3):a.startsWith("else if ")?a.substring(8):a.startsWith("elseif ")?a.substring(7):a.startsWith("elif ")?a.substring(5):null;}
    private static Set<String> allCondReadVars(Ini ini){
        Set<String> out=new HashSet<>();
        for(Section s:conversionSections(ini)){if(controlSection(s.name))continue;
            for(String l:s.lines){
                String c=condition(l);if(c!=null){Matcher m=CONDITION_VAR.matcher(c);while(m.find())out.add(m.group());}
                else{String[] a=kv(l);if(a!=null&&(a[0].equals("drawindexed")||texFxArgument(a[0]))){Matcher m=CONDITION_VAR.matcher(lower(a[1]));while(m.find())out.add(m.group());}}
            }}
        return out;
    }
    private static boolean isRenderEffectLine(Ini ini,Section s,String line,Set<String> condReadVars,Set<String> visited){
        String[] a=kv(line);if(a==null)return false;String k=a[0],v=a[1];
        if(binding(k)||k.equals("drawindexed")||k.equals("handling")||texFxArgument(k)
            ||k.startsWith("resource\\gimi\\")||(k.startsWith("resource")&&!k.startsWith("resource\\")))return true;
        if(lower(s.name).startsWith("resource")&&(k.equals("filename")||k.equals("type")||k.equals("stride")||k.equals("format")))return true;
        if(k.startsWith("$")&&condReadVars.contains(k))return true;
        if(k.equals("run")){
            if(nnFix(v)||orFix(v)||gimiSetTextures(v)||texFxComponent(v))return true;
            Section t=ini.sections.get(lower(v.trim()));
            if(t!=null)return sectionHasRenderEffect(ini,t,condReadVars,visited);
        }
        return false;
    }
    private static boolean sectionHasRenderEffect(Ini ini,Section s,Set<String> condReadVars,Set<String> visited){
        if(!visited.add(lower(s.name)))return false;
        for(String l:s.lines)if(isRenderEffectLine(ini,s,l,condReadVars,visited))return true;
        return false;
    }
    /** Variables an effectful if / else if of one section reads, with the CommandLists it runs (pure-UI/dead blocks ignored). */
    private static Set<String> sectionVars(Ini ini,Section s,Set<String> visited){return sectionVars(ini,s,visited,allCondReadVars(ini));}
    private static Set<String> sectionVars(Ini ini,Section s,Set<String> visited,Set<String> condReadVars){
        Set<String> out=new HashSet<>();if(!visited.add(lower(s.name)))return out;
        final class IfFrame{final Set<String> vars=new HashSet<>();boolean effectful;}
        Deque<IfFrame> stack=new ArrayDeque<>();Set<Integer> skip=ini.unmatched(s);
        for(int i=0;i<s.lines.size();i++){if(skip.contains(i))continue;String l=s.lines.get(i),a=lower(l);
            if(a.startsWith("if ")){IfFrame f=new IfFrame();Matcher m=CONDITION_VAR.matcher(a.substring(3));while(m.find())f.vars.add(m.group());stack.push(f);continue;}
            if(a.startsWith("else if ")||a.startsWith("elseif ")||a.startsWith("elif ")){
                int cut=a.startsWith("else if ")?8:a.startsWith("elseif ")?7:5;
                Matcher m=CONDITION_VAR.matcher(a.substring(cut));
                if(!stack.isEmpty()){while(m.find())stack.peek().vars.add(m.group());}else{while(m.find())out.add(m.group());}
                continue;
            }
            if(a.equals("else"))continue;
            if(a.equals("endif")){if(!stack.isEmpty()){IfFrame f=stack.pop();if(f.effectful)out.addAll(f.vars);}continue;}
            String[] kvp=kv(l);if(kvp==null)continue;
            boolean eff=false;
            if(kvp[0].equals("run")){
                Section t=ini.sections.get(lower(kvp[1].trim()));
                if(t!=null){Set<String> sub=sectionVars(ini,t,visited,condReadVars);out.addAll(sub);eff=!sub.isEmpty()||sectionHasRenderEffect(ini,t,condReadVars,new HashSet<>());}
                else eff=nnFix(kvp[1])||orFix(kvp[1])||gimiSetTextures(kvp[1])||texFxComponent(kvp[1]);
            }else eff=isRenderEffectLine(ini,s,l,condReadVars,new HashSet<>());
            if(eff)for(IfFrame f:stack)f.effectful=true;
        }
        while(!stack.isEmpty()){IfFrame f=stack.pop();if(f.effectful)out.addAll(f.vars);}
        return out;}
    /** Variables an effectful if / else if of a drawing, CommandList or Resource section reads: the only ones that can change what is drawn. */
    static List<String> conditionVars(Ini ini){
        Set<String> condRead=allCondReadVars(ini),used=new HashSet<>();
        for(Section s:conversionSections(ini))if(!controlSection(s.name))used.addAll(sectionVars(ini,s,new HashSet<>(),condRead));
        List<String> out=new ArrayList<>();for(String k:ini.vars.keySet())if(used.contains(k)&&ini.choices.containsKey(k))out.add(k);return out;}
    /** Equivalence-class value quotient: collapses provably indistinguishable values of a variable during enumeration
     *  (e.g. a 32-value switch where only 0, 1, and >=2 are tested) and expands them back into exact `when` predicates. */
    static final class ValueQuotient {
        final Map<String,List<Integer>> repChoices;
        final Map<String,Map<Integer,List<Integer>>> expand;
        final int collapsedValues;
        ValueQuotient(Map<String,List<Integer>> rc,Map<String,Map<Integer,List<Integer>>> ex,int collapsed){repChoices=rc;expand=ex;collapsedValues=collapsed;}
        List<Integer> expandValue(String var,int rep){
            Map<Integer,List<Integer>> m=expand.get(var);if(m==null)return Collections.singletonList(rep);
            List<Integer> cls=m.get(rep);return cls!=null?cls:Collections.singletonList(rep);
        }
        private static String stripOuterParens(String s){
            String t=s.trim();
            while(t.startsWith("!"))t=t.substring(1).trim();
            while(!t.isEmpty()){
                int open=0,close=0,minBal=0;
                for(int i=0;i<t.length();i++){char ch=t.charAt(i);if(ch=='(')open++;else if(ch==')')close++;minBal=Math.min(minBal,open-close);}
                if(open>close&&t.startsWith("(")){t=t.substring(1).trim();while(t.startsWith("!"))t=t.substring(1).trim();continue;}
                if(close>open&&t.endsWith(")")){t=t.substring(0,t.length()-1).trim();continue;}
                break;
            }
            return t;
        }
        static ValueQuotient identity(Map<String,List<Integer>> effChoices){return new ValueQuotient(new LinkedHashMap<>(effChoices),Collections.emptyMap(),0);}
        static ValueQuotient build(Ini ini,List<String> effVars,Map<String,Integer> effDefaults,Map<String,List<Integer>> effChoices,Set<String> bundleNames){
            Set<String> ineligible=new HashSet<>(bundleNames);
            Map<String,LinkedHashSet<String>> unaryAtoms=new HashMap<>();
            for(Section s:conversionSections(ini)){
                if(controlSection(s.name))continue;
                for(String l:s.lines){
                    String c=condition(l);
                    if(c!=null){
                        boolean hasArith=c.indexOf('+')>=0||c.indexOf('-')>=0||c.indexOf('*')>=0||c.indexOf('/')>=0||c.indexOf('%')>=0;
                        String[] parts=c.split("\\|\\||&&");
                        for(String rawAtom:parts){
                            String t=stripOuterParens(rawAtom);if(t.isEmpty())continue;
                            Set<String> vs=new HashSet<>();Matcher m=CONDITION_VAR.matcher(t);while(m.find())vs.add(m.group());
                            if(vs.isEmpty())continue;
                            if(vs.size()>1||t.contains("draw_type")||t.contains("rt_width")||t.contains("rt_height")||t.contains("window_width")||t.contains("window_height")||t.contains("res_width")||t.contains("res_height")||t.contains("cursor_")||t.contains("time")){
                                ineligible.addAll(vs);continue;
                            }
                            String v=vs.iterator().next();
                            int bal=0;boolean ok=true;for(int i=0;i<t.length();i++){char ch=t.charAt(i);if(ch=='(')bal++;else if(ch==')'){bal--;if(bal<0){ok=false;break;}}}
                            if(!ok||bal!=0||(hasArith&&parts.length>1&&!rawAtom.trim().equals(t)))ineligible.add(v);
                            else unaryAtoms.computeIfAbsent(v,x->new LinkedHashSet<>()).add(t);
                        }
                    }else{
                        String[] a=kv(l);if(a==null)continue;
                        if(a[0].startsWith("$")){ineligible.add(a[0]);Matcher m=CONDITION_VAR.matcher(lower(a[1]));while(m.find())ineligible.add(m.group());}
                        if(a[0].equals("drawindexed")||texFxArgument(a[0])){
                            Matcher m=CONDITION_VAR.matcher(lower(a[1]));while(m.find())ineligible.add(m.group());
                        }
                    }
                }
            }
            Map<String,List<Integer>> repChoices=new LinkedHashMap<>(effChoices);
            Map<String,Map<Integer,List<Integer>>> expand=new LinkedHashMap<>();
            int collapsed=0;
            for(String v:effVars){
                List<Integer> vals=effChoices.get(v);if(vals==null||vals.size()<=2||ineligible.contains(v))continue;
                Set<String> atoms=unaryAtoms.get(v);if(atoms==null||atoms.isEmpty())continue;
                Integer def=effDefaults.get(v);
                Map<String,List<Integer>> buckets=new LinkedHashMap<>();boolean ok=true;
                Map<String,Integer> probe=new HashMap<>(ini.vars);
                for(int x:vals){
                    probe.put(v,x);StringBuilder sig=new StringBuilder(atoms.size());
                    for(String atom:atoms){
                        try{sig.append(new Expr(atom,probe).eval()!=0?'1':'0');}catch(RuntimeException ex){ok=false;break;}
                    }
                    if(!ok)break;
                    buckets.computeIfAbsent(sig.toString(),k->new ArrayList<>()).add(x);
                }
                if(!ok||buckets.size()>=vals.size())continue;
                List<Integer> reps=new ArrayList<>(buckets.size());Map<Integer,List<Integer>> exMap=new LinkedHashMap<>();
                for(List<Integer> cls:buckets.values()){int rep=(def!=null&&cls.contains(def))?def:cls.get(0);reps.add(rep);exMap.put(rep,cls);}
                repChoices.put(v,reps);expand.put(v,exMap);collapsed+=(vals.size()-reps.size());
            }
            return new ValueQuotient(repChoices,expand,collapsed);
        }
    }
    /**
     * The variables in groups that change what is drawn independently of each other: variables read by one section
     * (with its CommandLists) belong together, so do those of the sections drawing one IB hash, and those of a section that
     * binds vertex streams or of a Resource section go with every section using them. Each group is enumerated on its own
     * with the others at their initial values, so the limit applies per group, not to the whole mod.
     */
    /** A coupled [Key*] cycle section whose variables only ever change together across presets (e.g. Odette's KeySwap7). */
    static final class KeyBundle {
        final String name,section;
        final List<String> members;
        final List<List<Integer>> presets;
        final int defaultIndex;
        KeyBundle(String n,String sec,List<String> m,List<List<Integer>> p,int d){name=n;section=sec;members=m;presets=p;defaultIndex=d;}
    }
    static Map<String,KeyBundle> detectKeyBundles(Ini ini,List<String> condVars){
        Set<String> condSet=new HashSet<>(condVars);
        Map<String,Integer> keyWriters=new HashMap<>();
        Set<String> otherWriters=new HashSet<>();
        for(Section s:ini.sections.values()){
            String n=lower(s.name);
            if(n.startsWith("key")){
                Set<String> inThisKey=new HashSet<>();
                for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].startsWith("$")&&ini.vars.containsKey(a[0]))inThisKey.add(a[0]);}
                for(String v:inThisKey)keyWriters.put(v,keyWriters.getOrDefault(v,0)+1);
            }else if(!n.equals("constants")&&!n.equals("persist")){
                for(String l:s.lines){String t=l.replaceFirst("(?i)^(?:pre|post)\\s+","").trim();String[] a=kv(t);
                    if(a!=null&&a[0].startsWith("$")&&ini.vars.containsKey(a[0]))otherWriters.add(a[0]);}
            }
        }
        Map<String,KeyBundle> out=new LinkedHashMap<>();
        Set<String> usedNames=new HashSet<>(ini.vars.keySet());
        for(Section s:ini.sections.values()){
            if(!lower(s.name).startsWith("key"))continue;
            String type="";LinkedHashMap<String,List<Integer>> varRows=new LinkedHashMap<>();
            for(String l:s.lines){String[] a=kv(l);if(a==null)continue;
                if(a[0].equals("type")&&type.isEmpty())type=lower(a[1]);
                else if(a[0].startsWith("$")&&ini.vars.containsKey(a[0])&&!varRows.containsKey(a[0])){
                    if(!a[1].matches("-?\\d+(?:\\s*,\\s*-?\\d+)+"))continue;
                    List<Integer> vals=new ArrayList<>();
                    for(String tok:a[1].split(","))vals.add(Integer.parseInt(tok.trim()));
                    varRows.put(a[0],vals);
                }
            }
            if(!type.equals("cycle")||varRows.size()<2)continue;
            int len=-1;boolean ok=true,touchesCond=false;
            for(Map.Entry<String,List<Integer>> e:varRows.entrySet()){
                if(len<0)len=e.getValue().size();
                if(e.getValue().size()!=len||len<2||len>64){ok=false;break;}
                if(keyWriters.getOrDefault(e.getKey(),0)!=1||otherWriters.contains(e.getKey())){ok=false;break;}
                if(condSet.contains(e.getKey()))touchesCond=true;
            }
            if(!ok||!touchesCond)continue;
            List<String> members=new ArrayList<>(varRows.keySet());
            List<List<Integer>> presets=new ArrayList<>();
            int defIdx=-1;
            for(int i=0;i<len;i++){
                List<Integer> row=new ArrayList<>(members.size());boolean isDef=true;
                for(String m:members){int v=varRows.get(m).get(i);row.add(v);if(v!=ini.vars.get(m))isDef=false;}
                presets.add(row);
                if(isDef&&defIdx<0)defIdx=i;
            }
            if(defIdx<0)continue;
            String base="$"+lower(s.name).replaceAll("[^a-z0-9_]","_");
            String vname=base;for(int n=2;usedNames.contains(vname);n++)vname=base+"_"+n;
            usedNames.add(vname);
            out.put(vname,new KeyBundle(vname,s.name,members,presets,defIdx));
        }
        return out;
    }
    /** Find variables that are ever assigned outside [Constants]/[Persist] (in [Key*], [Present], or [CommandList*]). */
    static Set<String> writtenVariables(Ini ini){
        Set<String> out=new HashSet<>();
        for(Section s:ini.sections.values()){String n=lower(s.name);if(n.equals("constants")||n.equals("persist"))continue;
            for(String l:s.lines){String t=l.replaceFirst("(?i)^(?:pre|post)\\s+","").trim();String[] a=kv(t);
                if(a!=null&&a[0].startsWith("$")&&ini.vars.containsKey(a[0]))out.add(a[0]);}}
        return out;
    }
    /** Detect synchronized fan-out assignments in [Present] (e.g. if $ctrl == 0 -> $a=0,$b=0; elif $ctrl == 1 -> $a=1,$b=1)
     *  whose target variables are only ever written inside [Present]. */
    static Map<String,KeyBundle> detectPresentBundles(Ini ini,Collection<String> effVars,Set<String> existingBundles){
        Section present=ini.sections.get("present");if(present==null)return Collections.emptyMap();
        Set<String> effSet=new HashSet<>(effVars);
        Set<String> nonPresentWriters=new HashSet<>();
        for(Section s:ini.sections.values()){String n=lower(s.name);if(n.equals("constants")||n.equals("persist")||n.equals("present"))continue;
            for(String l:s.lines){String t=l.replaceFirst("(?i)^(?:pre|post)\\s+","").trim();String[] a=kv(t);
                if(a!=null&&a[0].startsWith("$")&&ini.vars.containsKey(a[0]))nonPresentWriters.add(a[0]);}}
        Map<String,KeyBundle> out=new LinkedHashMap<>();
        Pattern eqPat=Pattern.compile("^(\\$[a-z_][a-z0-9_]*)\\s*==\\s*(-?\\d+)$");
        int i=0;List<String> lines=present.lines;
        while(i<lines.size()){
            String a=lower(lines.get(i));
            if(!a.startsWith("if ")){i++;continue;}
            Matcher m0=eqPat.matcher(a.substring(3).trim());
            if(!m0.matches()){i++;continue;}
            String ctrl=m0.group(1);
            List<Map<String,Integer>> branches=new ArrayList<>();
            boolean ok=true;int depth=1,j=i+1;
            Map<String,Integer> cur=new LinkedHashMap<>();
            while(j<lines.size()&&depth>0){
                String low=lower(lines.get(j));
                if(low.startsWith("if ")){ok=false;depth++;j++;continue;}
                if(low.equals("endif")){depth--;if(depth==0)branches.add(cur);j++;continue;}
                if(depth==1&&(low.startsWith("elif ")||low.startsWith("elseif ")||low.startsWith("else if "))){
                    branches.add(cur);cur=new LinkedHashMap<>();
                    int cut=low.startsWith("else if ")?8:low.startsWith("elseif ")?7:5;
                    Matcher mk=eqPat.matcher(low.substring(cut).trim());
                    if(!mk.matches()||!mk.group(1).equals(ctrl))ok=false;
                    j++;continue;
                }
                if(depth==1&&low.equals("else")){ok=false;j++;continue;}
                if(depth==1&&ok){
                    String t=lines.get(j).replaceFirst("(?i)^(?:pre|post)\\s+","").trim();String[] kvp=kv(t);
                    if(kvp!=null&&kvp[0].startsWith("$")&&kvp[1].matches("-?\\d+")&&ini.vars.containsKey(kvp[0]))cur.put(kvp[0],Integer.parseInt(kvp[1]));
                    else ok=false;
                }
                j++;
            }
            i=j;
            if(!ok||branches.size()<2)continue;
            Set<String> membersSet=new LinkedHashSet<>(branches.get(0).keySet());
            for(Map<String,Integer> br:branches)if(!br.keySet().equals(membersSet)){ok=false;break;}
            if(!ok)continue;
            List<String> members=new ArrayList<>();
            for(String mem:membersSet)if(effSet.contains(mem)&&!nonPresentWriters.contains(mem))members.add(mem);
            if(members.size()<2)continue;
            List<List<Integer>> presets=new ArrayList<>();int defIdx=-1;
            for(int b=0;b<branches.size();b++){
                List<Integer> row=new ArrayList<>(members.size());boolean isDef=true;
                for(String mem:members){int v=branches.get(b).get(mem);row.add(v);if(v!=ini.vars.get(mem))isDef=false;}
                presets.add(row);if(isDef&&defIdx<0)defIdx=b;
            }
            if(defIdx<0)continue;
            if(existingBundles.contains(ctrl)||out.containsKey(ctrl)||effSet.contains(ctrl))continue;
            out.put(ctrl,new KeyBundle(ctrl,"Present:"+ctrl,members,presets,defIdx));
        }
        return out;
    }
    static Map<String,Integer> expandBundles(Map<String,Integer> virt,Ini ini,Map<String,KeyBundle> bundles){
        if(bundles.isEmpty())return virt;
        Map<String,Integer> out=new LinkedHashMap<>(ini.vars);
        for(Map.Entry<String,Integer> e:virt.entrySet()){
            KeyBundle b=bundles.get(e.getKey());
            if(b!=null){List<Integer> row=b.presets.get(e.getValue());for(int i=0;i<b.members.size();i++)out.put(b.members.get(i),row.get(i));}
            else if(ini.vars.containsKey(e.getKey()))out.put(e.getKey(),e.getValue());
        }
        return out;
    }
    private static Map<String,Object> bundlesJson(Map<String,KeyBundle> bundles,Collection<String> shown){
        Map<String,Object> out=new LinkedHashMap<>();
        for(KeyBundle b:bundles.values()){if(shown!=null&&!shown.contains(b.name))continue;
            List<Object> ps=new ArrayList<>();for(List<Integer> row:b.presets)ps.add(new ArrayList<Object>(row));
            out.put(b.name,Json.of("members",new ArrayList<Object>(b.members),"presets",ps));}
        return out;
    }
    static List<List<Integer>> groupVars(Ini ini,List<String> names){return groupVarsMapped(ini,names,Collections.emptyMap());}
    static List<List<Integer>> groupVarsMapped(Ini ini,List<String> names,Map<String,String> memberToBundle){
        int[] up=new int[names.size()];for(int i=0;i<up.length;i++)up[i]=i;
        java.util.function.IntUnaryOperator root=x->{while(up[x]!=x){up[x]=up[up[x]];x=up[x];}return x;};
        java.util.function.Consumer<Collection<String>> join=vs->{int first=-1;for(String raw:vs){String v=memberToBundle.getOrDefault(raw,raw);int k=names.indexOf(v);if(k<0)continue;if(first<0)first=k;else up[root.applyAsInt(k)]=root.applyAsInt(first);}};
        Map<String,Set<String>> byHash=new HashMap<>(),resources=new HashMap<>();List<Set<String>> providers=new ArrayList<>();Map<Section,Set<String>> own=new LinkedHashMap<>();
        for(Section s:conversionSections(ini)){if(controlSection(s.name))continue;Set<String> vs=sectionVars(ini,s,new HashSet<>());own.put(s,vs);join.accept(vs);if(vs.isEmpty())continue;
            String hash="";boolean draws=false,binds=false;for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("hash"))hash=lower(a[1]);if(a[0].equals("drawindexed"))draws=true;if(a[0].matches("vb[0-9]+"))binds=true;}
            boolean child=false;for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].equals("ib"))child=true;}
            if(!hash.isEmpty()&&!child)byHash.computeIfAbsent(hash,k->new HashSet<>()).addAll(vs);
            if(lower(s.name).startsWith("resource"))resources.put(lower(s.name),vs);
            else if(lower(s.name).startsWith("textureoverride")&&binds&&!draws)providers.add(vs);}
        // Sections of one IB hash draw their own parts; only the hash-level section (no ib of its own, e.g. drawindexed =
        // auto) reaches all of them, so its variables join each of theirs.
        for(Section s:own.keySet()){String hash="";boolean child=false;for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("hash"))hash=lower(a[1]);if(a[0].equals("ib"))child=true;}
            Set<String> parent=byHash.get(hash);if(!child||parent==null||parent.isEmpty())continue;Set<String> both=new HashSet<>(parent);both.addAll(own.get(s));join.accept(both);}
        // Vertex streams bound by a section without draws can reach any draw: their variables join every section's.
        // A Resource section's variables join those of the sections that name it.
        for(Map.Entry<Section,Set<String>> e:own.entrySet()){Set<String> both=new HashSet<>(e.getValue());
            for(Set<String> vs:providers)both.addAll(vs);
            for(String l:e.getKey().lines){String low=lower(l);for(Map.Entry<String,Set<String>> r:resources.entrySet())if(low.contains(r.getKey()))both.addAll(r.getValue());}
            if(!e.getValue().isEmpty()||both.size()>e.getValue().size())join.accept(both);}
        Map<Integer,List<Integer>> groups=new LinkedHashMap<>();for(int i=0;i<names.size();i++)groups.computeIfAbsent(root.applyAsInt(i),k->new ArrayList<>()).add(i);
        return new ArrayList<>(groups.values());}
    /** Linear-time iterative cube merging for compact DNF `when` clauses: each cube maps var -> allowed values (missing var = wildcard). */
    static List<Map<String,TreeSet<Integer>>> mergeCubes(List<Map<String,TreeSet<Integer>>> input,Map<String,List<Integer>> fullChoices){
        List<Map<String,TreeSet<Integer>>> cubes=new ArrayList<>(input.size());
        Set<String> seen=new HashSet<>();
        for(Map<String,TreeSet<Integer>> raw:input){
            Map<String,TreeSet<Integer>> norm=new LinkedHashMap<>();
            for(Map.Entry<String,TreeSet<Integer>> e:raw.entrySet()){
                List<Integer> full=fullChoices.get(e.getKey());
                if(full==null||e.getValue().size()<full.size())norm.put(e.getKey(),new TreeSet<>(e.getValue()));
            }
            if(norm.isEmpty())return Collections.singletonList(new LinkedHashMap<>());
            String sig=cubeKey(norm);if(seen.add(sig))cubes.add(norm);
        }
        for(int pass=0;pass<24;pass++){
            boolean changed=false;
            // Group by exact keySet, then for each key v group by all other keys to merge differing-in-1-var cubes in O(N*k).
            Map<Set<String>,List<Map<String,TreeSet<Integer>>>> byKeys=new LinkedHashMap<>();
            for(Map<String,TreeSet<Integer>> c:cubes)byKeys.computeIfAbsent(c.keySet(),k->new ArrayList<>()).add(c);
            List<Map<String,TreeSet<Integer>>> next=new ArrayList<>(cubes.size());
            Set<String> nextSeen=new HashSet<>();
            for(Map.Entry<Set<String>,List<Map<String,TreeSet<Integer>>>> ke:byKeys.entrySet()){
                List<Map<String,TreeSet<Integer>>> group=ke.getValue();
                if(group.size()<2){for(Map<String,TreeSet<Integer>> c:group)if(nextSeen.add(cubeKey(c)))next.add(c);continue;}
                List<String> keys=new ArrayList<>(ke.getKey());Collections.sort(keys);
                for(String v:keys){
                    Map<String,List<Map<String,TreeSet<Integer>>>> buckets=new LinkedHashMap<>();
                    for(Map<String,TreeSet<Integer>> c:group){
                        if(!c.containsKey(v)){buckets.computeIfAbsent("\0"+cubeKey(c),x->new ArrayList<>()).add(c);continue;}
                        StringBuilder sb=new StringBuilder();
                        for(String ok:keys){if(ok.equals(v))continue;sb.append(ok).append('=').append(c.get(ok)).append(';');}
                        buckets.computeIfAbsent(sb.toString(),x->new ArrayList<>()).add(c);
                    }
                    List<Map<String,TreeSet<Integer>>> merged=new ArrayList<>(buckets.size());
                    for(List<Map<String,TreeSet<Integer>>> b:buckets.values()){
                        if(b.size()==1){merged.add(b.get(0));continue;}
                        changed=true;
                        Map<String,TreeSet<Integer>> comb=new LinkedHashMap<>();
                        for(String ok:keys){if(!ok.equals(v)&&b.get(0).containsKey(ok))comb.put(ok,new TreeSet<>(b.get(0).get(ok)));}
                        TreeSet<Integer> u=new TreeSet<>();
                        for(Map<String,TreeSet<Integer>> c:b)u.addAll(c.get(v));
                        List<Integer> full=fullChoices.get(v);
                        if(full==null||u.size()<full.size())comb.put(v,u);
                        if(comb.isEmpty())return Collections.singletonList(new LinkedHashMap<>());
                        merged.add(comb);
                    }
                    group=merged;
                }
                for(Map<String,TreeSet<Integer>> c:group)if(nextSeen.add(cubeKey(c)))next.add(c);
            }
            cubes=next;
            if(!changed)break;
        }
        // Remove subsumed cubes when list is moderate in size.
        if(cubes.size()>1&&cubes.size()<=512){
            boolean[] drop=new boolean[cubes.size()];
            for(int i=0;i<cubes.size();i++){if(drop[i])continue;
                Map<String,TreeSet<Integer>> a=cubes.get(i);
                for(int j=0;j<cubes.size();j++){if(i==j||drop[j])continue;
                    Map<String,TreeSet<Integer>> b=cubes.get(j);
                    if(cubeSubsumes(a,b))drop[j]=true;
                }
            }
            List<Map<String,TreeSet<Integer>>> kept=new ArrayList<>();
            for(int i=0;i<cubes.size();i++)if(!drop[i])kept.add(cubes.get(i));
            cubes=kept;
        }
        return cubes;
    }
    private static String cubeKey(Map<String,TreeSet<Integer>> c){
        List<String> ks=new ArrayList<>(c.keySet());Collections.sort(ks);
        StringBuilder sb=new StringBuilder();for(String k:ks)sb.append(k).append('=').append(c.get(k)).append(';');return sb.toString();
    }
    private static boolean cubeSubsumes(Map<String,TreeSet<Integer>> a,Map<String,TreeSet<Integer>> b){
        if(!b.keySet().containsAll(a.keySet()))return false;
        for(Map.Entry<String,TreeSet<Integer>> e:a.entrySet())if(!e.getValue().containsAll(b.get(e.getKey())))return false;
        return true;
    }
    private static void expandCubeTuples(Map<String,TreeSet<Integer>> cube,List<String> vars,Map<String,List<Integer>> fullChoices,int depth,int[] cur,LinkedHashSet<List<Integer>> out,int limit){
        if(out.size()>limit)return;
        if(depth==vars.size()){List<Integer> row=new ArrayList<>(vars.size());for(int x:cur)row.add(x);out.add(row);return;}
        String v=vars.get(depth);Collection<Integer> vals=cube.containsKey(v)?cube.get(v):fullChoices.get(v);
        for(int x:vals){cur[depth]=x;expandCubeTuples(cube,vars,fullChoices,depth+1,cur,out,limit);if(out.size()>limit)return;}
    }
    /** Encode merged cubes into compact `when` JSON: standard `allow` for <=64 tuples (100% legacy-compatible),
     *  `deny` when negated is tiny, or compact DNF `clauses` when allow exceeds 64 tuples. Returns null for always-on. */
    static Map<String,Object> cubesToWhen(List<Map<String,TreeSet<Integer>>> cubes,List<String> varOrder,Map<String,List<Integer>> fullChoices,Set<String> shown,boolean forceAllow){
        for(Map<String,TreeSet<Integer>> c:cubes)if(c.isEmpty())return null;
        Set<String> usedSet=new LinkedHashSet<>();
        for(String v:varOrder)for(Map<String,TreeSet<Integer>> c:cubes)if(c.containsKey(v)){usedSet.add(v);break;}
        for(Map<String,TreeSet<Integer>> c:cubes)usedSet.addAll(c.keySet());
        if(usedSet.isEmpty())return null;
        List<String> vars=new ArrayList<>(usedSet);
        shown.addAll(vars);
        // Fast check for small standard allow (<=64 tuples, or when forceAllow is required e.g. replaceWhen).
        int allowLimit=forceAllow?MAX_ASSIGNMENTS:64;
        long estSum=0;
        for(Map<String,TreeSet<Integer>> c:cubes){
            long p=1;for(String v:vars){p*=c.containsKey(v)?c.get(v).size():fullChoices.get(v).size();if(p>allowLimit+1)break;}
            estSum+=p;if(estSum>allowLimit*4L)break;
        }
        if(forceAllow||estSum<=allowLimit*4L){
            LinkedHashSet<List<Integer>> expanded=new LinkedHashSet<>();
            int[] cur=new int[vars.size()];
            for(Map<String,TreeSet<Integer>> c:cubes){expandCubeTuples(c,vars,fullChoices,0,cur,expanded,allowLimit);if(expanded.size()>allowLimit)break;}
            if(expanded.size()<=allowLimit){
                return Json.of("vars",new ArrayList<Object>(vars),"allow",new ArrayList<Object>(expanded));
            }
        }
        // Check tiny complement `deny` (only if full domain is <=4096).
        long fullProd=1;for(String v:vars){fullProd*=fullChoices.get(v).size();if(fullProd>MAX_ASSIGNMENTS)break;}
        if(fullProd<=MAX_ASSIGNMENTS){
            LinkedHashSet<List<Integer>> expanded=new LinkedHashSet<>();
            int[] cur=new int[vars.size()];
            for(Map<String,TreeSet<Integer>> c:cubes)expandCubeTuples(c,vars,fullChoices,0,cur,expanded,MAX_ASSIGNMENTS);
            long denyCount=fullProd-expanded.size();
            if(denyCount==0)return null;
            if(denyCount<=64&&denyCount<cubes.size()){
                List<Object> deny=new ArrayList<>((int)denyCount);
                for(int i=0;i<(int)fullProd;i++){
                    List<Integer> row=new ArrayList<>(vars.size());int rem=i;
                    for(int k=vars.size()-1;k>=0;k--){List<Integer> vals=fullChoices.get(vars.get(k));row.add(0,vals.get(rem%vals.size()));rem/=vals.size();}
                    if(!expanded.contains(row))deny.add(row);
                }
                return Json.of("vars",new ArrayList<Object>(vars),"deny",deny);
            }
        }
        // Compact DNF clauses (each clause maps var -> sorted list of allowed values).
        if(cubes.size()<=512){
            List<Object> clauseList=new ArrayList<>(cubes.size());
            for(Map<String,TreeSet<Integer>> c:cubes){
                Map<String,Object> co=new LinkedHashMap<>();
                for(String v:vars)if(c.containsKey(v))co.put(v,new ArrayList<Object>(c.get(v)));
                clauseList.add(co);
            }
            return Json.of("clauses",clauseList);
        }
        // Final fallback to full allow/deny if domain <= MAX_ASSIGNMENTS.
        check(fullProd<=MAX_ASSIGNMENTS,"绘制条件过于复杂，无法压缩至 512 条子句或 4096 组取值");
        LinkedHashSet<List<Integer>> expanded=new LinkedHashSet<>();
        int[] cur=new int[vars.size()];
        for(Map<String,TreeSet<Integer>> c:cubes)expandCubeTuples(c,vars,fullChoices,0,cur,expanded,MAX_ASSIGNMENTS);
        return Json.of("vars",new ArrayList<Object>(vars),"allow",new ArrayList<Object>(expanded));
    }
    /** Branch-scoped, guard-aware per-draw dependency analysis with per-site DNF clause union:
     *  - Keeps bindingDeps scoped per if/elif/else branch so sibling outfits never pollute each other.
     *  - Uses path guards during DFS enumeration (over ValueQuotient representatives) to turn outfit x toggle Cartesian
     *    products from multiplication into addition.
     *  - Computes exact per-site cubes and merges their union into compact `when` clauses/allow/deny. */
    static final class PerDrawPlan {
        static final class Guard {
            final String expr;final boolean expectTrue;final Set<String> effDeps;
            Guard(String e,boolean t,Set<String> d){expr=e;expectTrue=t;effDeps=d;}
        }
        static final class SiteSpec {
            final String siteKey;final List<String> vars;final int[] validRuns;
            SiteSpec(String sk,List<String> vs,int[] vr){siteKey=sk;vars=vs;validRuns=vr;}
        }
        static final class BranchFrame {
            final Set<String> condVars=new LinkedHashSet<>();
            final Map<String,Set<String>> preBindings;
            final Map<String,Set<String>> mergedBindings=new LinkedHashMap<>();
            final List<String> prevGuards=new ArrayList<>();
            String curGuard;boolean hasElse;
            BranchFrame(Map<String,Set<String>> pre,String guard){preBindings=copyBindings(pre);curGuard=guard;}
        }
        final Map<String,List<SiteSpec>> siteSpecsBySite=new LinkedHashMap<>();
        final List<Map<String,Integer>> runs=new ArrayList<>();
        final List<String> effVars;
        final Map<String,List<Integer>> fullChoices;
        final Map<String,Integer> defaults;
        final ValueQuotient quotient;
        final boolean feasible;
        final int patternCount,prunedBranches;
        private PerDrawPlan(List<String> ev,Map<String,Integer> def,Map<String,List<Integer>> ch,ValueQuotient q,boolean ok,int patterns,int pruned){
            effVars=ev;defaults=def;fullChoices=ch;quotient=q;feasible=ok;patternCount=patterns;prunedBranches=pruned;
        }
        private static Map<String,Set<String>> copyBindings(Map<String,Set<String>> src){
            Map<String,Set<String>> out=new LinkedHashMap<>(src.size());
            for(Map.Entry<String,Set<String>> e:src.entrySet())out.put(e.getKey(),new LinkedHashSet<>(e.getValue()));
            return out;
        }
        private static void mergeBindingsInto(Map<String,Set<String>> dst,Map<String,Set<String>> src){
            for(Map.Entry<String,Set<String>> e:src.entrySet())dst.computeIfAbsent(e.getKey(),k->new LinkedHashSet<>()).addAll(e.getValue());
        }
        private static Set<String> extractOwners(String text,Map<String,String> m2b,Set<String> effSet){
            Set<String> out=new LinkedHashSet<>();Matcher m=CONDITION_VAR.matcher(lower(text));
            while(m.find()){String v=m2b.getOrDefault(m.group(),m.group());if(effSet.contains(v))out.add(v);}
            return out;
        }
        private static Guard parseGuard(Ini ini,String expr,boolean expectTrue,Map<String,String> m2b,Set<String> effSet,Set<String> renderWritten){
            if(expr==null||expr.trim().isEmpty())return null;
            String low=lower(expr);
            if(low.contains("draw_type")||low.contains("rt_width")||low.contains("rt_height")||low.contains("window_width")||low.contains("window_height")||low.contains("res_width")||low.contains("res_height")||low.contains("cursor_")||low.contains("time"))return null;
            Set<String> effDeps=new LinkedHashSet<>();
            Matcher m=CONDITION_VAR.matcher(low);
            while(m.find()){
                String raw=m.group();if(renderWritten.contains(raw))return null;
                String owner=m2b.getOrDefault(raw,raw);
                if(effSet.contains(owner))effDeps.add(owner);
                else if(!ini.vars.containsKey(raw))return null;
            }
            try{new Expr(expr,ini.vars).eval();}catch(RuntimeException ex){return null;}
            return new Guard(expr,expectTrue,effDeps);
        }
        private static List<Guard> activeGuards(Ini ini,Deque<BranchFrame> stack,Map<String,String> m2b,Set<String> effSet,Set<String> renderWritten){
            List<Guard> out=new ArrayList<>();
            List<BranchFrame> frames=new ArrayList<>(stack);Collections.reverse(frames);
            for(BranchFrame f:frames){
                for(String pg:f.prevGuards){Guard g=parseGuard(ini,pg,false,m2b,effSet,renderWritten);if(g!=null)out.add(g);}
                if(f.curGuard!=null){Guard g=parseGuard(ini,f.curGuard,true,m2b,effSet,renderWritten);if(g!=null)out.add(g);}
            }
            return out;
        }
        private static void scanSection(Ini ini,Section s,String sitePrefix,Map<String,String> m2b,Set<String> effSet,Set<String> globalDeps,
                Set<String> renderWritten,Deque<BranchFrame> branchStack,Map<String,Set<String>> bindingDeps,
                List<Object[]> rawSites,int depth){
            if(depth>=16)return;
            Set<Integer> skip=ini.unmatched(s);String secKey=lower(s.name);
            for(int i=0;i<s.lines.size();i++){if(skip.contains(i))continue;String l=s.lines.get(i),a=lower(l);
                if(a.startsWith("if ")){
                    String expr=l.substring(3).trim();
                    BranchFrame bf=new BranchFrame(bindingDeps,expr);bf.condVars.addAll(extractOwners(expr,m2b,effSet));
                    branchStack.push(bf);continue;
                }
                if(a.startsWith("else if ")||a.startsWith("elseif ")||a.startsWith("elif ")){
                    int cut=a.startsWith("else if ")?8:a.startsWith("elseif ")?7:5;
                    String expr=l.substring(cut).trim();
                    if(!branchStack.isEmpty()){
                        BranchFrame bf=branchStack.peek();
                        mergeBindingsInto(bf.mergedBindings,bindingDeps);
                        bindingDeps.clear();bindingDeps.putAll(copyBindings(bf.preBindings));
                        if(bf.curGuard!=null)bf.prevGuards.add(bf.curGuard);
                        bf.curGuard=expr;bf.condVars.addAll(extractOwners(expr,m2b,effSet));
                    }
                    continue;
                }
                if(a.equals("else")){
                    if(!branchStack.isEmpty()){
                        BranchFrame bf=branchStack.peek();
                        mergeBindingsInto(bf.mergedBindings,bindingDeps);
                        bindingDeps.clear();bindingDeps.putAll(copyBindings(bf.preBindings));
                        if(bf.curGuard!=null)bf.prevGuards.add(bf.curGuard);
                        bf.curGuard=null;bf.hasElse=true;
                    }
                    continue;
                }
                if(a.equals("endif")){
                    if(!branchStack.isEmpty()){
                        BranchFrame bf=branchStack.pop();
                        mergeBindingsInto(bf.mergedBindings,bindingDeps);
                        if(!bf.hasElse)mergeBindingsInto(bf.mergedBindings,bf.preBindings);
                        bindingDeps.clear();bindingDeps.putAll(bf.mergedBindings);
                    }
                    continue;
                }
                String[] kvp=kv(l);if(kvp==null)continue;String k=kvp[0],v=kvp[1];
                Set<String> cur=new LinkedHashSet<>();for(BranchFrame bf:branchStack)cur.addAll(bf.condVars);
                if(binding(k)||k.startsWith("resource\\gimi\\")||(k.startsWith("resource")&&!k.startsWith("resource\\"))||texFxArgument(k)){
                    String bkey=k.startsWith("resource\\gimi\\")?("gimi:"+k.substring(14)):(k.startsWith("resource")&&!k.startsWith("resource\\")?"custom-res:"+k:k);
                    Set<String> d=new LinkedHashSet<>(cur);
                    String clean=lower(v.replaceFirst("(?i)^(?:ref|reference|copy|copy_desc)\\s+","").trim());
                    Set<String> refd=bindingDeps.get("custom-res:"+clean);if(refd!=null)d.addAll(refd);
                    bindingDeps.put(bkey,d);
                }else if(k.equals("run")){
                    Section t=ini.sections.get(lower(v.trim()));
                    if(t!=null)scanSection(ini,t,sitePrefix+">"+secKey+":"+i,m2b,effSet,globalDeps,renderWritten,branchStack,bindingDeps,rawSites,depth+1);
                    else if(nnFix(v)||orFix(v)||gimiSetTextures(v)){
                        if(!cur.isEmpty())bindingDeps.computeIfAbsent("tex-fix",x->new LinkedHashSet<>()).addAll(cur);
                    }else if(texFxComponent(v)){
                        Set<String> d=new LinkedHashSet<>(globalDeps);d.addAll(cur);
                        for(Set<String> bd:bindingDeps.values())d.addAll(bd);
                        rawSites.add(new Object[]{sitePrefix+"|"+secKey+":"+i,d,activeGuards(ini,branchStack,m2b,effSet,renderWritten)});
                    }
                }else if(k.equals("drawindexed")){
                    Set<String> d=new LinkedHashSet<>(globalDeps);d.addAll(cur);d.addAll(extractOwners(v,m2b,effSet));
                    for(Set<String> bd:bindingDeps.values())d.addAll(bd);
                    rawSites.add(new Object[]{sitePrefix+"|"+secKey+":"+i,d,activeGuards(ini,branchStack,m2b,effSet,renderWritten)});
                }
            }
        }
        static PerDrawPlan build(Ini ini,List<String> effVars,Map<String,Integer> defaults,Map<String,List<Integer>> fullChoices,
                Map<String,String> m2b,Map<String,KeyBundle> bundles,ValueQuotient quotient){
            Set<String> effSet=new HashSet<>(effVars);
            Set<String> globalDeps=new LinkedHashSet<>(),renderWritten=new HashSet<>();
            Map<String,Set<String>> hashAutoDeps=new HashMap<>();
            for(Section s:conversionSections(ini)){String n=lower(s.name);if(controlSection(n))continue;
                for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].startsWith("$"))renderWritten.add(a[0]);}
                Set<String> sv=new LinkedHashSet<>();for(String v:sectionVars(ini,s,new HashSet<>())){String o=m2b.getOrDefault(v,v);if(effSet.contains(o))sv.add(o);}
                if(sv.isEmpty())continue;
                if(n.startsWith("resource")){globalDeps.addAll(sv);continue;}
                if(n.startsWith("textureoverride")){
                    String h="";boolean draws=false,binds=false,hasIb=false,hasThis=false;
                    for(String l:s.lines){String[] a=kv(l);if(a==null)continue;
                        if(a[0].equals("hash"))h=lower(a[1]);if(a[0].equals("drawindexed"))draws=true;
                        if(a[0].matches("vb[0-9]+"))binds=true;if(a[0].equals("ib"))hasIb=true;if(a[0].equals("this"))hasThis=true;}
                    if((binds&&!draws&&!hasIb)||(hasThis&&!draws&&!hasIb&&!binds))globalDeps.addAll(sv);
                    if(!h.isEmpty()&&!hasIb)hashAutoDeps.computeIfAbsent(h,x->new LinkedHashSet<>()).addAll(sv);
                }
            }
            List<Object[]> rawSites=new ArrayList<>();
            for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride"))continue;
                String partLower=lower(s.name.substring(15));
                Deque<BranchFrame> branchStack=new ArrayDeque<>();Map<String,Set<String>> bindingDeps=new LinkedHashMap<>();
                scanSection(ini,s,partLower,m2b,effSet,globalDeps,renderWritten,branchStack,bindingDeps,rawSites,0);
                String h="";boolean hasIb=false;
                for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("hash"))h=lower(a[1]);if(a[0].equals("ib"))hasIb=true;}
                if(hasIb&&!h.isEmpty()){
                    Set<String> d=new LinkedHashSet<>(globalDeps);for(Set<String> bd:bindingDeps.values())d.addAll(bd);
                    Set<String> hd=hashAutoDeps.get(h);if(hd!=null)d.addAll(hd);
                    rawSites.add(new Object[]{partLower+"|auto:"+h,d,Collections.<Guard>emptyList()});
                }
            }
            // Deduplicate (deps, guards) patterns and run guard-aware DFS over ValueQuotient representatives.
            Map<Map<String,Integer>,Integer> runIdx=new LinkedHashMap<>();
            List<Map<String,Integer>> runs=new ArrayList<>();
            runs.add(new LinkedHashMap<>(defaults));runIdx.put(runs.get(0),0);
            Map<String,int[]> patternCache=new LinkedHashMap<>();
            Map<String,List<String>> patternVars=new LinkedHashMap<>();
            Map<String,List<SiteSpec>> bySite=new LinkedHashMap<>();
            int[] prunedCount={0};
            for(Object[] entry:rawSites){
                String siteKey=(String)entry[0];
                @SuppressWarnings("unchecked") Set<String> depSet=(Set<String>)entry[1];
                @SuppressWarnings("unchecked") List<Guard> guards=(List<Guard>)entry[2];
                // Order variables: guard-referenced vars first (smallest representative domain first), then remaining effVars.
                Set<String> guardVarSet=new HashSet<>();for(Guard g:guards)guardVarSet.addAll(g.effDeps);
                List<String> ordered=new ArrayList<>();for(String v:effVars)if(depSet.contains(v))ordered.add(v);
                ordered.sort((a,b)->{
                    boolean ga=guardVarSet.contains(a),gb=guardVarSet.contains(b);
                    if(ga!=gb)return ga?-1:1;
                    return Integer.compare(quotient.repChoices.get(a).size(),quotient.repChoices.get(b).size());
                });
                StringBuilder pk=new StringBuilder();pk.append(ordered);
                for(Guard g:guards)pk.append('|').append(g.expectTrue?'+':'-').append(g.expr);
                String patKey=pk.toString();
                int[] valid=patternCache.get(patKey);
                if(valid==null){
                    List<List<Guard>> byDepth=new ArrayList<>(ordered.size()+1);
                    for(int i=0;i<=ordered.size();i++)byDepth.add(new ArrayList<>());
                    Map<String,Integer> pos=new HashMap<>();for(int i=0;i<ordered.size();i++)pos.put(ordered.get(i),i);
                    for(Guard g:guards){
                        int maxD=0;boolean allIn=true;
                        for(String v:g.effDeps){Integer p=pos.get(v);if(p==null){allIn=false;break;}if(p+1>maxD)maxD=p+1;}
                        if(allIn)byDepth.get(maxD).add(g);
                    }
                    List<Integer> collected=new ArrayList<>();
                    Map<String,Integer> cur=new LinkedHashMap<>(defaults);
                    boolean[] overflow={false};
                    dfsGuard(ini,bundles,quotient.repChoices,ordered,byDepth,0,cur,collected,runs,runIdx,overflow,prunedCount);
                    if(overflow[0])return new PerDrawPlan(effVars,defaults,fullChoices,quotient,false,0,0);
                    valid=new int[collected.size()];for(int i=0;i<collected.size();i++)valid[i]=collected.get(i);
                    patternCache.put(patKey,valid);patternVars.put(patKey,ordered);
                }
                bySite.computeIfAbsent(siteKey,k->new ArrayList<>()).add(new SiteSpec(siteKey,patternVars.get(patKey),valid));
            }
            PerDrawPlan plan=new PerDrawPlan(effVars,defaults,fullChoices,quotient,true,patternCache.size(),prunedCount[0]);
            plan.runs.addAll(runs);plan.siteSpecsBySite.putAll(bySite);
            return plan;
        }
        private static boolean checkGuards(Ini ini,Map<String,KeyBundle> bundles,List<Guard> guards,Map<String,Integer> cur){
            if(guards.isEmpty())return true;
            Map<String,Integer> env=expandBundles(cur,ini,bundles);
            for(Guard g:guards){
                boolean res=new Expr(g.expr,env).eval()!=0;
                if(res!=g.expectTrue)return false;
            }
            return true;
        }
        private static void dfsGuard(Ini ini,Map<String,KeyBundle> bundles,Map<String,List<Integer>> repChoices,List<String> vars,
                List<List<Guard>> byDepth,int depth,Map<String,Integer> cur,List<Integer> out,
                List<Map<String,Integer>> runs,Map<Map<String,Integer>,Integer> runIdx,boolean[] overflow,int[] pruned){
            if(overflow[0])return;
            if(!checkGuards(ini,bundles,byDepth.get(depth),cur)){pruned[0]++;return;}
            if(depth==vars.size()){
                if(out.size()>=MAX_ASSIGNMENTS){overflow[0]=true;return;}
                Integer id=runIdx.get(cur);
                if(id==null){id=runs.size();if(id>=16384){overflow[0]=true;return;}Map<String,Integer> snap=new LinkedHashMap<>(cur);runs.add(snap);runIdx.put(snap,id);}
                out.add(id);return;
            }
            String v=vars.get(depth);Integer prev=cur.get(v);
            for(int x:repChoices.get(v)){
                cur.put(v,x);
                dfsGuard(ini,bundles,repChoices,vars,byDepth,depth+1,cur,out,runs,runIdx,overflow,pruned);
                if(overflow[0])return;
            }
            if(prev!=null)cur.put(v,prev);
        }
        List<Object> drawTable(Group g,int[] sigOf,int signatures,Set<String> shown){
            List<String> keys=new ArrayList<>();Map<String,String[]> fields=new HashMap<>();
            Map<String,LinkedHashSet<String>> sitesForKey=new LinkedHashMap<>();
            Map<String,Set<Integer>> siteEmits=new HashMap<>();
            for(int c=0;c<signatures;c++){ComboRows cr=g.combos.get(c);
                if(cr!=null){check(cr.subs.size()<=256,"同时绘制超过 256 次");check(mergedSubmeshCount(cr.rows)<=64,"子网格超过 64");
                    for(int i=0;i<cr.subs.size();i++){String k=cr.subs.get(i)[0]+","+cr.subs.get(i)[1]+","+cr.rows.get(i)[0]+","+cr.rows.get(i)[1];
                        if(!fields.containsKey(k)){keys.add(k);fields.put(k,new String[]{Integer.toString(cr.subs.get(i)[0]),Integer.toString(cr.subs.get(i)[1]),cr.rows.get(i)[0],cr.rows.get(i)[1]});}
                        String site=cr.sites.get(i);
                        sitesForKey.computeIfAbsent(k,x->new LinkedHashSet<>()).add(site);
                        siteEmits.computeIfAbsent(site+"\0"+k,x->new HashSet<>()).add(c);}}}
            check(!keys.isEmpty()&&keys.size()<=1024,"部件绘制段数量："+keys.size());
            List<Object> out=new ArrayList<>();
            for(String k:keys){
                List<Map<String,TreeSet<Integer>>> allCubes=new ArrayList<>();
                for(String site:sitesForKey.getOrDefault(k,new LinkedHashSet<>())){
                    List<SiteSpec> specs=siteSpecsBySite.get(site);
                    if(specs==null||specs.isEmpty())throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                    Set<Integer> emittedSigs=siteEmits.getOrDefault(site+"\0"+k,Collections.emptySet());
                    for(SiteSpec spec:specs){
                        List<Map<String,TreeSet<Integer>>> specCubes=new ArrayList<>();
                        for(int rid:spec.validRuns){
                            if(!emittedSigs.contains(sigOf[rid]))continue;
                            Map<String,Integer> run=runs.get(rid);
                            Map<String,TreeSet<Integer>> cube=new LinkedHashMap<>();
                            for(String v:spec.vars)cube.put(v,new TreeSet<>(quotient.expandValue(v,run.get(v))));
                            specCubes.add(cube);
                        }
                        if(!specCubes.isEmpty())allCubes.addAll(mergeCubes(specCubes,fullChoices));
                    }
                }
                if(allCubes.isEmpty())throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                List<Map<String,TreeSet<Integer>>> merged=mergeCubes(allCubes,fullChoices);
                String[] f=fields.get(k);Map<String,Object> d=Json.of("start",Integer.parseInt(f[0]),"count",Integer.parseInt(f[1]),"material",f[2],"slot",Integer.parseInt(f[3]));
                Map<String,Object> whenObj=cubesToWhen(merged,effVars,fullChoices,shown,false);
                if(whenObj!=null)d.put("when",whenObj);
                out.add(d);
            }
            return out;
        }
    }
    /** Evaluate a generated draw's `when` map (`allow`, `deny`, or DNF `clauses`) against a virtual assignment. */
    @SuppressWarnings("unchecked")
    private static boolean whenMatches(Object whenObj,Map<String,Integer> a){
        if(whenObj==null)return true;
        Map<String,Object> w=(Map<String,Object>)whenObj;
        Object clausesObj=w.get("clauses");
        if(clausesObj!=null){
            for(Object co:(List<Object>)clausesObj){
                Map<String,Object> cm=(Map<String,Object>)co;boolean ok=true;
                for(Map.Entry<String,Object> e:cm.entrySet()){
                    Integer val=a.get(e.getKey());boolean hit=false;
                    for(Object vo:(List<Object>)e.getValue())if(val!=null&&val.intValue()==((Number)vo).intValue()){hit=true;break;}
                    if(!hit){ok=false;break;}
                }
                if(ok)return true;
            }
            return false;
        }
        List<Object> vs=(List<Object>)w.get("vars");
        boolean isDeny=w.get("deny")!=null;
        List<Object> list=(List<Object>)w.get(isDeny?"deny":"allow");
        boolean hit=false;
        for(Object rowObj:list){List<Object> row=(List<Object>)rowObj;boolean ok=true;
            for(int i=0;i<vs.size();i++){Integer val=a.get(vs.get(i));if(val==null||val.intValue()!=((Number)row.get(i)).intValue()){ok=false;break;}}
            if(ok){hit=true;break;}}
        return isDeny?!hit:hit;
    }
    /**
     * Runs to evaluate: run 0 has every variable at its initial value; then, group by group, every other assignment of that
     * group's variables with the rest at their initial values.
     */
    static final class Variation {
        final Map<String,Integer> base;final List<String> names;final List<List<Integer>> values=new ArrayList<>();final List<List<Integer>> groups;
        final List<Map<String,Integer>> runs=new ArrayList<>();final List<int[]> runOf=new ArrayList<>();  // {group, local index}
        // runAt[g][i]: the run of group g's local assignment i (0.7.107: run() searched every run, and drawTable asks it
        // for every draw x variable x assignment, about 3e9 steps for Varka's 4096 outfits).
        final int[][] runAt;
        Variation(Ini ini,List<String> names,List<List<Integer>> groups){this(ini.vars,toListMap(ini.choices),names,groups);}
        Variation(Map<String,Integer> baseVars,Map<String,List<Integer>> choiceMap,List<String> names,List<List<Integer>> groups){
            this.base=baseVars;this.names=names;this.groups=groups;for(String k:names)values.add(new ArrayList<>(choiceMap.get(k)));
            runs.add(new LinkedHashMap<>(base));runOf.add(new int[]{-1,0});runAt=new int[groups.size()][];
            for(int g=0;g<groups.size();g++){int n=size(g),d=local(g,base);runAt[g]=new int[n];for(int i=0;i<n;i++){if(i==d)continue;runAt[g][i]=runs.size();runs.add(assignment(g,i));runOf.add(new int[]{g,i});}}}
        private static Map<String,List<Integer>> toListMap(Map<String,TreeSet<Integer>> m){Map<String,List<Integer>> o=new LinkedHashMap<>();for(Map.Entry<String,TreeSet<Integer>> e:m.entrySet())o.put(e.getKey(),new ArrayList<>(e.getValue()));return o;}
        int size(int g){long t=1;for(int v:groups.get(g)){t*=values.get(v).size();if(t>Integer.MAX_VALUE/2)return Integer.MAX_VALUE/2;}return (int)t;}
        /** Value index of the k-th variable of group g in local assignment i (the group's first variable changes slowest). */
        int digit(int g,int i,int k){List<Integer> vs=groups.get(g);int stride=1;for(int j=vs.size()-1;j>k;j--)stride*=values.get(vs.get(j)).size();return i/stride%values.get(vs.get(k)).size();}
        int local(int g,Map<String,Integer> a){List<Integer> vs=groups.get(g);int i=0;for(int k=0;k<vs.size();k++){int v=vs.get(k);i=i*values.get(v).size()+values.get(v).indexOf(a.get(names.get(v)));}return i;}
        Map<String,Integer> assignment(int g,int i){Map<String,Integer> a=new LinkedHashMap<>(base);List<Integer> vs=groups.get(g);for(int k=0;k<vs.size();k++)a.put(names.get(vs.get(k)),values.get(vs.get(k)).get(digit(g,i,k)));return a;}
        /** The run of group g's local assignment i (its initial assignment is run 0). */
        int run(int g,int i){if(i<0||i>=runAt[g].length)throw new IllegalStateException();return runAt[g][i];}
    }
    private static Set<String> lines(String signature){Set<String> out=new HashSet<>();for(String l:signature.split("\n"))if(!l.isEmpty())out.add(l);return out;}
    interface Sig {String of(Map<String,Integer> assignment)throws Exception;}
    /** What some groups changed together draw, against what each one's own run adds and removes (lines as sets). */
    static boolean consistent(Ini ini,Variation var,String[] sig,Map<Integer,Integer> set,Sig sigOf)throws Exception{
        Set<String> base=lines(sig[0]),want=new HashSet<>(base);Map<String,Integer> a=new LinkedHashMap<>(var.base);
        for(Map.Entry<Integer,Integer> e:set.entrySet()){int g=e.getKey(),i=e.getValue();Map<String,Integer> mine=var.assignment(g,i);for(int v:var.groups.get(g))a.put(var.names.get(v),mine.get(var.names.get(v)));
            Set<String> l=lines(sig[var.run(g,i)]);for(String x:base)if(!l.contains(x))want.remove(x);for(String x:l)if(!base.contains(x))want.add(x);}
        return lines(sigOf.of(a)).equals(want);}
    /** The t-th pair of n groups (0,1), (0,2) … (n-2,n-1): does it include group g? */
    static boolean pairHas(int t,int n,int g){for(int a=0;a<n;a++)for(int b=a+1;b<n;b++){if(t--==0)return g==a||g==b;}return false;}
    /** Variables a draw depends on in more than one group: the groups were not independent after all. */
    static final class Entangled extends RuntimeException {final Set<Integer> groups;Entangled(Set<Integer> g){super("款式变量组之间相互影响");groups=g;}}
    /**
     * One part's draws (model.json version 2): each distinct draw once, in order of first use, with "when" (the variables
     * it depends on and the value tuples it is drawn for) unless it is always drawn. A variable is a dependency when
     * changing it alone turns the draw on or off somewhere in its group's runs; then the draw depends on those only.
     */
    private static int mergedSubmeshCount(List<String[]> rows){
        int count=0;String lastMat=null,lastSlot=null;
        for(String[] r:rows){if(lastMat==null||!lastMat.equals(r[0])||!lastSlot.equals(r[1])){count++;lastMat=r[0];lastSlot=r[1];}}
        return count;
    }
    static List<Object> drawTable(Group g,Variation var,int[] sigOf,int signatures,Set<String> shown){
        Map<String,List<Integer>> full=new LinkedHashMap<>();for(int i=0;i<var.names.size();i++)full.put(var.names.get(i),var.values.get(i));
        return drawTable(g,var,sigOf,signatures,shown,ValueQuotient.identity(full),full,false);
    }
    static List<Object> drawTable(Group g,Variation var,int[] sigOf,int signatures,Set<String> shown,
            ValueQuotient quotient,Map<String,List<Integer>> fullChoices,boolean forceAllow){
        List<String> keys=new ArrayList<>();Map<String,String[]> fields=new HashMap<>();List<Set<String>> present=new ArrayList<>();
        for(int c=0;c<signatures;c++){Set<String> on=new HashSet<>();ComboRows cr=g.combos.get(c);
            if(cr!=null){check(cr.subs.size()<=256,"同时绘制超过 256 次");check(mergedSubmeshCount(cr.rows)<=64,"子网格超过 64");for(int i=0;i<cr.subs.size();i++){String k=cr.subs.get(i)[0]+","+cr.subs.get(i)[1]+","+cr.rows.get(i)[0]+","+cr.rows.get(i)[1];if(!fields.containsKey(k)){keys.add(k);fields.put(k,new String[]{Integer.toString(cr.subs.get(i)[0]),Integer.toString(cr.subs.get(i)[1]),cr.rows.get(i)[0],cr.rows.get(i)[1]});}on.add(k);}}
            present.add(on);}
        check(!keys.isEmpty()&&keys.size()<=1024,"部件绘制段数量："+keys.size());
        List<Object> out=new ArrayList<>();
        for(String k:keys){Set<Integer> varies=new TreeSet<>();List<Integer> deps=new ArrayList<>();int depGroup=-1;
            for(int gr=0;gr<var.groups.size();gr++){List<Integer> vs=var.groups.get(gr);int n=var.size(gr);
                for(int kk=0;kk<vs.size();kk++){boolean depends=false;int stride=1;for(int j=vs.size()-1;j>kk;j--)stride*=var.values.get(vs.get(j)).size();int count=var.values.get(vs.get(kk)).size();
                    for(int i=0;i<n&&!depends;i++){if(var.digit(gr,i,kk)+1>=count)continue;depends=present.get(sigOf[var.run(gr,i)]).contains(k)!=present.get(sigOf[var.run(gr,i+stride)]).contains(k);}
                    if(depends){deps.add(kk);varies.add(gr);depGroup=gr;}}}
            if(varies.size()>1)throw new Entangled(varies);
            String[] f=fields.get(k);Map<String,Object> d=Json.of("start",Integer.parseInt(f[0]),"count",Integer.parseInt(f[1]),"material",f[2],"slot",Integer.parseInt(f[3]));
            if(!deps.isEmpty()){
                List<Integer> vs=var.groups.get(depGroup);
                List<String> depNames=new ArrayList<>(deps.size());
                for(int kk:deps)depNames.add(var.names.get(vs.get(kk)));
                List<Map<String,TreeSet<Integer>>> cubes=new ArrayList<>();
                for(int i=0;i<var.size(depGroup);i++)if(present.get(sigOf[var.run(depGroup,i)]).contains(k)){
                    Map<String,TreeSet<Integer>> cube=new LinkedHashMap<>();
                    for(int idx=0;idx<deps.size();idx++){
                        int kk=deps.get(idx);String vn=depNames.get(idx);
                        int rep=var.values.get(vs.get(kk)).get(var.digit(depGroup,i,kk));
                        cube.put(vn,new TreeSet<>(quotient.expandValue(vn,rep)));
                    }
                    cubes.add(cube);
                }
                List<Map<String,TreeSet<Integer>>> merged=mergeCubes(cubes,fullChoices);
                Map<String,Object> whenObj=cubesToWhen(merged,depNames,fullChoices,shown,forceAllow);
                if(whenObj!=null)d.put("when",whenObj);
            }
            else if(!present.get(sigOf[0]).contains(k))throw new Entangled(new TreeSet<>(Arrays.asList(-1)));
            out.add(d);}
        return out;}
    static final class Bones {String name;Map<String,Object> target;List<String> names;List<Integer> parents;byte[] binds;int count;boolean synthetic;
        Bones(String n,List<String> a,byte[] b,Map<String,Object> t){name=n;names=a;binds=b;target=t;count=a.size();check(count>0&&count<=512&&b.length==64*count,"骨骼记录无效："+n);}
        /** No skeleton library: a renderer known only by name; the runtime takes the skeleton from the game (GIMI indices are the game's own order). */
        Bones(String n){name=n;count=512;synthetic=true;} }
    static final String[] DEFAULT_RENDERERS={"Body","Face","Brow","Face_Eye"};
    /**
     * skeletons/<id>/skeleton.json, written by the runtime (the library folder, or a manual export <id>-<time>): one record
     * per renderer with its bone names, bindposes and the identity of its original mesh. `id` 0 accepts any character.
     */
    static List<Bones> bones(File root,int id)throws Exception {
        File f=root.isDirectory()?new File(root,"skeleton.json"):root;check(f.isFile(),"骨骼目录里没有 skeleton.json："+root);
        Map<String,Object> j=Json.obj(Json.read(f,64L<<20),"skeleton.json");
        check("gibox-skeleton".equals(j.get("format")),"不是 GIBox 骨骼记录："+f);long version=Json.integer(j.get("version"),"version",1,1000000);check(version==1,"骨骼记录版本 "+version+" 不支持（新版 GIBox 记录的？）");
        long sid=Json.integer(j.get("id"),"id",1,10001999);check(sid==Characters.SCENE||sid>=10000000,"骨骼记录角色无效");check(id==0||sid==id,"骨骼记录属于另一个角色（"+sid+"）");
        List<Bones> out=new ArrayList<>();Set<String> seen=new HashSet<>();
        for(Object r:Json.arr(j.get("renderers"),"renderers",1,64)){
            Map<String,Object> x=Json.obj(r,"renderer");String n=safe(Json.str(x.get("name"),"renderer.name",64));check(seen.add(lower(n)),"重复的渲染器："+n);
            List<String> names=new ArrayList<>();for(Object b:Json.arr(x.get("bones"),n+".bones",1,512)){String bn=Json.str(b,n+".bones",256);check(bn.indexOf('\t')<0&&bn.indexOf('\n')<0&&bn.indexOf('\r')<0,"骨骼名无效："+n);names.add(bn);}
            List<Integer> parents=new ArrayList<>();for(Object p:Json.arr(x.get("parents"),n+".parents",names.size(),names.size()))parents.add((int)Json.integer(p,n+".parents",-1,names.size()-1));
            ByteBuffer binds=buf(new byte[64*names.size()]);for(Object v:Json.arr(x.get("bindposes"),n+".bindposes",16*names.size(),16*names.size()))binds.putFloat(Json.finite(v,n+".bindposes"));
            Map<String,Object> target=fingerprint(x.get("target"));
            check(target==null||!ModelManifest.lowerLod((String)target.get("mesh")),"骨骼记录里 "+n+" 是低精度模型 "+(target==null?"":target.get("mesh"))+"（角色刚加载时记下的），骨骼比完整模型少。让角色在大世界出场一次（骨骼库会自动更新）或靠近角色重新导出后再转换");
            Bones b=new Bones(n,names,binds.array(),target);b.parents=parents;out.add(b);
        }
        return out;}
    /** A re-conversion can reuse this model's complete source palette when the separate library is unavailable. */
    static List<Bones> previousBones(File dir,int id)throws Exception {
        if(!ModelManifest.exists(dir)||id==0)return null;ModelManifest summary=ModelManifest.read(dir);if(summary.id!=id)return null;
        Map<String,Object> model=Json.obj(Json.read(new File(dir,"model.json"),4L<<20),"model.json");List<Object> parts=Json.arr(model.get("parts"),"parts",1,64);
        for(Object raw:parts){Map<String,Object> p=Json.obj(raw,"part");if(!(p.get("skeleton") instanceof Map))return null;}
        Map<String,Object> blob=Json.obj(model.get("blob"),"blob");check("model.bin".equals(blob.get("file")),"已有模型 blob.file 无效");long size=Json.integer(blob.get("size"),"blob.size",1,768L<<20),expected=Json.integer(blob.get("crc32"),"blob.crc32",0,0xffffffffL);
        File file=new File(dir,"model.bin");java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        List<Bones> out=new ArrayList<>();Set<String> seen=new HashSet<>();
        try(RandomAccessFile bin=new RandomAccessFile(file,"r")){check(bin.length()==size,"已有模型数据尺寸不符，不能复用骨骼");byte[] chunk=new byte[65536];for(long left=size;left>0;){int n=(int)Math.min(left,chunk.length);bin.readFully(chunk,0,n);crc.update(chunk,0,n);left-=n;}check(crc.getValue()==expected,"已有模型数据校验失败，不能复用骨骼");
         for(Object raw:parts){Map<String,Object> p=Json.obj(raw,"part"),sk=Json.obj(p.get("skeleton"),"skeleton"),target=fingerprint(p.get("target"));
            check(p.get("target")==null||target!=null,"已有模型目标记录无效");if(target!=null&&ModelManifest.lowerLod((String)target.get("mesh")))return null;String name=Json.str(p.get("renderer"),"renderer",256);if(!seen.add(lower(name)))return null;
            int count=(int)Json.integer(p.get("bones"),"bones",1,512);if(target!=null){check(((Number)target.get("bones")).intValue()==count,"已有模型目标骨骼数不符");check(name.equalsIgnoreCase((String)target.get("renderer")),"已有模型目标渲染器不符");}
            List<String> names=new ArrayList<>();for(Object value:Json.arr(sk.get("bones"),"skeleton.bones",count,count)){String n=Json.str(value,"bone",256);check(n.indexOf('\t')<0&&n.indexOf('\n')<0&&n.indexOf('\r')<0,"已有模型骨骼名无效");names.add(n);}
            List<Object> view=Json.arr(sk.get("bindposes"),"bindposes",2,2);long offset=Json.integer(view.get(0),"bindposes offset",0,size),length=Json.integer(view.get(1),"bindposes size",64L*count,64L*count);check(offset<=size-length,"已有模型绑定矩阵越界");
            byte[] bytes=new byte[(int)length];bin.seek(offset);bin.readFully(bytes);ByteBuffer values=buf(bytes);while(values.hasRemaining())check(Float.isFinite(values.getFloat()),"已有模型绑定矩阵含无效数值");
            Bones b=new Bones(name,names,bytes,target);if(sk.get("parents")!=null){b.parents=new ArrayList<>();for(Object parent:Json.arr(sk.get("parents"),"parents",count,count))b.parents.add((int)Json.integer(parent,"parent",-1,count-1));}out.add(b);
        }}return out;
    }
    /** The original mesh's identity (model.hpp fingerprintOf); one that does not check out is left for the runtime to learn. */
    static Map<String,Object> fingerprint(Object v){
        if(!(v instanceof Map))return null;
        try{Map<String,Object> t=Json.obj(v,"target");Object mesh=t.get("mesh");check(mesh==null||(mesh instanceof String&&((String)mesh).length()<=256),"mesh");
            return Json.of("renderer",Json.str(t.get("renderer"),"renderer",256),"mesh",mesh==null?"":mesh,"vertices",Json.integer(t.get("vertices"),"vertices",1,500000),"submeshes",Json.integer(t.get("submeshes"),"submeshes",1,64),"bones",Json.integer(t.get("bones"),"bones",0,512));}
        catch(IllegalArgumentException e){return null;}
    }
    /**
     * Parts by the renderer their IB hash is on in the game (Options.deviceRenderers), before names: a mod names its parts
     * freely (Alyosha's Hat_Off is "Hood" in his mods), and a part no renderer name matches would go to Body and be
     * skinned with Body's bones. Without a bone library the renderer is added like the default ones (the runtime takes
     * its bones from the game); with one that lacks it, the part is left out rather than put on another renderer.
     */
    private static void deviceParts(Ini ini,List<Bones> bones,Map<String,String> map,Options o,StringBuilder log){
        if(o.deviceRenderers.isEmpty())return;boolean synthetic=true;for(Bones b:bones)synthetic&=b.synthetic;
        for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride"))continue;String h=null;boolean draws=false,indexed=false;
            for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("hash"))h=lower(a[1].trim());if(a[0].equals("ib")||a[0].equals("draw")||a[0].equals("drawindexed"))draws=true;if(a[0].equals("ib")||a[0].equals("drawindexed"))indexed=true;}
            if(!o.sceneTargets.isEmpty()&&indexed&&h!=null)check(o.deviceRenderers.containsKey(h),"场景部件 "+s.name+" 的 hash "+h+" 没有可用的内置骨骼，不能套用其他网格");
            String r=h==null?null:o.deviceRenderers.get(h),part=s.name.substring(15);if(r==null||map.containsKey(lower(part)))continue;
            Bones have=null;for(Bones b:bones)if(b.name.equalsIgnoreCase(r))have=b;
            if(have==null&&synthetic){have=new Bones(r);bones.add(have);}
            if(have!=null){if(rigid(have))ini.rigidHashes.add(h);map.put(lower(part),have.name);if(draws)log.append(part).append(" -> ").append(have.name).append("（IB hash ").append(h).append(" 在设备 hash 表中是游戏的 ").append(have.name).append("）\n");}
            else{map.put(lower(part),"skip");if(draws)log.append(part).append("：IB hash ").append(h).append(" 在设备 hash 表中是游戏的 ").append(r).append("，骨骼库中没有它的记录，此部件不转换（让角色出场一次更新骨骼库后重新转换）\n");}}
    }
    private static Bones target(String part,List<Bones> bones,Map<String,String> map){String manual=map.get(lower(part));if(manual!=null){for(Bones b:bones)if(b.name.equalsIgnoreCase(manual))return b;throw new IllegalArgumentException("映射目标不存在："+manual);}String a=lower(part).replaceFirst("[a-z]$","");Bones best=null;int score=0;boolean tie=false;for(Bones b:bones){String n=lower(b.name).replaceFirst("_lod[0-9]+$","");int k=lower(part).endsWith(n)||a.endsWith(n)?n.length():0;if(k>score){score=k;best=b;tie=false;}else if(k>0&&k==score)tie=true;}check(!tie,"渲染器映射有歧义："+part);if(best!=null)return best;if(bones.size()==1)return bones.get(0);throw new IllegalArgumentException("请手工映射部件："+part);}
    static final class IntList {int[] data;int size;IntList(){this(1024);}IntList(int capacity){data=new int[capacity];}int size(){return size;}void add(int n){check(size<15000000,"索引数超限");if(size==data.length)data=Arrays.copyOf(data,Math.min(15000000,Math.max(size+1,size+size/2)));data[size++]=n;}}
    static final class Vertex {byte[] pos,norm,uv,tangent,color,weights;List<byte[]> extra=new ArrayList<>();boolean unweighted;int trimmedWeights;}
    /** Packed records keep retained vertex data out of thousands of Java objects and tiny arrays. */
    static final class PackedVertices {
        static final int STRIDE=112,CHUNK=4096;final List<byte[]> chunks=new ArrayList<>();int count,trimmed,requiredBones=1,extras=3;
        int size(){return count;}byte[] chunk(int i){return chunks.get(i/CHUNK);}int offset(int i){return i%CHUNK*STRIDE;}
        void add(Vertex v){check(count<500000,"顶点数超限");if(count%CHUNK==0)chunks.add(new byte[CHUNK*STRIDE]);byte[] out=chunk(count);int p=offset(count);
            System.arraycopy(v.pos,0,out,p,12);System.arraycopy(v.norm,0,out,p+12,12);System.arraycopy(v.uv,0,out,p+24,8);System.arraycopy(v.weights,0,out,p+32,32);System.arraycopy(v.color,0,out,p+64,4);System.arraycopy(v.tangent,0,out,p+68,16);
            extras=Math.min(extras,v.extra.size());for(int k=0;k<v.extra.size();k++)System.arraycopy(v.extra.get(k),0,out,p+84+8*k,8);
            out[p+108]=(byte)(v.unweighted?1:0);if(v.trimmedWeights>0)trimmed++;ByteBuffer skin=buf(v.weights);for(int k=0;k<4;k++)if(skin.getFloat(4*k)>0)requiredBones=Math.max(requiredBones,skin.getInt(16+4*k)+1);count++;}
        boolean unweighted(int i){return chunk(i)[offset(i)+108]!=0;}
        float position(int i,int axis){return buf(chunk(i)).getFloat(offset(i)+axis*4);}
        void copyWeights(int to,int from){System.arraycopy(chunk(from),offset(from)+32,chunk(to),offset(to)+32,32);chunk(to)[offset(to)+108]=0;}
        byte[] column(int stride,int field){byte[] out=new byte[count*stride];for(int i=0;i<count;i++)System.arraycopy(chunk(i),offset(i)+field,out,i*stride,stride);return out;}
    }
    /** A permutation is exact: move every attribute together and remap every index, without changing any triangle. */
    static final class WeightOrder {
        static final class Bucket {final IntList slots=new IntList(4);int cursor;}
        final Map<ByteBuffer,Bucket> buckets=new HashMap<>();final int count;
        WeightOrder(PackedVertices vertices){count=vertices.size();byte[] weights=vertices.column(32,32);for(int i=0;i<count;i++)buckets.computeIfAbsent(ByteBuffer.wrap(weights,32*i,32).slice(),k->new Bucket()).slots.add(i);}
        boolean align(Group group){if(group.vertices.size()!=count)return false;for(Bucket b:buckets.values())b.cursor=0;
            byte[] weights=group.vertices.column(32,32);int[] order=new int[count];for(int i=0;i<count;i++){Bucket b=buckets.get(ByteBuffer.wrap(weights,32*i,32).slice());if(b==null||b.cursor>=b.slots.size())return false;order[i]=b.slots.data[b.cursor++];}
            PackedVertices old=group.vertices,sorted=new PackedVertices();sorted.count=count;sorted.trimmed=old.trimmed;sorted.requiredBones=old.requiredBones;sorted.extras=old.extras;
            for(int i=0;i<count;i+=PackedVertices.CHUNK)sorted.chunks.add(new byte[PackedVertices.CHUNK*PackedVertices.STRIDE]);
            for(int i=0;i<count;i++)System.arraycopy(old.chunk(i),old.offset(i),sorted.chunk(order[i]),sorted.offset(order[i]),PackedVertices.STRIDE);
            // Compact maps keep one-based final vertex indices for the optional morph stream.
            for(int[] map:group.compact.values())for(int i=0;i<map.length;i++)if(map[i]!=0)map[i]=order[map[i]-1]+1;
            for(int i=0;i<group.indices.size();i++)group.indices.data[i]=order[group.indices.data[i]];group.vertices=sorted;return true;}
    }
    static final class BufferCache extends LinkedHashMap<File,byte[]> {
        long bytes;BufferCache(){super(16,.75f,true);}
        @Override public byte[] put(File file,byte[] data){byte[] old=super.put(file,data);bytes+=data.length-(old==null?0:old.length);Iterator<Map.Entry<File,byte[]>> it=entrySet().iterator();while(bytes>16L*1024*1024&&it.hasNext()){bytes-=it.next().getValue().length;it.remove();}return old;}
        @Override public void clear(){super.clear();bytes=0;}
    }
    /** Submeshes and material rows of one renderer part in one variant combination. */
    static final class ComboRows {final List<int[]> subs=new ArrayList<>();final List<String[]> rows=new ArrayList<>();final List<String> sites=new ArrayList<>();String key(){StringBuilder s=new StringBuilder();for(int i=0;i<subs.size();i++)s.append(subs.get(i)[0]).append(',').append(subs.get(i)[1]).append(':').append(rows.get(i)[0]).append('#').append(rows.get(i)[1]).append(';');return s.toString();}}
    /** One renderer: union of every combination's vertices and index ranges, plus per-combination submeshes. */
    static final class Group {Bones bones;String name;PackedVertices vertices=new PackedVertices();IntList indices=new IntList();Map<String,int[]> compact=new LinkedHashMap<>();final Map<int[],Resource> positionStreams=new IdentityHashMap<>();Map<String,int[]> ranges=new HashMap<>();Map<Integer,ComboRows> combos=new HashMap<>();List<Object> draws;final ExtraBoneFallback extraBones=new ExtraBoneFallback();Group(Bones b,String n){bones=b;name=n;} }
    static final class MaterialDef {String name;Resource diffuse,light,normal;boolean flipRows=true;}
    static final class Build {boolean animationBoneFallback=false;final LinkedHashMap<String,Group> groups=new LinkedHashMap<>();final LinkedHashMap<String,MaterialDef> materials=new LinkedHashMap<>();final BufferCache cache=new BufferCache();}
    /** Explicit, lossy import experiment for baked geometry animation, never the default or a PC-equivalence claim.
     * Keep each vertex's own supported associations; refuse a vertex with no supported association instead of
     * inventing a bone, borrowing a neighbour, or dropping the vertex. tidy() then normalizes the retained weights. */
    static final class ExtraBoneFallback {
        int vertices,associations,min=Integer.MAX_VALUE,max=-1;float keptMin=Float.POSITIVE_INFINITY,keptMax;String first="";
        void apply(float[] w,int[] ids,int count,String file,int vertex){
            float total=0;for(float x:w){check(Float.isFinite(x)&&x>=0,"非法权重");total+=x;}check(Float.isFinite(total),"非法权重");if(total==0)return;
            int bad=0;float kept=0;for(int k=0;k<4;k++)if(w[k]/total>WEIGHT_EPSILON){check(ids[k]>=0,"负骨骼索引："+ids[k]);if(ids[k]>=count)bad++;else kept+=w[k];}
            if(bad==0)return;check(kept>0,"动画骨骼兼容失败："+file+" 顶点 "+vertex+" 的有效权重全部引用库外骨骼，不能确定如何绑定；未修改已有模型");
            if(first.isEmpty())first=file+" vertex="+vertex+" rawWeights="+Arrays.toString(w)+" rawIndices="+Arrays.toString(ids);
            vertices++;associations+=bad;keptMin=Math.min(keptMin,kept);keptMax=Math.max(keptMax,kept);
            for(int k=0;k<4;k++)if(ids[k]>=count){if(w[k]/total>WEIGHT_EPSILON){min=Math.min(min,ids[k]);max=Math.max(max,ids[k]);}w[k]=0;ids[k]=0;}
        }
        String summary(){return vertices+" 个顶点，忽略 "+associations+" 条库外关联，编号 "+min+".."+max+"；保留权重原始总和 "+keptMin+".."+keptMax+"；"+first;}
    }
    /** Relative to this vertex's total: a little above one float32 ULP at 1. Unused exporter slots can contain a tiny
     * positive residue and a sentinel bone index. Remove that residue before checking indices; real weights still fail. */
    static final float WEIGHT_EPSILON=2e-7f;
    // Allow at most one UNORM16 step of missing influences per vertex, not per slot.
    // Keep valid small weights and reject negative indices and wholly unbound vertices.
    static final float MISSING_WEIGHT_LIMIT=1f/65535f;
    static int cleanWeights(float[] w,int[] ids,int boneCount){
        float sum=0;for(float x:w){check(Float.isFinite(x)&&x>=0,"非法权重");sum+=x;}check(Float.isFinite(sum),"非法权重");int trimmed=0;
        float missing=0;
        for(int k=0;k<4;k++)if(ids[k]>=boneCount)missing+=w[k];
        boolean residue=sum>0 && missing/sum<=MISSING_WEIGHT_LIMIT;
        for(int k=0;k<4;k++){
            if(sum==0||w[k]/sum<=WEIGHT_EPSILON||(residue&&ids[k]>=boneCount)){if(w[k]>0)trimmed++;w[k]=0;ids[k]=0;}
            else check(ids[k]>=0&&ids[k]<boneCount,"骨骼索引越界：索引 "+ids[k]+"，骨骼数 "+boneCount+"，有效权重 "+(w[k]/sum));
        }
        return trimmed;
    }
    private static float half(short bits){int h=bits&65535,sign=(h&32768)<<16,exp=(h>>>10)&31,m=h&1023;
        if(exp==0)return Math.scalb((float)((h&32768)==0?m:-m),-24);
        return Float.intBitsToFloat(sign|((exp==31?255:exp+112)<<23)|(m<<13));}
    private static Vertex packed28(byte[] data,int index){
        check(data.length%28==0&&index>=0&&(long)(index+1)*28<=data.length,"Packed28 顶点缓冲长度或索引无效");
        ByteBuffer in=buf(data);int at=index*28;check(half(in.getShort(at+6))==1f,"不支持的 Packed28 位置格式");
        Vertex v=new Vertex();v.pos=new byte[12];v.norm=new byte[12];v.tangent=new byte[16];v.color=Arrays.copyOfRange(data,at+12,at+16);v.weights=new byte[32];buf(v.weights).putFloat(1f);
        float norm=0;for(int k=0;k<3;k++){float x=half(in.getShort(at+k*2));check(Float.isFinite(x),"非法几何数值");buf(v.pos).putFloat(k*4,x);float n=Math.max(-1f,data[at+8+k]/127f);buf(v.norm).putFloat(k*4,n);norm+=n*n;}
        check(norm>=0.85f&&norm<=1.15f,"不支持的 Packed28 法线格式");
        for(int k=0;k<4;k++)buf(v.tangent).putFloat(k*4,Math.max(-1f,data[at+24+k]/127f));
        for(int channel=0;channel<2;channel++){float u=half(in.getShort(at+16+channel*4)),w=half(in.getShort(at+18+channel*4));byte[] uv=uv(u,w,true);if(channel==0)v.uv=uv;else v.extra.add(uv);}
        return v;
    }
    private static Vertex vertex(Resource position,Resource blend,Resource tex,byte[] p,byte[] b,byte[] t,int i,int boneCount,ExtraBoneFallback fallback,boolean flipV){
        if(position.stride==28)return packed28(p,i);
        check(position.stride>=40&&blend.stride==32&&tex.stride>=12&&tex.stride<=36&&(tex.stride-4)%8==0,"顶点流 stride 不兼容");check(i>=0&&(long)(i+1)*position.stride<=p.length&&(long)(i+1)*32<=b.length&&(long)(i+1)*tex.stride<=t.length,"顶点索引越界");int po=i*position.stride,bo=i*32,to=i*tex.stride;Vertex v=new Vertex();v.pos=Arrays.copyOfRange(p,po,po+12);v.norm=Arrays.copyOfRange(p,po+12,po+24);v.tangent=Arrays.copyOfRange(p,po+24,po+40);v.color=Arrays.copyOfRange(t,to,to+4);
        ByteBuffer uvData=buf(t);v.uv=uv(uvData.getFloat(to+4),uvData.getFloat(to+8),flipV);
        for(int k=12;k+8<=tex.stride;k+=8)v.extra.add(uv(uvData.getFloat(to+k),uvData.getFloat(to+k+4),flipV));
        v.weights=new byte[32];ByteBuffer bi=buf(b),wo=buf(v.weights);float[] w=new float[4];int[] ids=new int[4];for(int k=0;k<4;k++){w[k]=bi.getFloat(bo+4*k);ids[k]=bi.getInt(bo+16+4*k);}
        if(fallback!=null)fallback.apply(w,ids,boneCount,blend.file.getName(),i);
        try{v.trimmedWeights=cleanWeights(w,ids,boneCount);}catch(IllegalArgumentException ex){float[] originalWeights=new float[4];int[] originalIndices=new int[4];for(int k=0;k<4;k++){originalWeights[k]=bi.getFloat(bo+4*k);originalIndices[k]=bi.getInt(bo+16+4*k);}
            String whole=ex.getMessage()!=null&&ex.getMessage().startsWith("骨骼索引越界")?"；"+outOfRange(b,boneCount):"";
            throw new IllegalArgumentException(ex.getMessage()+" ["+blend.file.getName()+" vertex="+i+" rawWeights="+Arrays.toString(originalWeights)+" rawIndices="+Arrays.toString(originalIndices)+"]"+whole,ex);}
        boolean weighted=false;for(float x:w)weighted|=x>0;if(weighted)tidy(w,ids,wo);else v.unweighted=true;for(byte[] channel:Arrays.asList(v.pos,v.norm,v.tangent)){ByteBuffer c=buf(channel);for(int k=0;k<channel.length;k+=4)check(Float.isFinite(c.getFloat(k)),"非法几何数值");}return v;
    }
    /** For a strict refusal: every vertex of the Blend buffer whose effective weights reach past the skeleton, the
     *  indices, and how many still sum to 1 without those links (links added on top of a complete set, as weights 1 and
     *  1; if they have no effect on PC, leaving them out is what PC shows), and how many have nothing left. */
    static String outOfRange(byte[] b,int boneCount){ByteBuffer bi=buf(b);int n=b.length/32,bad=0,whole=0,none=0,min=Integer.MAX_VALUE,max=-1;
        for(int i=0;i<n;i++){float total=0,kept=0;boolean out=false;
            for(int k=0;k<4;k++){float x=bi.getFloat(i*32+4*k);if(Float.isFinite(x)&&x>0)total+=x;}
            if(!(total>0)||!Float.isFinite(total))continue;
            for(int k=0;k<4;k++){float x=bi.getFloat(i*32+4*k);int id=bi.getInt(i*32+16+4*k);if(!(Float.isFinite(x)&&x/total>WEIGHT_EPSILON))continue;
                if(id<0||id>=boneCount){out=true;min=Math.min(min,id);max=Math.max(max,id);}else kept+=x;}
            if(!out)continue;bad++;if(kept==0)none++;else if(Math.abs(kept-1)<=1e-3f)whole++;}
        return "此 Blend 文件 "+n+" 个顶点里 "+bad+" 个引用骨骼库外的骨骼（编号 "+min+".."+max+"，库内 0.."+(boneCount-1)+"）；其中 "+whole+" 个去掉这些关联后其余权重总和仍为 1，"+none+" 个的有效权重全在库外";}
    /** One vertex's four weights: the same bone listed twice added together, largest first, summing to 1; empty slots 0 on bone 0. */
    static void tidy(float[] w,int[] ids,ByteBuffer out){
        float[] tw=new float[4];int[] ti=new int[4];int n=0;
        for(int k=0;k<4;k++){if(!(w[k]>0))continue;int j=0;while(j<n&&ti[j]!=ids[k])j++;if(j<n)tw[j]+=w[k];else{tw[n]=w[k];ti[n]=ids[k];n++;}}
        Integer[] order=new Integer[n];for(int k=0;k<n;k++)order[k]=k;final float[] fw=tw;final int[] fi=ti;Arrays.sort(order,(x,y)->fw[x]!=fw[y]?Float.compare(fw[y],fw[x]):Integer.compare(fi[x],fi[y]));
        float sum=0;for(int k=0;k<n;k++)sum+=tw[k];
        for(int k=0;k<4;k++){out.putFloat(4*k,k<n?tw[order[k]]/sum:0f);out.putInt(16+4*k,k<n?ti[order[k]]:0);}}
    private static byte[] uv(float u,float v,boolean flipV){check(Float.isFinite(u)&&Float.isFinite(v),"非法 UV");return buf(new byte[8]).putFloat(u).putFloat(flipV?1-v:v).array();}
    static final class ResizedImage { final int width, height; final byte[] pixels; ResizedImage(int w,int h,byte[] p){width=w;height=h;pixels=p;} }
    /** Proportionally resize RGBA8 pixels so max(w, h) <= maxSide: uses fast 2x2 box halving for integer octaves,
     *  exact area averaging for non-power-of-two ratios, and tangent-space normal renormalization when normalMap=true. */
    static ResizedImage resizeRgba(byte[] pixels,int w,int h,int maxSide,boolean normalMap){
        int limit=Math.max(64,Math.min(4096,maxSide));
        if(w<=limit&&h<=limit)return new ResizedImage(w,h,pixels);
        int big=Math.max(w,h);
        int tw=w>=h?limit:Math.max(1,(int)Math.round((double)w*limit/big));
        int th=h>=w?limit:Math.max(1,(int)Math.round((double)h*limit/big));
        while(w>=tw*2&&h>=th*2){
            int nw=w/2,nh=h/2;byte[] n=new byte[nw*nh*4];
            for(int j=0;j<nh;j++)for(int i=0;i<nw;i++){
                int p00=((j*2)*w+i*2)*4,p10=p00+4,p01=((j*2+1)*w+i*2)*4,p11=p01+4,o=(j*nw+i)*4;
                for(int c=0;c<4;c++)n[o+c]=(byte)(((pixels[p00+c]&255)+(pixels[p10+c]&255)+(pixels[p01+c]&255)+(pixels[p11+c]&255)+2)>>2);
            }
            pixels=n;w=nw;h=nh;
        }
        if(w!=tw||h!=th){
            byte[] out=new byte[tw*th*4];double sx=(double)w/tw,sy=(double)h/th;
            for(int y=0;y<th;y++){
                double y0=y*sy,y1=(y+1)*sy;int iy0=(int)Math.floor(y0),iy1=Math.min(h,(int)Math.ceil(y1));
                for(int x=0;x<tw;x++){
                    double x0=x*sx,x1=(x+1)*sx;int ix0=(int)Math.floor(x0),ix1=Math.min(w,(int)Math.ceil(x1));
                    double a0=0,a1=0,a2=0,a3=0,wsum=0;
                    for(int j=iy0;j<iy1;j++){
                        double wy=Math.min(y1,j+1)-Math.max(y0,j);if(wy<=0)continue;
                        int row=j*w;
                        for(int i=ix0;i<ix1;i++){
                            double wx=Math.min(x1,i+1)-Math.max(x0,i);if(wx<=0)continue;
                            double wt=wx*wy;wsum+=wt;int idx=(row+i)*4;
                            a0+=(pixels[idx]&255)*wt;a1+=(pixels[idx+1]&255)*wt;a2+=(pixels[idx+2]&255)*wt;a3+=(pixels[idx+3]&255)*wt;
                        }
                    }
                    int o=(y*tw+x)*4;
                    if(wsum>0){
                        out[o]=(byte)Math.max(0,Math.min(255,(int)Math.round(a0/wsum)));
                        out[o+1]=(byte)Math.max(0,Math.min(255,(int)Math.round(a1/wsum)));
                        out[o+2]=(byte)Math.max(0,Math.min(255,(int)Math.round(a2/wsum)));
                        out[o+3]=(byte)Math.max(0,Math.min(255,(int)Math.round(a3/wsum)));
                    }
                }
            }
            pixels=out;w=tw;h=th;
        }
        if(normalMap){
            for(int o=0;o<pixels.length;o+=4){
                double nx=(pixels[o]&255)/127.5-1.0,ny=(pixels[o+1]&255)/127.5-1.0,nz=(pixels[o+2]&255)/127.5-1.0;
                double len=Math.sqrt(nx*nx+ny*ny+nz*nz);
                if(len>0.1){
                    pixels[o]=(byte)Math.max(0,Math.min(255,(int)Math.round((nx/len*0.5+0.5)*255.0)));
                    pixels[o+1]=(byte)Math.max(0,Math.min(255,(int)Math.round((ny/len*0.5+0.5)*255.0)));
                    pixels[o+2]=(byte)Math.max(0,Math.min(255,(int)Math.round((nz/len*0.5+0.5)*255.0)));
                }
            }
        }
        return new ResizedImage(w,h,pixels);
    }
    /** Plan unique texture views in material order. Workers never mutate the manifest or blob. */
    static final class TextureJob {
        final File file;
        final boolean flip, normal;
        final int limit;
        final Map<String,Object> view=new LinkedHashMap<>();
        TextureJob(File f,boolean flip,int limit,boolean normal){
            file=f;this.flip=flip;this.limit=limit;this.normal=normal;
        }
        ResizedImage decode(TextureDecoder decoder)throws Exception {
            byte[] raw=decodeWithLimit(decoder,read(file),limit);
            check(raw!=null&&raw.length>=8,"纹理解码返回值无效");
            ByteBuffer header=buf(raw);
            int w=header.getInt(),h=header.getInt();
            check(w>0&&h>0&&w<=8192&&h<=8192&&raw.length==8+4L*w*h,"纹理解码尺寸无效");
            // Native DDS usually returns the target size. Keep its header until writing, avoiding a full RGBA copy.
            if(w<=limit&&h<=limit)return new ResizedImage(w,h,raw);
            return resizeRgba(Arrays.copyOfRange(raw,8,raw.length),w,h,limit,normal);
        }
        long write(ResizedImage image,BlobWriter blob)throws IOException {
            int w=image.width,h=image.height;
            view.put("width",w);view.put("height",h);view.put("data",blob.putImage(image,flip));
            return 4L*w*h;
        }
        // Budget both compressed copies and the full source resolution (DDS resizes after decoding).
        long cost(){
            try(DataInputStream in=new DataInputStream(new FileInputStream(file))){
                byte[] header=new byte[24];in.readFully(header);
                ByteBuffer b=buf(header);int w,h;
                if(b.getInt(0)==0x20534444){w=b.getInt(16);h=b.getInt(12);}
                else if(b.order(ByteOrder.BIG_ENDIAN).getLong(0)==0x89504e470d0a1a0aL){w=b.getInt(16);h=b.getInt(20);}
                else return Long.MAX_VALUE;
                if(w<1||h<1||w>8192||h>8192||file.length()>(32L<<20))return Long.MAX_VALUE;
                return (4L<<20)+2*file.length()+16L*w*h;
            }catch(IOException ex){return Long.MAX_VALUE;}
        }
    }
    private static Map<String,Object> texture(Map<String,TextureJob> jobs,File f,boolean flip,int limit,boolean normal)throws IOException {
        String ext=lower(f.getName());check(ext.endsWith(".dds")||ext.endsWith(".png"),"当前转换器支持 DDS / PNG 纹理："+f);
        String key=f.getCanonicalPath()+"|"+flip+"|"+limit+"|"+normal;
        return jobs.computeIfAbsent(key,k->new TextureJob(f,flip,limit,normal)).view;
    }
    static long writeTextures(List<TextureJob> jobs,TextureDecoder decoder,BlobWriter blob,StringBuilder log)throws Exception {
        Runtime rt=Runtime.getRuntime();
        boolean parallel=decoder instanceof TextureCache&&rt.availableProcessors()>1;
        ExecutorService worker=null;
        int pairs=0;
        long total=0,start=System.nanoTime();
        try {
            for(int i=0;i<jobs.size();i++){
                TextureJob first=jobs.get(i);
                TextureJob next=parallel&&i+1<jobs.size()?jobs.get(i+1):null;
                long budget=Math.min(256L<<20,(rt.maxMemory()-rt.totalMemory()+rt.freeMemory())/2);
                if(next==null||first.cost()>budget-next.cost()){
                    total+=first.write(first.decode(decoder),blob);
                    continue;
                }
                if(worker==null)worker=Executors.newSingleThreadExecutor();
                Future<ResizedImage> ready=worker.submit(()->next.decode(decoder));
                total+=first.write(first.decode(decoder),blob);
                try {total+=next.write(ready.get(),blob);}
                catch(ExecutionException e){
                    Throwable cause=e.getCause();
                    if(cause instanceof Exception)throw (Exception)cause;
                    if(cause instanceof Error)throw (Error)cause;
                    throw e;
                }
                pairs++;i++;
            }
        }finally{
            if(worker!=null){worker.shutdownNow();worker.awaitTermination(1,TimeUnit.MINUTES);}
        }
        if(log!=null&&!jobs.isEmpty())log.append("贴图处理：").append((System.nanoTime()-start)/1000000)
            .append(" ms，并行 ").append(pairs).append(" 对\n");
        return total;
    }
    /** Draws of one variable assignment, each resolved to its target renderer. */
    private static LinkedHashMap<Draw,Bones> resolve(Ini ini,File src,List<Bones> boneRecords,Map<String,String> mapping,Map<String,Integer> vars,Map<String,Resource> rs,StringBuilder log){return resolve(ini,src,boneRecords,mapping,vars,rs,log,null);}
    private static LinkedHashMap<Draw,Bones> resolve(Ini ini,File src,List<Bones> boneRecords,Map<String,String> mapping,Map<String,Integer> vars,Map<String,Resource> rs,StringBuilder log,String fallback){
        // The initial state may legitimately have geometry replacement disabled (e.g. Shenhe's $vision=1).
        // Reject a mod only after examining all available assignments, not before its active state is visited.
        List<Draw> core=ini.coreDraws==null?null:ini.coreDraws.get(vars);List<Draw> draws=new ArrayList<>();
        if(core!=null)for(Draw d:core){Draw x=new Draw(d.part,d.bindings,d.count,d.start);x.hash=d.hash;x.issuer=d.issuer;draws.add(x);}else draws=drawCalls(ini,vars,rs,mapping);
        gimiTextures(ini,vars,draws);thisTextures(ini,vars,draws,rs);
        if(draws.isEmpty())return new LinkedHashMap<>();
        LinkedHashMap<Draw,Bones> targets=new LinkedHashMap<>();Map<String,Bones> byHash=new HashMap<>();List<Draw> pending=new ArrayList<>();
        for(Draw d:draws){if("skip".equalsIgnoreCase(mapping.get(lower(d.part))))continue;try{Bones b=target(d.part,boneRecords,mapping);targets.put(d,b);if(!d.hash.isEmpty()){Bones prev=byHash.putIfAbsent(d.hash,b);check(prev==null||prev==b,"同一 IB hash 的部件映射到了不同渲染器："+d.hash);}}catch(IllegalArgumentException e){if(d.hash.isEmpty()||mapping.containsKey(lower(d.part)))throw e;pending.add(d);}}
        Bones fallbackBones=null;if(fallback!=null)for(Bones b:boneRecords)if(b.name.equalsIgnoreCase(fallback))fallbackBones=b;
        for(Draw d:pending){Bones b=byHash.get(d.hash);if(b==null&&fallbackBones!=null){b=fallbackBones;byHash.put(d.hash,b);if(log!=null)log.append(d.part).append(" -> ").append(b.name).append("（未匹配到渲染器名，按默认渲染器）\n");targets.put(d,b);continue;}check(b!=null,"请手工映射部件："+d.part+"（同一 hash 的其他部件也没有匹配到渲染器）");targets.put(d,b);if(log!=null)log.append(d.part).append(" -> ").append(b.name).append("（按同一 IB hash 推定）\n");}
        LinkedHashMap<Draw,Bones> ordered=new LinkedHashMap<>();for(Draw d:draws)if(targets.containsKey(d))ordered.put(d,targets.get(d));return ordered;
    }
    private static Resource[] textures(Draw d,Map<String,Resource> rs){Resource diffuse=null,light=null,normal=null;
        if("nnfix".equals(d.bindings.get("texture-role:layout"))){
            String color=d.bindings.get("texture-role:diffuse"),mask=d.bindings.get("texture-role:lightmap");
            return new Resource[]{unbound(color)?null:resource(rs,color),unbound(mask)?null:resource(rs,mask),null};
        }
        // GIMI's legacy Nahida IB identifies the normal/diffuse/lightmap layout even in older exports whose
        // filenames misleadingly say Diffuse/LightMap/Shadow. Apply per draw, only with the full three-slot layout.
        // Explicit NNFix above has priority, including on this IB. Unknown hashes keep the existing role resolver.
        if("8b268d05".equals(d.hash)&&!unbound(d.bindings.get("ps-t0"))&&!unbound(d.bindings.get("ps-t1"))&&!unbound(d.bindings.get("ps-t2")))
            return new Resource[]{resource(rs,d.bindings.get("ps-t1")),resource(rs,d.bindings.get("ps-t2")),resource(rs,d.bindings.get("ps-t0"))};
        for(Map.Entry<String,String> binding:d.bindings.entrySet())if(binding.getKey().startsWith("ps-t")&&!unbound(binding.getValue())){Resource r=resource(rs,binding.getValue());String file=lower(r.file.getName());
            // Resource names often keep the semantic role when the file is called Skin.dds or has a typo (Ayaka's
            // ResourceAyakaHeadDiffuse.hair_type_2.black points at HairDifuse_Type_2_black.dds). Preserve file hints first.
            String role=file.contains("lightmap")||file.contains("normal")||file.contains("diffuse")?file:lower(binding.getValue());
            if(role.contains("lightmap"))light=r;else if(role.contains("normal"))normal=r;else if(role.contains("diffuse"))diffuse=r;}
        Resource[] out={diffuse,light,normal};String[] gimi={"gimi:diffuse","gimi:lightmap","gimi:normalmap"};
        for(int k=0;k<3;k++)if(d.bindings.containsKey(gimi[k])){String v=d.bindings.get(gimi[k]);out[k]=unbound(v)?null:resource(rs,v);}
        String[] viaThis={"this:diffuse","this:lightmap","this:normalmap"};
        for(int k=0;k<3;k++)if(out[k]==null&&d.bindings.containsKey(viaThis[k]))out[k]=resource(rs,d.bindings.get(viaThis[k]));
        if(out[0]==null&&out[1]==null&&out[2]==null&&"orfix".equals(d.bindings.get("texture-role:layout"))){
            String n0=d.bindings.get("texture-role:normal"),n1=d.bindings.get("texture-role:diffuse"),n2=d.bindings.get("texture-role:lightmap");
            if(!unbound(n0)&&!unbound(n1)&&!unbound(n2)){out[0]=resource(rs,n1);out[1]=resource(rs,n2);out[2]=resource(rs,n0);}
            else if(!unbound(n0)&&!unbound(n1)&&unbound(n2)){out[0]=resource(rs,n0);out[1]=resource(rs,n1);}
        }
        return out;}
    /**
     * Textures given as 3DMigoto texture replacements ("[TextureOverrideXBodyDiffuse] hash = <the game's texture>
     * this = ResourceXBodyDiffuse"): on PC the game's draw of that part binds the game texture, and the override puts
     * the mod's in its place. A part's draw takes such a texture in a role it does not bind itself (ps-t, GIMI) when
     *  - the PC database names the texture hash as that role of this IB at this match_first_index, or
     *  - the override's section is the part's section name plus Diffuse / LightMap / NormalMap.
     * A face texture (Face has no IB of its own) stays the face texture swap.
     */
    private static void thisTextures(Ini ini,Map<String,Integer> vars,List<Draw> draws,Map<String,Resource> rs){
        List<String[]> ov=new ArrayList<>();   // {texture hash, section name, resource}
        for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride"))continue;Evaluated e=new Evaluated(ini,s,vars,rs);String t=e.bindings.get("this");
            if(unbound(t)||e.declaresDraw||!e.draws.isEmpty())continue;boolean buffers=false;for(String k:e.bindings.keySet())buffers|=k.equals("ib")||k.matches("vb[0-9]+");if(buffers)continue;
            ov.add(new String[]{lower(e.hash),s.name,t});}
        if(ov.isEmpty())return;
        for(Draw d:draws){Section s=ini.sections.get("textureoverride"+lower(d.part));if(s==null)continue;String first="";
            for(String l:s.lines){String[] a=kv(l);if(a!=null&&a[0].equals("match_first_index"))first=a[1].trim();}
            String stem=lower(d.part).replaceAll("[^a-z0-9]","");
            for(String[] o:ov){String role=null,why=null;
                List<String[]> hits=ini.pcTextures.get(o[0]);if(hits!=null&&!first.isEmpty())for(String[] h:hits)if(h[0].equals(lower(d.hash))&&h[1].equals(first)){role=h[2];why="PC 数据库";}
                if(role==null){String on=lower(o[1].substring("textureoverride".length())).replaceAll("[^a-z0-9]","");for(String r:new String[]{"diffuse","lightmap","normalmap"})if(on.equals(stem+r)){role=r;why="段名";}}
                if(role==null||d.bindings.containsKey("this:"+role))continue;
                d.bindings.put("this:"+role,o[2]);ini.compatibility.add("贴图替换 ["+o[1]+"]（this =）→ "+d.part+" 的"+(role.equals("diffuse")?"颜色贴图":role.equals("lightmap")?"光照贴图":"法线贴图")+"（依据"+why+"）");}}}
    /**
     * GIMI's own way to give a draw its textures: Resource\GIMI\Diffuse / LightMap / NormalMap = ref ..., then
     * run = CommandList\GIMI\SetTextures, which GIMI's d3dx.ini (not the mod) binds to the shader's slots. The roles are
     * named, so they are taken as named (bindings gimi:diffuse ...), over what file names suggest; only when the draw's
     * section runs SetTextures, as on PC nothing is bound without it.
     */
    private static void gimiTextures(Ini ini,Map<String,Integer> vars,List<Draw> draws){
        for(Draw d:draws){Section s=ini.sections.get("textureoverride"+lower(d.part));if(s==null)continue;Map<String,String> roles=new LinkedHashMap<>(),custom=new LinkedHashMap<>();boolean[] run={false};
            gimiScan(ini,s,vars,roles,custom,run,0,ini.slotFilter(s));if(run[0])for(Map.Entry<String,String> e:roles.entrySet())d.bindings.put("gimi:"+e.getKey(),e.getValue());}}
    private static void gimiScan(Ini ini,Section s,Map<String,Integer> vars,Map<String,String> roles,Map<String,String> custom,boolean[] run,int depth,int filter){
        if(depth>=16)return;
        for(String l:ini.active(s,vars,filter)){String[] a=kv(l);if(a==null)continue;
            if(a[0].startsWith("resource\\gimi\\")){String role=a[0].substring(14);if(!role.equals("diffuse")&&!role.equals("lightmap")&&!role.equals("normalmap"))continue;
                String v=resolveCustomRef(ini,custom,a[1].trim()),lv=lower(v);if(lv.startsWith("ref "))v=v.substring(4).trim();else if(lv.startsWith("copy "))v=v.substring(5).trim();roles.put(role,v);}
            else if(a[0].startsWith("resource")&&!a[0].startsWith("resource\\"))custom.put("custom-res:"+a[0],resolveCustomRef(ini,custom,a[1]));
            else if(a[0].equals("run")){Section t=ini.sections.get(lower(a[1].trim()));if(t!=null)gimiScan(ini,t,vars,roles,custom,run,depth+1,filter);else if(gimiSetTextures(a[1]))run[0]=true;}}}
    private static boolean gimiSetTextures(String commandList){return lower(commandList).replace(" ","").endsWith("\\settextures")&&lower(commandList).contains("gimi");}
    private static boolean rigid(Bones b){return b.target!=null&&((Number)b.target.get("bones")).intValue()==0;}
    private static String path(Resource r){return r==null?"-":r.file.getPath();}
    /**
     * The renderer material slot of a draw: a part name ending in a capital letter picks it (BodyA = 0, BodyB = 1 …);
     * otherwise the part's place among the sections of its IB hash by match_first_index (on the PC the IB is split in
     * the renderer's submesh order); otherwise 0. It never depends on which other draws are on.
     */
    private static int slot(Ini ini,Draw d){char last=d.part.charAt(d.part.length()-1);if(last>='A'&&last<='Z')return checkedSlot(last-'A');
        if(d.hash.isEmpty())return 0;TreeMap<Long,String> parts=new TreeMap<>();
        for(Section s:ini.sections.values()){if(!lower(s.name).startsWith("textureoverride"))continue;String h="";Long first=null;
            for(String l:s.lines){String[] a=kv(l);if(a==null)continue;if(a[0].equals("hash"))h=lower(a[1]);if(a[0].equals("match_first_index"))try{first=Long.parseLong(a[1].trim());}catch(NumberFormatException e){}}
            if(h.equals(d.hash)&&first!=null)parts.put(first,lower(s.name.substring(15)));}
        int i=0;for(String n:parts.values()){if(n.equals(lower(d.part)))return checkedSlot(i);i++;}return 0;}
    private static int checkedSlot(int s){check(s<64,"材质槽越界");return s;}
    /** What a combination draws, without reading buffers: used to find the variables that actually change the model. */
    private static String signature(Ini ini,File src,List<Bones> boneRecords,Map<String,String> mapping,Map<String,Integer> vars,String fallback)throws Exception{
        Map<String,Resource> rs=resources(ini,src,vars);LinkedHashMap<Draw,Bones> resolved=resolve(ini,src,boneRecords,mapping,vars,rs,null,fallback);
        StringBuilder s=new StringBuilder(!resolved.isEmpty()||geometryOverride(ini,vars,rs)?"replace\n":"original\n");
        for(Map.Entry<Draw,Bones> e:resolved.entrySet()){Draw d=e.getKey();Resource[] t=textures(d,rs);
            s.append(e.getValue().name).append('|').append(d.part).append('#').append(slot(ini,d)).append('|').append(path(stream(rs,d.bindings,0))).append('|').append(path(rigid(e.getValue())?null:stream(rs,d.bindings,1))).append('|').append(path(stream(rs,d.bindings,2))).append('|').append(path(resource(rs,d.bindings.get("ib")))).append('|').append(d.start).append('|').append(d.count).append('|').append(path(t[0])).append(path(t[1])).append(path(t[2])).append('\n');}
        return s.toString();}
    // A small overrun at the end of a triangle list can come from a stale export count.
    // Never repair a bad start, a partial triangle, an automatic draw or a major mismatch.
    static int drawCount(int start,int requested,int available){
        check(start>=0&&start<available,"drawindexed 范围：起点 "+start+"，索引总数 "+available);
        int remaining=available-start;
        int count=requested==-1?remaining:requested;
        check(count>0&&count%3==0,"drawindexed 范围：索引数量不是正的三角形倍数 "+count);
        if(count<=remaining)return count;
        int excess=count-remaining;
        check(remaining%3==0 && excess<=96 && excess*50L<=count,
            "drawindexed 范围：起点 "+start+"，请求 "+count+"，剩余 "+remaining);
        return remaining;
    }
    private static void collect(Ini ini,File src,List<Bones> boneRecords,Map<String,String> mapping,Map<String,Integer> vars,int combo,Build b,StringBuilder log,String fallback)throws Exception {
        Map<String,Resource> rs=resources(ini,src,vars);LinkedHashMap<Draw,Bones> targets=resolve(ini,src,boneRecords,mapping,vars,rs,combo==0?log:null,fallback);
        for(Map.Entry<Draw,Bones> entry:targets.entrySet()){Draw d=entry.getKey();Bones target=entry.getValue();Group g=b.groups.computeIfAbsent(lower(target.name),k->new Group(target,"Part"+b.groups.size()));
            boolean rigid=rigid(target);
            Resource pos=stream(rs,d.bindings,0),blend=rigid?new Resource(pos.file,32,""):stream(rs,d.bindings,1),tex=stream(rs,d.bindings,2),indices=resource(rs,d.bindings.get("ib"));check(indices!=null,"缺少索引流");
            if(combo==0)log.append(d.part).append(": Position=").append(pos.file.getName()).append(", Blend=").append(blend.file.getName()).append(", Texcoord=").append(tex.file.getName()).append('\n');
            byte[] p=b.cache.get(pos.file),bl=rigid?null:b.cache.get(blend.file),t=b.cache.get(tex.file),ix=b.cache.get(indices.file);if(p==null){p=read(pos.file);b.cache.put(pos.file,p);}if(rigid){check(pos.stride>=40||pos.stride==28,"静态武器 Position 顶点布局尚不支持：stride="+pos.stride);bl=new byte[p.length/pos.stride*32];ByteBuffer weights=buf(bl);for(int v=0;v<bl.length;v+=32)weights.putFloat(v,1f);}else if(bl==null){bl=read(blend.file);b.cache.put(blend.file,bl);}if(t==null){t=read(tex.file);b.cache.put(tex.file,t);}if(ix==null){ix=read(indices.file);b.cache.put(indices.file,ix);}
            int stride=lower(indices.format).contains("r16_uint")?2:lower(indices.format).contains("r32_uint")?4:indices.stride;check(stride==2||stride==4,"索引格式必须为 R16_UINT 或 R32_UINT");check(ix.length%stride==0,"索引流长度");
            int count=drawCount(d.start,d.count,ix.length/stride);
            if(count<d.count)ini.compatibility.add("drawindexed 尾部越界："+indices.file.getName()+" 起点 "+d.start+"，请求 "+d.count+"，仅转换有效的 "+count+" 个索引，忽略 "+(d.count-count)+" 个库外索引");
            Resource[] tx=textures(d,rs);
            // Skinned draws that retain the game's diffuse use its UV convention, even with shared input streams.
            boolean flipV=rigid||tx[0]!=null;
            String streamId=identity(pos)+"|"+(rigid?"rigid":identity(blend))+"|"+identity(tex)+"|"+flipV;
            String rangeKey=streamId+"|"+identity(indices)+"|"+stride+"|"+d.start+"|"+count;
            int[] range=g.ranges.get(rangeKey);
            if(range==null){
                int[] remap=g.compact.get(streamId);
                if(remap==null){remap=new int[Math.min(p.length/pos.stride,Math.min(bl.length/32,t.length/tex.stride))];g.compact.put(streamId,remap);g.positionStreams.put(remap,pos);}
                int start=g.indices.size();ByteBuffer ib=buf(ix);
                for(int j=0;j<count;j++){
                    int old=stride==2?(ib.getShort((d.start+j)*2)&65535):ib.getInt((d.start+j)*4);
                    check(old>=0&&old<remap.length,"顶点索引越界");
                    int compact=remap[old]-1;
                    if(compact<0){
                        compact=g.vertices.size();check(compact<500000,"顶点数超限");remap[old]=compact+1;
                        g.vertices.add(vertex(pos,blend,tex,p,bl,t,old,target.count,b.animationBoneFallback?g.extraBones:null,flipV));
                    }
                    g.indices.add(compact);
                }
                range=new int[]{start,count};g.ranges.put(rangeKey,range);
            }
            ComboRows rows=g.combos.computeIfAbsent(combo,k->new ComboRows());String materialKey=path(tx[0])+"|"+path(tx[1])+"|"+path(tx[2])+"|"+flipV;
            if("8b268d05".equals(d.hash)&&!"nnfix".equals(d.bindings.get("texture-role:layout"))&&tx[0]!=null&&tx[1]!=null&&tx[2]!=null)
                ini.compatibility.add("已按纳西妲 IB 8b268d05 识别贴图：ps-t0 为法线，ps-t1 为颜色，ps-t2 为光照遮罩（优先于文件名）");
            MaterialDef m=b.materials.get(materialKey);if(m==null){m=new MaterialDef();m.name="Material"+b.materials.size();m.diffuse=tx[0];m.light=tx[1];m.normal=tx[2];m.flipRows=flipV;b.materials.put(materialKey,m);}
            rows.rows.add(new String[]{m.name,Integer.toString(slot(ini,d))});rows.subs.add(range);rows.sites.add(d.site);
        }
    }
    /**
     * Vertices the mod author left without any bone weight (all four 0). On PC such a vertex is skinned by nothing and
     * collapses to the origin (a spike towards the feet); here it takes the weights of the nearest weighted vertex of the
     * same part, which is where it was meant to move with. A part with no weighted vertex at all is refused.
     */
    static int fixUnweighted(Group g){
        IntList bad=new IntList(),good=new IntList();for(int i=0;i<g.vertices.size();i++)(g.vertices.unweighted(i)?bad:good).add(i);
        if(bad.size()==0)return 0;
        check(good.size()>0,g.bones.name+"：所有顶点的权重都是 0（MOD 没有绑定骨骼），无法转换");
        check(bad.size()<=20000,g.bones.name+"：有 "+bad.size()+" 个顶点没有权重（MOD 本身的问题），太多了，无法自动修补");
        float[] gp=new float[good.size()*3];for(int j=0;j<good.size();j++)for(int k=0;k<3;k++)gp[j*3+k]=g.vertices.position(good.data[j],k);
        for(int j=0;j<bad.size();j++){int i=bad.data[j];float x=g.vertices.position(i,0),y=g.vertices.position(i,1),z=g.vertices.position(i,2);int best=0;double bd=Double.MAX_VALUE;
            for(int k=0;k<good.size();k++){double dx=gp[k*3]-x,dy=gp[k*3+1]-y,dz=gp[k*3+2]-z,d=dx*dx+dy*dy+dz*dz;if(d<bd){bd=d;best=k;}}
            g.vertices.copyWeights(i,good.data[best]);}
        return bad.size();}
    /** model.bin: written front to back with its CRC-32; put() returns the [offset, length] view of what it wrote. */
    static final class BlobWriter implements Closeable {
        static final long MAX=768L<<20;
        final OutputStream out;final java.util.zip.CRC32 crc=new java.util.zip.CRC32();long size;
        BlobWriter(File f)throws IOException{out=new BufferedOutputStream(new FileOutputStream(f),1<<16);}
        private void raw(byte[] b,int off,int len)throws IOException{check(size+len<=MAX,"模型数据超过 768 MB");out.write(b,off,len);crc.update(b,off,len);size+=len;}
        private long align()throws IOException{int pad=(int)((16-size%16)%16);if(pad>0)raw(new byte[pad],0,pad);return size;}
        List<Object> put(byte[] b)throws IOException{long at=align();raw(b,0,b.length);return Arrays.<Object>asList(at,(long)b.length);}
        List<Object> putImage(ResizedImage image,boolean flip)throws IOException{
            long at=align();int stride=image.width*4,bytes=stride*image.height,offset=image.pixels.length-bytes;
            if(flip)for(int row=image.height-1;row>=0;row--)raw(image.pixels,offset+stride*row,stride);
            else raw(image.pixels,offset,bytes);
            return Arrays.<Object>asList(at,(long)bytes);
        }
        @Override public void close()throws IOException{out.close();}
    }
    private static List<Object> emitParts(Build b,BlobWriter blob)throws Exception {
        List<Object> parts=new ArrayList<>();
            for(Group g:b.groups.values()){
                int n=g.vertices.size(),ni=g.indices.size();
                check(n>0&&n<=500000&&ni>0&&ni<=15000000&&ni%3==0,"部件尺寸越界");for(ComboRows c:g.combos.values()){check(c.subs.size()<=256,"同时绘制超过 256 次");check(mergedSubmeshCount(c.rows)<=64,"子网格超过 64");}
                int bones=g.bones.synthetic?g.vertices.requiredBones:g.bones.count;
                Map<String,Object> data=new LinkedHashMap<>();
                data.put("positions",blob.put(g.vertices.column(12,0)));data.put("normals",blob.put(g.vertices.column(12,12)));data.put("uv",blob.put(g.vertices.column(8,24)));
                ByteBuffer ix=buf(new byte[4*ni]);for(int i=0;i<ni;i++)ix.putInt(g.indices.data[i]);data.put("indices",blob.put(ix.array()));
                data.put("weights",blob.put(g.vertices.column(32,32)));
                data.put("colors",blob.put(g.vertices.column(4,64)));data.put("tangents",blob.put(g.vertices.column(16,68)));
                for(int e=0;e<g.vertices.extras;e++)data.put("uv"+(e+2),blob.put(g.vertices.column(8,84+8*e)));
                Map<String,Object> part=Json.of("name",g.name,"renderer",g.bones.name,"bones",bones,"vertices",n,"indices",ni,"data",data);
                if(!g.bones.synthetic){Map<String,Object> sk=Json.of("bones",g.bones.names,"bindposes",blob.put(g.bones.binds));if(g.bones.parents!=null)sk.put("parents",new ArrayList<Object>(g.bones.parents));part.put("skeleton",sk);}
                if(g.bones.target!=null)part.put("target",g.bones.target);
                // A part not drawn at all with the initial values (only possible after falling back to them) shows nothing.
                part.put("draws",g.draws!=null?g.draws:Collections.singletonList(Json.of("start",0,"count",0,"material",b.materials.values().iterator().next().name,"slot",0)));parts.add(part);
            }
        return parts;
    }
    private static List<Object> emitMaterials(Build b,TextureDecoder decode,BlobWriter blob,Options o,StringBuilder log)throws Exception {
        Set<File> uniqueDiffuse=new HashSet<>();
        for(MaterialDef m:b.materials.values())if(m.diffuse!=null)uniqueDiffuse.add(m.diffuse.file);
        int[] limits=(o!=null?o:new Options()).resolveTextureLimits(uniqueDiffuse.size(),log);
        int mainMax=limits[0],auxMax=limits[1];
        List<Object> materials=new ArrayList<>();Map<String,TextureJob> jobs=new LinkedHashMap<>();
        for(MaterialDef m:b.materials.values()){
            Map<String,Object> e=Json.of("name",m.name);boolean flipRows=m.flipRows;
            if(m.diffuse==null&&m.light==null&&m.normal==null)e.put("original",true);
            if(m.diffuse!=null)e.put("main",texture(jobs,m.diffuse.file,flipRows,mainMax,false));
            if(m.light!=null)e.put("lightmap",texture(jobs,m.light.file,flipRows,auxMax,false));
            if(m.normal!=null)e.put("normalmap",texture(jobs,m.normal.file,flipRows,auxMax,true));
            materials.add(e);
        }
        long totalBytes=writeTextures(new ArrayList<>(jobs.values()),decode,blob,log);
        if(log!=null&&!jobs.isEmpty()){
            log.append("贴图分辨率：主贴图上限 ").append(mainMax).append("，光照/法线上限 ").append(auxMax)
               .append("，共 ").append(jobs.size()).append(" 张去重贴图（约 ")
               .append(Math.max(1,(totalBytes+(1<<19))>>20)).append(" MiB）\n");
        }
        return materials;
    }
    /** Parts and textures share one blob. Source buffers/remaps are not needed during texture decoding. */
    private static Map<String,Object> emit(File out,Build b,int combos,TextureDecoder decode,Options o,StringBuilder log)throws Exception {
        b.cache.clear();for(Group g:b.groups.values()){g.compact.clear();g.positionStreams.clear();g.ranges.clear();}
        try(BlobWriter blob=new BlobWriter(new File(out,"model.bin"))){
            List<Object> parts=emitParts(b,blob);b.groups.clear();
            List<Object> materials=emitMaterials(b,decode,blob,o,log);blob.out.flush();
            return Json.of("blob",Json.of("file","model.bin","size",blob.size,"crc32",blob.crc.getValue()),"parts",parts,"materials",materials);
        }
    }
    /** A JSON request in, a JSON reply out (logic_import.hpp). */
    public interface Rehearsal {String run(String request)throws Exception;}
    /** The same for the 3DMigoto backend's draws (logic_import.hpp drawsJson). */
    public interface CoreDraws {String run(String request)throws Exception;}
    /** The Present program follows the game (its clock, its draws), so no order can be rehearsed; what it draws can
     *  still be converted as outfits, for the logic core to pick in the game. */
    static final class Driven extends IllegalArgumentException {Driven(String m){super(m);}}
    /** A bounded frame loop, compiled from Present: the counter / modulo / wrap pattern (present-loop), or else what
     *  the logic core's rehearsal of the program finds (present-sequence: frames by the values of what the draws read,
     *  and the order without input). Other dynamic programs fail explicitly. */
    static final class Animation {
        boolean stableWeights=true;String variable;int first,last,step,initial;double counter,period,counterStep;final List<Integer> values=new ArrayList<>();
        final List<Map<String,Integer>> assignments=new ArrayList<>();final List<Integer> sequence=new ArrayList<>();int loop;String rehearsal="";
        /** The variables a frame is converted with. */
        Map<String,Integer> vars(Ini ini,int frame){Map<String,Integer> v=new LinkedHashMap<>(ini.vars);if(sequence.isEmpty())v.put(variable,values.get(frame));else v.putAll(assignments.get(frame));return v;}
        static Animation parse(Ini ini,File src,Rehearsal r)throws Exception{
            try{return parse(ini);}
            catch(IllegalArgumentException ex){
                if(hasMenu2dSection(ini))return null;
                if(r==null||ini.sections.get("present")==null)throw ex;
                return rehearsed(ini,src,r,ex.getMessage());}}
        /** The program's frames from the logic core; null when what is drawn never changes (an ordinary model then). */
        static Animation rehearsed(Ini ini,File src,Rehearsal r,String why)throws Exception{
            List<File> files=logicSet(ini,src);check(!files.isEmpty()&&files.size()<=64,why+"；逻辑核心预演：INI 文件数 "+files.size());
            List<Object> list=new ArrayList<>();String main=null;
            for(File f:files){String body=ModConfig.source(f);String ns=logicNamespace(src,placed(ini,src,f),body);list.add(Json.of("namespace",ns,"text",body));if(f.getCanonicalFile().equals(ini.file.getCanonicalFile()))main=ns;}
            check(main!=null,why+"；逻辑核心预演：主 INI 不在 XXMI 会加载的文件里");
            Map<String,Object> j=Json.obj(Json.parse(r.run(Json.write(Json.of("main",main,"files",list)))),"预演结果");
            if(!Boolean.TRUE.equals(j.get("ok"))){String m=why+"；逻辑核心预演也无法确定："+j.get("reason");if(Boolean.TRUE.equals(j.get("external")))throw new Driven(m);throw new IllegalArgumentException(m);}
            Animation a=new Animation();
            for(Object x:Json.arr(j.get("frames"),"预演 frames",1,64)){Map<String,Integer> m=new LinkedHashMap<>();for(Map.Entry<String,Object> e:Json.obj(x,"预演 frame").entrySet()){check(e.getKey().startsWith("$"),"预演变量："+e.getKey());m.put(e.getKey(),(int)Json.integer(e.getValue(),e.getKey(),-1000000,1000000));}a.assignments.add(m);}
            if(a.assignments.size()<2)return null;
            for(Object x:Json.arr(j.get("sequence"),"预演 sequence",1,1<<20))a.sequence.add((int)Json.integer(x,"预演 sequence",0,a.assignments.size()-1));
            a.loop=(int)Json.integer(j.get("loop"),"预演 loop",0,a.sequence.size()-1);for(int i=0;i<a.assignments.size();i++)a.values.add(i);
            StringBuilder t=new StringBuilder("逻辑核心预演 ").append(j.get("states")).append(" 个程序状态、").append(j.get("presents")).append(" 次 Present");
            for(Object p:Json.arr(j.get("phases"),"phases",0,4096)){Map<String,Object> ph=Json.obj(p,"phase");t.append("；").append(ph.get("var")).append(" 只按取余使用，按相位（模 ").append(ph.get("modulus")).append("）比较");}
            List<Object> keys=Json.arr(j.get("keys"),"keys",0,4096);if(!keys.isEmpty())t.append("；探索了按键 ").append(keys).append("，其中 ").append(j.get("keyFrames")).append(" 帧只有按键能到");
            for(Object n:Json.arr(j.get("notes"),"notes",0,4096))t.append("；").append(n);
            t.append("；未采用取余循环的原因：").append(why);a.rehearsal=t.toString();return a;}
        static double number(Ini ini,String expression){String x=lower(expression.trim());Double n=x.startsWith("$")?ini.numbers.get(x):Double.valueOf(x);check(n!=null&&Double.isFinite(n),"动画常量无效："+expression);return n;}
        static int integer(Ini ini,String x){double n=number(ini,x);check(n==Math.rint(n)&&Math.abs(n)<=1000000,"动画帧号必须是整数："+x);return (int)n;}
        static Animation parse(Ini ini){
            Section present=ini.sections.get("present");if(present==null)return null;List<String> model=conditionVars(ini);boolean dynamic=false;
            Set<Section> ticks=new LinkedHashSet<>();conversionSections(ini,present,ticks);
            // Present changes what is drawn: a draw variable set from a variable, or set at all under an if on one (a
            // constant written when a counter reaches a value is still a change over time; an unconditional reset is not).
            for(Section section:ticks){List<Boolean> open=new ArrayList<>();
                for(String l:section.lines){String x=lower(l).replaceAll("\\s+","").replaceFirst("^post","");
                    if(x.startsWith("if")&&!x.startsWith("if=")){open.add(x.contains("$"));continue;}
                    if(x.startsWith("elseif")||x.startsWith("elif")){if(!open.isEmpty())open.set(open.size()-1,open.get(open.size()-1)||x.contains("$"));continue;}
                    if(x.equals("endif")){if(!open.isEmpty())open.remove(open.size()-1);continue;}
                    int eq=x.indexOf('=');if(eq<=0||!model.contains(x.substring(0,eq)))continue;
                    if(x.substring(eq+1).contains("$")||open.contains(Boolean.TRUE))dynamic=true;}}
            if(!dynamic)return null;
            List<String> lines=new ArrayList<>();for(String l:present.lines)lines.add(lower(l).replaceAll("\\s+",""));
            String why="暂不支持此 Present 动画程序；目前仅支持按计数器取余、递增帧号并循环的模型动画，无法作为普通款式合并";
            check(lines.size()==8,why);
            Matcher timing=Pattern.compile("if(\\$[a-z_][a-z0-9_]*)%(.+)==0").matcher(lines.get(0));
            Matcher bound=Pattern.compile("if(\\$[a-z_][a-z0-9_]*)<(.+)").matcher(lines.get(1));
            check(timing.matches()&&bound.matches(),why);Animation a=new Animation();a.variable=bound.group(1);
            check(model.contains(a.variable),why);for(String v:model)check(v.equals(a.variable),"动画同时带其他绘制款式变量，暂不支持："+v);
            String increment=a.variable+"="+a.variable+"+",clock=timing.group(1);
            check(lines.get(2).startsWith(increment)&&lines.get(3).equals("else")&&lines.get(4).startsWith(a.variable+"=")&&lines.get(5).equals("endif")&&lines.get(6).equals("endif")&&lines.get(7).startsWith("post"+clock+"="+clock+"+"),why);
            a.first=integer(ini,lines.get(4).substring(a.variable.length()+1));a.last=integer(ini,bound.group(2));a.step=integer(ini,lines.get(2).substring(increment.length()));
            a.initial=integer(ini,a.variable);a.counter=number(ini,clock);a.period=number(ini,timing.group(2));a.counterStep=number(ini,lines.get(7).substring(("post"+clock+"="+clock+"+").length()));
            check(a.first<=a.last&&a.step>0&&a.period>0&&a.counterStep>0&&a.period<=1000000&&a.counterStep<=1000000,"动画循环边界或周期无效");
            int frame=a.initial;do{check(!a.values.contains(frame)&&a.values.size()<64,"动画超过 64 帧或帧序列不闭合");a.values.add(frame);frame=frame<a.last?frame+a.step:a.first;}while(frame!=a.initial);
            return a;
        }
        Map<String,Object> json(List<Object> frames){if(!sequence.isEmpty())return Json.of("kind","present-sequence","stableWeights",stableWeights,"sequence",sequence,"loop",loop,"frames",frames);
            return Json.of("kind","present-loop","stableWeights",stableWeights,"variable",variable,"first",first,"last",last,"step",step,"initial",initial,"counter",counter,"period",period,"counterStep",counterStep,"frames",frames);}
    }
    private static void memoryBudget(Ini ini,File src,List<Bones> bones,Map<String,String> map,List<Map<String,Integer>> assignments,String fallback,StringBuilder log)throws Exception {
        Map<String,Long> streams=new HashMap<>();Set<String> ranges=new HashSet<>();long indices=0,input=0;
        for(Map<String,Integer> vars:assignments){Map<String,Resource> rs=resources(ini,src,vars);for(Map.Entry<Draw,Bones> entry:resolve(ini,src,bones,map,vars,rs,null,fallback).entrySet()){Draw d=entry.getKey();boolean rigid=rigid(entry.getValue());
            Resource p=stream(rs,d.bindings,0),b=rigid?null:stream(rs,d.bindings,1),t=stream(rs,d.bindings,2),ix=resource(rs,d.bindings.get("ib"));check(ix!=null&&(p.stride>=40||(rigid&&p.stride==28))&&(rigid||b.stride==32)&&t.stride>=12,"顶点流或索引流无效");
            int stride=lower(ix.format).contains("r16_uint")?2:lower(ix.format).contains("r32_uint")?4:ix.stride;check(stride==2||stride==4,"索引格式必须为 R16_UINT 或 R32_UINT");
            long count=d.count<0?ix.file.length()/stride-d.start:d.count;check(count>0&&count<=15000000,"drawindexed 范围");String id=identity(p)+"|"+(rigid?"rigid":identity(b))+"|"+identity(t)+"|"+(rigid||textures(d,rs)[0]!=null);
            long vertices=Math.min(p.file.length()/p.stride,Math.min(rigid?p.file.length()/p.stride:b.file.length()/32,t.file.length()/t.stride));streams.put(id,vertices);
            if(ranges.add(id+"|"+identity(ix)+"|"+d.start+"|"+count))indices+=count;
            input=Math.max(input,p.file.length()+(rigid?0:b.file.length())+t.file.length()+ix.file.length());}}
        long vertices=0;for(long n:streams.values())vertices+=n;
        long estimate=vertices*128+indices*6+input+16L*1024*1024,budget=Math.min(160L*1024*1024,Runtime.getRuntime().maxMemory()/2);
        log.append("转换内存预算：几何估算 ").append(estimate/1024/1024).append(" MiB，预算 ").append(budget/1024/1024).append(" MiB\n");
        check(estimate<=budget,"模型几何预计超出转换内存预算（"+estimate/1024/1024+" / "+budget/1024/1024+" MiB）；请减少同时转换的款式或拆分动画资源");
    }
    /** The INI files XXMI loads for a mod (include_recursive with exclude_recursive = DISABLED*): every .ini under the
     *  folder except DISABLED* and desktop.ini, a folder's files (case-insensitive order) before its subfolders. */
    /** The INIs XXMI loads with this scheme switched on: what it loads from the mod folder, with the converted INI in
     *  and the other model INIs (the other schemes) out, as a PC user switches one scheme on and the rest off. */
    static List<File> logicSet(Ini ini,File src)throws Exception{List<File> files=new ArrayList<>();logicFiles(src,files,0);File main=ini.file.getCanonicalFile();boolean in=false;
        for(Iterator<File> it=files.iterator();it.hasNext();){File f=it.next().getCanonicalFile();if(f.equals(main)){in=true;continue;}if(ModConfig.geometry(f))it.remove();}
        if(!in)files.add(ini.file);return files;}
    /** Where XXMI sees an INI of the set: the converted one at the folder it is switched on in (its namespace and its
     *  relative paths as on PC once moved there), the others where they are. */
    static File placed(Ini ini,File src,File f)throws Exception{return f.getCanonicalFile().equals(ini.file.getCanonicalFile())?new File(ModConfig.switchedOn(src,f),f.getName()):f;}
    private static void logicFiles(File dir,List<File> out,int depth){File[] all=dir.listFiles();if(all==null||depth>8)return;
        List<File> files=new ArrayList<>(),dirs=new ArrayList<>();for(File f:all){String n=lower(f.getName());if(n.startsWith("disabled")||n.equals("desktop.ini")||n.startsWith("."))continue;
            if(f.isDirectory())dirs.add(f);else if(n.endsWith(".ini"))files.add(f);}
        Comparator<File> order=(a,b)->lower(a.getName()).compareTo(lower(b.getName()));files.sort(order);dirs.sort(order);out.addAll(files);for(File d:dirs)logicFiles(d,out,depth+1);}
    private static final String[] LOGIC_FIELDS={"ib","position","blend","texcoord","ps-t0","ps-t1","ps-t2"};
    /** The namespace XXMI gives an INI: Mods\<mod folder>\<path>, or what its "namespace =" line (before the first
     *  section) says. */
    private static String logicNamespace(File root,File f,String text)throws Exception{String ns="Mods\\"+root.getName()+"\\"+f.getCanonicalPath().substring(root.getCanonicalPath().length()+1).replace('/','\\');
        return new MigotoIni(false).add(ns,text);}
    /** Every [Resource] of the logic INIs by the key the logic core gives it (lowercase "resource\<namespace>\<name>"),
     *  and what it is: the file it resolves to under the mod (relative to its INI, as 3DMigoto resolves it, letter case
     *  matched like the conversion does) and the layout keys. Equal identities are the same resource to a renderer.
     *  The game side has no access to the mod folder; it looks resources up here (logic_game.hpp), so both use one rule. */
    private static Map<String,String> logicResources(File root,List<File> files,List<String> namespaces,List<String> texts)throws Exception{
        Map<String,String> out=new TreeMap<>();String base=root.getCanonicalPath();
        for(int i=0;i<files.size();i++){
          MigotoIni parsed=new MigotoIni(false);
          parsed.add(namespaces.get(i),texts.get(i));
          for(MigotoIni.Section s:parsed.sections.values()){
            if(!lower(s.local).startsWith("resource")||s.local.length()<=8)continue;
            Map<String,String> fields=new LinkedHashMap<>();
            for(MigotoIni.Line line:s.lines)fields.putIfAbsent(lower(line.key),line.val);
            String key=MigotoIni.lower(s.name);
            if(!out.containsKey(key))out.put(key,logicIdentity(root,base,files.get(i),fields,key));
          }
        }
        return out;}
    private static String logicIdentity(File root,String base,File ini,Map<String,String> kv,String key){String id;String file=kv.get("filename");
        if(file!=null){try{String rel=ini.getParentFile().getCanonicalPath().substring(base.length());rel=(rel.startsWith(File.separator)?rel.substring(1)+"/":rel.isEmpty()?"":rel+"/")+file.replace('\\','/').replace("\"","").trim();
                File r=inside(root,rel);id="file:"+lower(r.getCanonicalPath().substring(base.length()+1).replace('\\','/'));}
            catch(Exception ex){id="outside:"+lower(file.trim());}}
        else if(kv.containsKey("data")){String d=lower(kv.get("data"));id="data:"+(d.length()<=128?d:Integer.toHexString(d.hashCode())+":"+d.length());}
        else id="empty:"+key;
        for(String k:new String[]{"type","stride","format","width","height","depth","mips","array","byte_width"})if(kv.containsKey(k))id+=","+k+"="+lower(kv.get(k));
        return id;}
    /** What the logic core gives a binding as: the identity of the [Resource] it names (looked up like the core does:
     *  the main INI's namespace first, then the global name), "null", or "-" when nothing is bound. Null: not known. */
    private static String logicRef(String v,Map<String,String> table,String mainNs){if(v==null)return "-";String n=lower(v.replaceFirst("(?i)^ref(?:erence)?\\s+","").trim());if(n.equals("null"))return "null";
        if(!n.startsWith("resource"))return null;String own="resource\\"+lower(mainNs)+"\\"+n.substring(8);String id=table.get(own);return id!=null?id:table.get(n);}
    /** A TextureOverride section as 3DMigoto matches and orders it: hash, match_first_index, match_priority, name. */
    static final class LogicSection {String name,hash="";Long first;int priority;}
    private static List<LogicSection> logicSections(Ini ini,StringBuilder why){List<LogicSection> out=new ArrayList<>();
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){LogicSection x=new LogicSection();x.name=s.name.substring(15);
            for(String l:s.lines){String[] a=kv(l);if(a==null)continue;
                try{if(a[0].equals("hash"))x.hash=lower(a[1].trim());if(a[0].equals("match_first_index"))x.first=Long.parseLong(a[1].trim());if(a[0].equals("match_priority"))x.priority=Integer.parseInt(a[1].trim());}
                catch(NumberFormatException ex){why.append(s.name).append(" 的 ").append(a[0]).append(" 不是数字");return null;}}
            out.add(x);}
        return out;}
    /** One part's signature for one assignment, in the form the game side computes from the logic core's selection:
     *  "hidden" (handling = skip, no draw of its own), "original" (the game draws it), or its draws in 3DMigoto's
     *  order (match_priority, section name, command order), each with its range and the identity of every field,
     *  "original|" first when the game's own draw is not skipped. Null with the reason when it cannot be stated. */
    private static String logicSignature(List<Draw> draws,boolean skip,Map<String,LogicSection> byName,Map<String,String> table,String mainNs,StringBuilder why){
        if(draws.isEmpty())return skip?"hidden":"original";
        List<Draw> order=new ArrayList<>(draws);
        order.sort((x,y)->{LogicSection a=byName.get(x.issuer),b=byName.get(y.issuer);int pa=a==null?0:a.priority,pb=b==null?0:b.priority;return pa!=pb?Integer.compare(pa,pb):("TextureOverride"+x.issuer).compareTo("TextureOverride"+y.issuer);});
        StringBuilder out=new StringBuilder(skip?"":"original|");
        for(Draw d:order){for(String k:d.bindings.keySet())if(k.startsWith("compat:")||k.startsWith("texture-role:")){why.append(d.part).append(" 用了 TexFx / ORFix 兼容转换");return null;}
            out.append("kind=drawindexed;count=").append(d.count<0?"auto":Integer.toString(d.count)).append(";start=").append(d.start).append(";base=0;");
            for(String f:LOGIC_FIELDS){String v=f.equals("ib")||f.startsWith("ps-t")?d.bindings.get(f):d.bindings.get(streamKey(f.equals("position")?0:f.equals("blend")?1:2));
                String id=logicRef(v,table,mainNs);if(id==null){why.append(d.part).append(" 的 ").append(f).append(" = ").append(v).append(" 不是本 MOD 的 [Resource]");return null;}
                out.append(f).append('=').append(id).append(';');}
            out.append('|');}
        return out.toString();}
    /** For the 3DMigoto logic core in the game (experiments.logicCore): the mod's INI files in logic/ with the
     *  identity of every [Resource]; the draws the runtime replays every frame, in the GIMI layout of a character (the
     *  Position and Blend buffers are matched in the skinning pass, the Texcoord buffer and the IB at each part's
     *  draw, vertex buffers checked before the IB); where each field of a part's draws is read; and per frame each
     *  part's signature (logicSignature), by which the runtime picks the prebuilt frame. Null, with the reason in the
     *  log, when that cannot be stated; the old frame loop plays the model then. */
    /** The logic data of a frame animation: each frame's signatures under "frames". */
    @SuppressWarnings("unchecked")
    private static Map<String,Object> logic(Ini ini,File src,Animation an,Map<String,String> mapping,File out,StringBuilder log)throws Exception{
        List<Map<String,Integer>> assignments=new ArrayList<>();for(int i=0;i<an.values.size();i++)assignments.add(an.vars(ini,i));
        Map<String,Object> data=logicData(ini,src,assignments,mapping,out,log,"帧");if(data==null)return null;List<Object> sigs=(List<Object>)data.remove("choices"),frames=new ArrayList<>();
        for(int i=0;i<sigs.size();i++)frames.add(Json.of("value",an.values.get(i),"draws",sigs.get(i)));data.put("frames",frames);return data;}
    /** The logic data of an outfit model: per converted assignment (one for each distinct drawn result) its values of
     *  the model's variant variables and its signatures, under "variants". */
    @SuppressWarnings("unchecked")
    static Map<String,Object> logicVariants(Ini ini,File src,List<Map<String,Integer>> kept,Collection<String> variables,Map<String,String> mapping,File out,StringBuilder log)throws Exception{
        return logicVariants(ini,src,kept,kept,variables,mapping,out,log);}
    @SuppressWarnings("unchecked")
    static Map<String,Object> logicVariants(Ini ini,File src,List<Map<String,Integer>> keptReal,List<Map<String,Integer>> keptVirt,Collection<String> variables,Map<String,String> mapping,File out,StringBuilder log)throws Exception{
        if(keptReal.size()>256){log.append("逻辑核心数据：").append(keptReal.size()).append(" 种绘制结果，超过 256，不写入\n");return null;}
        Map<String,Object> data=logicData(ini,src,keptReal,mapping,out,log,"种款式");if(data==null)return null;List<Object> sigs=(List<Object>)data.remove("choices"),variants=new ArrayList<>();
        for(int i=0;i<sigs.size();i++){Map<String,Object> values=new LinkedHashMap<>();for(String v:variables)values.put(v,keptVirt.get(i).get(v));variants.add(Json.of("assignment",values,"draws",sigs.get(i)));}
        data.put("variants",variants);return data;}
    /** What frames and outfits share: files, resources, the draws replayed, fields; per assignment the signatures
     *  ("choices", taken out by the callers). unit names the choices in the log. */
    /** The 3DMigoto backend: for each assignment (a static model's one, every outfit, every animation frame), the
     *  logic core runs the mod's INIs as XXMI loads them and replays
     *  the game's draws (layout's passes); what each part's draws bind and their ranges become the draws converted,
     *  in place of the converter's own evaluation, which stays as the comparison. Any difference is logged, and the
     *  core's draws are used. When the core cannot state them (a resource of another INI, a draw kind or base vertex
     *  this converter does not build), the converter's own are used and the log says why. */
    static void coreDraws(Ini ini,File src,List<Map<String,Integer>> assignments,Map<String,String> mapping,CoreDraws core,StringBuilder log)throws Exception{
        StringBuilder why=new StringBuilder();ini.coreDraws=null;LogicLayout L=layout(ini,src,assignments,mapping,why);
        if(L==null){log.append("3dm 后端未用于本次转换：").append(why).append("；按转换器自己的求值\n");return;}
        if(L.firstDraw.isEmpty()){log.append("3dm 后端未用于本次转换：INI 没有模型绘制（没有自己的 IB 和顶点缓冲），没有可运行的绘制\n");return;}
        Map<Map<String,Integer>,List<Draw>> out=new HashMap<>();List<String> differ=new ArrayList<>();int count=0;
        List<List<Draw>> all;try{all=coreDrawsOf(L,assignments,core);}catch(Exception ex){log.append("3dm 后端未用于本次转换：").append(ex.getMessage()).append("；按转换器自己的求值\n");return;}
        for(int i=0;i<assignments.size();i++){Map<String,Integer> vars=assignments.get(i);List<Draw> ds=all.get(i);
            for(Draw d:ds)if(!"skip".equalsIgnoreCase(mapping.get(lower(d.part))))count++;
            Map<String,Resource> rs=resources(ini,src,vars);List<String> mine=new ArrayList<>(),theirs=new ArrayList<>();
            for(Draw d:L.drawn.get(i))mine.add(drawText(d,rs));for(Draw d:ds)if(!"skip".equalsIgnoreCase(mapping.get(lower(d.part))))theirs.add(drawText(d,rs));
            if(!mine.equals(theirs)){List<String> a=new ArrayList<>(mine),b=new ArrayList<>(theirs);a.removeAll(theirs);b.removeAll(mine);
                for(String x:a)differ.add("旧求值有、3dm 后端没有："+x);for(String x:b)differ.add("3dm 后端有、旧求值没有："+x);if(a.isEmpty()&&b.isEmpty())differ.add("绘制顺序不同："+theirs);}
            out.put(new LinkedHashMap<>(vars),ds);}
        ini.coreDraws=out;
        if(differ.isEmpty())log.append("3dm 后端：由逻辑核心按 XXMI 的方式运行 INI 决定绘制（").append(count).append(" 次），与转换器自己的求值一致\n");
        else{log.append("3dm 后端：由逻辑核心按 XXMI 的方式运行 INI 决定绘制（").append(count).append(" 次），与转换器自己的求值不同，按 3dm 后端转换：\n");for(int k=0;k<differ.size()&&k<8;k++)log.append("    ").append(differ.get(k)).append('\n');if(differ.size()>8)log.append("    …共 ").append(differ.size()).append(" 处\n");}}
    /** One draw as the comparison sees it: the part, its range and the file of every field. */
    private static String drawText(Draw d,Map<String,Resource> rs){StringBuilder t=new StringBuilder(d.part).append(" count=").append(d.count<0?"auto":Integer.toString(d.count)).append(" start=").append(d.start);
        String[] names={"ib","position","blend","texcoord"};String[] keys={"ib",streamKey(0),streamKey(1),streamKey(2)};
        for(int k=0;k<4;k++){String v=d.bindings.get(keys[k]);t.append(' ').append(names[k]).append('=').append(unbound(v)?"-":resource(rs,v).file.getName());}
        for(int k=0;k<3;k++){String v=d.bindings.get("ps-t"+k);t.append(" ps-t").append(k).append('=').append(v==null?"-":unbound(v)?"null":resource(rs,v).file.getName());}
        return t.toString();}
    /** The core's draws for every assignment: one request per 512 assignments (the INIs sent once), each run on its own
     *  engine in the core. */
    private static List<List<Draw>> coreDrawsOf(LogicLayout L,List<Map<String,Integer>> assignments,CoreDraws core)throws Exception{
        List<Object> files=new ArrayList<>();for(int i=0;i<L.files.size();i++)files.add(Json.of("namespace",L.namespaces.get(i),"text",L.texts.get(i)));
        List<List<Draw>> out=new ArrayList<>();
        for(int from=0;from<assignments.size();from+=512){List<Object> batch=new ArrayList<>();
            for(Map<String,Integer> vars:assignments.subList(from,Math.min(assignments.size(),from+512))){Map<String,Object> v=new LinkedHashMap<>();for(Map.Entry<String,Integer> e:vars.entrySet())v.put(e.getKey(),(long)e.getValue());batch.add(v);}
            Map<String,Object> reply=Json.obj(Json.parse(core.run(Json.write(Json.of("main",L.mainNs,"files",files,"assignments",batch,"passes",L.passes)))),"3dm 后端结果");
            check(Boolean.TRUE.equals(reply.get("ok")),"逻辑核心无法运行此 INI："+reply.get("reason"));
            List<Object> results=Json.arr(reply.get("results"),"results",batch.size(),batch.size());
            for(Object r:results)out.add(coreDrawsOf(L,Json.obj(r,"3dm 后端结果")));}
        return out;}
    @SuppressWarnings("unchecked")
    private static List<Draw> coreDrawsOf(LogicLayout L,Map<String,Object> reply)throws Exception{
        Map<String,Map<String,Object>> byName=new LinkedHashMap<>();for(Object x:Json.arr(reply.get("passes"),"passes",1,256)){Map<String,Object> p=Json.obj(x,"pass");byName.put((String)p.get("name"),p);}
        String prefix="resource\\"+lower(L.mainNs)+"\\";List<Draw> out=new ArrayList<>();
        for(Object raw:L.passes){Map<String,Object> pass=Json.obj(raw,"pass");String part=(String)pass.get("name");if(part.equals("skin"))continue;Map<String,Object> got=byName.get(part);check(got!=null,"缺少绘制结果："+part);
            Map<String,Object> fields=Json.obj(L.fields.get(part),"fields");
            for(Object dx:Json.arr(got.get("draws"),"draws",0,64)){Map<String,Object> d=Json.obj(dx,"draw");Map<String,Object> b=Json.obj(d.get("bindings"),"bindings");
                check("drawindexed".equals(d.get("kind")),part+" 的绘制是 "+d.get("kind")+"，转换器只建 drawindexed");boolean auto=Boolean.TRUE.equals(d.get("auto"));List<Object> args=Json.arr(d.get("args"),"args",0,8);
                int count=-1,start=0;if(!auto){check(args.size()==3,part+" 的 drawindexed 参数");count=(int)((Number)args.get(0)).doubleValue();start=(int)((Number)args.get(1)).doubleValue();check(((Number)args.get(2)).doubleValue()==0,part+" 的 drawindexed baseVertex 不是 0");if(count==0)continue;}
                String ib=coreName(b.get("ib"),prefix);if("null".equals(ib))continue;check(ib!=null,part+" 的绘制没有用 MOD 的索引缓冲");
                Map<String,String> bindings=new LinkedHashMap<>();bindings.put("ib",ib);
                for(int k=0;k<3;k++){String t=coreName(b.get("ps-t"+k),prefix);if(t!=null)bindings.put("ps-t"+k,t);}
                String[] f={"position","blend","texcoord"};
                for(int k=0;k<3;k++){List<Object> at=Json.arr(fields.get(f[k]),"field",2,2);String from=(String)at.get(0),slot=(String)at.get(1);Object ref;
                    if(from.equals(part))ref=b.get(slot);else{Map<String,Object> other=byName.get(from);check(other!=null,"缺少绘制结果："+from);List<Object> od=Json.arr(other.get("draws"),"draws",0,64);
                        ref=Json.obj(od.isEmpty()?other.get("bindings"):Json.obj(od.get(0),"draw").get("bindings"),"bindings").get(slot);}
                    String n=coreName(ref,prefix);check(n!=null&&!n.equals("null"),part+" 的 "+streamName(k)+" 顶点流不是 MOD 的资源（"+ref+"）");bindings.put(streamKey(k),n);}
                Draw x=new Draw(part,bindings,count,start);x.hash=String.valueOf(Json.obj(pass.get("bindings"),"bindings").get("ib"));x.issuer=part;out.add(x);}}
        return out;}
    /** A core ref as the converter names the resource: the main INI's [Resource] by section name, "null", or null for
     *  the game's own or nothing bound. A resource of another INI is not one this converter can read. */
    private static String coreName(Object ref,String prefix){if(!(ref instanceof String))return null;String r=(String)ref;if(r.equals("null"))return "null";if(!r.startsWith("mod:"))return null;
        String key=r.substring(4);check(key.startsWith(prefix),"用到另一个 INI 的资源 "+key);return "resource"+key.substring(prefix.length());}
    /** What the logic core needs to replay an assignment's draws as the game issues them: the INIs XXMI loads with
     *  their namespaces, every [Resource] by identity, the draws (the skinning pass with the Position / Blend hashes,
     *  then each part's IB hash and first index) and where each field of a part is read; plus the converter's own
     *  draws per assignment. Null, with the reason in why, when that cannot be stated. */
    static final class LogicLayout {final List<File> files=new ArrayList<>();final List<String> namespaces=new ArrayList<>(),texts=new ArrayList<>();String mainNs;Map<String,String> table;
        final Map<String,LogicSection> byName=new HashMap<>();final List<Object> passes=new ArrayList<>();final Map<String,Object> fields=new LinkedHashMap<>();
        final Map<String,Draw> firstDraw=new LinkedHashMap<>();final List<List<Draw>> drawn=new ArrayList<>();}
    static LogicLayout layout(Ini ini,File src,List<Map<String,Integer>> assignments,Map<String,String> mapping,StringBuilder why)throws Exception{
        LogicLayout L=new LogicLayout();List<File> files=logicSet(ini,src);
        if(files.isEmpty()||files.size()>64){why.append("INI 文件数 ").append(files.size());return null;}
        long total=0;
        for(File f:files){String body=ModConfig.source(f);total+=body.length();
            if(total>8L*1024*1024){why.append("INI 合计超过 8 MiB");return null;}
            String ns=logicNamespace(src,placed(ini,src,f),body);L.files.add(f);L.namespaces.add(ns);L.texts.add(body);if(f.getCanonicalFile().equals(ini.file.getCanonicalFile()))L.mainNs=ns;}
        if(L.mainNs==null){why.append("主 INI 不在 XXMI 会加载的文件里");return null;}
        List<File> seen=new ArrayList<>();for(File f:files)seen.add(placed(ini,src,f));L.table=logicResources(src,seen,L.namespaces,L.texts);
        List<LogicSection> sections=logicSections(ini,why);if(sections==null)return null;
        for(LogicSection x:sections)L.byName.put(x.name,x);
        Map<String,Integer> vars0=assignments.get(0);Map<String,Resource> rs0=resources(ini,src,vars0);
        for(Resource resource:rs0.values())if(streamKind(resource)==3){why.append("合并静态顶点流使用内置转换器");return null;}
        // The vertex-buffer sections that serve parts (no draw, no IB): grouped by scope (supports both single-scope and
        // multi-scope models such as Body + Hair).
        class ScopeStreams { final String scope; final String[] hash=new String[3],slot=new String[3]; ScopeStreams(String sc){scope=sc;} }
        Map<String,ScopeStreams> scopeMap=new LinkedHashMap<>();
        for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){Evaluated e=new Evaluated(ini,s,vars0,rs0);
            if(e.declaresDraw||e.bindings.containsKey("ib")||e.hash.isEmpty())continue;
            ScopeStreams ss=null;
            for(int k=0;k<3;k++){String v=e.bindings.get(streamKey(k));if(v==null)continue;String at=null;
                for(Map.Entry<String,String> b:e.bindings.entrySet())if(b.getKey().matches("vb[0-9]+")&&v.equals(b.getValue()))at=b.getKey();
                if(at==null)continue;
                if(ss==null)ss=scopeMap.computeIfAbsent(e.scope,ScopeStreams::new);
                if(ss.hash[k]!=null&&!(ss.hash[k].equals(e.hash)&&ss.slot[k].equals(at))){why.append(streamName(k)).append(" 顶点流在同一作用域由多个段提供");return null;}
                ss.hash[k]=e.hash;ss.slot[k]=at;}}
        // Every assignment's draws; the parts are the sections that draw in any of them.
        // The draws converted: the 3DMigoto backend's once it ran (the logic data then records what the core in the game
        // will select), else the converter's own.
        for(Map<String,Integer> vars:assignments){List<Draw> ds=new ArrayList<>();List<Draw> core=ini.coreDraws==null?null:ini.coreDraws.get(vars);for(Draw d:core!=null?core:drawCalls(ini,vars,resources(ini,src,vars),mapping))if(!"skip".equalsIgnoreCase(mapping.get(lower(d.part)))){ds.add(d);L.firstDraw.putIfAbsent(d.part,d);}L.drawn.add(ds);}
        boolean multiScope=scopeMap.size()>1;
        Map<String,String> skinPassName=new LinkedHashMap<>();
        for(ScopeStreams ss:scopeMap.values()){
            if(ss.hash[0]==null&&ss.hash[1]==null)continue;
            Map<String,Object> b=new LinkedHashMap<>();List<Object> checks=new ArrayList<>();
            for(int k=0;k<2;k++)if(ss.hash[k]!=null){if(b.containsKey(ss.slot[k])){why.append("Position 和 Blend 在同一槽位");return null;}b.put(ss.slot[k],ss.hash[k]);checks.add(ss.slot[k]);}
            String pname=multiScope?("skin:"+(ss.scope.isEmpty()?"default":ss.scope)):"skin";
            skinPassName.put(ss.scope,pname);
            L.passes.add(Json.of("name",pname,"bindings",b,"checks",checks));}
        Set<String> keys=new HashSet<>();
        for(Draw d:L.firstDraw.values()){LogicSection own=L.byName.get(d.part);Long first=own==null?null:own.first;
            if(!keys.add(d.hash+"|"+first)){why.append(d.part).append(" 和另一个部件的 hash / match_first_index 相同，无法分开");return null;}
            ScopeStreams[] best=new ScopeStreams[3];int[] bestScore={-1,-1,-1};
            for(int k=0;k<3;k++){
                for(ScopeStreams ss:scopeMap.values()){if(ss.hash[k]==null)continue;
                    int score=scopeScore(ss.scope,d,rs0);if(score<0&&!multiScope)score=0;if(score<0)continue;
                    if(score>bestScore[k]){bestScore[k]=score;best[k]=ss;}}
            }
            Map<String,Object> b=new LinkedHashMap<>();b.put("ib",d.hash);
            if(best[2]!=null)b.put(best[2].slot[2],best[2].hash[2]);
            String fhash=best[0]!=null?ini.filterHashes.get(best[0].scope):(ini.filterHashes.size()==1?ini.filterHashes.values().iterator().next():null);
            if(fhash!=null&&!b.containsKey("vb0"))b.put("vb0",fhash);
            Map<String,Object> pass=Json.of("name",d.part,"bindings",b,"checks",Arrays.asList("vb0","vb1","vb2","ib"));if(first!=null)pass.put("call",Json.of("first_index",first));L.passes.add(pass);
            Map<String,Object> r=new LinkedHashMap<>();
            for(String f:LOGIC_FIELDS){String from=d.part,at=f;
                if(!f.equals("ib")&&!f.startsWith("ps-t")){int k=f.equals("position")?0:f.equals("blend")?1:2;String v=d.bindings.get(streamKey(k));at=null;
                    for(Map.Entry<String,String> x:d.bindings.entrySet())if(x.getKey().matches("vb[0-9]+")&&v!=null&&v.equals(x.getValue()))at=x.getKey();   // its own binding
                    if(at==null){if(best[k]==null){why.append(d.part).append(" 的 ").append(streamName(k)).append(" 来源不明");return null;}at=best[k].slot[k];if(k<2)from=skinPassName.get(best[k].scope);}}
                r.put(f,Arrays.asList(from,at));}
            L.fields.put(d.part,r);}
        return L;}
    private static Map<String,Object> logicData(Ini ini,File src,List<Map<String,Integer>> assignments,Map<String,String> mapping,File out,StringBuilder log,String unit)throws Exception{
        StringBuilder why=new StringBuilder();LogicLayout L=layout(ini,src,assignments,mapping,why);if(L==null){log.append("逻辑核心数据：").append(why).append("，不写入\n");return null;}
        File dir=new File(out,"logic");check(dir.mkdirs(),"无法创建 logic 目录");List<Object> list=new ArrayList<>();
        for(int i=0;i<L.files.size();i++){write(dir,i+".ini",text(L.texts.get(i)));list.add(Json.of("namespace",L.namespaces.get(i),"file","logic/"+i+".ini"));}
        List<File> files=L.files;String mainNs=L.mainNs;Map<String,String> table=L.table;Map<String,LogicSection> byName=L.byName;List<Object> passes=L.passes;Map<String,Object> fields=L.fields;
        Map<String,Draw> firstDraw=L.firstDraw;List<List<Draw>> drawn=L.drawn;List<String> texts=L.texts;
        // Whether a part's own draw is skipped: any section 3DMigoto matches for it (same hash, its first index or none) skips.
        List<Object> frames=new ArrayList<>();
        for(int i=0;i<assignments.size();i++){Map<String,Integer> vars=assignments.get(i);Map<String,Resource> rs=resources(ini,src,vars);Map<String,Object> sig=new LinkedHashMap<>();
            for(Draw part:firstDraw.values()){LogicSection own=byName.get(part.part);Long first=own==null?null:own.first;boolean skip=false;
                for(Section s:ini.sections.values())if(lower(s.name).startsWith("textureoverride")){LogicSection x=byName.get(s.name.substring(15));
                    if(x==null||!x.hash.equals(part.hash)||(x.first!=null&&!x.first.equals(first)))continue;skip|="skip".equals(new Evaluated(ini,s,vars,rs).bindings.get("handling"));}
                List<Draw> mine=new ArrayList<>();for(Draw d:drawn.get(i))if(d.part.equals(part.part))mine.add(d);
                String text=logicSignature(mine,skip,byName,table,mainNs,why);if(text==null){log.append("逻辑核心数据：").append(why).append("，不写入\n");return null;}
                sig.put(part.part,text);}
            frames.add(sig);}
        List<Object> keyList=logicKeys(texts);
        log.append("逻辑核心数据：").append(files.size()).append(" 个 INI、").append(table.size()).append(" 个资源、").append(passes.size()).append(" 次绘制、").append(frames.size()).append(" ").append(unit).append("的资源记录、").append(keyList.size()).append(" 个可在 App 里按的按键（实验开关“逻辑核心驱动”使用；关闭时仍按原来的方式）\n");
        return Json.of("signature",2,"main",mainNs,"files",list,"resources",table,"passes",passes,"fields",fields,"choices",frames,"keys",keyList);}
    /** The [Key] sections of the logic files, for the App's switch panel: every type (activate, toggle, hold, cycle; the
     *  first type= line counts, as in 3DMigoto), the file's index, the section as the file writes it, "back" for a cycle
     *  with back =, "bind" (its key= values, as labels) and "presets": what each preset assigns, split as 3DMigoto splits a
     *  cycle (KeyOverrideCycle::ParseIniSection: comma lists by position, a blank or non-numeric entry leaves the variable
     *  alone; one preset for the other types), with "special" when that preset has a condition or a run (then choosing
     *  it directly may not equal stepping to it, and the App only steps). A section without key= or back= is not a key. */
    static List<Object> logicKeys(List<String> texts){List<Object> out=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for(int i=0;i<texts.size();i++)for(MigotoIni.Section block:MigotoIni.fileKeys(texts.get(i),i,seen)){
            if(!block.isKey())continue;
            String section=block.local;
            Map<String,String> first=new LinkedHashMap<>();List<String> binds=new ArrayList<>();boolean back=false;
            for(MigotoIni.Line line:block.lines){
                String k=lower(line.key),v=line.val;
                if(k.equals("key")){if(v.length()<=64)binds.add(v);}else if(k.equals("back"))back=true;
                else first.putIfAbsent(k,k.equals("type")?lower(v):v);
            }
            if((!binds.isEmpty()||back)&&out.size()<256){
                        String t=first.getOrDefault("type","activate");if(!t.equals("cycle")&&!t.equals("toggle")&&!t.equals("hold"))t="activate";
                        Map<String,Object> k=Json.of("file",i,"section",section,"type",t);if(back&&t.equals("cycle"))k.put("back",true);
                        k.put("bind",new ArrayList<Object>(binds.subList(0,Math.min(binds.size(),8))));k.put("presets",keyPresets(first,t.equals("cycle")));out.add(k);}
        }
        return out;}
    private static List<Object> keyPresets(Map<String,String> first,boolean cycle){List<Object> out=new ArrayList<>();
        Map<String,List<String>> vars=new LinkedHashMap<>();for(Map.Entry<String,String> e:first.entrySet())if(e.getKey().startsWith("$")&&e.getKey().length()>1&&e.getKey().length()<=64)vars.put(e.getKey(),KeyBinds.column(e.getValue(),cycle));
        List<String> cond=KeyBinds.column(first.getOrDefault("condition",""),cycle),run=KeyBinds.column(first.getOrDefault("run",""),cycle);
        int n=KeyBinds.presetCount(first,cycle);boolean hasRun=false;
        for(int i=0;i<n;i++){Map<String,Object> values=new LinkedHashMap<>();boolean special=false;
            for(Map.Entry<String,List<String>> e:vars.entrySet()){if(values.size()>=16)break;String cell=KeyBinds.cell(e.getValue(),i);if(cell.isEmpty())continue;
                if(cell.length()<=32&&cell.matches("-?\\d+(?:\\.\\d+)?"))values.put(e.getKey(),cell);else if(!cycle)special=true;}   // a cycle skips what does not read as a number, like sscanf
            hasRun|=!KeyBinds.cell(run,i).isEmpty();if(hasRun||!KeyBinds.cell(cond,i).isEmpty())special=true;
            out.add(Json.of("values",values,"special",special));}
        return out;}
    private static File convertAnimation(Ini ini,File src,List<Bones> bones,Map<String,String> mapping,File dest,int id,Options o,TextureDecoder decoder,StringBuilder log,Animation animation)throws Exception {
        ConversionTimer timer=new ConversionTimer(log);
        if(o.animationBoneFallback){for(Bones bone:bones)check(!bone.synthetic,"动画骨骼兼容需要完整骨骼库或本 MOD 已保存的完整骨骼记录，不能用未知的索引上限判断哪些关联可忽略");
            for(Section section:ini.sections.values()){String n=lower(section.name);check(!n.startsWith("customshader")&&!n.startsWith("shaderoverride"),"动画骨骼兼容暂不支持自定义着色器；需要先实现其矩阵资源和蒙皮规则");
                for(String line:section.lines){String[] a=kv(line);if(a!=null)check(!a[0].startsWith("vs-t")&&!a[0].startsWith("vs-cb")&&!a[0].startsWith("cs-t")&&!a[0].startsWith("cs-u"),"动画骨骼兼容暂不支持自定义矩阵资源绑定："+a[0]);}}}
        dest=dest.getCanonicalFile();File parent=dest.getParentFile();check(parent.isDirectory()||parent.mkdirs(),"无法创建输出根目录");check(o.replace||!dest.exists(),"输出目录已存在："+dest);
        File tmp=Files.createTempDirectory(parent.toPath(),".model-convert-").toFile();
        if(animation.sequence.isEmpty())log.append("模型动画：").append(animation.values.size()).append(" 帧，按 Present 次数推进；计数周期 ").append(animation.period).append("，完整转换，不合并为款式网格\n");
        else log.append("模型动画：").append(animation.values.size()).append(" 帧，由逻辑核心预演 Present 程序得出（不是固定的取余循环）；无按键时的顺序 ").append(animation.sequence.size()).append(" 步，从第 ").append(animation.loop).append(" 步起循环；").append(animation.rehearsal).append("\n");
        log.append("动画骨骼兼容：").append(o.animationBoneFallback?"开启（实验）：忽略库外关联，保留每个顶点自身的有效权重并重新归一化；可能改变运动，不保证与 PC 等价":"关闭：越界的有效权重仍会拒绝转换").append('\n');
        try{
            if(o.core!=null){List<Map<String,Integer>> each=new ArrayList<>();for(int fi=0;fi<animation.values.size();fi++)each.add(animation.vars(ini,fi));coreDraws(ini,src,each,mapping,o.core,log);}
            Build registry=new Build();Map<String,WeightOrder> weights=new HashMap<>();List<Object> frames=new ArrayList<>(),firstParts=null;String layout=null;
            try(BlobWriter blob=new BlobWriter(new File(tmp,"model.bin"))){
                for(int fi=0;fi<animation.values.size();fi++){int frame=animation.values.get(fi);Map<String,Integer> vars=animation.vars(ini,fi);memoryBudget(ini,src,bones,mapping,Collections.singletonList(vars),o.fallback,log);
                    Build b=new Build();b.animationBoneFallback=o.animationBoneFallback;b.materials.putAll(registry.materials);
                    try{collect(ini,src,bones,mapping,vars,0,b,log,o.fallback);}
                    catch(IllegalArgumentException ex){if(o.animationBoneFallback||ex.getMessage()==null||!ex.getMessage().startsWith("骨骼索引越界"))throw ex;
                        throw new IllegalArgumentException(ex.getMessage()+"。手机上此角色的骨骼中没有这些编号；如果它们在 PC 上本就不起作用，可在设置中将日志级别设为“调试”，在此 MOD 详情的“动画转换实验”中打开“忽略越界骨骼关联”后重新转换（实验：去掉库外关联、其余权重重新归一化，不保证与 PC 等价）",ex);}
                    check(!b.groups.isEmpty(),"动画帧没有有效模型绘制："+frame);
                    for(Group g:b.groups.values())if(g.extraBones.vertices>0)log.append("animation-bone-fallback 帧 ").append(frame).append("，部件 ").append(g.name).append("：").append(g.extraBones.summary()).append('\n');
                    Variation one=new Variation(ini,new ArrayList<>(),new ArrayList<>());for(Group g:b.groups.values()){fixUnweighted(g);WeightOrder order=weights.get(g.name);if(order==null)weights.put(g.name,new WeightOrder(g.vertices));else if(!order.align(g))animation.stableWeights=false;g.draws=drawTable(g,one,new int[]{0},1,new HashSet<>());g.compact.clear();g.positionStreams.clear();g.ranges.clear();}b.cache.clear();
                    List<Object> parts=emitParts(b,blob);StringBuilder key=new StringBuilder();for(Object raw:parts){Map<String,Object> p=Json.obj(raw,"part");key.append(p.get("name")).append('|').append(p.get("renderer")).append('|').append(p.get("vertices")).append('|').append(p.get("bones")).append(Json.obj(p.get("data"),"data").keySet());
                        for(Object dr:Json.arr(p.get("draws"),"draws",1,64)){Map<String,Object> d=Json.obj(dr,"draw");key.append('|').append(d.get("material")).append('#').append(d.get("slot"));}}
                    if(layout==null){layout=key.toString();firstParts=parts;for(Group g:b.groups.values())log.append("动画骨骼要求：").append(g.name).append(" / ").append(g.bones.name).append(g.bones.synthetic?"，无骨骼名映射，按索引绑定至少 ":"，骨骼库 ").append(g.bones.synthetic?g.vertices.requiredBones:g.bones.count).append(" 根；转换成功不代表已通过游戏骨骼匹配\n");}else check(layout.equals(key.toString()),"动画各帧的顶点数、骨骼或材质槽布局不同；两个播放实验暂不支持此布局：帧 "+frame);
                    registry.materials.putAll(b.materials);b.groups.clear();frames.add(Json.of("value",frame,"parts",parts));
                    check(blob.size<=256L*1024*1024,"动画几何数据超过 256 MiB 预算");log.append("动画帧 ").append(frame).append("：写出完成，累计几何 ").append(blob.size/1024/1024).append(" MiB\n");
                }
                log.append("动画权重固定排列：").append(animation.stableWeights?"所有帧一致；动态模式不改写权重":"存在实际权重变化；请使用缓存帧网格模式").append('\n');
                List<Map<String,Integer>> frameVars=new ArrayList<>();for(int fi=0;fi<animation.values.size();fi++)frameVars.add(animation.vars(ini,fi));
                Resource face=faceTexture(ini,src,frameVars,log);List<Object> swaps=face==null?null:faceSwap(face,registry);
                timer.mark("动画预演与帧网格");
                weights.clear();List<Object> materials=emitMaterials(registry,decoder,blob,o,log);blob.out.flush();String generation;synchronized(ModelConverter.class){generation=System.currentTimeMillis()+"-"+(++generationCounter);}
                timer.mark("动画贴图与材质");
                Map<String,Object> animationInfo=animation.json(frames);animationInfo.put("bonePolicy",o.animationBoneFallback?"retain-valid-experimental":"strict");
                Map<String,Object> manifest=Json.of("format","gibox-model","version",4,"name",dest.getName(),"generation",generation,"character",o.character(id),"flags",Json.of("originalMaterials",false,"diffuseOnly",false),"animation",animationInfo,"parts",firstParts,"materials",materials,"blob",Json.of("file","model.bin","size",blob.size,"crc32",blob.crc.getValue()));
                if(swaps!=null)manifest.put("textures",swaps);
                Map<String,Object> logic=logic(ini,src,animation,mapping,tmp,log);if(logic!=null)manifest.put("logic",logic);
                if(o.sourcePath!=null)manifest.put("source",Json.of("path",o.sourcePath,"signature",o.sourceSignature==null?"":o.sourceSignature));
                if(MorphCompiler.hasCompute(ini))log.append("实时形变未启用：逐帧网格动画不支持共用一套形变数据，保留原有帧动画\n");
                packageKeys(ini,src,tmp,null,null,log);
                timer.mark("动画逻辑与按键打包");
                write(tmp,"conversion.log",text(log.toString()));write(tmp,"model.json",text(Json.write(manifest)));
            }
            commit(tmp,dest,o.replace);log.append("完成：").append(dest).append('\n');return dest;
        }finally{if(tmp.exists())remove(tmp);}
    }
    public static final class Options {
        /** Set by convert when the same model's checked, embedded source skeleton was reused. */
        public boolean reusedSkeleton=false;
        /** Lossy, opt-in experiment, applied only to present-loop geometry animation with a known skeleton. */
        public boolean animationBoneFallback=false;
        public Options animationBoneFallback(boolean value){animationBoneFallback=value;return this;}
        /** The logic core's rehearsal of a Present program the frame-loop pattern does not cover (NativeBridge.rehearse in
         *  the App); null: such programs are refused as before. */
        public Rehearsal rehearsal=null;
        public Options rehearsal(Rehearsal r){rehearsal=r;return this;}
        /** The 3DMigoto backend (NativeBridge.draws in the App): the logic core decides what every outfit and frame
         *  draws; null: the converter's own evaluation, as before. */
        public CoreDraws core=null;
        public Options core(CoreDraws c){core=c;return this;}
        public String mapping="",fallback=null,sourcePath=null,sourceSignature=null;public File ini=null;
        /** The INI scheme to convert when the mod folder holds several model INIs. */
        public Options ini(File f){ini=f;return this;}public boolean variants=false;public boolean replace=false;public List<String> names=new ArrayList<>();
        public Options mapping(String m){mapping=m==null?"":m;return this;}public Options variants(boolean v){variants=v;return this;}public Options replace(boolean r){replace=r;return this;}
        /** Renderer for draws whose names match no renderer and share no IB hash with one that does (one-click import uses "Body"). */
        public Options fallback(String r){fallback=r;return this;}
        /** Where the mod was converted from (model.json "source"): its folder and ModLibrary.signature(). */
        public Options source(String path,String signature){sourcePath=path;sourceSignature=signature;return this;}
        /** Character name tokens (model.json "character.names") for a conversion without skeleton library; the runtime finds the character by its skeleton names
         *  (with an ID: the character's model name, so it is also found on the party and detail pages before it was on the field). */
        public Options names(List<String> n){names=new ArrayList<>(n);return this;}
        /** The outfit (prefab, Outfits) the model is for: model.json character.outfit, so the game shows it only there. */
        public String outfit;public Options outfit(String prefab){outfit=prefab;return this;}
        /** IB hash -> the game renderer it is on, for this character (DeviceHashes: this device's hash map): a part whose
         *  hash is here goes to that renderer whatever its name says; a manual mapping still wins. */
        public Map<String,String> deviceRenderers=new HashMap<>();
        public Map<String,List<String[]>> pcTextures=new HashMap<>();
        /** pc-hashes.json's texture hashes, for "this =" texture replacements (DeviceHashes.pcTextures). */
        public Options pcTextures(Map<String,List<String[]>> m){pcTextures=m==null?new HashMap<>():m;return this;}
        public Options deviceRenderers(Map<String,String> m){deviceRenderers=new HashMap<>();if(m!=null)for(Map.Entry<String,String> e:m.entrySet())deviceRenderers.put(lower(e.getKey()),e.getValue());return this;}
        public List<Object> sceneTargets=new ArrayList<>();
        Map<String,Object> character(int id){Map<String,Object> c=Json.of("id",id,"names",new ArrayList<Object>(names));if(outfit!=null&&!outfit.isEmpty())c.put("outfit",outfit);if(Characters.isScene(id))c.put("targets",sceneTargets);return c;}
        /** Where a texture-only mod's read-only diagnostic goes (GIBox/texture-diag, TextureDiag); null: none. */
        public File textureDiag=null;
        public Options textureDiag(File dir){textureDiag=dir;return this;}
        /** A texture-only mod is imported as one (TextureMod: texture.json, no mesh) instead of being refused. */
        public boolean textureMods=false;
        /** Texture max side policy: "auto" (2048 main / 1024 aux, auto-cap to 1024 on huge >24-texture mods), "1024", "2048", or "4096". */
        public String textureResolution="auto";
        public Options textureResolution(String mode){
            if("1024".equals(mode)||"2048".equals(mode)||"4096".equals(mode)||"auto".equals(mode))textureResolution=mode;
            else textureResolution="auto";
            return this;
        }
        int[] resolveTextureLimits(int uniqueMainTextures,StringBuilder log){
            if("1024".equals(textureResolution))return new int[]{1024,1024};
            if("2048".equals(textureResolution))return new int[]{2048,2048};
            if("4096".equals(textureResolution))return new int[]{4096,4096};
            if(uniqueMainTextures>24){
                if(log!=null)log.append("贴图分辨率（智能高清）：去重主贴图共 ").append(uniqueMainTextures).append(" 张，为避免手机显存溢出已自动降至 1024\n");
                return new int[]{1024,1024};
            }
            return new int[]{2048,1024};
        }
        public Options textureMods(boolean on){textureMods=on;return this;}
    }
    /** A texture-only mod: its read-only diagnostic written for the game side (phase 1, nothing is replaced); the
     *  sentence that says so, for the refusal. Called only when the refusal is certain. */
    private static String textureDiag(File src,Ini ini,int id,File dest,Options o,StringBuilder log){if(o.textureDiag==null)return "";
        try{Map<String,Object> doc=TextureDiag.analyze(src,ini.file,id,dest.getName(),log);File f=TextureDiag.write(o.textureDiag,dest.getName(),doc);log.append("纯贴图诊断已写出：").append(f.getPath()).append('\n');
            return "。已写出只读诊断 "+TextureDiag.DIR+"/"+f.getName()+"：进游戏让该角色出场，日志里的 texture-diag-* 记录 INI 规则和游戏渲染器、子网格、材质槽的对应情况；这一阶段不改变画面";}
        catch(Exception e){log.append("纯贴图诊断未写出：").append(e.getMessage()).append('\n');return "（只读诊断未写出："+e.getMessage()+"）";}}
    private static int generationCounter=0;
    private static boolean hasMenu2dSection(Ini ini){
        for(Section s:ini.sections.values()){
            boolean cs=lower(s.name).startsWith("customshader");
            for(String l:s.lines){
                String low=lower(l);
                if(cs){String[] a=kv(low);if(a!=null&&a[0].equals("draw")&&a[1].replace(" ","").startsWith("4,"))return true;}
                if(low.matches("^[xyzw](?:87|88)\\s*=.*"))return true;
            }
        }
        return false;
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
    static boolean packageMenu2d(Ini ini,File src,File outDir,Map<String,KeyBundle> bundles,Set<String> shown,StringBuilder log){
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
            if(bundles!=null&&!bundles.isEmpty()){Map<String,Object> bj=bundlesJson(bundles,shown);if(!bj.isEmpty())doc.put("bundles",bj);}
            write(menuDir,"menu.json",text(Json.write(doc)));
            log.append("2D 菜单：已打包 ").append(fileEntries.size()).append(" 个 INI、").append(copiedAssets.size()).append(" 张菜单贴图（可在详情页打开交互式 2D 菜单）\n");
            return true;
        }catch(Exception ex){
            log.append("2D 菜单打包跳过：").append(ex.getMessage()).append('\n');
            try{remove(new File(outDir,"menu2d"));}catch(Exception ignored){}
            return false;
        }
    }
    /** Package all PC [Key*] bindings (and collapsed bundle maps) into keys.json for the in-app and floating virtual keyboard. */
    static boolean packageKeys(Ini ini,File src,File outDir,Map<String,KeyBundle> bundles,Set<String> shown,StringBuilder log){
        try{
            List<File> files=logicSet(ini,src);
            if(files.isEmpty()||files.size()>64)return false;
            List<String> texts=new ArrayList<>(files.size());
            long total=0;
            for(File f:files){
                if(f.length()>4L*1024*1024)continue;
                String body=ModConfig.source(f);
                total+=body.length();if(total>8L*1024*1024)break;
                texts.add(body);
            }
            Map<String,KeyBinds.Bundle> kbMap=new LinkedHashMap<>();
            if(bundles!=null){
                for(KeyBundle b:bundles.values()){
                    if(shown!=null&&!shown.contains(b.name))continue;
                    kbMap.put(b.name,new KeyBinds.Bundle(b.name,b.members,b.presets));
                }
            }
            KeyBinds.KeySet set=KeyBinds.extractFromTexts(texts,kbMap,ini.vars);
            if(set.isEmpty())return false;
            KeyBinds.writeJson(new File(outDir,KeyBinds.FILE),set);
            log.append("PC 虚拟键盘：已提取 ").append(set.entries.size()).append(" 个按键绑定（支持 App 内与游戏内悬浮虚拟键盘）\n");
            return true;
        }catch(Exception ex){
            return false;
        }
    }
    /** Converts one PC mod into one GIBox model folder. Variant combinations share the vertices; each has its own draws. */
    // A large group of independent on/off draws can hit the enumeration limit exactly.
    // Only use sparse evaluation for literal draw ranges with fixed resource bindings.
    static boolean independentDrawSwitches(Ini ini,List<String> vars){
        if(vars.size()<9||vars.size()>12||ini.dynamicResources)return false;
        Set<String> seen=new HashSet<>();
        for(String v:vars)if(!ini.choices.get(v).equals(new TreeSet<>(Arrays.asList(0,1))))return false;
        for(Section section:conversionSections(ini)){
            boolean guarded=false,base=false,conditional=false;
            for(String raw:section.lines){
                String line=lower(raw.trim());
                if(line.equals("endif")){if(!guarded)return false;guarded=false;continue;}
                if(line.startsWith("if ")){
                    if(guarded||!lower(section.name).startsWith("textureoverride"))return false;
                    String test=line.substring(3).replaceAll("\\s+","");
                    if(!test.endsWith("==1"))return false;
                    String v=test.substring(0,test.length()-3);
                    if(!vars.contains(v))return false;
                    seen.add(v);guarded=true;conditional=true;continue;
                }
                String[] a=kv(line);
                if(a==null||vars.contains(a[0])||a[1].contains("$"))return false;
                if(a[0].equals("drawindexed")){
                    if(!a[1].matches("[0-9]+\\s*,\\s*[0-9]+\\s*,\\s*0"))return false;
                    if(!guarded)base=true;
                }else if(guarded)return false;
            }
            if(guarded||(conditional&&!base))return false;
        }
        return seen.containsAll(vars);
    }

    public static File convert(File src,File boneDir,File dest,int id,Options o,TextureDecoder decoder,StringBuilder log)throws Exception {
        return convertImpl(src,boneDir,dest,id,o,decoder,log,true);
    }
    private static File convertImpl(File src,File boneDir,File dest,int id,Options o,TextureDecoder decoder,StringBuilder log,boolean allowSparse)throws Exception {
        ConversionTimer timer=new ConversionTimer(log);
        synchronized(insideCache){insideCache.clear();}
        Ini ini=new Ini(src,o.ini);ini.pcTextures=o.pcTextures;List<Bones> bones;
        // A mod that converts (or fails for another reason) leaves no texture-only diagnostic of an earlier import behind.
        if(o.textureDiag!=null&&(!textureOnly(ini)||o.textureMods))TextureDiag.remove(o.textureDiag,dest.getName());
        if(o.textureMods&&textureOnly(ini))return TextureMod.install(src,ini,id,dest,o,decoder,log);
        check(!Characters.isScene(id)||!o.sceneTargets.isEmpty(),"场景网格 MOD 需要先按 hash 匹配目标和内置骨骼");
        log.append("模型主 INI：").append(ini.file.getName()).append('\n');
        for(File sibling:ModConfig.allInis(src))if(!sibling.getCanonicalFile().equals(ini.file.getCanonicalFile()))log.append("未导入辅助 INI：").append(src.toPath().relativize(sibling.toPath())).append("（帮助、菜单或独立贴图配置；不包含在本次模型转换中）\n");
        if(o.variants)for(Map.Entry<String,TreeSet<Integer>> e:ini.excludedChoices.entrySet())
            log.append("款式 ").append(e.getKey()).append(" 按按键列出的值和初始值取 ").append(ini.choices.get(e.getKey())).append("；仅在条件中出现的值不作为可选款式：").append(e.getValue()).append('\n');
        check(o.names.size()<=16,"角色名过多");for(String n:o.names)check(n.matches("[a-z0-9]{3,40}"),"角色名格式："+n);
        o.reusedSkeleton=false;List<Bones> saved=null;if(boneDir==null&&o.replace)try{saved=previousBones(dest,id);}catch(Exception ex){log.append("未复用已有骨骼记录：").append(ex.getMessage()).append('\n');}
        if(saved!=null){bones=saved;o.reusedSkeleton=true;log.append("骨骼复用：独立骨骼库不可用，保留本 MOD 已有转换中的完整骨骼和目标网格记录\n");}
        else if(boneDir==null){check((id==0&&!o.names.isEmpty())||(id>=10000000&&id<=10001999),"没有骨骼目录时需要角色 ID 或角色名");bones=new ArrayList<>();for(String r:DEFAULT_RENDERERS)bones.add(new Bones(r));if(o.fallback==null)o.fallback="Body";}
        else{check(Characters.isScene(id)||(id>=10000000&&id<=10001999),"角色 ID 越界");bones=bones(boneDir,id);}Map<String,String> map=new LinkedHashMap<>();
        if(!o.mapping.trim().isEmpty())for(String row:o.mapping.split(";")){String[] a=row.trim().split("=",-1);check(a.length==2&&!a[0].trim().isEmpty()&&!a[1].trim().isEmpty(),"映射格式：部件=渲染器;部件=skip");check(map.put(lower(a[0].trim()),a[1].trim())==null,"重复映射");}
        deviceParts(ini,bones,map,o,log);
        Animation animation;String driven=null;try{animation=Animation.parse(ini,src,o.rehearsal);}catch(Driven d){animation=null;driven=d.getMessage();}
        timer.mark("INI、骨骼与动画识别");
        if(animation!=null)return convertAnimation(ini,src,bones,map,dest,id,o,decoder,log,animation);
        // Variants: every assignment of the variables that an if of a drawing section reads (not the ones only key or
        // Present sections use), one signature each; the distinct signatures are built, and each draw keeps the values of
        // the variables it depends on.
        List<String> condVars=o.variants?conditionVars(ini):new ArrayList<>();
        // Collapse coupled multi-variable [Key*] cycles when raw variables exceed 16 or section groups exceed MAX_ASSIGNMENTS.
        Map<String,KeyBundle> bundles=new LinkedHashMap<>();
        Map<String,String> memberToBundle=new HashMap<>();
        List<String> effVars=new ArrayList<>(condVars);
        Map<String,Integer> effDefaults=new LinkedHashMap<>(ini.vars);
        Map<String,List<Integer>> effChoices=new LinkedHashMap<>();
        for(Map.Entry<String,TreeSet<Integer>> e:ini.choices.entrySet())effChoices.put(e.getKey(),new ArrayList<>(e.getValue()));
        boolean needCollapse=condVars.size()>16;
        if(!needCollapse){
            for(List<Integer> gr:groupVars(ini,condVars)){long t=1;for(int v:gr){t*=ini.choices.get(condVars.get(v)).size();if(t>MAX_ASSIGNMENTS){needCollapse=true;break;}}if(needCollapse)break;}
        }
        if(o.variants&&needCollapse){
            // 1) Collapse coupled [Key*] cycle presets into single virtual variables.
            Map<String,KeyBundle> cand=detectKeyBundles(ini,condVars);
            if(!cand.isEmpty()){
                bundles.putAll(cand);
                for(KeyBundle kb:cand.values()){
                    for(String m:kb.members)memberToBundle.put(m,kb.name);
                    List<Integer> idxVals=new ArrayList<>(kb.presets.size());for(int i=0;i<kb.presets.size();i++)idxVals.add(i);
                    effDefaults.put(kb.name,kb.defaultIndex);effChoices.put(kb.name,idxVals);
                    log.append("已合并联动按键变量：").append(kb.section).append(" -> ").append(kb.name).append("（").append(kb.members).append("，").append(kb.presets.size()).append(" 档）\n");
                }
                LinkedHashSet<String> collapsed=new LinkedHashSet<>();
                for(String v:effVars)collapsed.add(memberToBundle.getOrDefault(v,v));
                effVars=new ArrayList<>(collapsed);
            }
            // 2) Pin never-written config flags (only when the INI actually writes other variables).
            Set<String> written=writtenVariables(ini);
            if(!written.isEmpty()){
                List<String> pinned=new ArrayList<>(),keptVars=new ArrayList<>();
                for(String v:effVars){if(bundles.containsKey(v)||written.contains(v))keptVars.add(v);else pinned.add(v);}
                if(!pinned.isEmpty()&&!keptVars.isEmpty()){effVars=keptVars;log.append("已固定未写入的配置变量：").append(pinned).append('\n');}
            }
            // 3) Collapse synchronized [Present] fan-out variables (e.g. $swapkey_texture -> $swapkey_texture_ps_t*).
            Map<String,KeyBundle> pb=detectPresentBundles(ini,effVars,bundles.keySet());
            if(!pb.isEmpty()){
                bundles.putAll(pb);
                for(KeyBundle kb:pb.values()){
                    for(String m:kb.members)memberToBundle.put(m,kb.name);
                    List<Integer> idxVals=new ArrayList<>(kb.presets.size());for(int i=0;i<kb.presets.size();i++)idxVals.add(i);
                    effDefaults.put(kb.name,kb.defaultIndex);effChoices.put(kb.name,idxVals);
                    log.append("已合并 Present 联动变量：").append(kb.section).append(" -> ").append(kb.name).append("（").append(kb.members).append("，").append(kb.presets.size()).append(" 档）\n");
                }
                LinkedHashSet<String> collapsed=new LinkedHashSet<>();
                for(String v:effVars)collapsed.add(memberToBundle.getOrDefault(v,v));
                effVars=new ArrayList<>(collapsed);
            }
        }
        ValueQuotient quotient=o.variants&&!effVars.isEmpty()
            ?ValueQuotient.build(ini,effVars,effDefaults,effChoices,bundles.keySet())
            :ValueQuotient.identity(effChoices);
        if(quotient.collapsedValues>0){
            log.append("已自动合并等价变量取值：减少 ").append(quotient.collapsedValues).append(" 个冗余取值枚举\n");
        }
        List<List<String>> named=new ArrayList<>();for(List<Integer> gr:groupVarsMapped(ini,effVars,memberToBundle)){List<String> n=new ArrayList<>();for(int v:gr)n.add(effVars.get(v));named.add(n);}
        boolean anyOversized=false;
        for(List<String> gr:named){long t=1;for(String v:gr){t*=quotient.repChoices.get(v).size();if(t>MAX_ASSIGNMENTS){anyOversized=true;break;}}if(anyOversized)break;}
        PerDrawPlan perDrawPlan=null;
        boolean sparse=allowSparse&&!anyOversized&&named.size()==1&&bundles.isEmpty()&&driven==null
            &&quotient.collapsedValues==0&&independentDrawSwitches(ini,effVars);
        if(o.variants&&(anyOversized||sparse)){
            PerDrawPlan candidate=PerDrawPlan.build(ini,effVars,effDefaults,effChoices,memberToBundle,bundles,quotient);
            if(candidate.feasible){perDrawPlan=candidate;log.append("已启用条件树剪枝按绘制段分组：").append(effVars.size()).append(" 个变量，").append(candidate.patternCount).append(" 个路径模式，剪枝 ").append(candidate.prunedBranches).append(" 次，共 ").append(candidate.runs.size()).append(" 次求值\n");}
        }
        Map<Map<String,Integer>,String> sigCache=new HashMap<>();final Map<String,String> fmap=map;final List<Bones> fbones=bones;
        final Map<String,KeyBundle> fbundles=bundles;
        Sig sigOf0=a->{Map<String,Integer> real=expandBundles(a,ini,fbundles);String x=sigCache.get(real);if(x==null){x=signature(ini,src,fbones,fmap,real,o.fallback);sigCache.put(new LinkedHashMap<>(real),x);}return x;};
        Variation var=null;String[] sig=null;Random rnd=new Random(1);
        List<Map<String,Integer>> kept=new ArrayList<>();int[] sigOf=null;
        if(perDrawPlan==null){
            // Groups that turn out to affect each other (two of them changed together draw something else than each changed
            // alone predicts) are merged and checked again; if merging exceeds MAX_ASSIGNMENTS, retry guard-aware PerDrawPlan
            // before falling back to initial values.
            boolean triedMidPerDraw=anyOversized;
            while(true){
                boolean mergedTooBig=false;
                for(List<String> gr:named){long t=1;for(String v:gr){t*=quotient.repChoices.get(v).size();if(t>MAX_ASSIGNMENTS){mergedTooBig=true;break;}}if(mergedTooBig)break;}
                if(mergedTooBig&&o.variants&&!triedMidPerDraw){
                    triedMidPerDraw=true;
                    PerDrawPlan candidate=PerDrawPlan.build(ini,effVars,effDefaults,effChoices,memberToBundle,bundles,quotient);
                    if(candidate.feasible){perDrawPlan=candidate;log.append("合并组超限，已自动切换为条件树剪枝按绘制段分组：").append(effVars.size()).append(" 个变量，").append(candidate.patternCount).append(" 个路径模式，剪枝 ").append(candidate.prunedBranches).append(" 次，共 ").append(candidate.runs.size()).append(" 次求值\n");break;}
                }
                List<String> names=new ArrayList<>();List<List<Integer>> groups=new ArrayList<>();
                for(Iterator<List<String>> it=named.iterator();it.hasNext();){List<String> gr=it.next();long t=1;for(String v:gr)t*=quotient.repChoices.get(v).size();
                    if(t>MAX_ASSIGNMENTS){log.append("这几个款式变量互相关联，取值组合过多（").append(t).append(" 种，上限 ").append(MAX_ASSIGNMENTS).append("），只用初始值：").append(gr).append('\n');it.remove();continue;}
                    List<Integer> idx=new ArrayList<>();for(String v:gr){idx.add(names.size());names.add(v);}groups.add(idx);}
                var=new Variation(effDefaults,quotient.repChoices,names,groups);sig=new String[var.runs.size()];for(int i=0;i<sig.length;i++)sig[i]=sigOf0.of(var.runs.get(i));
                if(groups.size()<2)break;
                int[] bad=null;int pairs=0;
                for(int a=0;a<groups.size()&&bad==null&&pairs<300;a++)for(int b=a+1;b<groups.size()&&bad==null&&pairs<300;b++,pairs++)
                    {// small pairs: every combination; larger ones: 8 samples
                     int na=var.size(a),nb=var.size(b);boolean all=(long)na*nb<=16;
                     for(int t=0;t<(all?na*nb:8)&&bad==null;t++){Map<Integer,Integer> set=new LinkedHashMap<>();set.put(a,all?t/nb:rnd.nextInt(na));set.put(b,all?t%nb:rnd.nextInt(nb));if(!consistent(ini,var,sig,set,sigOf0))bad=new int[]{a,b};}}
                if(bad!=null){List<String> merged=new ArrayList<>(named.get(bad[0]));merged.addAll(named.get(bad[1]));named.remove(bad[1]);named.set(bad[0],merged);continue;}
                boolean ok=true;for(int t=0;t<16&&ok;t++){Map<Integer,Integer> set=new LinkedHashMap<>();for(int g=0;g<groups.size();g++)if(rnd.nextBoolean())set.put(g,rnd.nextInt(var.size(g)));ok=consistent(ini,var,sig,set,sigOf0);}
                if(!ok){log.append("款式变量之间相互影响（同时修改多组时的绘制结果与分别修改时不一致），无法分组处理，仅转换默认款式\n");named.clear();continue;}
                break;}
            if(perDrawPlan==null){
                Map<String,Integer> sigIndex=new LinkedHashMap<>();sigOf=new int[var.runs.size()];
                for(int i=0;i<var.runs.size();i++){Integer c=sigIndex.get(sig[i]);if(c==null){c=kept.size();sigIndex.put(sig[i],c);kept.add(var.runs.get(i));}sigOf[i]=c;}
            }
        }
        if(perDrawPlan!=null){
            var=new Variation(effDefaults,effChoices,effVars,new ArrayList<>());
            sig=new String[perDrawPlan.runs.size()];for(int i=0;i<sig.length;i++)sig[i]=sigOf0.of(perDrawPlan.runs.get(i));
            Map<String,Integer> sigIndex=new LinkedHashMap<>();sigOf=new int[perDrawPlan.runs.size()];
            // Preserve first appearance of each range: defaults, then binary enumeration order.
            List<Integer> order=new ArrayList<>();
            for(int i=0;i<sig.length;i++)order.add(i);
            if(sparse){
                final List<Map<String,Integer>> runs=perDrawPlan.runs;
                order.subList(1,order.size()).sort(Comparator.comparingInt(i->{
                    int n=0;for(String v:named.get(0))n=2*n+runs.get(i).get(v);return n;
                }));
            }
            for(int i:order){Integer c=sigIndex.get(sig[i]);if(c==null){c=kept.size();sigIndex.put(sig[i],c);kept.add(perDrawPlan.runs.get(i));}sigOf[i]=c;}
        }
        timer.mark("款式分析与绘制去重");
        List<Map<String,Integer>> keptReal=new ArrayList<>(kept.size());for(Map<String,Integer> a:kept)keptReal.add(expandBundles(a,ini,bundles));
        dest=dest.getCanonicalFile();File parent=dest.getParentFile();check(parent.isDirectory()||parent.mkdirs(),"无法创建输出根目录");check(o.replace||!dest.exists(),"输出目录已存在："+dest);
        check(!dest.getName().isEmpty()&&dest.getName().getBytes(StandardCharsets.UTF_8).length<=255,"模型名过长："+dest.getName());
        File tmp=Files.createTempDirectory(parent.toPath(),".model-convert-").toFile();
        try{
            if(o.core!=null&&perDrawPlan==null)coreDraws(ini,src,keptReal,map,o.core,log);
            timer.mark("绘制逻辑预演");
            memoryBudget(ini,src,bones,map,keptReal,o.fallback,log);Build b=new Build();for(int c=0;c<keptReal.size();c++)collect(ini,src,bones,map,keptReal.get(c),c,b,log,o.fallback);
            if(b.groups.isEmpty()&&textureOnly(ini))check(false,"所选 INI "+ini.file.getName()+" 是纯贴图 MOD：只把贴图换到游戏自己的模型上，没有自己的网格（IB 和顶点缓冲）。GIBox 还不支持纯贴图 MOD；脸部贴图（FaceHeadDiffuse）目前只在带网格的 MOD 里随网格一起替换"+textureDiag(src,ini,id,dest,o,log));
            check(!b.groups.isEmpty(),"所选 INI "+ini.file.getName()+" 没有可转换的模型绘制："+(o.variants?"已开启款式枚举；请检查是否为纯贴图配置、部件全部跳过或依赖未支持的外部绘制命令":"当前只转换默认款式；可在手动转换中开启‘转换全部款式’，并检查部件映射及外部绘制命令"));
            Set<String> shown=new LinkedHashSet<>();
            Object replaceWhen=null;
            try{
                if(perDrawPlan!=null){
                    for(Group g:b.groups.values())g.draws=perDrawPlan.drawTable(g,sigOf,kept.size(),shown);
                    // Verify per-draw `when` predicates against 24 random full assignments of all shown variables (including non-representative quotient values).
                    List<String> shownList=new ArrayList<>(shown);
                    boolean allReplace=true;for(String sx:sig)if(!sx.startsWith("replace\n")){allReplace=false;break;}
                    for(int sample=0;sample<24;sample++){
                        Map<String,Integer> sampleVirt=new LinkedHashMap<>(effDefaults);
                        if(sample>0)for(String vn:shownList){List<Integer> vals=effChoices.get(vn);sampleVirt.put(vn,vals.get(rnd.nextInt(vals.size())));}
                        Map<String,Integer> sampleReal=expandBundles(sampleVirt,ini,bundles);
                        Map<String,Resource> rs=resources(ini,src,sampleReal);
                        LinkedHashMap<Draw,Bones> resolved=resolve(ini,src,bones,map,sampleReal,rs,null,o.fallback);
                        if(resolved.isEmpty()&&!geometryOverride(ini,sampleReal,rs))allReplace=false;
                        Map<String,List<String>> expected=new HashMap<>();
                        for(Map.Entry<Draw,Bones> e:resolved.entrySet()){
                            Draw d=e.getKey();Bones target=e.getValue();String gk=lower(target.name);Group g=b.groups.get(gk);
                            if(g==null)throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                            boolean rigid=rigid(target);
                            Resource pos=stream(rs,d.bindings,0),blend=rigid?new Resource(pos.file,32,""):stream(rs,d.bindings,1),tex=stream(rs,d.bindings,2),indices=resource(rs,d.bindings.get("ib"));
                            Resource[] tx=textures(d,rs);boolean flipV=rigid||tx[0]!=null;
                            byte[] ix=b.cache.get(indices.file);if(ix==null){ix=read(indices.file);b.cache.put(indices.file,ix);}
                            int stride=lower(indices.format).contains("r16_uint")?2:lower(indices.format).contains("r32_uint")?4:indices.stride;
                            int count=drawCount(d.start,d.count,ix.length/stride);
                            String streamId=identity(pos)+"|"+(rigid?"rigid":identity(blend))+"|"+identity(tex)+"|"+flipV;
                            String rangeKey=streamId+"|"+identity(indices)+"|"+stride+"|"+d.start+"|"+count;
                            int[] range=g.ranges.get(rangeKey);
                            MaterialDef m=b.materials.get(path(tx[0])+"|"+path(tx[1])+"|"+path(tx[2])+"|"+flipV);
                            if(range==null||m==null)throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                            expected.computeIfAbsent(gk,x->new ArrayList<>()).add(range[0]+","+range[1]+","+m.name+","+slot(ini,d));
                        }
                        for(Map.Entry<String,Group> ge:b.groups.entrySet()){
                            List<String> actual=new ArrayList<>();List<String[]> activeRows=new ArrayList<>();
                            for(Object dro:ge.getValue().draws){@SuppressWarnings("unchecked")Map<String,Object> dm=(Map<String,Object>)dro;
                                if(whenMatches(dm.get("when"),sampleVirt)){
                                    String mat=String.valueOf(dm.get("material")),sl=String.valueOf(dm.get("slot"));
                                    actual.add(dm.get("start")+","+dm.get("count")+","+mat+","+sl);
                                    activeRows.add(new String[]{mat,sl});
                                }
                            }
                            check(actual.size()<=256,"同时绘制超过 256 次");check(mergedSubmeshCount(activeRows)<=64,"子网格超过 64");
                            List<String> exp=expected.getOrDefault(ge.getKey(),Collections.emptyList());
                            List<String> aSort=new ArrayList<>(actual),eSort=new ArrayList<>(exp);Collections.sort(aSort);Collections.sort(eSort);
                            if(!aSort.equals(eSort))throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                        }
                    }
                    if(!allReplace)throw new Entangled(new TreeSet<>(Collections.singletonList(-1)));
                }else{
                    for(Group g:b.groups.values())g.draws=drawTable(g,var,sigOf,kept.size(),shown,quotient,effChoices,false);
                    Group gate=new Group(null,"replacement");
                    for(int r=0;r<sig.length;r++)if(sig[r].startsWith("replace\n")&&!gate.combos.containsKey(sigOf[r])){ComboRows row=new ComboRows();row.subs.add(new int[]{0,0});row.rows.add(new String[]{"enabled","0"});gate.combos.put(sigOf[r],row);}
                    replaceWhen=Json.obj(drawTable(gate,var,sigOf,kept.size(),shown,quotient,effChoices,true).get(0),"replacement").get("when");
                }
            }
            catch(Entangled e){
                if(sparse&&perDrawPlan!=null){
                    log.append("绘制段验证未通过，改用完整枚举\n");
                    return convertImpl(src,boneDir,dest,id,o,decoder,log,false);
                }
                log.append("款式变量之间相互影响（有绘制段同时取决于几组变量），无法分组处理，只转换默认款式\n");shown.clear();
                check(sig[0].startsWith("replace\n"),"初始款式关闭替换，且其关联款式无法分组；不能把关闭状态转换成空模型");
                Variation none=new Variation(ini,new ArrayList<>(),new ArrayList<>());int[] only={0};for(Group g:b.groups.values()){Map<Integer,ComboRows> c=new HashMap<>();if(g.combos.containsKey(sigOf[0]))c.put(0,g.combos.get(sigOf[0]));g.combos.clear();g.combos.putAll(c);}
                for(Group g:b.groups.values())g.draws=g.combos.isEmpty()?null:drawTable(g,none,only,1,shown);}
            for(Group g:b.groups.values()){int trimmed=g.vertices.trimmed;if(trimmed>0)log.append(g.bones.name).append("：已清理 ").append(trimmed).append(" 个顶点的微小权重（常规阈值 ").append(WEIGHT_EPSILON).append("，库外权重合计占比上限 ").append(MISSING_WEIGHT_LIMIT).append("），并重新归一化\n");int fixed=fixUnweighted(g);if(fixed>0)log.append(g.bones.name).append("：").append(fixed).append(" 个顶点没有权重（MOD 本身的问题，PC 上这些点会被拉到原点），已沿用最近顶点的权重\n");}
            for(Group g:b.groups.values())log.append(g.bones.name).append(": ").append(g.vertices.size()).append(" 顶点，").append(g.indices.size()).append(" 索引").append(g.bones.synthetic?"（骨骼取自游戏内角色）":g.bones.target==null?"（骨骼库没有网格特征，首次在场景中出现时识别）":"").append('\n');
            for(String x:ini.external){if(nnFix(x))log.append("已按 NNFix 识别贴图：ps-t0 为颜色图，ps-t1 为材质遮罩，不使用法线图\n");else if(orFix(x))log.append("已按 ORFix 识别贴图：缺省无名贴图按 ps-t0=法线、ps-t1=颜色、ps-t2=光照遮罩回退\n");else if(gimiSetTextures(x))log.append("已按 GIMI 命名空间识别贴图：Resource\\GIMI\\Diffuse / LightMap / NormalMap 按名称对应颜色、光照和法线贴图（").append(x).append(" 由 GIMI 提供）\n");else if(!texFxComponent(x))log.append("已忽略外部 CommandList：").append(x).append('\n');}ini.external.clear();
            for(String note:ini.compatibility)log.append(note).append('\n');
            // Every assignment, not only the kept ones: a value that only changes the face draws the same geometry.
            List<Map<String,Integer>> faceRuns=new ArrayList<>();for(Map<String,Integer> a:(perDrawPlan!=null?kept:var.runs))faceRuns.add(expandBundles(a,ini,bundles));
            Resource face=faceTexture(ini,src,faceRuns,log);List<Object> swaps=face==null?null:faceSwap(face,b);
            b.cache.clear();
            timer.mark("网格、权重与款式校验");
            MorphCompiler.compile(ini,src,b,tmp,log);
            timer.mark("动态形变");
            Map<String,Object> data=emit(tmp,b,kept.size(),decoder,o,log);if(swaps!=null)data.put("textures",swaps);
            timer.mark("贴图与模型数据写入");
            String generation;synchronized(ModelConverter.class){generation=System.currentTimeMillis()+"-"+(++generationCounter);}
            Map<String,Object> manifest=Json.of("format","gibox-model","version",2,"name",dest.getName(),"generation",generation,
                "character",o.character(id),"flags",Json.of("originalMaterials",false,"diffuseOnly",false));
            if(!shown.isEmpty()){
                List<Object> vars=new ArrayList<>();Map<String,Object> defaults=new LinkedHashMap<>();long product=1;boolean overflowProd=false;
                List<String> varOrder=perDrawPlan!=null?effVars:var.names;
                for(String k:varOrder){if(!shown.contains(k))continue;List<Integer> values=effChoices.get(k);for(int x:values)check(Math.abs(x)<=1000000,"款式变量值过大："+k);vars.add(Json.of("name",k,"values",new ArrayList<Object>(values)));defaults.put(k,effDefaults.get(k));if(!overflowProd){if(product>Long.MAX_VALUE/Math.max(1,values.size()))overflowProd=true;else product*=values.size();}}
                check(vars.size()<=32,"款式变量过多");manifest.put("variants",Json.of("vars",vars,"default",defaults));
                log.append("款式变量：").append(shown).append("，").append(overflowProd?"超大量":Long.toString(product)).append(" 种取值组合（游戏内切换，无需重新转换）\n");}
            manifest.putAll(data);
            // A program that follows the game: every outfit its draws can show is converted, and the logic core picks
            // among them in the game (real clock, the App's keys). Without outfits to pick it would show only the start.
            if(driven!=null){check(!shown.isEmpty(),driven+"；也没有可在游戏里选择的款式变量，只能显示初始状态，所以不转换");
                log.append("Present 程序跟随游戏（时钟、游戏的绘制等），无法预演播放顺序：按款式变量的全部取值转换；打开实验开关“逻辑核心驱动”时，进游戏由逻辑核心按真实时间和 App 里的按键选择款式；关闭时按款式表手动切换。原因：").append(driven).append('\n');}
            if(!shown.isEmpty()&&perDrawPlan==null){
                Map<String,Object> logic=logicVariants(ini,src,keptReal,kept,shown,map,tmp,log);
                if(logic!=null){
                    if(driven!=null)logic.put("driven",true);
                    if(!bundles.isEmpty()){Map<String,Object> bj=bundlesJson(bundles,shown);if(!bj.isEmpty())logic.put("bundles",bj);}
                    manifest.put("logic",logic);}
                else if(driven!=null)log.append("逻辑核心数据未写入（原因见上）：此 MOD 只能按款式表手动切换\n");}
            if(replaceWhen!=null){manifest.put("version",3);manifest.put("replaceWhen",replaceWhen);log.append("未启用几何替换的款式保留游戏原模型和材质；此模型需要支持格式 3 的 GIBox\n");}
            if(o.sourcePath!=null)manifest.put("source",Json.of("path",o.sourcePath,"signature",o.sourceSignature==null?"":o.sourceSignature));
            packageMenu2d(ini,src,tmp,bundles,shown,log);
            packageKeys(ini,src,tmp,bundles,shown,log);
            timer.mark("逻辑、菜单与按键打包");
            write(tmp,"conversion.log",text(log.toString()));
            // Written last: the runtime reloads a folder when model.json changes.
            write(tmp,"model.json",text(Json.write(manifest)));
            commit(tmp,dest,o.replace);log.append("完成：").append(dest).append('\n');return dest;
        }finally{if(tmp.exists())remove(tmp);}
    }
    /** Old entry point kept for callers that still pass the mapping and variant flag. */
    public static List<File> convert(File src,File boneDir,File dest,int id,String mapping,boolean variants,TextureDecoder decoder,StringBuilder log)throws Exception {
        return Collections.singletonList(convert(src,boneDir,dest,id,new Options().mapping(mapping).variants(variants),decoder,log));}
    /** Swap the finished folder in: readers see either the old or the new folder, never a half-written one. */
    static void commit(File tmp,File dest,boolean replace)throws Exception{
        if(!dest.exists()){Files.move(tmp.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE);return;}check(replace,"输出目录已存在："+dest);
        File old=new File(dest.getParentFile(),".old-"+dest.getName()+"-"+System.nanoTime());Files.move(dest.toPath(),old.toPath(),StandardCopyOption.ATOMIC_MOVE);
        try{Files.move(tmp.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE);}catch(Exception e){Files.move(old.toPath(),dest.toPath(),StandardCopyOption.ATOMIC_MOVE);throw e;}
        // Keep what the runtime wrote (learned.json, bonemap-*.tsv), unless the folder now belongs to another character
        // (it was learned from the old one).
        File[] leftovers=sameCharacter(old,dest)?old.listFiles():null;
        if(leftovers!=null)for(File f:leftovers){String n=f.getName();if((n.equals("learned.json")||(n.startsWith("bonemap-")&&n.endsWith(".tsv")))&&!new File(dest,n).exists())try{Files.copy(f.toPath(),new File(dest,n).toPath());}catch(Exception ignored){}}
        remove(old);
    }
    /** Same character before and after a re-conversion: same ID and names in model.json. */
    static boolean sameCharacter(File before,File after){
        try{ModelManifest a=ModelManifest.read(before),b=ModelManifest.read(after);return a.id==b.id&&(a.id!=0||a.names.equals(b.names));}catch(Exception e){return false;}
    }
    static void remove(File f)throws IOException {if(f.isDirectory()){File[] a=f.listFiles();if(a!=null)for(File c:a)remove(c);}Files.deleteIfExists(f.toPath());}
}
