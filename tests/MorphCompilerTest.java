// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import com.gibox.tool.ModelConverter.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32;

/** Standalone host checks. Optional argument: directory containing the original Nicole INI. */
public final class MorphCompilerTest {
    private static void check(boolean ok,String detail){if(!ok)throw new AssertionError(detail);}
    private static String shader(boolean animation){
        StringBuilder s=new StringBuilder("struct V { float3 p; float3 n; float4 t; };\n"
            +"RWStructuredBuffer<V> result : register(u3); StructuredBuffer<V> source:register(t7); StructuredBuffer<V> destination:register(t13);\n"
            +"Texture1D<float4> vars:register(t120);\n#define amount vars[20].z\n"
            +"[numthreads(1,1,1)] void main(uint3 invocation : SV_DispatchThreadID){uint vertex=invocation.x; V change;\n");
        String[] fields={"p","n","t"};
        for(String k:fields)s.append("change."+k+"=destination[vertex]."+k+"-source[vertex]."+k+";\n");
        for(String k:fields)s.append("result[vertex]."+k+" += change."+k+" * "+(animation?"(0.5*(sin(amount*12)+1))":"amount")+";\n");
        return s.append("}\n").toString();
    }
    private static String ini(){
        StringBuilder s=new StringBuilder("[Constants]\nglobal persist $A=0.65\nglobal $W=0.25\nglobal $on=1\nglobal $p\nglobal $elapsed\nglobal $since\n"
            +"[Present]\n$elapsed=time-$since\n$since=time\nrun=CustomShaderOuter\n"
            +"[CustomShaderOuter]\ncs=first.hlsl\nz20=$A\ncs-t7=copy ResourceStart\ncs-t13=copy ResourceNext\ncs-u3=copy ResourceStart\nDispatch=4,1,1\n"
            +"if $on\nz20=1\nelse\nz20=0\nendif\ncs-t13=copy ResourceOther\nDispatch=4,1,1\n"
            +"if $on == 2\nrun=CustomShaderCycle\nendif\nResourceDisplayed=ref cs-u3\ncs-u3=null\n"
            +"[CustomShaderCycle]\n$p=$p+$W*$elapsed\nz20=$p\ncs-t13=copy ResourceCycle\ncs=second.hlsl\nDispatch=4,1,1\n");
        for(String name:Arrays.asList("Start","Next","Other","Cycle","Displayed"))s.append("[Resource"+name+"]\ntype=Buffer\nstride=40\nfilename="+name+".buf\n");
        return s.toString();
    }
    private static Vertex vertex(int id){
        Vertex v=new Vertex();v.pos=new byte[12];v.norm=new byte[12];v.tangent=new byte[16];v.color=new byte[4];v.uv=new byte[8];v.weights=new byte[32];v.weights[0]=(byte)id;return v;
    }
    private static Map<String,Object> read(File out)throws Exception{
        Map<String,Object> doc=Json.obj(Json.read(new File(out,"morph.json"),65536),"morph");
        CRC32 crc=new CRC32();crc.update(Files.readAllBytes(new File(out,"morph.bin").toPath()));
        check(Fixtures.number(doc,"crc32")==crc.getValue()&&Fixtures.number(doc,"version")==1,"checksum/version");return doc;
    }
    private static void put(File f,String s)throws IOException{Files.write(f.toPath(),s.getBytes(StandardCharsets.UTF_8));}
    private static void synthetic(File src)throws Exception{
        File iniFile=new File(src,"m.ini"),first=new File(src,"first.hlsl");
        put(first,shader(false));put(new File(src,"second.hlsl"),shader(true));put(iniFile,ini());
        int multiplier=0;for(String name:Arrays.asList("Start","Next","Other","Cycle","Displayed")){
            ByteBuffer data=ByteBuffer.allocate(160).order(ByteOrder.LITTLE_ENDIAN);for(int i=0;i<40;i++)data.putFloat((i+1)*(multiplier+1));
            Files.write(new File(src,name+".buf").toPath(),data.array());multiplier++;
        }
        Build build=new Build();Group part=new Group(null,"Part8");build.groups.put("test",part);
        int[] remap={2,0,3,1};part.compact.put("renamed",remap);part.positionStreams.put(remap,new Resource(new File(src,"Displayed.buf"),40,""));
        part.vertices.add(vertex(3));part.vertices.add(vertex(0));part.vertices.add(vertex(2));
        PackedVertices sorted=new PackedVertices();sorted.add(vertex(2));sorted.add(vertex(3));sorted.add(vertex(0));
        check(new WeightOrder(sorted).align(part),"weight order");
        File out=new File(src,"ok");check(out.mkdir(),"fixture directory");StringBuilder log=new StringBuilder();
        MorphCompiler.compile(new Ini(src,iniFile),src,build,out,log);check(new File(out,"morph.json").exists(),log.toString());
        Map<String,Object> doc=read(out),p=Json.obj(Json.arr(doc.get("parts"),"parts",1,1).get(0),"part");
        check("Part8".equals(p.get("name"))&&Fixtures.number(p,"vertices")==3&&Fixtures.number(p,"base")==0,"part metadata");
        List<Object> targets=Json.arr(p.get("targets"),"targets",3,3);
        check("$a".equals(Json.obj(targets.get(0),"first").get("weight")),"linear weight");
        check("$on".equals(Json.obj(targets.get(1),"second").get("when")),"conditional gate");
        Map<String,Object> sine=Json.obj(targets.get(2),"sine");
        check("$w".equals(sine.get("speed"))&&Fixtures.number(sine,"frequency")==12&&"$on == 2".equals(sine.get("when")),"time and condition");
        check(((Number)Json.obj(doc.get("defaults"),"defaults").get("$a")).doubleValue()==0.65,"float default");
        ByteBuffer bin=ByteBuffer.wrap(Files.readAllBytes(new File(out,"morph.bin").toPath())).order(ByteOrder.LITTLE_ENDIAN);
        for(int stream=0;stream<4;stream++){
            if(stream>0)check(Fixtures.number(Json.obj(targets.get(stream-1),"t"),"offset")==bin.position(),"offset");
            for(int orig:new int[]{2,3,0})for(int f=1;f<=10;f++)check(bin.getFloat()==(orig*10+f)*Math.max(stream,1),"ordered base/delta");
        }
        check(!bin.hasRemaining(),"no implicit padding");
        for(int i=0;i<6;i++){
            String conf=ini(),code=shader(false);
            if(i==0)code=code.replace("change.t * amount","change.t * amount * 2");
            if(i==1)conf=conf.replace("Dispatch=4","Dispatch=5");
            if(i==2)conf=conf.replace("$W*$elapsed","$W*$on");
            if(i==3)conf=conf.replace("cs-t7=copy ResourceStart","cs-t7=copy ResourceOther");
            if(i==4)code+="void additional(){}";
            if(i==5){byte[] malformed=Files.readAllBytes(new File(src,"Cycle.buf").toPath());ByteBuffer.wrap(malformed).order(ByteOrder.LITTLE_ENDIAN).putFloat(Float.NaN);Files.write(new File(src,"Cycle.buf").toPath(),malformed);}
            put(iniFile,conf);put(first,code);File fail=new File(src,"fallback"+i);check(fail.mkdir(),"fallback dir");log.setLength(0);
            MorphCompiler.compile(new Ini(src,iniFile),src,build,fail,log);
            check(fail.list().length==0&&log.toString().contains("保留静态模型"),"unsafe recognition "+i+": "+log);
        }
    }
    private static void projected(File tmp)throws Exception{
        // All 6 input vertices must be present, although the first frame uses only 0..2.
        File root=new File(tmp,"package"),out=new File(tmp,"projected");
        String config=GimiPatternsTest.ini("global $frame = 0\n","","","")
            .replace("handling = skip\ndrawindexed = auto","handling = skip")
            .replace("ps-t0 = ResourceCitlaliHeadDiffuse\n","ps-t0 = ResourceCitlaliHeadDiffuse\ndrawindexed = auto\n")
            .replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ps-t0 = ResourceCitlaliBodyDiffuse\nif $frame\ndrawindexed = 3,0,0\nendif\n")
            .replace("global $frame = 0","global $frame = 0\nglobal $mix = 0.75")
            +"\n[Present]\n$frame = ($frame + 1) % 2\nrun = CustomShaderMix\n"
            +"[CustomShaderMix]\ncs=Blend.hlsl\nz20=$mix\ncs-t7=copy ResourceBase\ncs-t13=copy ResourceLift\n"
            +"cs-u3=copy ResourceBase\nDispatch=6,1,1\nResourceCitlaliPosition=ref cs-u3\ncs-u3=null\n"
            +"[ResourceBase]\ntype=Buffer\nstride=40\nfilename=Base.buf\n"
            +"[ResourceLift]\ntype=Buffer\nstride=40\nfilename=Lift.buf\n";
        File src=GimiPatternsTest.mod(root,"nested",config);
        put(new File(src,"Blend.hlsl"),shader(false));
        byte[] buf=Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath());
        GimiPatternsTest.put(src,"Base.buf",buf);
        for(int i=0;i<6;i++)ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).putFloat(i*40+4,i+1);
        GimiPatternsTest.put(src,"Lift.buf",buf);
        Options opt=new Options().variants(true).ini(new File(src,"Citlali.ini"));
        opt.indexedVulkan=true;opt.resourceOnly=true;
        StringBuilder log=new StringBuilder();
        ModelConverter.convert(root,null,out,0,opt,dds->ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1).putInt(1).putInt(-1).array(),log);
        check(new File(out,"morph.json").isFile()&&Fixtures.part(out,0).containsKey("runtimeDraws"),log.toString());
        Map<String,Object> p=Json.obj(Json.arr(read(out).get("parts"),"parts",1,1).get(0),"part");
        check(Fixtures.number(p,"vertices")==6,"projected vertices included");
        ByteBuffer base=Fixtures.data(out,0,"positions");
        ByteBuffer binary=ByteBuffer.wrap(Files.readAllBytes(new File(out,"morph.bin").toPath())).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<6;i++)check(binary.getFloat(240+i*40+4)==base.getFloat(i*12)+1,"delta in final compact order");
    }
    private static void original(File src,File tmp)throws Exception{
        File assets=new File("app/src/main/assets"),out=new File(tmp,"model");int id=10000131;
        Options opt=new Options().variants(true).pcTextures(DeviceHashes.pcTextures(assets));
        ModTargets.Index index=ModTargets.index(assets);
        opt.pcSkin=index.skin;opt.pcMatrixViews=index.pcMatrixViews;
        opt.indexedVulkan=true;
        opt.resourceOnly=true;
        // Geometry integration; texture codec behavior is orthogonal to the sidecar.
        StringBuilder log=new StringBuilder();
        ModelConverter.convert(src,null,out,id,opt,dds->ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1).putInt(1).putInt(-1).array(),log);
        check(new File(out,"morph.json").isFile(),log.toString());
        Map<String,Object> doc=read(out),part=Json.obj(Json.arr(doc.get("parts"),"parts",1,1).get(0),"part");
        check("Part1".equals(part.get("name"))&&Fixtures.number(part,"vertices")==31719,"original compact count");
        Json.arr(part.get("targets"),"targets",5,5);byte[] bytes=Files.readAllBytes(new File(out,"morph.bin").toPath());check(bytes.length==7612560,"5 targets");
        ByteBuffer bin=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer[] attrs={Fixtures.data(out,1,"positions"),Fixtures.data(out,1,"normals"),Fixtures.data(out,1,"tangents")};
        for(int i=0;i<31719;i++)for(int k=0;k<10;k++)check(bin.getInt()==attrs[k<3?0:k<6?1:2].getInt(),"morph vs model vertex "+i);
        System.out.println("Original model: 31719 ordered base vertices, 5 targets, CRC="+doc.get("crc32"));
    }
    public static void main(String[] args)throws Exception{
        File tmp=Files.createTempDirectory("gibox-morph-").toFile();try{synthetic(tmp);projected(tmp);if(args.length>0)original(new File(args[0]),args.length>1?new File(args[1]):tmp);}
        finally{ModelConverter.remove(tmp);}System.out.println("Morph compiler PASS: generic kernels, remap, permutation, conditional targets, clock, fallback");
    }
}
