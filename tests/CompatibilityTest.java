package com.gibox.tool;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Regression inputs matching the uploaded legacy Nahida and HoHE package structures. Host-only. */
public final class CompatibilityTest {
    private static void ok(boolean value,String detail){if(!value)throw new AssertionError(detail);}
    private static final ModelConverter.TextureDecoder DECODE = image -> ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(1).putInt(1).putInt(image[0]&255).array();
    private static int pixel(File out,Map<String,Object> material,String role)throws Exception{
        return Fixtures.view(out,Json.obj(material.get(role),role).get("data")).getInt(0);
    }
    private static void legacy(File base)throws Exception{
        for(int mode=0;mode<3;mode++){
            String bindings="ps-t0 = ResourceNormalData\nif $swapvar == 4\nps-t1 = ResourceOtherColor\nelse\nps-t1 = ResourceColorData\nendif\nps-t2 = ResourceMaskData\n"
                +(mode==1?"run = CommandList\\global\\ORFix\\NNFix\n":"");
            String text=GimiPatternsTest.ini("global persist $swapvar = 0\n","",bindings,"")
                .replace("44444444",mode==2?"aabbccdd":"8b268d05")
                +"\n[KeySwap]\nkey = r\ntype = cycle\n$swapvar = 0,1,2,3,4\n"
                +"[ResourceNormalData]\nfilename = FalseDiffuse.dds\n[ResourceColorData]\nfilename = FalseLightMap.dds\n"
                +"[ResourceOtherColor]\nfilename = OtherLightMap.dds\n[ResourceMaskData]\nfilename = FalseShadow.dds\n";
            File src=GimiPatternsTest.mod(base,"legacy"+mode,text),out=new File(base,"legacy-out"+mode);
            GimiPatternsTest.put(src,"FalseDiffuse.dds",new byte[]{11});GimiPatternsTest.put(src,"FalseLightMap.dds",new byte[]{22});
            GimiPatternsTest.put(src,"OtherLightMap.dds",new byte[]{44});GimiPatternsTest.put(src,"FalseShadow.dds",new byte[]{33});
            // Same numeric index data, encoded as the original legacy package's R16 stream.
            GimiPatternsTest.put(src,"CitlaliHead.ib",ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort((short)0).putShort((short)1).putShort((short)2).array());
            GimiPatternsTest.put(src,"CitlaliBody.ib",ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort((short)3).putShort((short)4).putShort((short)5).array());
            GimiPatternsTest.put(src,"Citlali.ini",text.replace("R32_UINT","R16_UINT"));
            StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000073,new ModelConverter.Options().variants(true).fallback("Body"),DECODE,log);
            // Outfit logic data: one record per distinct drawn result, with its value of the variant variable; the
            // native check sets each outfit's values in the logic and needs the driver to pick that outfit.
            Object logicData=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model").get("logic");
            if(mode==0){List<Object> variants=Json.arr(Json.obj(logicData,"logic").get("variants"),"variants",2,2);
                ok(Json.obj(Json.obj(variants.get(0),"v").get("assignment"),"a").equals(Json.of("$swapvar",0L))||Json.obj(Json.obj(variants.get(0),"v").get("assignment"),"a").get("$swapvar").equals(0.0),"first outfit: "+variants.get(0));
                ok(((Number)Json.obj(Json.obj(variants.get(1),"v").get("assignment"),"a").get("$swapvar")).intValue()==4&&Json.obj(Json.obj(variants.get(1),"v").get("draws"),"d").toString().contains("ps-t1=file:otherlightmap.dds"),"the outfit that differs: "+variants.get(1));
                if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"the native driver picks every converted outfit");}
                // The mod's cycle key is offered to the App, and the App reads the same list back.
                List<Object> keys=Json.arr(Json.obj(logicData,"logic").get("keys"),"keys",1,8);boolean swap=false;for(Object k:keys)swap|=Json.obj(k,"key").get("section").equals("KeySwap")&&Json.obj(k,"key").get("type").equals("cycle");
                ok(swap&&ModelManifest.read(out).keys.size()==keys.size(),"logic keys: "+keys);}
            if(mode==1){ok(logicData!=null,"NNFix keeps live logic: "+log);
                if(nativeChecker!=null)ok(new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start().waitFor()==0,"native NNFix material snapshots");}
            for(int state=0;state<5;state++)for(Object raw:Fixtures.draws(out,0,Fixtures.set("$swapvar",state))){
                Map<String,Object> draw=Json.obj(raw,"draw"),m=Fixtures.material(out,(String)draw.get("material"));
                if(mode==0){ok(pixel(out,m,"main")== (state==4?44:22),"legacy IB must select real color across variants");
                    ok(pixel(out,m,"lightmap")==33&&pixel(out,m,"normalmap")==11,"legacy mask/normal roles");}
                else {ok(pixel(out,m,"main")==11&&pixel(out,m,"lightmap")== (state==4?44:22),"explicit NNFix and unknown IB preserve their conventions");
                    ok(!m.containsKey("normalmap"),"no inferred normal on NNFix or unknown layout");}
            }
            ok((mode!=0)||log.toString().contains("优先于文件名"),"layout decision must be explained");
        }
    }
    private static void materialSnapshots(File base)throws Exception{
        for(boolean named:new boolean[]{false,true}){
            String apply=named?"Resource\\GIMI\\LightMap = ref ps-t2 unless_null\n"
                +"Resource\\GIMI\\LightMap = ref null unless_null\nrun = CommandList\\GIMI\\SetTextures\n"
                :"run = CommandList\\global\\ORFix\\ORFix\n";
            String draw="run = CommandListApply\nps-t2 = ResourceRamp\ndrawindexed = 3,0,0\n";
            String commands="ps-t1 = ResourceCitlaliHeadDiffuse\nps-t2 = ResourceFirst\n"+draw+
                "if $horns == 1\nps-t69 = ResourceMask\nps-t2 = ResourceSecond\n"+draw+"endif\n";
            String text=GimiPatternsTest.ini("global persist $horns = 1\n","","","namespace = MaterialTest\n")
                .replace("drawindexed = auto\n","")
                .replace("ps-t0 = ResourceCitlaliHeadDiffuse\n",commands)
                .replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ps-t0 = ResourceCitlaliBodyDiffuse\ndrawindexed = auto\n")
                +"[CommandListApply]\n"+apply+"[KeyHorns]\nkey = h\ntype = cycle\n$horns = 0,1\n";
            String[] names={"First","Second","Ramp","Mask"};
            for(String n:names)text+="[Resource"+n+"]\nfilename = "+n+".dds\n";
            File src=GimiPatternsTest.mod(base,"material-"+named,text);
            for(int i=0;i<names.length;i++)GimiPatternsTest.put(src,names[i]+".dds",new byte[]{(byte)(71+i)});
            for(boolean nativeCore:new boolean[]{false,true}){
                if(nativeCore&&nativeChecker==null)continue;
                File out=new File(base,"material-"+named+"-"+nativeCore);
                ModelConverter.Options opts=new ModelConverter.Options().variants(true).mapping("CitlaliHead=Body;CitlaliBody=Body");
                if(nativeCore)opts.core(req->runNative("--draws",req,base));
                StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000107,opts,DECODE,log);
                if(nativeCore)ok(log.toString().contains("由逻辑核心按 XXMI"),"native material conversion: "+log);
                String field=named?"mat-lightmap":"mat-or2";
                Map<String,Object> model=Fixtures.manifest(out);
                String logic=String.valueOf(model.get("logic"));
                ok(logic.contains(field+"=file:first.dds;")&&logic.contains(field+"=file:second.dds;")
                    &&logic.contains("ps-t2=file:ramp.dds;"),"per-draw identities: "+logic);
                ok(new String(Files.readAllBytes(new File(out,"logic/0.ini").toPath()),StandardCharsets.UTF_8).equals(text)
                    &&String.valueOf(model.get("shaderTextures")).contains("69:resource\\materialtest\\mask"),"original INI and TexFx mask");
                for(int horns=0;horns<=1;horns++){
                    List<Integer> pixels=new ArrayList<>();
                    for(Object row:Fixtures.draws(out,0,Fixtures.set("$horns",horns))){
                        Map<String,Object> m=Fixtures.material(out,(String)Json.obj(row,"draw").get("material"));
                        if(m.containsKey("lightmap"))pixels.add(pixel(out,m,"lightmap"));
                    }
                    ok(pixels.equals(horns==1?Arrays.asList(71,72):Collections.singletonList(71)),"packed draw masks: "+pixels);
                }
                if(nativeChecker!=null)ok(new ProcessBuilder(nativeChecker,out.toString()).inheritIO().start().waitFor()==0,
                    "native replay finds each packed choice");
            }
        }
    }
    private static void hohe(File base)throws Exception{
        String key="[KeyWings]\nkey = 6\ntype = cycle\n$wings = 0,1\n";
        String text=GimiPatternsTest.ini("global persist $wings = 1\n","","drawindexed = 3,0,0\n","")
            .replace("drawindexed = auto\n","")
            .replace("ps-t0 = ResourceCitlaliBodyDiffuse\ndrawindexed = 3,0,0\n",
                "ps-t0 = ResourceCitlaliBodyDiffuse\nif $wings == 1\n$\\TexFx\\_1 = 3\n$\\TexFx\\_2 = 3\n$\\TexFx\\_3 = -1\nrun = CommandList\\TexFx\\Component.1\nendif\n")
            +"\n[Present]\npost $wings = 1\n[Present]\nrun = CommandListMenu\n"+key+key
            +"[CommandListMenu]\nif $unknown_menu_only\nrun = CommandListMouseOnly\nendif\n";
        File archive=new File(base,"wrapper"),src=GimiPatternsTest.mod(archive,"HoHE",text),face=new File(src,"face");face.mkdirs();
        GimiPatternsTest.put(src,"help.ini","[Constants]\nglobal $active = 0\n[Present]\npost $active = 0\n");
        GimiPatternsTest.put(face,"face.ini","[TextureOverrideFace]\nhash = 895cd4d0\nrun = CommandList\\GIMI\\SetTextures\n");
        GimiPatternsTest.put(src,"DISABLED-old.ini",text);
        Files.move(new File(src,"CitlaliTexcoord.buf").toPath(),new File(src,"CitlaliTexCoord.buf").toPath());
        File textures=new File(src,"resources");textures.mkdir();GimiPatternsTest.put(textures,"pigment.png",new byte[]{7});
        GimiPatternsTest.put(src,"Citlali.ini",text.replace("filename = CitlaliHeadDiffuse.dds","filename = Resources/Pigment.png"));
        GimiPatternsTest.put(src,"CitlaliBody.ib",ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(4).putInt(5).putInt(5).putInt(4).putInt(3).array());
        ok(ModLibrary.modRoot(archive).equals(src)&&ModLibrary.ini(src).getName().equals("Citlali.ini"),"main geometry must win over help and face INIs");
        File out=new File(base,"hohe-out");StringBuilder log=new StringBuilder();
        ModelConverter.convert(src,null,out,10000073,new ModelConverter.Options().variants(true).fallback("Body"),DECODE,log);
        ok(Fixtures.draws(out,0,Fixtures.set("$wings",0)).size()==1&&Fixtures.draws(out,0,Fixtures.set("$wings",1)).size()==2,"TexFx-only component is conditional and retained");
        ok(ModelManifest.read(out).vars.keySet().equals(Collections.singleton("$wings")),"mouse/menu conditions must not create model variants");
        List<Object> on=Fixtures.draws(out,0,Fixtures.set("$wings",1));boolean body=false,color=false;
        for(Object raw:on){Map<String,Object>d=Json.obj(raw,"draw"),m=Fixtures.material(out,(String)d.get("material"));
            if(Fixtures.number(d,"slot")==1){body=true;ok(Fixtures.number(d,"count")==3,"TexFx count");}
            else color|=pixel(out,m,"main")==7;
        }
        ByteBuffer ix=Fixtures.data(out,0,"indices"),positions=Fixtures.data(out,0,"positions");
        ok(body&&color&&positions.getFloat(ix.getInt(12)*12)==4&&positions.getFloat(ix.getInt(16)*12)==3&&positions.getFloat(ix.getInt(20)*12)==2,"TexFx first index and signed base vertex survive compaction; PNG and PC filename casing");
        ok(log.toString().contains("重复 Present")&&log.toString().contains("重复按键")&&log.toString().contains("TexFx Component 兼容转换")&&log.toString().contains("face.ini"),"compatibility decisions and limits must be visible");
        if(nativeChecker!=null){
            File replayOut=new File(base,"hohe-replay");
            StringBuilder replayLog=new StringBuilder();
            ModelConverter.convert(src,null,replayOut,10000073,new ModelConverter.Options().variants(true).fallback("Body")
                .core(request->runNative("--draws",request,base)),DECODE,replayLog);
            ok(Fixtures.draws(replayOut,0,Fixtures.set("$wings",0)).size()==1
                &&Fixtures.draws(replayOut,0,Fixtures.set("$wings",1)).equals(on),
                "core replay preserves the conditional Component geometry");
            Map<String,Object> manifest=Json.obj(Json.read(new File(replayOut,"model.json"),4L<<20),"model");
            ok(manifest.containsKey("logic")&&!replayLog.toString().contains("未被逻辑核心完整回放"),replayLog.toString());
            ok(new ProcessBuilder(nativeChecker,replayOut.toString()).inheritIO().start().waitFor()==0,"core replay finds packed Component variants");

            File vulkanOut=new File(base,"hohe-vulkan");
            ModelConverter.Options vulkan=new ModelConverter.Options().variants(true).fallback("Body");
            vulkan.indexedVulkan=true;
            vulkan.transparencyCore=request->runNative("--draws",request,base);
            replayLog.setLength(0);
            ModelConverter.convert(src,null,vulkanOut,10000073,vulkan,DECODE,replayLog);
            ok(Fixtures.manifest(vulkanOut).containsKey("logic")&&
                Fixtures.draws(vulkanOut,0,Fixtures.set("$wings",0)).size()==1&&
                Fixtures.draws(vulkanOut,0,Fixtures.set("$wings",1)).size()==2,
                "Vulkan Component replay is available with the optional core converter disabled: "+replayLog);
            ok(new ProcessBuilder(nativeChecker,vulkanOut.toString()).inheritIO().start().waitFor()==0,
                "native replay finds Component variants from the dedicated Vulkan converter");
        }
        // Two actual geometry INIs must never silently pick one, even when both have a face sidecar.
        GimiPatternsTest.put(src,"second.ini",text);boolean refused=false;
        try{ModLibrary.modRoot(archive);}catch(IllegalArgumentException e){refused=e.getMessage().contains("套 INI 方案");}ok(refused,"ambiguous geometry must be refused until a scheme is chosen");
        // Several model INIs are schemes: listed, the choice stored in modelswap.txt, and only that one converted.
        ModLibrary.check(archive);List<String> schemes=Importer.schemes(archive);
        ok(schemes.equals(Arrays.asList("HoHE/Citlali.ini","HoHE/second.ini")),"schemes are the model INIs, not help/face sidecars: "+schemes);
        boolean help=false,escape=false;try{Importer.setScheme(archive,"HoHE/help.ini");}catch(IllegalArgumentException e){help=true;}
        try{Importer.setScheme(archive,"../escape.ini");}catch(IllegalArgumentException e){escape=true;}ok(help&&escape,"only model INIs inside the mod can be chosen");
        Importer.setScheme(archive,"HoHE/second.ini");ok(Importer.scheme(archive).equals("HoHE/second.ini")&&ModLibrary.mainIni(archive).getName().equals("second.ini")&&ModLibrary.modRoot(archive).equals(src),"the stored scheme is used");
        File chosenOut=new File(base,"scheme-out");StringBuilder chosenLog=new StringBuilder();
        ModelConverter.convert(src,null,chosenOut,10000073,new ModelConverter.Options().variants(true).fallback("Body").ini(ModLibrary.mainIni(archive)),DECODE,chosenLog);
        ok(chosenLog.toString().contains("模型主 INI：second.ini")&&chosenLog.toString().contains("未导入辅助 INI：Citlali.ini"),"conversion uses the chosen scheme: "+chosenLog);
        Files.delete(new File(src,"second.ini").toPath());refused=false;try{ModLibrary.mainIni(archive);}catch(IllegalArgumentException e){refused=e.getMessage().contains("已不存在");}ok(refused,"a removed scheme asks again");
        ModLibrary.setOverride(archive,"ini",null);GimiPatternsTest.put(src,"second.ini",text);
        // A second section of a name already used: as 3DMigoto (IniHandler), only the first is read, the rest said.
        Files.delete(new File(src,"second.ini").toPath());GimiPatternsTest.put(src,"Citlali.ini",text+"\n[TextureOverrideCitlaliHead]\nib = ResourceCitlaliBodyIB\n");
        {ModelConverter.Ini dup=new ModelConverter.Ini(src);ok(dup.compatibility.contains("重复的 INI 段 [TextureOverrideCitlaliHead]：与 3DMigoto 一样只用第一个，后面的忽略")&&!dup.sections.get("textureoverridecitlalihead").lines.contains("ib = ResourceCitlaliBodyIB"),"the first of two sections of one name is used: "+dup.compatibility);}
    }
    // A Present program the frame-loop pattern does not cover (back and forth), through the logic core's rehearsal
    // (core_test --rehearse in place of NativeBridge.rehearse): frames by the values the draws read, the order
    // without input, and the native check playing it by the logic driver and by the sequence FrameLoop side by side.
    // A counter that later opens a branch is refused with the rehearsal's reason.
    private static void rehearsedAnimation(File base)throws Exception{
        if(nativeChecker==null)return;
        ModelConverter.Rehearsal native_=request->{File req=File.createTempFile("rehearse-",".json",base);Files.write(req.toPath(),request.getBytes("UTF-8"));
            Process p=new ProcessBuilder(nativeChecker,"--rehearse",req.getAbsolutePath()).redirectErrorStream(true).start();java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();byte[] chunk=new byte[65536];for(int n;(n=p.getInputStream().read(chunk))>0;)bytes.write(chunk,0,n);String reply=new String(bytes.toByteArray(),"UTF-8").trim();ok(p.waitFor()==0,"rehearsal tool: "+reply);return reply;};
        String program="[Present]\n$frame = $frame + $dir\nif $frame >= 2\n$dir = -1\nendif\nif $frame <= 0\n$dir = 1\nendif\n";
        String text=GimiPatternsTest.ini("global $frame = 0\nglobal $dir = 1\n","if $frame == 1\nvb0 = ResourceNextPosition\nendif\n","","")+"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n"+program;
        File src=GimiPatternsTest.mod(base,"rehearsed",text),out=new File(base,"rehearsed-out");byte[] next=Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath());ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN).putFloat(0,99);GimiPatternsTest.put(src,"Next.buf",next);
        boolean refused=false;try{ModelConverter.convert(src,null,new File(base,"rehearsed-none"),10000107,new ModelConverter.Options().variants(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){refused=e.getMessage().contains("暂不支持此 Present 动画程序");}
        ok(refused,"without the rehearsal the program is refused as before");
        StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).rehearsal(native_),DECODE,log);
        Map<String,Object> anim=Json.obj(Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model").get("animation"),"animation");
        List<Integer> sequence=new ArrayList<>();for(Object x:Json.arr(anim.get("sequence"),"sequence",1,16))sequence.add(((Number)x).intValue());
        ok("present-sequence".equals(anim.get("kind"))&&sequence.equals(Arrays.asList(0,1,2,1))&&((Number)anim.get("loop")).intValue()==0&&Json.arr(anim.get("frames"),"frames",3,3).size()==3,"rehearsed frames and order: "+anim.get("kind")+" "+sequence+" loop "+anim.get("loop"));
        ok(log.toString().contains("由逻辑核心预演 Present 程序得出")&&log.toString().contains("未采用取余循环的原因"),"the conversion log says where the frames come from: "+log);
        ok(Json.arr(Json.obj(Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model").get("logic"),"logic").get("frames"),"logic frames",3,3).size()==3,"logic data for every rehearsed frame");
        Process check=new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"the native loader reads the sequence and the logic driver follows it");
        GimiPatternsTest.put(src,"Citlali.ini",text.replace(program,"[Present]\n$t = $t + 1\nif $t > 100\n$frame = 1\nendif\n").replace("global $dir = 1\n","global $dir = 1\nglobal $t = 0\n"));refused=false;
        ModelConverter.Rehearsal bounded=request->{
            Map<String,Object> options=Json.obj(Json.parse(request),"rehearsal request");
            options.put("limits",Json.of("presents",256,"ms",10000));
            return native_.run(Json.write(options));
        };
        try{ModelConverter.convert(src,null,new File(base,"rehearsed-counter"),10000107,new ModelConverter.Options().variants(true).rehearsal(bounded),DECODE,new StringBuilder());}catch(IllegalArgumentException e){refused=e.getMessage().contains("逻辑核心预演也无法确定")&&e.getMessage().contains("256 次 Present 内没有重复");}
        ok(refused,"a counter that opens a branch later is refused, with the rehearsal's reason");
    }
    static String runNative(String flag,String request,File base)throws Exception{File req=File.createTempFile("native-",".json",base);Files.write(req.toPath(),request.getBytes("UTF-8"));
        Process p=new ProcessBuilder(nativeChecker,flag,req.getAbsolutePath()).redirectErrorStream(true).start();java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();byte[] chunk=new byte[65536];
        for(int n;(n=p.getInputStream().read(chunk))>0;)bytes.write(chunk,0,n);String reply=new String(bytes.toByteArray(),"UTF-8").trim();ok(p.waitFor()==0,"native tool "+flag+": "+reply);return reply;}
    // The 3DMigoto backend: the logic core runs the INI and its draws are converted (a static model, an outfit model, a
    // frame animation). A standard GIMI
    // mod gives the same model as the converter's own evaluation; with an IB-level drawindexed = auto and a part's own
    // draw, 3DMigoto draws both for that part (the old evaluation only the part's own), and the log names it; a core
    // that cannot run leaves the converter's own evaluation, with the reason.
    private static void runtimeGeometry(File base)throws Exception{
        String constants="global persist $look = 0\nglobal persist $trim = 1\nglobal $frame = 0\n"+GimiPatternsTest.varDecls(24);
        String config=GimiPatternsTest.ini(constants,"","","")
            .replace("handling = skip\ndrawindexed = auto","handling = skip")
            .replace("ps-t0 = ResourceCitlaliHeadDiffuse\n\n","ps-t0 = ResourceCitlaliHeadDiffuse\ndrawindexed = auto\n\n")
            .replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ps-t0 = ResourceCitlaliBodyDiffuse\n"
                +"vb0 = ResourceCitlaliPosition\nvb1 = ResourceCitlaliBlend\nvb2 = ResourceCitlaliTexcoord\n"
                +"if $frame == 0 && $look == 0\ndrawindexed = 3,0,0\nelse\nib = ResourceAlternateIB\n"
                +"vb0 = ResourceAlternatePosition\nvb1 = ResourceAlternateBlend\n"
                +"ps-t0 = ResourceCitlaliHeadDiffuse\ndrawindexed = 6,0,0\nendif\n")
            +"\n[Present]\n$frame = ($frame + 1) % 2\n"
            +"[KeyAppearance]\nkey = H\ntype = cycle\n$look = 0,1\n$trim = 1,0\n"
            +"[KeySecond]\nkey = J\ntype = cycle\n$v0 = 0,1,2\n"
            +"[ResourceAlternateIB]\ntype = Buffer\nformat = DXGI_FORMAT_R16_UINT\nfilename = Alternate.ib\n"
            +"[ResourceAlternatePosition]\ntype = Buffer\nstride = 40\nfilename = AlternatePosition.buf\n"
            +"[ResourceAlternateBlend]\ntype = Buffer\nstride = 32\nfilename = AlternateBlend.buf\n";
        File src=GimiPatternsTest.mod(base,"runtime-geometry",config),out=new File(base,"runtime-geometry-out");
        GimiPatternsTest.put(src,"Alternate.ib",ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putShort((short)5).putShort((short)4).putShort((short)3).putShort((short)3).putShort((short)4).putShort((short)5).array());
        byte[] position=Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath());
        ByteBuffer.wrap(position).order(ByteOrder.LITTLE_ENDIAN).putFloat(3*40,9);
        GimiPatternsTest.put(src,"AlternatePosition.buf",position);
        byte[] blend=Files.readAllBytes(new File(src,"CitlaliBlend.buf").toPath());
        ByteBuffer.wrap(blend).order(ByteOrder.LITTLE_ENDIAN).putInt(3*32+16,0);
        GimiPatternsTest.put(src,"AlternateBlend.buf",blend);
        ModelConverter.Options options=new ModelConverter.Options().variants(true).mapping("CitlaliHead=body;CitlaliBody=body");
        options.indexedVulkan=true;
        StringBuilder log=new StringBuilder();
        try{ModelConverter.convert(src,null,out,10000107,options,DECODE,log);}
        catch(IllegalArgumentException ex){throw new AssertionError(log.toString(),ex);}
        Map<String,Object> manifest=Fixtures.manifest(out),part=Fixtures.part(out,0);
        ok(!manifest.containsKey("animation")&&!manifest.containsKey("variants"),"live geometry requires no enumerated assignments: "+log);
        List<Object> rows=Json.arr(part.get("runtimeDraws"),"runtime draws",3,3);
        Set<Object> resourceKeys=new HashSet<>();
        for(Object draw:rows)resourceKeys.addAll(Json.arr(Json.obj(draw,"draw").get("resourceKeys"),"source keys",1,32));
        ok(resourceKeys.size()>=3,"head and both Body ranges have distinct original-INI identities: "+resourceKeys);
        ok(resourceKeys.stream().anyMatch(key->key.toString().contains("position=file:alternateposition.buf")
            &&key.toString().contains("blend=file:alternateblend.buf")),
            "the projected row keeps its own Position and Blend resources");
        ok(Fixtures.draws(out,0,new HashMap<>()).size()==2,"the fallback mesh retains the default draws");
        Map<String,Object> logic=Json.obj(manifest.get("logic"),"logic");
        List<Object> keys=Json.arr(logic.get("keys"),"keys",2,2);
        ok(Json.arr(Json.obj(keys.get(0),"appearance").get("presets"),"appearance",2,2).size()==2
            &&Json.arr(Json.obj(keys.get(1),"secondary").get("presets"),"secondary",3,3).size()==3,
            "two independent cycles retain two and three authored positions");
        if(nativeChecker!=null){
            Process nativeLoad=new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start();
            ok(nativeLoad.waitFor()==0,"the native loader accepts runtime geometry and its Unity fallback");
        }
    }
    private static void staticBackend(File base)throws Exception{
        if(nativeChecker==null)return;ModelConverter.CoreDraws core=r->runNative("--draws",r,base);
        String text=GimiPatternsTest.ini("global $x = 0\n","","","");File src=GimiPatternsTest.mod(base,"backend",text);
        StringBuilder plain=new StringBuilder(),log=new StringBuilder();File a=new File(base,"backend-plain"),b=new File(base,"backend-core");
        ModelConverter.convert(src,null,a,10000107,new ModelConverter.Options(),DECODE,plain);ModelConverter.convert(src,null,b,10000107,new ModelConverter.Options().core(core),DECODE,log);
        Object pa=Json.obj(Json.read(new File(a,"model.json"),4L<<20),"m").get("parts"),pb=Json.obj(Json.read(new File(b,"model.json"),4L<<20),"m").get("parts");
        ok(log.toString().contains("3dm 后端：由逻辑核心按 XXMI 的方式运行 INI 决定绘制（2 次），与转换器自己的求值一致")&&!plain.toString().contains("3dm 后端"),"the backend's draws agree on a standard mod: "+log);
        ok(String.valueOf(pa).equals(String.valueOf(pb))&&Arrays.equals(Files.readAllBytes(new File(a,"model.bin").toPath()),Files.readAllBytes(new File(b,"model.bin").toPath())),"and the converted model is the same, byte for byte");
        GimiPatternsTest.put(src,"Citlali.ini",text.replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ps-t0 = ResourceCitlaliBodyDiffuse\ndrawindexed = 3, 0, 0\n"));
        GimiPatternsTest.put(src,"CitlaliBody.ib",ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(4).putInt(5).putInt(0).putInt(1).putInt(2).array());   // its own draw: the first 3; auto: all 6
        StringBuilder both=new StringBuilder(),old=new StringBuilder();File c=new File(base,"backend-both"),d=new File(base,"backend-old");
        ModelConverter.convert(src,null,c,10000107,new ModelConverter.Options().core(core),DECODE,both);ModelConverter.convert(src,null,d,10000107,new ModelConverter.Options(),DECODE,old);
        long ic=0,id=0;for(Object x:Json.arr(Json.obj(Json.read(new File(c,"model.json"),4L<<20),"m").get("parts"),"parts",1,4))ic+=Fixtures.number(Json.obj(x,"p"),"indices");
        for(Object x:Json.arr(Json.obj(Json.read(new File(d,"model.json"),4L<<20),"m").get("parts"),"parts",1,4))id+=Fixtures.number(Json.obj(x,"p"),"indices");
        ok(both.toString().contains("与转换器自己的求值不同，按 3dm 后端转换")&&both.toString().contains("3dm 后端有、旧求值没有：CitlaliBody count=auto start=0 ib=CitlaliBody.ib")&&ic==id+6,"the IB-level auto draw is drawn for the part too, as on PC: "+ic+" vs "+id+"\n"+both);
        String nested=text.replace("drawindexed = auto", "run = CustomShaderOuter")
            +"\n[CustomShaderOuter]\ncull = none\nrun = CustomShaderInner\n"
            +"[CustomShaderInner]\nblend = add one one\nrun = CustomShaderCompute\ndraw = 3, 2\ndraw = auto\ndrawinstanced = 6, 5, 7, 9\npost drawindexed = auto\n"
            +"[CustomShaderCompute]\ndispatch = 1, 2, 3\n";
        File nestedSrc=GimiPatternsTest.mod(base,"nested-shader",nested),nestedOut=new File(base,"nested-shader-out");
        StringBuilder nestedLog=new StringBuilder();
        ModelConverter.convert(nestedSrc,null,nestedOut,10000107,new ModelConverter.Options().core(core),DECODE,nestedLog);
        Map<String,Object> nestedModel=Json.obj(Json.read(new File(nestedOut,"model.json"),4L<<20),"nested model");
        ok(nestedLog.toString().contains("由逻辑核心按 XXMI")&&nestedModel.containsKey("logic")&&
            String.valueOf(pa).equals(String.valueOf(nestedModel.get("parts")))&&
            Arrays.equals(Files.readAllBytes(new File(a,"model.bin").toPath()),Files.readAllBytes(new File(nestedOut,"model.bin").toPath())),
            "scoped non-indexed draws and dispatches must remain live without contributing packed index ranges: "+nestedLog);
        // An outfit model (every outfit) and a frame animation (every frame): the same model either way, and the
        // logic data the game side matches against.
        String outfit=GimiPatternsTest.ini("global $look = 0\n","if $look == 1\nvb0 = ResourceNextPosition\nendif\n","","")+"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n[KeyLook]\nkey = 1\ntype = cycle\n$look = 0,1\n";
        String program="[Present]\nif $counter % $speed == 0\nif $frame < $last\n$frame = $frame + 1\nelse\n$frame = $first\nendif\nendif\npost $counter = $counter + 1\n";
        String animated=GimiPatternsTest.ini("global $speed = 0.5\nglobal $counter = 0\nglobal $frame = 0\nglobal $first = 0\nglobal $last = 2\n","if $frame == 1\nvb0 = ResourceNextPosition\nendif\n","","")+"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n"+program;
        for(String[] k:new String[][]{{"backend-outfit",outfit,"2 次"},{"backend-animation",animated,"6 次"}}){File m=GimiPatternsTest.mod(base,k[0],k[1]);byte[] next=Files.readAllBytes(new File(m,"CitlaliPosition.buf").toPath());ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN).putFloat(0,99);GimiPatternsTest.put(m,"Next.buf",next);
            File x=new File(base,k[0]+"-plain"),y=new File(base,k[0]+"-core");StringBuilder lx=new StringBuilder(),ly=new StringBuilder();
            ModelConverter.convert(m,null,x,10000107,new ModelConverter.Options().variants(true),DECODE,lx);ModelConverter.convert(m,null,y,10000107,new ModelConverter.Options().variants(true).core(core),DECODE,ly);
            ok(ly.toString().contains("与转换器自己的求值一致")&&Arrays.equals(Files.readAllBytes(new File(x,"model.bin").toPath()),Files.readAllBytes(new File(y,"model.bin").toPath())),k[0]+": the same model through the backend: "+ly);
            Map<String,Object> jx=Json.obj(Json.read(new File(x,"model.json"),4L<<20),"m"),jy=Json.obj(Json.read(new File(y,"model.json"),4L<<20),"m");
            ok(String.valueOf(jx.get("parts")).equals(String.valueOf(jy.get("parts")))&&String.valueOf(jx.get("logic")).equals(String.valueOf(jy.get("logic")))&&jy.get("logic")!=null,k[0]+": parts and logic data the same");
            Process check=new ProcessBuilder(nativeChecker,y.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,k[0]+": the native driver follows it");}
        // GIMI can change a mesh's normal map while continuing to use the game's diffuse.
        String normalBinding="Resource\\GIMI\\NormalMap = ref ResourceEyesNormal\nrun = CommandList\\GIMI\\SetTextures\n";
        String partialIni=GimiPatternsTest.ini("","","run = CommandListEyes\n","")
            .replace("ps-t0 = ResourceCitlaliHeadDiffuse","ps-t0 = null")
            .replace("ib = ResourceCitlaliBodyIB","ib = ResourceCitlaliHeadIB")
            +"\n[CommandListEyes]\n"+normalBinding+"\n[ResourceEyesNormal]\nfilename = EyesNormal.dds\n";
        File partial=GimiPatternsTest.mod(base,"normal-only-mesh",partialIni),partialOut=new File(base,"normal-only-out");
        GimiPatternsTest.put(partial,"EyesNormal.dds",new byte[]{73});
        ModelConverter.convert(partial,null,partialOut,10000107,new ModelConverter.Options().fallback("Body"),
            image->ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(2).putInt(image[0]&255).putInt(211).array(),new StringBuilder());
        Map<String,Object> normalMaterial=Fixtures.material(partialOut,"Material0");
        ok(!normalMaterial.containsKey("main")&&!normalMaterial.containsKey("original")&&pixel(partialOut,normalMaterial,"normalmap")==73,
            "normal map with inherited diffuse must be emitted: "+normalMaterial);
        Map<String,Object> colorMaterial=Fixtures.material(partialOut,"Material1");
        ok(colorMaterial.containsKey("main")&&pixel(partialOut,colorMaterial,"normalmap")==211,"mixed draw must flip the shared normal map only with its own diffuse");
        ByteBuffer indices=Fixtures.data(partialOut,0,"indices"),uv=Fixtures.data(partialOut,0,"uv");
        ok(uv.getFloat(8*indices.getInt(0)+4)==.25f&&uv.getFloat(8*indices.getInt(12)+4)==.75f,
            "draws sharing index and vertex streams must use the UV orientation of their own material");
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,partialOut.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"native loader accepts normal-only material");}
        // A texture-only mod (XXMI's GIMI SetTextures on the game's own draws, no IB or vertex buffer of its own): said
        // so, the main INI not listed as an auxiliary one, and the backend not asked to run draws there are none of.
        File tex=GimiPatternsTest.mod(base,"texture-only","[Constants]\nglobal $active\n[TextureOverrideBodyA]\nhash = d5ae71a3\nmatch_first_index = 0\nResource\\GIMI\\Diffuse = ref ResourceBodyDiffuse\nrun = CommandList\\GIMI\\SetTextures\n[TextureOverrideEyes]\nhash = 848c5980\nps-t1 = ResourceBodyDiffuse\n[ResourceBodyDiffuse]\nfilename = CitlaliHeadDiffuse.dds\n");
        StringBuilder tl=new StringBuilder();String why="";try{ModelConverter.convert(tex,null,new File(base,"texture-only-out"),10000107,new ModelConverter.Options().variants(true).core(core),DECODE,tl);}catch(IllegalArgumentException e){why=e.getMessage();}
        ok(why.contains("是纯贴图 MOD")&&!tl.toString().contains("未导入辅助 INI：Citlali.ini")&&tl.toString().contains("3dm 后端未用于本次转换：INI 没有模型绘制"),"a texture-only mod is named as one: "+why+"\n"+tl);
        // With a diagnostic folder (the App's GIBox/texture-diag): the INI's rules written for the game side, read-only;
        // a later conversion under that name that is not texture-only takes the stale diagnostic away.
        File diagDir=new File(base,"texture-diag");StringBuilder dl=new StringBuilder();String dwhy="";
        try{ModelConverter.convert(tex,null,new File(base,"texture-only-diag"),10000107,new ModelConverter.Options().variants(true).textureDiag(diagDir),DECODE,dl);}catch(IllegalArgumentException e){dwhy=e.getMessage();}
        File diag=new File(diagDir,"texture-only-diag.json");Map<String,Object> dj=diag.isFile()?Json.obj(Json.read(diag,4L<<20),"diag"):new LinkedHashMap<>();
        List<Object> drules=dj.containsKey("rules")?Json.arr(dj.get("rules"),"rules",0,100):new ArrayList<>();
        ok(dwhy.contains("是纯贴图 MOD")&&dwhy.contains("已写出只读诊断 texture-diag/texture-only-diag.json")&&"gibox-texture-diag".equals(dj.get("format"))&&drules.size()==2
            &&String.valueOf(drules.get(0)).contains("first=0")&&String.valueOf(drules.get(0)).contains("kind=segment")&&String.valueOf(drules.get(0)).contains("role=diffuse")&&String.valueOf(drules.get(0)).contains("external=[CommandList\\GIMI\\SetTextures]")
            &&String.valueOf(drules.get(1)).contains("kind=hash-unknown")&&String.valueOf(drules.get(1)).contains("slot=ps-t1")&&dl.toString().contains("texture-diag-ini TextureOverrideBodyA: hash=d5ae71a3 match_first_index=0 kind=segment")
            &&!new File(base,"texture-only-diag").exists(),"a texture-only mod gets its read-only diagnostic: "+dwhy+"\n"+dl+"\n"+dj);
        ModelConverter.convert(src,null,new File(base,"texture-only-diag"),10000107,new ModelConverter.Options().textureDiag(diagDir),DECODE,new StringBuilder());
        ok(!diag.exists(),"a mod that converts leaves no texture diagnostic of that name");
        // As the App imports it (0.7.52): a texture-only model folder (texture.json + decoded textures, no mesh), with the
        // rules, the variants and the decoded textures; the App reads it as a converted model; no stale diagnostic.
        File texVar=GimiPatternsTest.mod(base,"texture-mod","[Constants]\nglobal persist $colour = 0\n[KeySwap]\nkey = 0\ntype = cycle\n$colour = 0,1\n[TextureOverrideBodyA]\nhash = d5ae71a3\nmatch_first_index = 0\nif $colour == 0\nResource\\GIMI\\Diffuse = ref ResourceBodyDiffuse\nendif\nrun = CommandList\\GIMI\\SetTextures\n[TextureOverrideEyes]\nhash = 848c5980\nps-t1 = ResourceBodyDiffuse\n[ResourceBodyDiffuse]\nfilename = CitlaliHeadDiffuse.dds\n");
        File texOut=new File(base,"texture-mod-out");StringBuilder ml=new StringBuilder();TextureDiag.write(diagDir,"texture-mod-out",new LinkedHashMap<>());
        ModelConverter.convert(texVar,null,texOut,10000107,new ModelConverter.Options().variants(true).textureDiag(diagDir).textureMods(true),DECODE,ml);
        Map<String,Object> tj=Json.obj(Json.read(new File(texOut,"texture.json"),4L<<20),"texture.json");ModelManifest mm=ModelManifest.read(texOut);
        ok("gibox-texture-mod".equals(tj.get("format"))&&!new File(texOut,"model.json").exists()&&new File(texOut,"textures/0.rgba").length()==4&&ModelManifest.exists(texOut)&&mm.textureMod&&mm.id==10000107
            &&mm.vars.get("$colour").equals(Arrays.asList(0,1))&&mm.defaults.get("$colour")==0&&Variants.read(texOut).values.containsKey("$colour")&&!TextureDiag.file(diagDir,"texture-mod-out").exists()
            &&String.valueOf(tj.get("diag")).contains("TextureOverrideBodyA")&&ml.toString().contains("纯贴图 MOD：2 / 2 条规则有可写入的贴图")&&ml.toString().contains("完成："),"a texture-only mod imports as one: "+ml+"\n"+tj);
        String rawIni="[Constants]\nglobal $mode = 0\nglobal $tint = 1\n[TextureOverrideRaw]\nhash = 12345678\nrun = CommandListPaint\n[CommandListPaint]\n"
            +"ResourceAlias = ref ResourcePaint\nthis = ref ResourceAlias\n[ResourceAlias]\n[ResourcePaint]\nfilename = Pigment.dds\n"
            +"[KeyPalette]\nkey = P\ntype = cycle\n$mode = 0,1\n$tint = 1,0\n";
        File rawMod=GimiPatternsTest.mod(base,"raw-texture",rawIni),rawOut=new File(base,"raw-texture-out");
        GimiPatternsTest.put(rawMod,"Pigment.dds",new byte[]{11});
        ModelConverter.TextureDecoder packedDecoder=new ModelConverter.TextureDecoder(){
            public byte[] decode(byte[] image)throws Exception{return DECODE.decode(image);}
            public byte[] decodeModel(byte[] image,boolean linear,int color){
                ByteBuffer b=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN);
                b.putInt(2).putInt(2).putInt(2).putInt(2);b.put(new byte[16]);b.putInt(0x02030405);return b.array();
            }
            public byte[] packDdsBlocks(byte[] image){
                return ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2).putInt(2).putInt(2).putInt(1).array();
            }
            public byte[] encodeGpu(byte[] image,boolean dds,boolean linear,int color,int role,boolean flip,boolean circle,float aspect,int fit){
                return ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2).putInt(2).putInt(2).putInt(10).array();
            }
        };
        ModelConverter.convert(rawMod,null,rawOut,Characters.SCENE,new ModelConverter.Options().textureMods(true),packedDecoder,new StringBuilder());
        Map<String,Object> nativePack=Json.obj(Json.read(new File(rawOut,"texture.json"),4L<<20),"direct texture");
        ModelManifest.Key palette=ModelManifest.read(rawOut).keys.get(0);
        ok(palette.file==0&&palette.selectable()&&palette.presets.get(1).values.equals(Json.of("$mode","1","$tint","0")),
            "texture packages expose the same multi-variable cycle metadata as models");
        ok("source.ini".equals(nativePack.get("gpuIni"))&&new String(Files.readAllBytes(new File(rawOut,"source.ini").toPath()),StandardCharsets.UTF_8).equals(rawIni)&&
            new File(rawOut,"textures/0.rgba").length()==16&&new File(rawOut,"textures/0.mips").length()==4&&
            new File(rawOut,"textures/0.blocks").length()==16&&new File(rawOut,"gpu/t-0-10.bin").length()==32,
            "keep the original resource program and prepared GPU upload encodings");
        String geometryIni="[TextureOverrideGeometry]\nhash = 12345678\nhandling = skip\n"
            +"vb0 = ref ResourceTriangle\nib = ref ResourceIndices\ndrawindexedinstanced = 3, 2, 1, -1, 3\n"
            +"[ResourceTriangle]\nfilename = Triangle.dat\ntype = Buffer\nstride = 12\nformat = DXGI_FORMAT_R32G32B32_FLOAT\n"
            +"[ResourceIndices]\ntype = Buffer\nfilename = Indices.ib\nformat = DXGI_FORMAT_R16_UINT\n";
        File geometrySrc=GimiPatternsTest.mod(base,"raw-geometry",geometryIni),geometryOut=new File(base,"raw-geometry-out");
        byte[] vertexBytes=new byte[8*12],indexBytes={0,0,1,0,7,0,2,0};
        vertexBytes[vertexBytes.length-1]=23;
        GimiPatternsTest.put(geometrySrc,"Triangle.dat",vertexBytes);
        GimiPatternsTest.put(geometrySrc,"Indices.ib",indexBytes);
        ModelConverter.convert(geometrySrc,null,geometryOut,Characters.SCENE,new ModelConverter.Options().textureMods(true),DECODE,new StringBuilder());
        Map<String,Object> geometryPack=Json.obj(Json.read(new File(geometryOut,"texture.json"),4L<<20),"direct geometry");
        List<Object> geometryBuffers=Json.arr(geometryPack.get("gpuBuffers"),"buffers",2,2);
        ok(Json.arr(geometryPack.get("textures"),"textures",0,0).isEmpty()
            &&Arrays.equals(vertexBytes,Files.readAllBytes(new File(geometryOut,(String)Json.obj(geometryBuffers.get(0),"vertex").get("file")).toPath()))
            &&Arrays.equals(indexBytes,Files.readAllBytes(new File(geometryOut,(String)Json.obj(geometryBuffers.get(1),"index").get("file")).toPath())),
            "independent VB and IB import keeps original bytes and needs no textures or skeleton");
        File oldGpuModel=new File(base,"oversize-gpu-model");
        Files.createDirectories(oldGpuModel.toPath());
        Map<String,Object> retained=Json.of("file","gpu/valid.bin","width",1024,"height",1024,"format",7);
        Map<String,Object> invalid=Json.of("file","gpu/too-large.bin","width",4096,"height",4096,"format",0);
        Map<String,Object> mainTexture=Json.of("width",1024,"height",1024,"data",Arrays.asList(0,8),"gpu",Arrays.asList(retained,invalid));
        Map<String,Object> oldModel=Json.of("gpuTextureVersion",1,"generation","original","logic",Json.of("main","original"),
            "materials",Collections.singletonList(Json.of("main",mainTexture)));
        File oldGpuManifest=new File(oldGpuModel,"model.json");
        Files.write(oldGpuManifest.toPath(),Json.write(oldModel).getBytes(StandardCharsets.UTF_8));
        ok(GpuTextures.upgradeModel(oldGpuModel)&&!GpuTextures.upgradeModel(oldGpuModel),"repair the manifest once without reconverting");
        Map<String,Object> repaired=Json.obj(Json.read(oldGpuManifest,4L<<20),"repaired model");
        Map<String,Object> repairedMaterial=Json.obj(Json.arr(repaired.get("materials"),"materials",1,1).get(0),"material");
        List<Object> gpu=Json.arr(Json.obj(repairedMaterial.get("main"),"main").get("gpu"),"gpu",1,1);
        ok("gpu/valid.bin".equals(Json.obj(gpu.get(0),"variant").get("file"))&&"original".equals(repaired.get("generation"))&&
            oldModel.get("logic").equals(repaired.get("logic")),"keep working GPU and INI data");
        String main="[Include]\ninclude = helper/Paint.ini\n[TextureOverrideEyes]\nhash = 12345678\n"
            +"match_vulkan = texture:87654321\nrun = CommandList\\PaintLib\\Apply\n";
        GimiPatternsTest.put(rawMod,"Citlali.ini",main);
        String helper="namespace = PaintLib\n[CommandListApply]\nthis = ref ResourcePaint\n[ResourcePaint]\nfilename = ../Pigment.dds\n";
        Files.createDirectories(new File(rawMod,"helper").toPath());
        GimiPatternsTest.put(rawMod,"helper/Paint.ini",helper);
        File oldManifest=new File(rawOut,TextureMod.FILE);
        nativePack.put("version",1);
        Files.write(oldManifest.toPath(),Json.write(nativePack).getBytes(StandardCharsets.UTF_8));
        File upgraded=new File(base,"native-upgraded");
        Importer.Mod oldPack=new Importer.Mod();oldPack.model=rawOut;oldPack.source=rawMod;
        ok(TextureMod.upgrade(oldPack,upgraded,packedDecoder,new StringBuilder())!=null,"upgrade the old texture package from its retained files");
        Map<String,Object> upgradedManifest=Json.obj(Json.read(new File(upgraded,TextureMod.FILE),4L<<20),"upgraded texture");
        ok(ModelManifest.readTextureMod(rawOut).version==1&&ModelManifest.readTextureMod(upgraded).version==TextureMod.VERSION&&
            upgradedManifest.containsKey("gpuIncludes")&&new String(Files.readAllBytes(new File(upgraded,"source-1.ini").toPath()),StandardCharsets.UTF_8).equals(helper)&&
            String.valueOf(upgradedManifest.get("textures")).contains("resource\\paintlib\\paint"),"stage the namespace and original resource without replacing the old package");
        // NPC and monster mods retain the scene classification, including meshes with only Vulkan draw rules.
        File sceneOut=new File(base,"texture-scene-out");StringBuilder sl=new StringBuilder();
        ModelConverter.convert(texVar,null,sceneOut,Characters.SCENE,new ModelConverter.Options().variants(true).textureMods(true),DECODE,sl);
        Map<String,Object> sj=Json.obj(Json.read(new File(sceneOut,"texture.json"),4L<<20),"texture.json");ModelManifest sm=ModelManifest.read(sceneOut);
        ok(sm.textureMod&&sm.id==Characters.SCENE&&String.valueOf(((Map<?,?>)sj.get("character")).get("id")).matches("1(\\.0)?")&&String.valueOf(((Map<?,?>)sj.get("diag")).get("character")).matches("1(\\.0)?"),"an NPC / monster texture mod: "+sj.get("character")+" "+((Map<?,?>)sj.get("diag")).get("character"));
        String sceneMesh="";try{ModelConverter.convert(src,null,new File(base,"scene-mesh-out"),Characters.SCENE,new ModelConverter.Options().textureMods(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){sceneMesh=e.getMessage();}
        ok(sceneMesh.contains("场景网格 MOD 需要先按 hash 匹配目标和内置骨骼")&&!new File(base,"scene-mesh-out").exists(),"a mesh mod for NPC / monster refused: "+sceneMesh);
        File gpuScene=new File(base,"scene-gpu-out");ModelConverter.Options gpuSceneOpt=new ModelConverter.Options();
        gpuSceneOpt.gpuScene=true;gpuSceneOpt.indexedVulkan=true;
        ModelConverter.convert(src,null,gpuScene,Characters.SCENE,gpuSceneOpt,DECODE,new StringBuilder());
        ok(ModelManifest.read(gpuScene).id==Characters.SCENE&&!Fixtures.part(gpuScene,0).containsKey("skeleton")&&
            Fixtures.part(gpuScene,0).containsKey("sourceDraws"),"scene mesh imports by its INI without database entries");
        String gpuMatch="vb0:a1a2a3a4,ps:b1b2b3b4,tex0.1:c1c2c3c4,cb0.3:d1d2d3d4,sb1.0:e1e2e3e4";
        File mixed=GimiPatternsTest.mod(base,"gpu-resources",GimiPatternsTest.ini("","","","").replace("match_first_index = 0\n",
            "match_first_index = 0\nmatch_index_count = 3\nmatch_vulkan = "+gpuMatch+"\n"));
        File mixedOut=new File(base,"gpu-resources-out");
        ModelConverter.convert(mixed,null,mixedOut,Characters.SCENE,gpuSceneOpt,DECODE,new StringBuilder());
        List<Object> matches=Json.arr(Fixtures.part(mixedOut,0).get("sourceDraws"),"source draws",2,2);
        ok(matches.stream().anyMatch(x->gpuMatch.equals(Json.obj(x,"draw").get("gpu"))&&!Json.obj(x,"draw").containsKey("ib")&&
           "44444444".equals(Json.obj(x,"draw").get("logicIb")))&&
           matches.stream().anyMatch(x->"44444444".equals(Json.obj(x,"draw").get("ib"))),"Vulkan rules and PC IB rules can target separate draws in one model");
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,mixedOut.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"native loader accepts mixed resource rules");}
        File sceneBones=new File(base,"scene-bones");Map<String,Object> sceneTarget=Fixtures.target("NpcBody",6,2,2);
        Fixtures.skeleton(sceneBones,Characters.SCENE,"NPC_Test",new String[]{"Scene0"},new String[]{"Root","Spine"},Collections.singletonMap("Scene0",sceneTarget));
        ModelConverter.Options sceneOpt=new ModelConverter.Options().textureMods(true).deviceRenderers(Collections.singletonMap("44444444","Scene0"));
        sceneOpt.sceneTargets=Arrays.asList(Json.of("target",sceneTarget,"owners",Arrays.asList("npc_test")));
        File meshOut=new File(base,"scene-mesh-valid");
        ModelConverter.convert(src,sceneBones,meshOut,Characters.SCENE,sceneOpt,DECODE,new StringBuilder());
        ok(ModelManifest.read(meshOut).id==Characters.SCENE&&Fixtures.part(meshOut,0).get("skeleton")!=null,"scene mesh keeps explicit target and embedded skeleton");
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,meshOut.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"native loader accepts scene mesh metadata");}
        File rigidSrc=GimiPatternsTest.mod(base,"rigid-weapon",text.replace("vb1 = ResourceCitlaliBlend\n", "").replace("draw = 6,0\n", ""));
        Map<String,Object> rigidTarget=Fixtures.target("Equip_Sword_Test",6,2,0);File rigidBones=new File(base,"rigid-bones");
        Fixtures.skeleton(rigidBones,Characters.SCENE,"Static",new String[]{"Scene0"},new String[]{"__rigid__"},Collections.singletonMap("Scene0",rigidTarget));
        ModelConverter.Options rigidOpt=new ModelConverter.Options().variants(true).deviceRenderers(Collections.singletonMap("44444444","Scene0"));
        rigidOpt.sceneTargets=Arrays.asList(Json.of("target",rigidTarget,"owners",Arrays.asList("@renderer:Equip_Sword_Test")));
        File rigidOut=new File(base,"rigid-out");ModelConverter.convert(rigidSrc,rigidBones,rigidOut,Characters.SCENE,rigidOpt,DECODE,new StringBuilder());
        ok(((Number)Json.obj(Fixtures.part(rigidOut,0).get("target"),"target").get("bones")).intValue()==0,"static weapon converts without a Blend binding");
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,rigidOut.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"native loader reads rigid weapon");}
        String packedIni="[TextureOverrideWeapon]\nhash = 11111111\nvb0 = ResourceWeapon\n[TextureOverrideWeaponIB]\nhash = 44444444\nhandling = skip\ndrawindexed = auto\n[TextureOverrideWeaponHead]\nhash = 44444444\nmatch_first_index = 0\nib = ResourceWeaponIB\n[ResourceWeapon]\ntype = Buffer\nstride = 28\nfilename = Weapon.buf\n[ResourceWeaponIB]\ntype = Buffer\nformat = DXGI_FORMAT_R16_UINT\nfilename = Weapon.ib\n";
        File packedSrc=GimiPatternsTest.mod(base,"packed-weapon",packedIni),packedOut=new File(base,"packed-out");
        ByteBuffer packed=ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<3;i++){packed.putShort((short)0x3c00).putShort((short)0).putShort((short)0).putShort((short)0x3c00);packed.put(new byte[]{0,127,0,0,(byte)255,(byte)128,0,(byte)255});packed.putShort((short)0x3800).putShort((short)0x3400).putShort((short)0).putShort((short)0x3c00);packed.put(new byte[]{127,0,0,127});}
        GimiPatternsTest.put(packedSrc,"Weapon.buf",packed.array());GimiPatternsTest.put(packedSrc,"Weapon.ib",ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort((short)0).putShort((short)1).putShort((short)2).array());
        ModelConverter.convert(packedSrc,rigidBones,packedOut,Characters.SCENE,rigidOpt,DECODE,new StringBuilder());
        Map<String,Object> packedPart=Fixtures.part(packedOut,0);
        ok(Fixtures.view(packedOut,Json.obj(packedPart.get("data"),"data").get("positions")).getFloat(0)==1f,"packed half position");
        Map<String,Object> packedData=Json.obj(packedPart.get("data"),"data");
        ok(Fixtures.view(packedOut,packedData.get("normals")).getFloat(4)==1f,"packed SNORM normal");
        ok(Fixtures.view(packedOut,packedData.get("uv")).getFloat(4)==.75f,"packed UV flipped once");
        ok(Fixtures.view(packedOut,packedData.get("colors")).get(0)==(byte)255,"packed color preserved");
        ok(Fixtures.view(packedOut,packedData.get("tangents")).getFloat(12)==1f,"packed tangent sign preserved");
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,packedOut.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"native loader reads packed static weapon");}
        packed.array()[6]=0;packed.array()[7]=0;GimiPatternsTest.put(packedSrc,"Weapon.buf",packed.array());
        try{ModelConverter.convert(packedSrc,rigidBones,new File(base,"bad-packed"),Characters.SCENE,rigidOpt,DECODE,new StringBuilder());ok(false,"unknown packed layout accepted");}catch(IllegalArgumentException expected){ok(expected.getMessage().contains("Packed28"),"invalid packed layout rejected: "+expected);}
        sceneOpt.deviceRenderers(Collections.singletonMap("11111111","Scene0"));
        try{ModelConverter.convert(src,sceneBones,new File(base,"scene-mesh-wrong-hash"),Characters.SCENE,sceneOpt,DECODE,new StringBuilder());ok(false,"scene draw borrowed another hash's skeleton");}
        catch(IllegalArgumentException expected){ok(expected.getMessage().contains("没有可用的内置骨骼"),"unmapped scene draw explains missing skeleton: "+expected);}
        String noUse="";try{ModelConverter.convert(GimiPatternsTest.mod(base,"texture-ramp","[TextureOverrideX]\nhash = 1\nps-t3 = ResourceRamp\n[ResourceRamp]\nfilename = Ramp.dds\n"),null,new File(base,"texture-ramp-out"),10000107,new ModelConverter.Options().textureMods(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){noUse=e.getMessage();}
        ok(noUse.contains("没有能写入的贴图")&&!new File(base,"texture-ramp-out").exists(),"nothing writable: refused, no folder: "+noUse);
        StringBuilder failed=new StringBuilder();ModelConverter.convert(src,null,new File(base,"backend-failed"),10000107,new ModelConverter.Options().core(r->"{\"ok\":false,\"reason\":\"no core\"}"),DECODE,failed);
        ok(failed.toString().contains("3dm 后端未用于本次转换：逻辑核心无法运行此 INI：no core；按转换器自己的求值"),"a core that cannot run leaves the converter's own evaluation: "+failed);
    }
    // A program that follows the clock (NahidaPoS's Qswap: Q shows the locked outfit for a while, ] / [ select):
    // no order to rehearse, so every outfit its draws can show is converted and the logic data is "driven"; without
    // the rehearsal it is refused as before. Its cycle key with back = is listed with "back".
    // A scheme shipped switched off (disabled/Q.ini, paths relative to the mod folder as on PC once moved up) is
    // offered beside the one XXMI loads (not a DISABLED... file, not a copy), converted from the folder it would be switched on in, and its logic data
    // leaves the other scheme out.
    private static void drivenOutfits(File base)throws Exception{
        if(nativeChecker==null)return;
        ModelConverter.Rehearsal native_=request->{File req=File.createTempFile("rehearse-",".json",base);Files.write(req.toPath(),request.getBytes("UTF-8"));
            Process p=new ProcessBuilder(nativeChecker,"--rehearse",req.getAbsolutePath()).redirectErrorStream(true).start();java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();byte[] chunk=new byte[65536];for(int n;(n=p.getInputStream().read(chunk))>0;)bytes.write(chunk,0,n);String reply=new String(bytes.toByteArray(),"UTF-8").trim();ok(p.waitFor()==0,"rehearsal tool: "+reply);return reply;};
        String keys="[KeySel]\nkey = ]\nback = [\ntype = cycle\n$sel = 0,1\n[KeyQ]\nkey = q\ntype = cycle\n$press = 1\n";
        String program="[Present]\nif $press == 1\n$start = time\n$press = 0\nendif\nif time - $start < 3\n$look = 1\nelse\n$look = $sel\nendif\n";
        String text=GimiPatternsTest.ini("global $look = 0\nglobal persist $sel = 0\nglobal $press = 0\nglobal $start = -100\n","if $look == 1\nvb0 = ResourceNextPosition\nendif\n","","")+"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n"+keys+program;
        File src=GimiPatternsTest.mod(base,"driven",text);byte[] next=Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath());ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN).putFloat(0,99);GimiPatternsTest.put(src,"Next.buf",next);
        boolean refused=false;try{ModelConverter.convert(src,null,new File(base,"driven-none"),10000107,new ModelConverter.Options().variants(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){refused=e.getMessage().contains("暂不支持此 Present 动画程序");}
        ok(refused,"without the rehearsal a program that follows the clock is refused as before");
        StringBuilder log=new StringBuilder();File out=new File(base,"driven-out");ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).rehearsal(native_),DECODE,log);
        Map<String,Object> manifest=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model"),logic=Json.obj(manifest.get("logic"),"logic");ModelManifest read=ModelManifest.read(out);
        ok(read.vars.get("$look").equals(Arrays.asList(0,1))&&Boolean.TRUE.equals(logic.get("driven"))&&read.driven&&Json.arr(logic.get("variants"),"variants",2,2).size()==2,"every outfit the draws can show, driven: "+read.vars+" "+logic.get("driven"));
        boolean back=false;for(ModelManifest.Key k:read.keys)back|=k.section.equals("KeySel")&&k.back;ok(back,"the cycle key with back = is listed with back");
        ok(log.toString().contains("Present 程序跟随游戏")&&log.toString().contains("读取了 time"),"the conversion log says why and what the core does: "+log);
        Process check=new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"the native driver picks every converted outfit of a driven model");
        // The live engine knows whether all columns are safe even when a package has stale metadata.
        ModelManifest.Key cycle=read.keys.get(0);
        ok(cycle.directChoices(-1)==2&&cycle.directChoices(0)==0&&cycle.directChoices(3)==3&&cycle.directChoices(4097)==0,
            "live direct selection overrides stale choices, with a bounded count");
        ok(ModelManifest.Key.selectedChoice(null,2)==null&&ModelManifest.Key.selectedChoice(-1,2)==null
                &&ModelManifest.Key.selectedChoice(-2,2)==null&&ModelManifest.Key.selectedChoice(0,0)==null,
            "opening before the first status or with no preset selected must leave every chip unselected");
        ok(ModelManifest.Key.selectedChoice(0,2)==0&&ModelManifest.Key.selectedChoice(2,3)==2
                &&ModelManifest.Key.selectedChoice(2,2)==null&&ModelManifest.Key.selectedChoice(1,2)==1,
            "a shrinking choice list clears the stale preset until the next valid snapshot");
        // Old metadata cannot distinguish a single guard from run=. Only the saved INI can.
        String guarded=text.replace("$sel = 0,1","condition = $press == 1\n$sel = 0,1");
        List<Object> oldKeys=ModelConverter.logicKeys(Arrays.asList(guarded));
        Json.obj(oldKeys.get(0),"key").remove("guarded");
        logic.put("keys",oldKeys);
        GimiPatternsTest.put(out,"model.json",Json.write(manifest));
        GimiPatternsTest.put(out,"logic/0.ini",guarded);
        ok(!ModelManifest.read(out).keys.get(0).selectable()&&ModelManifest.readForControls(out).keys.get(0).selectable(),
            "recover old guarded numeric choices without writing the package");
        GimiPatternsTest.put(out,"logic/0.ini",guarded.replace("condition = $press == 1","run = CommandListA"));
        ok(!ModelManifest.readForControls(out).keys.get(0).selectable(),"old command list stays step-only");
        // Switched-off scheme.
        File off=new File(src,"disabled");off.mkdirs();GimiPatternsTest.put(off,"Q.ini",text.replace("global $start = -100\n","global $start = -100\nglobal $only_q = 1\n"));
        GimiPatternsTest.put(off,"Q copy.ini",text);   // an exact copy of the enabled one: not a scheme
        GimiPatternsTest.put(src,"DISABLED old.ini",text.replace("global $look = 0\n","global $look = 0\nglobal $old = 1\n"));   // a switched-off file: a backup, not a scheme
        File q=new File(off,"Q.ini");List<String> schemes=ModLibrary.schemes(src);
        ok(schemes.equals(Arrays.asList("Citlali.ini","disabled/Q.ini"))&&Importer.scheme(src).equals("Citlali.ini"),"the switched-off scheme is offered, the loaded one stays in effect: "+schemes);
        ok(ModConfig.switchedOn(src,q).getCanonicalFile().equals(src.getCanonicalFile())&&ModConfig.switchedOn(src,new File(src,"DISABLED old.ini")).getCanonicalFile().equals(src.getCanonicalFile()),"a switched-off scheme is read from where it is switched on");
        File outQ=new File(base,"driven-q");ModelConverter.convert(src,null,outQ,10000107,new ModelConverter.Options().variants(true).rehearsal(native_).ini(q),DECODE,new StringBuilder());
        List<Object> files=Json.arr(Json.obj(Json.obj(Json.read(new File(outQ,"model.json"),4L<<20),"model").get("logic"),"logic").get("files"),"files",1,1);
        ok(Json.obj(files.get(0),"file").get("namespace").equals("Mods\\driven\\Q.ini")&&new String(Files.readAllBytes(new File(outQ,"logic/0.ini").toPath()),"UTF-8").contains("$only_q"),"the logic data is the chosen scheme only: "+files);
    }
    private static void animation(File base)throws Exception{
        String program="[Present]\nif $counter % $speed == 0\nif $frame < $last\n$frame = $frame + 1\nelse\n$frame = $first\nendif\nendif\npost $counter = $counter + 1\n";
        String text=GimiPatternsTest.ini("global $speed = 0.5\nglobal $counter = 0\nglobal $frame = 0\nglobal $first = 0\nglobal $last = 2\n",
            "if $frame == 1\nvb0 = ResourceNextPosition\nendif\n","","")+"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n"+program;
        File src=GimiPatternsTest.mod(base,"animation",text),out=new File(base,"animation-out");byte[] next=Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath());ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN).putFloat(0,99);GimiPatternsTest.put(src,"Next.buf",next);
        GimiPatternsTest.put(src,"DISABLED old.ini",text);   // XXMI skips it, so the logic data must too
        StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true),DECODE,log);
        Map<String,Object> manifest=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model");List<Object> frames=Json.arr(Json.obj(manifest.get("animation"),"animation").get("frames"),"frames",3,3);
        // The logic core's data: the INI as XXMI names it, the draws replayed (skinning pass, then each part with its
        // first index), where each field is read, and per frame what each draw used.
        Map<String,Object> logic=Json.obj(manifest.get("logic"),"logic");Map<String,Object> file=Json.obj(Json.arr(logic.get("files"),"files",1,1).get(0),"file");
        ok("Mods\\animation\\Citlali.ini".equals(file.get("namespace"))&&"logic/0.ini".equals(file.get("file"))&&new String(Files.readAllBytes(new File(out,"logic/0.ini").toPath()),"UTF-8").equals(text),"the mod's INI is shipped as XXMI loads it: "+file);
        List<Object> passes=Json.arr(logic.get("passes"),"passes",3,3);ok("skin".equals(Json.obj(passes.get(0),"pass").get("name"))&&Json.obj(Json.obj(passes.get(0),"pass").get("bindings"),"b").equals(Json.of("vb0","11111111","vb1","22222222")),"the skinning pass: "+passes.get(0));
        Map<String,Object> body=Json.obj(passes.get(2),"pass");ok("CitlaliBody".equals(body.get("name"))&&((Number)Json.obj(body.get("call"),"call").get("first_index")).doubleValue()==3&&Json.obj(body.get("bindings"),"b").equals(Json.of("ib","44444444","vb1","33333333")),"a part draw: "+body);
        Map<String,Object> reads=Json.obj(Json.obj(logic.get("fields"),"fields").get("CitlaliHead"),"head");ok(reads.get("position").equals(Arrays.asList("skin","vb0"))&&reads.get("texcoord").equals(Arrays.asList("CitlaliHead","vb1")),"fields are read where GIMI binds them: "+reads);
        List<Object> records=Json.arr(logic.get("frames"),"frames",3,3);String head1=(String)Json.obj(Json.obj(records.get(1),"frame").get("draws"),"draws").get("CitlaliHead");
        String head="file:citlalihead.ib,type=buffer,format=dxgi_format_r32_uint",tex="file:citlalitexcoord.buf,type=buffer,stride=20",blend="file:citlaliblend.buf,type=buffer,stride=32";
        ok(head1.equals("kind=drawindexed;count=auto;start=0;base=0;ib="+head+";position=file:next.buf,stride=40;blend="+blend+";texcoord="+tex+";ps-t0=file:citlaliheaddiffuse.dds;ps-t1=-;ps-t2=-;|"),"frame 1 records its own position buffer: "+head1);
        ok(Json.obj(logic.get("resources"),"resources").get("resource\\mods\\animation\\citlali.ini\\citlaliheadib").equals(head)&&Integer.valueOf(2).equals(((Number)logic.get("signature")).intValue()),"resources by the core's key and identity: "+logic.get("resources"));
        ok(log.toString().contains("逻辑核心数据：1 个 INI、8 个资源、3 次绘制、3 帧"),"the conversion log names the logic data: "+log);
        if(nativeChecker!=null){Process check=new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start();ok(check.waitFor()==0,"the native loader reads the logic data and its driver follows FrameLoop");}
        Files.delete(new File(src,"DISABLED old.ini").toPath());
        ok(ModelManifest.read(out).version==4&&ModelManifest.read(out).vars.isEmpty()&&log.toString().contains("完整转换"),"animation must not become a variant union");
        ok(log.toString().contains("动画骨骼要求：Part0 / Body，无骨骼名映射，按索引绑定至少 ")&&log.toString().contains("转换成功不代表已通过游戏骨骼匹配"),"conversion must disclose the indexed skeleton requirement before device playback");
        Map<String,Object> part=Json.obj(Json.arr(Json.obj(frames.get(1),"frame").get("parts"),"parts",1,64).get(0),"part");
        ok(Fixtures.number(part,"vertices")==6&&Fixtures.view(out,Json.obj(part.get("data"),"data").get("positions")).getFloat(0)==99,"frame-local geometry is preserved");
        ok(Boolean.TRUE.equals(Json.obj(manifest.get("animation"),"animation").get("stableWeights")),"the dynamic mode must have an explicit immutable-weight guarantee");
        // Rotating triangles changes first-use vertex order. A weight permutation must move all attributes and indices together.
        String permuted=text.replace("if $frame == 1\nvb0 = ResourceNextPosition\nendif\n", "if $frame == 1\nvb0 = ResourceNextPosition\nendif\n")
            .replace("ib = ResourceCitlaliHeadIB\n","if $frame == 1\nib = ResourceNextHead\nelse\nib = ResourceCitlaliHeadIB\nendif\n")
            .replace("ib = ResourceCitlaliBodyIB\n","if $frame == 1\nib = ResourceNextBody\nelse\nib = ResourceCitlaliBodyIB\nendif\n")
            +"[ResourceNextHead]\nformat = R32_UINT\nfilename = NextHead.ib\n[ResourceNextBody]\nformat = R32_UINT\nfilename = NextBody.ib\n";
        ByteBuffer skin=ByteBuffer.wrap(Files.readAllBytes(new File(src,"CitlaliBlend.buf").toPath())).order(ByteOrder.LITTLE_ENDIAN);for(int i=0;i<6;i++)skin.putInt(i*32+16,i%2);
        GimiPatternsTest.put(src,"CitlaliBlend.buf",skin.array());GimiPatternsTest.put(src,"NextHead.ib",ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(2).putInt(0).array());
        GimiPatternsTest.put(src,"NextBody.ib",ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(4).putInt(5).putInt(3).array());GimiPatternsTest.put(src,"Citlali.ini",permuted);
        File aligned=new File(base,"aligned-animation");ModelConverter.convert(src,null,aligned,10000107,new ModelConverter.Options().variants(true),DECODE,new StringBuilder());
        Map<String,Object> alignedManifest=Json.obj(Json.read(new File(aligned,"model.json"),4L<<20),"model");List<Object> alignedFrames=Json.arr(Json.obj(alignedManifest.get("animation"),"animation").get("frames"),"frames",3,3);
        byte[] initialWeights=Fixtures.data(aligned,0,"weights").array();Map<String,Object> alignedPart=Json.obj(Json.arr(Json.obj(alignedFrames.get(1),"frame").get("parts"),"parts",1,1).get(0),"part"),data=Json.obj(alignedPart.get("data"),"data");
        ByteBuffer weights=Fixtures.view(aligned,data.get("weights")),positions=Fixtures.view(aligned,data.get("positions")),indices=Fixtures.view(aligned,data.get("indices"));
        ok(Arrays.equals(initialWeights,weights.array())&&positions.getFloat(indices.getInt(0)*12)==1&&positions.getFloat(indices.getInt(4)*12)==2&&positions.getFloat(indices.getInt(8)*12)==99,"weight order must be fixed without changing the drawn triangles");
        String generation=ModelManifest.read(out).generation;GimiPatternsTest.put(src,"Citlali.ini",text.replace("post $counter = $counter + 1","post $counter = $counter + 1\n$frame = 0"));boolean rejected=false;
        try{ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).replace(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){rejected=e.getMessage().contains("Present 动画程序");}
        ok(rejected&&generation.equals(ModelManifest.read(out).generation),"unsupported programs fail before replacing a working conversion");
        GimiPatternsTest.put(src,"Citlali.ini",text);File models=new File(base,"animation-models");models.mkdir();
        Importer.Result result=Importer.convert(src,10000107,models,new File(base,"no-skeleton"),DECODE,new StringBuilder());ok(result.summary.contains("模型动画：3 帧"),"the import dialog must explain full animation conversion");
        ModelConverter.Options direct=new ModelConverter.Options().variants(true);
        direct.resourceOnly=true;direct.indexedVulkan=true;
        File pc=new File(base,"pc-view");ok(pc.mkdir(),"create PC reference fixture");
        Map<String,Object> component=Json.of("ib","44444444","position_vb","11111111","blend_vb","22222222",
            "verifiedDirectMatrixView",Json.of("elements",2,"stride",64));
        Map<String,Object> database=Json.of("characters",Collections.singletonList(Json.of("name","Synthetic","avatar",0,
            "components",Collections.singletonList(component))));
        GimiPatternsTest.put(pc,"pc-hashes.json",Json.write(database));
        ModTargets.Index references=ModTargets.index(pc);
        direct.pcSkin=references.skin;direct.pcMatrixViews=references.pcMatrixViews;
        File authored=new File(base,"direct-animation");
        for(int i=0;i<6;i++){
            skin.putFloat(i*32,.5f).putFloat(i*32+4,1f).putInt(i*32+16,i%2).putInt(i*32+20,i%2==0?119:-1);
            skin.putInt(i*32+24,99999);
        }
        GimiPatternsTest.put(src,"CitlaliBlend.buf",skin.array());
        ModelConverter.convert(src,null,authored,0,direct,DECODE,new StringBuilder());
        Map<String,Object> directManifest=Fixtures.manifest(authored);
        for(Object frame:Json.arr(Json.obj(directManifest.get("animation"),"animation").get("frames"),"frames",3,3)){
            Map<String,Object> row=Json.obj(Json.arr(Json.obj(frame,"frame").get("parts"),"parts",1,1).get(0),"part");
            ok(Fixtures.number(row,"pcMatrixView")==2,"stock Blend lacks zero-read evidence");
            ok(Arrays.equals(skin.array(),Fixtures.view(authored,Json.obj(row.get("data"),"data").get("weights")).array()),
                "animation changed an authored index or normalized a non-unit blend");
        }
        if(nativeChecker!=null){
            Process check=new ProcessBuilder(nativeChecker,authored.getAbsolutePath()).inheritIO().start();
            ok(check.waitFor()==0,"native reader rejected raw animated Blend");
        }
        GimiPatternsTest.put(src,"Extra.ini","[ShaderOverrideOther]\nhash = 123456789abcdef0\nvs-t0 = ResourceMatrices\n");
        try{
            ModelConverter.convert(src,null,new File(base,"unknown-palette"),0,direct,DECODE,new StringBuilder());
            throw new AssertionError("assumed stock PC matrix access with a custom binding");
        }catch(IllegalArgumentException expected){ok(expected.getMessage().contains("额外绑定"),expected.toString());}
        Files.delete(new File(src,"Extra.ini").toPath());
        // Invalid animation weights fail both directly and through a source carrying the retired setting.
        File library=new File(base,"animation-library/10000107");library.mkdirs();Fixtures.skeleton(library,10000107,"Scene/Avatar_Girl_Catalyst_Citlali",new String[]{"Body"},new String[]{"BoneA","BoneB"},Collections.singletonMap("Body",Fixtures.target("Body",6,2,2)));
        for(int i=0;i<6;i++){skin.putFloat(i*32,1).putFloat(i*32+4,1).putInt(i*32+16,119).putInt(i*32+20,i%2);}GimiPatternsTest.put(src,"CitlaliBlend.buf",skin.array());
        byte[] originalBlend=skin.array().clone();
        rejected=false;try{ModelConverter.convert(src,library,out,10000107,new ModelConverter.Options().replace(true),DECODE,new StringBuilder());}
        catch(IllegalArgumentException e){rejected=e.getMessage().contains("骨骼索引越界")&&e.getMessage().contains("6 个顶点里 6 个引用骨骼库外的骨骼（编号 119..119，库内 0..1）");}
        ok(rejected&&generation.equals(ModelManifest.read(out).generation),"strict animated import retains the previous model");
        String installedGeneration=ModelManifest.read(result.model).generation;
        ModLibrary.setOverride(src,"animationbones","retain-valid");
        rejected=false;
        try{Importer.convert(src,10000107,models,library.getParentFile(),DECODE,new StringBuilder());}
        catch(IllegalArgumentException e){rejected=e.getMessage().contains("骨骼索引越界");}
        ok(rejected&&installedGeneration.equals(ModelManifest.read(result.model).generation),
            "retired setting cannot bypass validation or replace the previous model");
        ok(Arrays.equals(originalBlend,Files.readAllBytes(new File(src,"CitlaliBlend.buf").toPath())),"source blend data remains untouched");
    }
    // A texture-only face override (GIMI FaceHeadDiffuse) becomes a material and a texture swap onto the game's Face renderer.
    // One that changes with a value only the face section reads is left out and said so; two face files at once are refused.
    private static void face(File base)throws Exception{
        String face="[TextureOverrideCitlaliFaceHeadDiffuse]\nhash = 55555555\nps-t0 = ResourceCitlaliFaceHeadDiffuse\n[ResourceCitlaliFaceHeadDiffuse]\nfilename = CitlaliFaceHeadDiffuse.dds\n";
        String text=GimiPatternsTest.ini("global $look = 0\n","","","")+face;File src=GimiPatternsTest.mod(base,"face",text);GimiPatternsTest.put(src,"CitlaliFaceHeadDiffuse.dds",new byte[128]);
        File out=new File(base,"face-out");StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true),DECODE,log);
        Map<String,Object> manifest=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model");Map<String,Object> swap=Json.obj(Json.arr(manifest.get("textures"),"textures",1,1).get(0),"texture");
        ok("Face".equals(swap.get("renderer"))&&"FaceTexture".equals(swap.get("material"))&&log.toString().contains("脸部贴图：CitlaliFaceHeadDiffuse.dds -> 游戏的 Face 渲染器"),"the face texture becomes a texture swap: "+log);
        boolean material=false;for(Object raw:Json.arr(manifest.get("materials"),"materials",1,64)){Map<String,Object> m=Json.obj(raw,"material");material|="FaceTexture".equals(m.get("name"))&&m.get("main")!=null;}
        ok(material,"the swap's material carries the face texture");
        // XXMI's exporters write the face override as "this = Resource..." (Varka's VarkaFaceADiffuse): the same swap.
        String viaThis=GimiPatternsTest.ini("global $look = 0\n","","","")+"[TextureOverrideCitlaliFaceADiffuse]\nhash = 98ec9704\nthis = ResourceCitlaliFaceADiffuse\n[ResourceCitlaliFaceADiffuse]\nfilename = CitlaliFaceADiffuse.dds\n";
        GimiPatternsTest.put(src,"CitlaliFaceADiffuse.dds",new byte[128]);GimiPatternsTest.put(src,"Citlali.ini",viaThis);log=new StringBuilder();
        ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).replace(true),DECODE,log);manifest=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model");
        ok(manifest.get("textures")!=null&&log.toString().contains("脸部贴图：CitlaliFaceADiffuse.dds -> 游戏的 Face 渲染器"),"a face override written as this = becomes the swap too: "+log);
        new File(src,"CitlaliFaceADiffuse.dds").delete();GimiPatternsTest.put(src,"Citlali.ini",text);
        String varying=GimiPatternsTest.ini("global $look = 0\n","","","")+"[TextureOverrideCitlaliFaceHeadDiffuse]\nhash = 55555555\nif $look == 0\nps-t0 = ResourceCitlaliFaceHeadDiffuse\nelse\nps-t0 = ResourceCitlaliFaceAlt\nendif\n"
            +"[ResourceCitlaliFaceHeadDiffuse]\nfilename = CitlaliFaceHeadDiffuse.dds\n[ResourceCitlaliFaceAlt]\nfilename = CitlaliFaceAlt.dds\n[KeyLook]\nkey = l\ntype = cycle\n$look = 0,1\n";
        GimiPatternsTest.put(src,"CitlaliFaceAlt.dds",new byte[128]);GimiPatternsTest.put(src,"Citlali.ini",varying);log=new StringBuilder();
        ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).replace(true),DECODE,log);manifest=Json.obj(Json.read(new File(out,"model.json"),4L<<20),"model");
        ok(manifest.get("textures")==null&&log.toString().contains("脸部贴图随款式或动画帧变化，暂不导入"),"a face that changes with a value only it reads is left out: "+log);
        GimiPatternsTest.put(src,"Citlali.ini",text+"[TextureOverrideCitlaliFaceDiffuseTwo]\nhash = 66666666\nps-t0 = ResourceCitlaliFaceAlt\n[ResourceCitlaliFaceAlt]\nfilename = CitlaliFaceAlt.dds\n");boolean rejected=false;
        try{ModelConverter.convert(src,null,new File(base,"face-two"),10000107,new ModelConverter.Options().variants(true),DECODE,new StringBuilder());}catch(IllegalArgumentException e){rejected=e.getMessage().contains("脸部贴图有多个来源");}
        ok(rejected,"two face files in one assignment are refused");
        // A frame animation whose every frame binds the same face texture swaps it too (the Traveler mod's layout).
        String program="[Present]\nif $counter % $speed == 0\nif $frame < $last\n$frame = $frame + 1\nelse\n$frame = $first\nendif\nendif\npost $counter = $counter + 1\n";
        String animated=GimiPatternsTest.ini("global $speed = 0.5\nglobal $counter = 0\nglobal $frame = 0\nglobal $first = 0\nglobal $last = 2\n","if $frame == 1\nvb0 = ResourceNextPosition\nendif\n","","")
            +"[ResourceNextPosition]\nstride = 40\nfilename = Next.buf\n"+program+face;
        GimiPatternsTest.put(src,"Next.buf",Files.readAllBytes(new File(src,"CitlaliPosition.buf").toPath()));GimiPatternsTest.put(src,"Citlali.ini",animated);log=new StringBuilder();
        File frames=new File(base,"face-frames");ModelConverter.convert(src,null,frames,10000107,new ModelConverter.Options().variants(true),DECODE,log);manifest=Json.obj(Json.read(new File(frames,"model.json"),4L<<20),"model");
        ok(ModelManifest.read(frames).version==4&&Json.arr(manifest.get("textures"),"textures",1,1).size()==1&&log.toString().contains("脸部贴图：CitlaliFaceHeadDiffuse.dds"),"an animation keeps its face texture: "+log);
    }
    /** The logic data of an INI-only mod (no geometry is built): tests/fixtures/logic-signature. A part with two
     *  drawindexed whose ranges come from a variable, another INI with a [Resource] of the same name, a DISABLED INI. */
    @SuppressWarnings("unchecked")
    private static void logicSignature(File base)throws Exception{File src=new File("tests/fixtures/logic-signature").getCanonicalFile(),out=new File(base,"logic-signature");out.mkdirs();
        ModelConverter.Ini ini=new ModelConverter.Ini(src,new File(src,"Hero.ini"));ModelConverter.Animation an=ModelConverter.Animation.parse(ini);ok(an!=null,"the fixture is a Present loop");
        java.lang.reflect.Method logic=ModelConverter.class.getDeclaredMethod("logic",ModelConverter.Ini.class,File.class,ModelConverter.Animation.class,Map.class,File.class,StringBuilder.class);logic.setAccessible(true);
        StringBuilder log=new StringBuilder();Map<String,Object> data=(Map<String,Object>)logic.invoke(null,ini,src,an,new HashMap<String,String>(),out,log);ok(data!=null,"logic data: "+log);
        List<Object> files=Json.arr(data.get("files"),"files",2,2);ok(Json.obj(files.get(0),"f").get("namespace").equals("Mods\\logic-signature\\extra.ini")&&Json.obj(files.get(1),"f").get("namespace").equals("Mods\\logic-signature\\Hero.ini"),"both INIs, DISABLED skipped: "+files);
        Map<String,Object> res=Json.obj(data.get("resources"),"resources");String head="file:head.ib,type=buffer,format=dxgi_format_r32_uint",body="file:body.ib,type=buffer,format=dxgi_format_r32_uint";
        ok(head.equals(res.get("resource\\mods\\logic-signature\\hero.ini\\heroheadib"))&&"file:other.ib,type=buffer,format=dxgi_format_r32_uint".equals(res.get("resource\\mods\\logic-signature\\extra.ini\\heroheadib"))&&"file:textures/diffuse.dds".equals(res.get("resource\\mods\\logic-signature\\hero.ini\\herodiffuse"))&&res.size()==7,"one key per INI, same name kept apart: "+res);
        List<Object> frames=Json.arr(data.get("frames"),"frames",2,2);String common=";position=file:position.buf,type=buffer,stride=40;blend=file:blend.buf,type=buffer,stride=32;texcoord=file:texcoord.buf,type=buffer,stride=20;ps-t0=file:textures/diffuse.dds;ps-t1=-;ps-t2=-;|";
        String body0=(String)Json.obj(Json.obj(frames.get(0),"frame").get("draws"),"d").get("HeroBody"),body1=(String)Json.obj(Json.obj(frames.get(1),"frame").get("draws"),"d").get("HeroBody"),head0=(String)Json.obj(Json.obj(frames.get(0),"frame").get("draws"),"d").get("HeroHead");
        ok(body0.equals("kind=drawindexed;count=3;start=0;base=0;ib="+body+common+"kind=drawindexed;count=3;start=3;base=0;ib="+body+common),"two draws, ranges from $half, in command order: "+body0);
        ok(body1.equals("kind=drawindexed;count=6;start=0;base=0;ib="+body+common)&&head0.equals("kind=drawindexed;count=auto;start=0;base=0;ib="+head+common),"frame 1 and the auto draw: "+body1+" / "+head0);}
    // INI slips 3DMigoto lets through: an endif with no if is dropped, an if with no endif does nothing (the lines after
    // it always run), and drawindexed = auto under a hash with no mod IB draws the game's own geometry: not converted.
    static void tolerance(File base)throws Exception{
        String g="global $creditinfo = 0\nglobal $x = 0\n";
        String[][] cases={{"stray-endif",GimiPatternsTest.ini(g,"","endif\n",""),"if / endif 不成对"},
            {"missing-endif",GimiPatternsTest.ini(g,"","if $x == 1\nps-t1 = ResourceCitlaliBodyDiffuse\n",""),"缺 endif 的 if 不起作用"},
            {"orphan-auto",GimiPatternsTest.ini(g,"","","")+"\n[TextureOverrideCitlaliExtra]\nhash = 55555555\ndrawindexed = auto\n","hash 55555555 上的 drawindexed = auto 没有 MOD 自己的索引缓冲"}};
        for(String[] c:cases){File src=GimiPatternsTest.mod(base,"tol-"+c[0],c[1]);StringBuilder log=new StringBuilder();
            ModelConverter.convert(src,null,new File(base,"tol-"+c[0]+"-out"),10000107,new ModelConverter.Options().variants(true).mapping("CitlaliHead=body;CitlaliBody=body"),DECODE,log);
            ok(log.toString().contains(c[2]),c[0]+" converts and says so: "+log);}
        // An if with no endif: its lines run whatever $x is, as in 3DMigoto (the light map is bound).
        ModelConverter.Ini ini=new ModelConverter.Ini(new File(base,"tol-missing-endif"));
        ok(ini.active(ini.sections.get("textureoverridecitlalihead"),new HashMap<>(ini.vars)).contains("ps-t1 = ResourceCitlaliBodyDiffuse"),"the lines after an unterminated if always run");}
    // Textures given as texture replacements ("this ="): the head's by its section name (TextureOverride<part>Diffuse),
    // the body's by the PC database (texture hash -> IB 44444444, first index 3, diffuse). Without them: no texture.
    static void thisTextures(File base)throws Exception{
        String text=GimiPatternsTest.ini("global $creditinfo = 0\n","","","").replace("ps-t0 = ResourceCitlaliHeadDiffuse\n","").replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","")
            +"\n[TextureOverrideCitlaliHeadDiffuse]\nhash = 77777777\nthis = ResourceCitlaliHeadDiffuse\n[TextureOverrideBodyTexA]\nhash = 99999999\nthis = ResourceCitlaliBodyDiffuse\n";
        File src=GimiPatternsTest.mod(base,"this-tex",text);GimiPatternsTest.put(src,"CitlaliHeadDiffuse.dds",new byte[]{11});GimiPatternsTest.put(src,"CitlaliBodyDiffuse.dds",new byte[]{22});
        Map<String,List<String[]>> pc=new HashMap<>();pc.put("99999999",Collections.singletonList(new String[]{"44444444","3","diffuse"}));
        File out=new File(base,"this-tex-out");StringBuilder log=new StringBuilder();
        ModelConverter.convert(src,null,out,10000107,new ModelConverter.Options().variants(true).mapping("CitlaliHead=body;CitlaliBody=body").pcTextures(pc),DECODE,log);
        List<Integer> mains=new ArrayList<>();for(Object raw:Fixtures.draws(out,0,new HashMap<>())){Map<String,Object> m=Fixtures.material(out,(String)Json.obj(raw,"draw").get("material"));mains.add(m.containsKey("main")?pixel(out,m,"main"):-1);}
        ok(mains.equals(Arrays.asList(11,22))&&log.toString().contains("贴图替换 [TextureOverrideCitlaliHeadDiffuse]（this =）→ CitlaliHead 的颜色贴图（依据段名）")
            &&log.toString().contains("贴图替换 [TextureOverrideBodyTexA]（this =）→ CitlaliBody 的颜色贴图（依据PC 数据库）"),"this = textures reach their parts: "+mains+" "+log);}
    private static String nativeChecker;   // tools/test_host.py passes build/host/core_test
    // The [Key] sections for the App's panel: every type with a key= or back= (the first type= counts, an unknown one is
    // activate, as 3DMigoto takes it); a section without a key, a commented-out type and a name 3DMigoto would not take are
    // left out. Presets as KeyOverrideCycle splits them: by position, blank or non-numeric cells left out; "special" with a
    // condition or a run at that position (the App then only steps).
    static void logicKeys(){
        String a="[KeyA]\r\nkey = 1\r\ntype = cycle\r\ntype = hold\r\n$x = 0,1\r\n[KeyB]\nback = 2\ntype = Toggle\n$x = 1\n[KeyHold]\nkey = 3\ntype = hold\n$x = 1\n"
            +"[KeyPlain]\nkey = 4\nkey = no_modifiers 4\n$x = 2\n[KeyNone]\ntype = cycle\n$x = 0,1\n[KeyNote]\nkey = 5\n;type = cycle\n[Key]\nkey = 6\ntype = cycle\n[TextureOverrideKey]\nkey = 7\ntype = cycle\n";
        List<Object> keys=ModelConverter.logicKeys(Arrays.asList(a,"[keyC]\nkey = 8\ntype = toggle\n"));
        List<Object> none=new ArrayList<>();Map<String,Object> empty=new LinkedHashMap<>();
        ok(keys.equals(Arrays.asList(
            Json.of("file",0,"section","KeyA","type","cycle","bind",Arrays.asList("1"),"presets",Arrays.asList(Json.of("values",Json.of("$x","0"),"special",false),Json.of("values",Json.of("$x","1"),"special",false))),
            Json.of("file",0,"section","KeyB","type","toggle","bind",none,"presets",Arrays.asList(Json.of("values",Json.of("$x","1"),"special",false))),
            Json.of("file",0,"section","KeyHold","type","hold","bind",Arrays.asList("3"),"presets",Arrays.asList(Json.of("values",Json.of("$x","1"),"special",false))),
            Json.of("file",0,"section","KeyPlain","type","activate","bind",Arrays.asList("4","no_modifiers 4"),"presets",Arrays.asList(Json.of("values",Json.of("$x","2"),"special",false))),
            Json.of("file",0,"section","KeyNote","type","activate","bind",Arrays.asList("5"),"presets",Arrays.asList(Json.of("values",empty,"special",false))),
            Json.of("file",1,"section","keyC","type","toggle","bind",Arrays.asList("8"),"presets",Arrays.asList(Json.of("values",empty,"special",false))))),"logic keys: "+keys);
        List<Object> back=ModelConverter.logicKeys(Arrays.asList("[KeySwap]\nkey = ]\nback = [\ntype = cycle\n$x = 0,1\n"));
        ok(back.size()==1&&Json.obj(back.get(0),"key").get("back").equals(true),"a cycle with back = is listed with back: "+back);
        String guarded="[KeyPalette]\nkey = J\ntype = cycle\ncondition = $active == 1\n$a = 0,1,2\n$b = 3,4,5\n";
        ok(Boolean.TRUE.equals(Json.obj(ModelConverter.logicKeys(Arrays.asList(guarded)).get(0),"key").get("guarded")),"single independent cycle guard");
        for(String unsafe:Arrays.asList(guarded+"run = CommandListA\n",guarded.replace("$active","$a"),guarded.replace("== 1","== 1, $ready")))
            ok(!Json.obj(ModelConverter.logicKeys(Arrays.asList(unsafe)).get(0),"key").containsKey("guarded"),"complex cycles must step");
        List<Object> special=ModelConverter.logicKeys(Arrays.asList("[KeyLook]\nkey = 1\ntype = cycle\n$a = 0,1,,2\n$b = 1,x,1\ncondition = ,,$on == 1\nrun = ,CommandListB\n[KeyExpr]\nkey = 2\n$a = $b + 1\n"));
        ok(special.equals(Arrays.asList(
            Json.of("file",0,"section","KeyLook","type","cycle","bind",Arrays.asList("1"),"presets",Arrays.asList(
                Json.of("values",Json.of("$a","0","$b","1"),"special",false),Json.of("values",Json.of("$a","1"),"special",true),
                Json.of("values",Json.of("$b","1"),"special",true),Json.of("values",Json.of("$a","2","$b","1"),"special",true))),
            Json.of("file",0,"section","KeyExpr","type","activate","bind",Arrays.asList("2"),"presets",Arrays.asList(Json.of("values",empty,"special",true))))),"cycle presets by position, special ones: "+special);
    }
    private static void write(File f,byte[] data)throws Exception{f.getParentFile().mkdirs();Files.write(f.toPath(),data);}
    /** Tier 1 compatibility & 2D menu packaging: multi-[Constants], elif, DRAW_TYPE, filter_index/vb0,
     *  multi-level Resource = ref Resource, ORFix 3-slot fallback, coupled [Key*] bundling + per-draw grouping,
     *  multi-scope layout(), >64 active draws merging to <=64 submeshes, and menu2d/ export. */
    static void tier1AndMenu2d(File base)throws Exception{
        // 1) Multi-[Constants], elif, DRAW_TYPE == 1, filter_index + vb0, multi-level ref, ORFix nameless 3-slot,
        //    80 active draws merging into 2 submeshes, plus embedded 2D menu packaging.
        File es=new File(base,"tier1-escoffier");
        byte[] pos=new byte[40*6],blend=new byte[32*6],tex=new byte[20*6],ib=new byte[4*3*80];
        ByteBuffer pb=ByteBuffer.wrap(pos).order(ByteOrder.LITTLE_ENDIAN),bl=ByteBuffer.wrap(blend).order(ByteOrder.LITTLE_ENDIAN),ix=ByteBuffer.wrap(ib).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<6;i++){pb.putFloat(i*40,i);pb.putFloat(i*40+12,1);bl.putFloat(i*32,1);}
        for(int i=0;i<80;i++){ix.putInt(i*12,0);ix.putInt(i*12+4,1);ix.putInt(i*12+8,2);}
        write(new File(es,"BodyPos.buf"),pos);write(new File(es,"BodyBlend.buf"),blend);write(new File(es,"BodyTex.buf"),tex);write(new File(es,"BodyIB.buf"),ib);
        byte[] dds=new byte[128];dds[0]='D';dds[1]='D';dds[2]='S';dds[3]=' ';
        write(new File(es,"tex0.dds"),dds);write(new File(es,"tex1.dds"),dds);write(new File(es,"tex2.dds"),dds);write(new File(es,"menu_btn.dds"),dds);
        StringBuilder draws=new StringBuilder();
        for(int i=0;i<80;i++)draws.append("drawindexed = 3, ").append(i*3).append(", 0\n");
        write(new File(es,"Mod.ini"),(
            "[Constants]\nglobal $style = 0\nglobal $mx = 0.15\n"
            +"[Constants]\nglobal $open = 1\n"
            +"[Present]\nif $mx < 0\n $mx = 0\nelif $mx > 1\n $mx = 1\nendif\n"
            +"if $open == 1\n x87 = 0.2\n y87 = 0.2\n z87 = 0.1\n w87 = 0.1\n ps-t100 = ResourceMenuBtn\n run = CustomShaderMenu\nendif\n"
            +"[CustomShaderMenu]\ndraw = 4, 0\n"
            +"[ResourceMenuBtn]\nfilename = menu_btn.dds\n"
            +"[ResourceSlot0]\n[ResourceSlot1]\n[ResourceSlot2]\n"
            +"[ResourceRes0]\n[ResourceRes1]\n[ResourceRes2]\n"
            +"[CommandListLoadRes]\nResourceRes0 = ref ResourceTex0\nResourceRes1 = ref ResourceTex1\nResourceRes2 = ref ResourceTex2\n"
            +"[CommandListBindTex]\nrun = CommandListLoadRes\nResourceSlot0 = ref ResourceRes0\nResourceSlot1 = ref ResourceRes1\nResourceSlot2 = ref ResourceRes2\n"
            +"ps-t0 = ref ResourceSlot0\nps-t1 = ref ResourceSlot1\nps-t2 = ref ResourceSlot2\nrun = CommandList\\global\\ORFix\\ORFix\n"
            +"[TextureOverrideBodyVertexLimitRaise]\nhash = 11110001\nfilter_index = 3000\n"
            +"[TextureOverrideBodyPosition]\nhash = 11110002\nif DRAW_TYPE == 1\n vb0 = ResourcePos\nendif\n"
            +"[TextureOverrideBodyBlend]\nhash = 11110003\nvb1 = ResourceBlend\n"
            +"[TextureOverrideBodyTexcoord]\nhash = 11110004\nif vb0 == 3000\n vb1 = ResourceTex\nendif\n"
            +"[TextureOverrideBodyA]\nhash = 22220001\nmatch_first_index = 0\nif vb0 == 3000\n ib = ResourceIB\n run = CommandListBindTex\n"
            +" if $style == 0\n"+draws+" elif $style == 1\n  drawindexed = 3, 0, 0\n endif\nendif\n"
            +"[ResourcePos]\ntype = Buffer\nstride = 40\nfilename = BodyPos.buf\n"
            +"[ResourceBlend]\ntype = Buffer\nstride = 32\nfilename = BodyBlend.buf\n"
            +"[ResourceTex]\ntype = Buffer\nstride = 20\nfilename = BodyTex.buf\n"
            +"[ResourceIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = BodyIB.buf\n"
            +"[ResourceTex0]\nfilename = tex0.dds\n[ResourceTex1]\nfilename = tex1.dds\n[ResourceTex2]\nfilename = tex2.dds\n"
        ).getBytes(StandardCharsets.UTF_8));
        File esOut=new File(base,"tier1-escoffier-out");StringBuilder log=new StringBuilder();
        ModelConverter.Options opt=new ModelConverter.Options().variants(true).fallback("Body");
        ModelConverter.convert(es,null,esOut,10000049,opt,CompatDecoder::decode,log);
        ModelManifest m=ModelManifest.read(esOut);
        ok(m.hasMenu2d&&new File(esOut,"menu2d/menu.json").isFile(),"tier1 2D menu packaged: "+log);
        ok(m.vars.containsKey("$style")&&m.vars.get("$style").equals(Arrays.asList(0,1)),"tier1 elif variant: "+m.vars);
        ok(log.toString().contains("已合并重复 Constants 段")&&log.toString().contains("已按 ORFix 识别贴图"),"tier1 log: "+log);

        // 2) Coupled [Key*] cycle bundling + per-draw grouping (>16 raw vars & >4096 section product) + multi-scope layout().
        File od=new File(base,"tier1-odette");
        write(new File(od,"BodyPos.buf"),pos);write(new File(od,"BodyBlend.buf"),blend);write(new File(od,"BodyTex.buf"),tex);write(new File(od,"BodyIB.buf"),ib);
        write(new File(od,"HairPos.buf"),pos);write(new File(od,"HairBlend.buf"),blend);write(new File(od,"HairTex.buf"),tex);write(new File(od,"HairIB.buf"),ib);
        write(new File(od,"BodyDiffuse.dds"),dds);write(new File(od,"menu.dds"),dds);
        StringBuilder odIni=new StringBuilder("[Constants]\n");
        for(int k=0;k<7;k++){odIni.append("global persist $a").append(k).append(" = 0\nglobal persist $b").append(k).append(" = 0\nglobal persist $c").append(k).append(" = 1\n");}
        for(int k=0;k<7;k++){
            odIni.append("[KeySwap").append(k).append("]\nkey = ").append(k+1).append("\ntype = cycle\n")
                .append("$a").append(k).append(" = 0,1,2,3\n$b").append(k).append(" = 0,1,0,1\n$c").append(k).append(" = 1,0,1,0\n");
        }
        odIni.append("[TextureOverrideBodyPosition]\nhash = 33330001\nvb0 = ResourceBodyPos\n")
            .append("[TextureOverrideBodyBlend]\nhash = 33330002\nvb1 = ResourceBodyBlend\n")
            .append("[TextureOverrideBodyTexcoord]\nhash = 33330003\nvb1 = ResourceBodyTex\n")
            .append("[TextureOverrideHairPosition]\nhash = 44440001\nvb0 = ResourceHairPos\n")
            .append("[TextureOverrideHairBlend]\nhash = 44440002\nvb1 = ResourceHairBlend\n")
            .append("[TextureOverrideHairTexcoord]\nhash = 44440003\nvb1 = ResourceHairTex\n")
            .append("[TextureOverrideBodyA]\nhash = 55550001\nmatch_first_index = 0\nib = ResourceBodyIB\nps-t0 = ResourceBodyDiffuse\n");
        for(int k=0;k<7;k++){
            odIni.append("if $a").append(k).append(" == 0 || $a").append(k).append(" == 2\n drawindexed = 3, ").append(k*3).append(", 0\nelif $b").append(k).append(" == 1 && $c").append(k).append(" == 0\n drawindexed = 3, ").append((k+10)*3).append(", 0\nendif\n");
        }
        odIni.append("[TextureOverrideHairA]\nhash = 66660001\nmatch_first_index = 0\nib = ResourceHairIB\nps-t0 = ResourceBodyDiffuse\ndrawindexed = 3, 0, 0\n")
            .append("[ResourceBodyPos]\ntype = Buffer\nstride = 40\nfilename = BodyPos.buf\n")
            .append("[ResourceBodyBlend]\ntype = Buffer\nstride = 32\nfilename = BodyBlend.buf\n")
            .append("[ResourceBodyTex]\ntype = Buffer\nstride = 20\nfilename = BodyTex.buf\n")
            .append("[ResourceBodyIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = BodyIB.buf\n")
            .append("[ResourceHairPos]\ntype = Buffer\nstride = 40\nfilename = HairPos.buf\n")
            .append("[ResourceHairBlend]\ntype = Buffer\nstride = 32\nfilename = HairBlend.buf\n")
            .append("[ResourceHairTex]\ntype = Buffer\nstride = 20\nfilename = HairTex.buf\n")
            .append("[ResourceHairIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = HairIB.buf\n")
            .append("[ResourceBodyDiffuse]\nfilename = BodyDiffuse.dds\n");
        write(new File(od,"OdetteTest.ini"),odIni.toString().getBytes(StandardCharsets.UTF_8));
        write(new File(od,"RenderImage.ini"),(
            "[Constants]\nglobal $show = 1\n[Present]\nif $show == 1\n x87 = 0.5\n y87 = 0.5\n z87 = 0.25\n w87 = 0.25\n ps-t127 = ResourceGuide\n run = CustomShaderGuide\nendif\n"
            +"[CustomShaderGuide]\ndraw = 4, 0\n[ResourceGuide]\nfilename = menu.dds\n"
        ).getBytes(StandardCharsets.UTF_8));
        File odOut=new File(base,"tier1-odette-out");StringBuilder odLog=new StringBuilder();
        ModelConverter.convert(od,null,odOut,10000049,opt,CompatDecoder::decode,odLog);
        ModelManifest om=ModelManifest.read(odOut);
        ok(om.vars.size()==7&&om.hasMenu2d,"21 raw vars collapsed into 7 bundles + per-draw grouping + 2D menu: "+om.vars+"\n"+odLog);
        ok(odLog.toString().contains("已合并联动按键变量")&&odLog.toString().contains("按绘制段分组"),"odette log: "+odLog);
        String menuJsonText=new String(Files.readAllBytes(new File(odOut,"menu2d/menu.json").toPath()),StandardCharsets.UTF_8);
        ok(menuJsonText.contains("\"bundles\"")&&menuJsonText.contains("$keyswap0"),"menu.json preserves collapsed bundle map");
        File guide=new File(base,"disabled-guide"),preview=new File(base,"disabled-guide-out");
        guide.mkdirs();File main=new File(guide,"Hero.ini");write(main,"[Constants]\nglobal $x = 0\n".getBytes(StandardCharsets.UTF_8));
        write(new File(guide,"DISABLED_RenderImage.ini"),"[CustomShaderMenu]\ndraw = 4, 0\n".getBytes(StandardCharsets.UTF_8));
        write(new File(guide,"Menu.dds"),new byte[256]);
        ok(ModelConverter.packageMenu2d(new ModelConverter.Ini(guide,main),guide,preview,null,null,new StringBuilder()),"guide packaged");
        ok(new File(preview,"menu2d/guide.dds").length()==256&&!new File(preview,"menu2d/ini").exists(),"disabled script is not executed or copied");
    }
    private static void textureResolution(File base)throws Exception {
        // 1) Non-power-of-two proportional resize preserves exact aspect ratio (3000x1500 -> 2048x1024)
        byte[] npot=new byte[300*150*4];
        for(int i=0;i<npot.length;i+=4){npot[i]=50;npot[i+1]=100;npot[i+2]=(byte)200;npot[i+3]=(byte)255;}
        ModelConverter.ResizedImage r1=ModelConverter.resizeRgba(npot,300,150,200,false);
        ok(r1.width==200&&r1.height==100&&r1.pixels.length==200*100*4,"proportional resize 300x150->200x100: "+r1.width+"x"+r1.height);
        ok((r1.pixels[0]&255)==50&&(r1.pixels[1]&255)==100&&(r1.pixels[2]&255)==200,"color preserved");

        // 2) Normal-map downscale renormalizes averaged tangent vectors to unit length
        byte[] norm=new byte[128*128*4];
        for(int y=0;y<128;y++)for(int x=0;x<128;x++){
            int o=(y*128+x)*4;
            boolean left=((x+y)&1)==0;
            norm[o]=(byte)(left?16:240);norm[o+1]=(byte)128;norm[o+2]=(byte)192;norm[o+3]=(byte)255;
        }
        ModelConverter.ResizedImage rn=ModelConverter.resizeRgba(norm,128,128,64,true);
        ok(rn.width==64&&rn.height==64,"normal resized to 64x64");
        int nz=rn.pixels[2]&255;
        ok(nz>=253,"normal map renormalized z to ~255 instead of 192: got "+nz);

        // 3) Policy presets + auto OOM protection on >24 unique diffuse textures
        ok(Arrays.equals(new ModelConverter.Options().textureResolution("auto").resolveTextureLimits(10,null),new int[]{2048,1024}),"auto <=24 => 2048/1024");
        ok(Arrays.equals(new ModelConverter.Options().textureResolution("auto").resolveTextureLimits(30,null),new int[]{1024,1024}),"auto >24 => 1024/1024");
        ok(Arrays.equals(new ModelConverter.Options().textureResolution("1024").resolveTextureLimits(4,null),new int[]{1024,1024}),"1024");
        ok(Arrays.equals(new ModelConverter.Options().textureResolution("2048").resolveTextureLimits(30,null),new int[]{2048,2048}),"2048");
        ok(Arrays.equals(new ModelConverter.Options().textureResolution("4096").resolveTextureLimits(30,null),new int[]{4096,4096}),"4096");

        // 4) Full ModelConverter.convert with SizedTextureDecoder passes role-specific maxSide limits
        File dir=new File(base,"res-mod");dir.mkdirs();
        byte[] pos=new byte[40*3],blend=new byte[32*3],tex=new byte[20*3],ib=new byte[12];
        ByteBuffer pb=ByteBuffer.wrap(pos).order(ByteOrder.LITTLE_ENDIAN),bl=ByteBuffer.wrap(blend).order(ByteOrder.LITTLE_ENDIAN),ix=ByteBuffer.wrap(ib).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<3;i++){pb.putFloat(i*40,i);pb.putFloat(i*40+12,1);bl.putFloat(i*32,1);ix.putInt(i*4,i);}
        write(new File(dir,"Pos.buf"),pos);write(new File(dir,"Blend.buf"),blend);write(new File(dir,"Tex.buf"),tex);write(new File(dir,"IB.buf"),ib);
        write(new File(dir,"Diffuse.dds"),new byte[]{'D'});write(new File(dir,"LightMap.dds"),new byte[]{'L'});write(new File(dir,"NormalMap.dds"),new byte[]{'N'});
        write(new File(dir,"Mod.ini"),(
            "[TextureOverrideBodyPosition]\nhash = 11110001\nvb0 = ResourcePos\n"
            +"[TextureOverrideBodyBlend]\nhash = 11110002\nvb1 = ResourceBlend\n"
            +"[TextureOverrideBodyTexcoord]\nhash = 11110003\nvb1 = ResourceTex\n"
            +"[TextureOverrideBody]\nhash = 22220001\nmatch_first_index = 0\nib = ResourceIB\n"
            +"ps-t0 = ResourceNormal\nps-t1 = ResourceDiffuse\nps-t2 = ResourceLight\ndrawindexed = 3, 0, 0\n"
            +"[ResourcePos]\ntype = Buffer\nstride = 40\nfilename = Pos.buf\n"
            +"[ResourceBlend]\ntype = Buffer\nstride = 32\nfilename = Blend.buf\n"
            +"[ResourceTex]\ntype = Buffer\nstride = 20\nfilename = Tex.buf\n"
            +"[ResourceIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = IB.buf\n"
            +"[ResourceDiffuse]\nfilename = Diffuse.dds\n"
            +"[ResourceLight]\nfilename = LightMap.dds\n"
            +"[ResourceNormal]\nfilename = NormalMap.dds\n"
        ).getBytes(StandardCharsets.UTF_8));
        Map<Byte,Integer> seenLimits=new HashMap<>();
        ModelConverter.SizedTextureDecoder sizedDecoder=(img,maxSide)->{
            seenLimits.put(img[0],maxSide);
            int s=Math.min(maxSide,2048);
            ByteBuffer bb=ByteBuffer.allocate(8+4*s*1).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(s).putInt(1);
            return bb.array();
        };
        File outAuto=new File(base,"res-out-auto");StringBuilder autoLog=new StringBuilder();
        ModelConverter.convert(dir,null,outAuto,10000049,new ModelConverter.Options().replace(true).fallback("Body").textureResolution("auto"),sizedDecoder,autoLog);
        ok(Integer.valueOf(2048).equals(seenLimits.get((byte)'D')),"auto diffuse maxSide=2048: "+seenLimits);
        ok(Integer.valueOf(1024).equals(seenLimits.get((byte)'L')),"auto lightmap maxSide=1024: "+seenLimits);
        ok(Integer.valueOf(1024).equals(seenLimits.get((byte)'N')),"auto normalmap maxSide=1024: "+seenLimits);
        Map<String,Object> mj=Json.obj(Json.read(new File(outAuto,"model.json"),1L<<20),"model.json");
        Map<String,Object> mat0=Json.obj(Json.arr(mj.get("materials"),"materials",1,10).get(0),"mat0");
        ok(Json.integer(Json.obj(mat0.get("main"),"main").get("width"),"w",1,4096)==2048,"manifest main width=2048");
        ok(Json.integer(Json.obj(mat0.get("lightmap"),"lightmap").get("width"),"w",1,4096)==1024,"manifest lightmap width=1024");

        // 5) 4K loading image is proportionally downscaled to 2048x1152 instead of throwing
        File lsMod=new File(base,"ls-4k");lsMod.mkdirs();
        write(new File(lsMod,"ls.ini"),"[ResourceLS.0]\nfilename = bg.png\n".getBytes(StandardCharsets.UTF_8));
        write(new File(lsMod,"bg.png"),new byte[]{1});
        File lsOut=new File(base,"ls-4k-out");
        LoadingImages.install(lsMod,lsOut,img->{
            ByteBuffer bb=ByteBuffer.allocate(8+4*3840*2160).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(3840).putInt(2160);return bb.array();
        },new StringBuilder());
        Map<String,Object> lj=Json.obj(Json.read(new File(lsOut,"loading.json"),1L<<20),"loading.json");
        Map<String,Object> row0=Json.obj(Json.arr(lj.get("images"),"images",1,64).get(0),"row0");
        ok(Json.integer(row0.get("width"),"w",1,2048)==2048&&Json.integer(row0.get("height"),"h",1,2048)==1152,"4K loading image resized to 2048x1152: "+row0);
    }
    private static void combinationReduction(File base)throws Exception {
        ModelConverter.Options opt=new ModelConverter.Options().variants(true).names(Collections.singletonList("combomod"));
        // 1) Branch-scoped guard-aware pruning + dead UI pruning + ValueQuotient + compact DNF clauses:
        //    6 outfits ($outfit=0..5), each with 2 exclusive toggles ($t0..$t11) => raw Cartesian 6 * 2^12 = 24,576 in ONE section!
        //    Plus $skin=0..15 where only 0, 1, >=2 are tested (13 redundant values collapsed by ValueQuotient),
        //    plus dead pure-UI variables ($ui_panel, $menu_hint) that never affect rendering.
        File mega=new File(base,"mega-combo");mega.mkdirs();
        ByteBuffer pbuf=ByteBuffer.allocate(3*40).order(ByteOrder.LITTLE_ENDIAN);
        for(int v=0;v<3;v++){pbuf.putFloat(v).putFloat(0).putFloat(0).putFloat(0).putFloat(0).putFloat(1).putFloat(1).putFloat(0).putFloat(0).putFloat(1);}
        ByteBuffer bbuf=ByteBuffer.allocate(3*32).order(ByteOrder.LITTLE_ENDIAN);
        for(int v=0;v<3;v++){bbuf.putFloat(1).putFloat(0).putFloat(0).putFloat(0).putInt(0).putInt(0).putInt(0).putInt(0);}
        ByteBuffer tbuf=ByteBuffer.allocate(3*20).order(ByteOrder.LITTLE_ENDIAN);
        for(int v=0;v<3;v++){tbuf.putInt(0xffffffff).putFloat(0).putFloat(0).putFloat(0).putFloat(0);}
        ByteBuffer ibuf=ByteBuffer.allocate(40*3*4).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<40;i++){ibuf.putInt(0).putInt(1).putInt(2);}
        write(new File(mega,"Pos.buf"),pbuf.array());write(new File(mega,"Blend.buf"),bbuf.array());
        write(new File(mega,"Tex.buf"),tbuf.array());write(new File(mega,"IB.buf"),ibuf.array());
        write(new File(mega,"Diffuse0.dds"),new byte[]{1});write(new File(mega,"Diffuse1.dds"),new byte[]{2});write(new File(mega,"Diffuse2.dds"),new byte[]{3});
        StringBuilder ini=new StringBuilder("[Constants]\nglobal persist $outfit = 0\nglobal persist $skin = 0\nglobal $ui_panel = 0\nglobal $menu_hint = 0\n");
        for(int i=0;i<12;i++)ini.append("global persist $t").append(i).append(" = 0\n");
        ini.append("[KeyOutfit]\nkey = o\ntype = cycle\n$outfit = 0,1,2,3,4,5\n")
           .append("[KeySkin]\nkey = s\ntype = cycle\n$skin = 0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15\n")
           .append("[KeyUI]\nkey = u\ntype = cycle\n$ui_panel = 0,1,2,3\n");
        for(int i=0;i<12;i++)ini.append("[KeyT").append(i).append("]\nkey = f").append(i).append("\ntype = cycle\n$t").append(i).append(" = 0,1\n");
        ini.append("[TextureOverrideBodyPosition]\nhash = 77770001\nvb0 = ResourcePos\n")
           .append("[TextureOverrideBodyBlend]\nhash = 77770002\nvb1 = ResourceBlend\n")
           .append("[TextureOverrideBodyTexcoord]\nhash = 77770003\nvb2 = ResourceTex\n")
           .append("[TextureOverrideBodyA]\nhash = 77770004\nmatch_first_index = 0\nib = ResourceIB\n")
           .append("if $ui_panel == 1\n  $menu_hint = 1\nendif\n")
           .append("if $skin == 0\n  ps-t0 = ResourceDiffuse0\nelif $skin == 1\n  ps-t0 = ResourceDiffuse1\nelse\n  ps-t0 = ResourceDiffuse2\nendif\n")
           .append("drawindexed = 3, 0, 0\n");
        for(int o=0;o<6;o++){
            ini.append(o==0?"if ":"elif ").append("$outfit == ").append(o).append('\n');
            ini.append("  drawindexed = 3, ").append((1+o*3)*3).append(", 0\n");
            ini.append("  if $t").append(o*2).append(" == 1\n    drawindexed = 3, ").append((2+o*3)*3).append(", 0\n  endif\n");
            ini.append("  if $t").append(o*2+1).append(" == 1\n    drawindexed = 3, ").append((3+o*3)*3).append(", 0\n  endif\n");
        }
        ini.append("endif\n")
           .append("[ResourcePos]\ntype = Buffer\nstride = 40\nfilename = Pos.buf\n")
           .append("[ResourceBlend]\ntype = Buffer\nstride = 32\nfilename = Blend.buf\n")
           .append("[ResourceTex]\ntype = Buffer\nstride = 20\nfilename = Tex.buf\n")
           .append("[ResourceIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = IB.buf\n")
           .append("[ResourceDiffuse0]\nfilename = Diffuse0.dds\n[ResourceDiffuse1]\nfilename = Diffuse1.dds\n[ResourceDiffuse2]\nfilename = Diffuse2.dds\n");
        write(new File(mega,"MegaCombo.ini"),ini.toString().getBytes(StandardCharsets.UTF_8));
        File megaOut=new File(base,"mega-combo-out");StringBuilder megaLog=new StringBuilder();
        ModelConverter.convert(mega,null,megaOut,10000049,opt,CompatDecoder::decode,megaLog);
        ModelManifest mm=ModelManifest.read(megaOut);
        ok(!mm.vars.containsKey("$ui_panel")&&!mm.vars.containsKey("$menu_hint"),"dead pure-UI vars pruned: "+mm.vars);
        ok(mm.vars.size()==14&&mm.vars.get("$skin").size()==16,"all 14 active vars & full 16 $skin values kept: "+mm.vars);
        ok(megaLog.toString().contains("已自动合并等价变量取值")&&megaLog.toString().contains("条件树剪枝"),"value quotient + guard pruning logged: "+megaLog);
        // Verify random combinations including non-representative $skin=7 and $skin=15!
        Map<String,Integer> st1=new HashMap<>();st1.put("$outfit",4);st1.put("$skin",15);st1.put("$t8",1);st1.put("$t9",0);st1.put("$t0",1);
        List<Object> d1=Fixtures.draws(megaOut,0,st1);
        ok(d1.size()==3,"outfit=4,t8=1,t9=0,t0=1(ignored) => base + outfit4 + t8 = 3 draws, got "+d1.size());
        Map<String,Integer> st2=new HashMap<>();st2.put("$outfit",4);st2.put("$skin",7);st2.put("$t8",1);st2.put("$t9",1);
        List<Object> d2=Fixtures.draws(megaOut,0,st2);
        ok(d2.size()==4,"outfit=4,skin=7,t8=1,t9=1 => 4 draws, got "+d2.size());
        if(nativeChecker!=null){Process p=new ProcessBuilder(nativeChecker,megaOut.getAbsolutePath()).inheritIO().start();ok(p.waitFor()==0,"native loader accepts mega-combo model");}

        // 2) >16 effective variables (20 independent toggles = 1,048,576 combinations!) + compact DNF clauses/deny!
        File wide=new File(base,"wide-20vars");wide.mkdirs();
        write(new File(wide,"Pos.buf"),pbuf.array());write(new File(wide,"Blend.buf"),bbuf.array());
        write(new File(wide,"Tex.buf"),tbuf.array());write(new File(wide,"IB.buf"),ibuf.array());
        write(new File(wide,"Diffuse0.dds"),new byte[]{1});
        StringBuilder wini=new StringBuilder("[Constants]\n");
        for(int i=0;i<20;i++)wini.append("global persist $w").append(i).append(" = 0\n");
        for(int i=0;i<20;i++)wini.append("[KeyW").append(i).append("]\nkey = k").append(i).append("\ntype = cycle\n$w").append(i).append(" = 0,1\n");
        wini.append("[TextureOverrideBodyPosition]\nhash = 88880001\nvb0 = ResourcePos\n")
            .append("[TextureOverrideBodyBlend]\nhash = 88880002\nvb1 = ResourceBlend\n")
            .append("[TextureOverrideBodyTexcoord]\nhash = 88880003\nvb2 = ResourceTex\n")
            .append("[TextureOverrideBodyA]\nhash = 88880004\nmatch_first_index = 0\nib = ResourceIB\nps-t0 = ResourceDiffuse0\n")
            .append("drawindexed = 3, 0, 0\n")
            // A shared draw active whenever NOT ($w0==1 && $w1==1 && ... && $w7==1) => 255/256 tuples -> should compress to tiny `deny`!
            .append("if !($w0 == 1 && $w1 == 1 && $w2 == 1 && $w3 == 1 && $w4 == 1 && $w5 == 1 && $w6 == 1 && $w7 == 1)\n  drawindexed = 3, 3, 0\nendif\n");
        for(int i=0;i<20;i++){
            wini.append("if $w").append(i).append(" == 1\n  drawindexed = 3, ").append((2+i)*3).append(", 0\nendif\n");
        }
        wini.append("[ResourcePos]\ntype = Buffer\nstride = 40\nfilename = Pos.buf\n")
            .append("[ResourceBlend]\ntype = Buffer\nstride = 32\nfilename = Blend.buf\n")
            .append("[ResourceTex]\ntype = Buffer\nstride = 20\nfilename = Tex.buf\n")
            .append("[ResourceIB]\ntype = Buffer\nformat = DXGI_FORMAT_R32_UINT\nfilename = IB.buf\n")
            .append("[ResourceDiffuse0]\nfilename = Diffuse0.dds\n");
        write(new File(wide,"Wide20.ini"),wini.toString().getBytes(StandardCharsets.UTF_8));
        File wideOut=new File(base,"wide-20vars-out");StringBuilder wideLog=new StringBuilder();
        ModelConverter.convert(wide,null,wideOut,10000049,opt,CompatDecoder::decode,wideLog);
        ModelManifest wm=ModelManifest.read(wideOut);
        ok(wm.vars.size()==20,"20 active variant variables (>1M combos) preserved: "+wm.vars.size()+"\n"+wideLog);
        String wideJson=new String(Files.readAllBytes(new File(wideOut,"model.json").toPath()),StandardCharsets.UTF_8);
        ok(wideJson.contains("\"deny\"")||wideJson.contains("\"clauses\""),"compact when (deny/clauses) emitted instead of 255 allow tuples");
        Map<String,Integer> allOff=new HashMap<>(),allEightOn=new HashMap<>();
        for(int i=0;i<8;i++)allEightOn.put("$w"+i,1);
        ok(Fixtures.draws(wideOut,0,allOff).size()==2,"all off => base + shared(deny) = 2 draws");
        ok(Fixtures.draws(wideOut,0,allEightOn).size()==9,"w0..w7 all on => base + 8 toggles (shared hidden by deny) = 9 draws, got "+Fixtures.draws(wideOut,0,allEightOn).size());
        if(nativeChecker!=null){Process p=new ProcessBuilder(nativeChecker,wideOut.getAbsolutePath()).inheritIO().start();ok(p.waitFor()==0,"native loader accepts 20-var compact when model");}
        // Even though wide-20vars uses PerDrawPlan (no logic.keys), keys.json must still be packaged!
        ok(wm.hasKeys,"wide-20vars has keys.json despite PerDrawPlan");
        KeyBinds.KeySet wks=KeyBinds.load(wideOut,null);
        ok(wks.entries.size()>=10,"wide-20vars keys.json loaded without source dir: "+wks.entries.size());
    }
    private static void virtualKeyboard(File base)throws Exception {
        // 1) Chord parsing and modifier matching
        KeyBinds.KeyChord c1=KeyBinds.KeyChord.parse("no_modifiers 1");
        ok(c1!=null&&c1.matches("1",0)&&!c1.matches("1",KeyBinds.MOD_ALT),"no_modifiers 1 matches plain 1 only");
        KeyBinds.KeyChord c2=KeyBinds.KeyChord.parse("ctrl alt VK_UP");
        ok(c2!=null&&c2.matches("UP",KeyBinds.MOD_CTRL|KeyBinds.MOD_ALT)&&!c2.matches("UP",KeyBinds.MOD_CTRL),"ctrl alt VK_UP requires both");
        KeyBinds.KeyChord c3=KeyBinds.KeyChord.parse("shift numpad5");
        ok(c3!=null&&c3.matches("NUM5",KeyBinds.MOD_SHIFT)&&"SHIFT+NUM 5".equals(c3.label()),"shift numpad5: "+(c3==null?null:c3.label()));
        KeyBinds.KeyChord cm=KeyBinds.KeyChord.parse("VK_LBUTTON");
        ok(cm!=null&&cm.mouse&&!cm.matches("LBUTTON",0),"mouse chord ignored for keyboard trigger");

        // 2) Full INI extraction, JSON round-trip, cycle/back/toggle/hold/condition/bundle projection
        String iniText="[Constants]\nglobal persist $outfit = 0\nglobal persist $wings = 0\nglobal $glow = 0\nglobal $a = 0\nglobal $b = 0\n"
            +"[KeyOutfit]\nkey = no_modifiers 1\nback = alt 1\ntype = cycle\n$outfit = 0,1,2\n"
            +"[KeyWings]\nkey = ctrl k\ncondition = $active == 1 && $outfit == 1\ntype = toggle\n$wings = 1\n"
            +"[KeyGlow]\nkey = shift g\ntype = hold\n$glow = 1\n"
            +"[KeyBundle]\nkey = numpad7\ntype = cycle\n$a = 0,1\n$b = 0,2\n";
        Map<String,KeyBinds.Bundle> bundles=new LinkedHashMap<>();
        bundles.put("$keybundle",new KeyBinds.Bundle("$keybundle",Arrays.asList("$a","$b"),Arrays.asList(Arrays.asList(0,0),Arrays.asList(1,2))));
        KeyBinds.KeySet extracted=KeyBinds.extractFromTexts(Collections.singletonList(iniText),bundles,null);
        File kf=new File(base,"keys-test.json");
        KeyBinds.writeJson(kf,extracted);
        KeyBinds.KeySet ks=KeyBinds.readJson(kf);
        ok(ks.entries.size()==4&&ks.bundles.containsKey("$keybundle"),"keys.json round-trip: "+ks.entries.size());

        Map<String,Integer> modelVars=new LinkedHashMap<>();
        modelVars.put("$outfit",0);modelVars.put("$wings",0);modelVars.put("$glow",0);modelVars.put("$keybundle",0);
        Map<String,List<Integer>> choices=new LinkedHashMap<>();
        choices.put("$outfit",Arrays.asList(0,1,2));
        choices.put("$wings",Arrays.asList(0,1));
        choices.put("$glow",Arrays.asList(0,1));
        choices.put("$keybundle",Arrays.asList(0,1));
        Map<String,Integer> sessionRaw=new LinkedHashMap<>(),cycles=new HashMap<>();
        Set<String> holds=new HashSet<>();

        // Press Ctrl+K while $outfit==0 -> condition blocks it
        KeyBinds.TriggerResult blocked=KeyBinds.trigger(ks,"K",KeyBinds.MOD_CTRL,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(!blocked.handled(),"Ctrl+K blocked when $outfit==0");

        // Press plain 1 -> $outfit 0 -> 1
        KeyBinds.TriggerResult r1=KeyBinds.trigger(ks,"1",0,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(r1.handled()&&Integer.valueOf(1).equals(r1.modelUpdates.get("$outfit")),"1 cycles $outfit to 1: "+r1.modelUpdates);
        modelVars.putAll(r1.modelUpdates);sessionRaw.putAll(r1.rawState);

        // Now Ctrl+K works -> toggles $wings to 1, then back to 0
        KeyBinds.TriggerResult r2=KeyBinds.trigger(ks,"K",KeyBinds.MOD_CTRL,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(r2.handled()&&Integer.valueOf(1).equals(r2.modelUpdates.get("$wings")),"Ctrl+K toggles $wings on");
        modelVars.putAll(r2.modelUpdates);sessionRaw.putAll(r2.rawState);
        KeyBinds.TriggerResult r3=KeyBinds.trigger(ks,"K",KeyBinds.MOD_CTRL,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(r3.handled()&&Integer.valueOf(0).equals(r3.modelUpdates.get("$wings")),"Ctrl+K toggles $wings off");
        modelVars.putAll(r3.modelUpdates);sessionRaw.putAll(r3.rawState);

        // Alt+1 -> back reverses $outfit 1 -> 0
        KeyBinds.TriggerResult rBack=KeyBinds.trigger(ks,"1",KeyBinds.MOD_ALT,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(rBack.handled()&&Integer.valueOf(0).equals(rBack.modelUpdates.get("$outfit")),"Alt+1 reverses $outfit to 0: "+rBack.modelUpdates);
        modelVars.putAll(rBack.modelUpdates);sessionRaw.putAll(rBack.rawState);

        // Shift+G -> hold down then hold up
        KeyBinds.TriggerResult rHold1=KeyBinds.trigger(ks,"G",KeyBinds.MOD_SHIFT,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(rHold1.handled()&&Integer.valueOf(1).equals(rHold1.modelUpdates.get("$glow")),"Shift+G hold down -> 1");
        modelVars.putAll(rHold1.modelUpdates);sessionRaw.putAll(rHold1.rawState);
        KeyBinds.TriggerResult rHold2=KeyBinds.trigger(ks,"G",KeyBinds.MOD_SHIFT,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(rHold2.handled()&&Integer.valueOf(0).equals(rHold2.modelUpdates.get("$glow")),"Shift+G hold up -> 0");

        // Numpad 7 -> updates collapsed bundle $keybundle from 0 to 1
        KeyBinds.TriggerResult rBun=KeyBinds.trigger(ks,"NUM7",0,modelVars,sessionRaw,choices,ks.defaults,cycles,holds);
        ok(rBun.handled()&&Integer.valueOf(1).equals(rBun.modelUpdates.get("$keybundle")),"NUM7 projects ($a=1,$b=2) to $keybundle=1: "+rBun.modelUpdates);

        // Same sections must reach the converter, geometry picker and both key consumers.
        File unified=new File(base,"unified");unified.mkdirs();
        File main=new File(unified,"Main.ini");
        String sample="\uFEFFnamespace = Hero\r\n[TextureOverrideBody] trailing\nib = ResourceIB\n"
            +"[ResourceIB]\nfilename = a;b.buf\n[KeyA] ; note\nkey =\nkey = ;\ntype = cycle\n$x = 0,1\n"
            +"[keyA]\nkey = Z\n[KeyEmpty]\nkey =\n[KeyEmpty]\nkey = Y\n";
        write(main,sample.getBytes(StandardCharsets.UTF_8));
        ok(ModConfig.geometry(main),"geometry header with trailing text");
        ModelConverter.Ini unifiedIni=new ModelConverter.Ini(unified,main);
        ok(unifiedIni.sections.get("resourceib").lines.contains("filename = a;b.buf"),"resource semicolon");
        List<String> sameNs=Arrays.asList(sample,"namespace=hero\n[KeyA]\nkey = 9");
        List<Object> logic=ModelConverter.logicKeys(sameNs);
        KeyBinds.KeySet keyboard=KeyBinds.extractFromTexts(sameNs,null,null);
        ok(logic.size()==1 && Collections.singletonList(";").equals(Json.obj(logic.get(0),"key").get("bind"))
            && keyboard.entries.size()==1 && keyboard.match(";",0).size()==1,"key consumers disagree: "+logic);

        // Semicolon, literal plus and legacy cache upgrades.
        KeyBinds.KeyChord cSemi=KeyBinds.KeyChord.parse(";");
        ok(cSemi!=null&&cSemi.matches(";",0)&&";".equals(cSemi.label()),"semicolon chord parsed: "+(cSemi==null?null:cSemi.label()));
        KeyBinds.KeyChord cCtrlSemi=KeyBinds.KeyChord.parse("ctrl+;");
        ok(cCtrlSemi!=null&&cCtrlSemi.matches(";",KeyBinds.MOD_CTRL),"ctrl+; chord parsed");
        KeyBinds.KeyChord cPlus=KeyBinds.KeyChord.parse("+");
        ok(cPlus!=null&&cPlus.matches("NUM+",0),"literal '+' chord parsed");

        String odetteIni="[Constants]\n; comment line\nglobal persist $tattoo = 0 ; inline comment\n"
            +"[KeySwapTattoo]\nkey = ;\nback = alt ;\ncondition = $active == 1\ntype = cycle\n$tattoo = 0,1,2\n";
        File odModel=new File(base,"odette-model"),odSrc=new File(base,"odette-src");
        odModel.mkdirs();odSrc.mkdirs();
        write(new File(odSrc,"Odette.ini"),odetteIni.getBytes(StandardCharsets.UTF_8));
        // Simulate a stale v1 keys.json written before ';' fix (missing KeySwapTattoo)
        write(new File(odModel,KeyBinds.FILE),"{\"format\":\"gibox-keys\",\"version\":1,\"keys\":[]}".getBytes(StandardCharsets.UTF_8));
        KeyBinds.KeySet upgraded=KeyBinds.load(odModel,odSrc);
        ok(upgraded.version==KeyBinds.FORMAT_VERSION&&upgraded.entries.size()==1,"v1 keys.json auto-upgraded to v2 with ';': "+upgraded.entries.size());
        // Verify upgraded v2 keys.json was persisted to modelDir (so in-game Xposed keyboard sees it with sourceDir=null!)
        KeyBinds.KeySet fromDisk=KeyBinds.load(odModel,null);
        ok(fromDisk.entries.size()==1&&fromDisk.entries.get(0).binds.get(0).matches(";",0),"in-game load sees persisted ';' key");
        Map<String,Integer> tVars=new LinkedHashMap<>();tVars.put("$tattoo",0);
        Map<String,List<Integer>> tChoices=Collections.singletonMap("$tattoo",Arrays.asList(0,1,2));
        KeyBinds.TriggerResult rSemi=KeyBinds.trigger(fromDisk,";",0,tVars,new LinkedHashMap<>(),tChoices,fromDisk.defaults,new HashMap<>(),new HashSet<>());
        ok(rSemi.handled()&&Integer.valueOf(1).equals(rSemi.modelUpdates.get("$tattoo")),"pressing ';' cycles $tattoo 0->1: "+rSemi.modelUpdates);
        tVars.putAll(rSemi.modelUpdates);
        KeyBinds.TriggerResult rSemiBack=KeyBinds.trigger(fromDisk,";",KeyBinds.MOD_ALT,tVars,new LinkedHashMap<>(),tChoices,fromDisk.defaults,new HashMap<>(),new HashSet<>());
        ok(rSemiBack.handled()&&Integer.valueOf(0).equals(rSemiBack.modelUpdates.get("$tattoo")),"pressing 'alt ;' reverses $tattoo 1->0: "+rSemiBack.modelUpdates);
    }
    static final class CompatDecoder {
        static byte[] decode(byte[] src){
            ByteBuffer b=ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(1).putInt(1).putInt(0xffffffff);return b.array();
        }
    }
    private static void avatarColorSpace(File base)throws Exception{
        File mod=new File(base,"avatar-color"),out=new File(base,"avatar-color-out");ok(mod.mkdir(),"avatar fixture directory");
        File ini=new File(mod,"Avatar.ini");
        String config="[ShaderOverrideAvatar]\nhash = 683a3517523f9dee\nps-t0 = ResourceAvatar\n[ResourceAvatar]\nfilename = Avatar.png\n";
        ByteBuffer png=ByteBuffer.allocate(8+13+12).putLong(0x89504e470d0a1a0aL);
        for(int i=0;i<3;i++){
            png.position(8);
            if(i!=0)png.putInt(1).putInt(0x73524742).put((byte)0).putInt(0); // sRGB
            png.putInt(0).putInt(0x49444154).putInt(0); // the test decoder supplies pixels
            Files.write(new File(mod,"Avatar.png").toPath(),Arrays.copyOf(png.array(),png.position()));
            GimiPatternsTest.put(mod,ini.getName(),config+(i==2?"override_color_space = Linear\n":""));
            LoadingImages.Profile.install(mod,ini,out,DECODE,new StringBuilder());
            Map<String,Object> doc=Json.obj(Json.read(new File(out,"profile.json"),1L<<20),"profile");
            ok(Json.obj(doc.get("avatar"),"avatar").get("linear").equals(i!=1),"avatar color space follows metadata and explicit override");
        }
    }
    private static void instancedGeometry(File base)throws Exception{
        String source=GimiPatternsTest.ini("","","","").replace("drawindexed = auto\n","");
        source=source.replace("ib = ResourceCitlaliHeadIB\n","draw = from_caller\nib = ResourceCitlaliHeadIB\ndrawindexedinstanced = 3, 2, 0, 3, 7\n");
        source=source.replace("ib = ResourceCitlaliBodyIB\n","ib = ResourceCitlaliBodyIB\ndrawindexedinstanced = 3, 1, 0, -3, 9\n");
        File mod=GimiPatternsTest.mod(base,"instanced-source",source);
        for(boolean useCore:new boolean[]{false,true}){
            if(useCore&&nativeChecker==null)continue;
            ModelConverter.Options options=new ModelConverter.Options().fallback("Body");
            if(useCore)options.core(req->runNative("--draws",req,base));
            File out=new File(base,"instanced-"+useCore);
            StringBuilder log=new StringBuilder();
            ModelConverter.convert(mod,null,out,10000107,options,DECODE,log);
            if(useCore)ok(log.toString().contains("3dm 后端：由逻辑核心"),"retain the replay without converting it to packed index geometry: "+log);
            ByteBuffer position=Fixtures.data(out,0,"positions");
            for(int i=0;i<6;i++)ok(position.getFloat(i*12)==(i+3)%6,"each index is rebased before compacting vertices: "+i);
            Map<String,Object> manifest=Fixtures.manifest(out);
            String logic=String.valueOf(manifest.get("logic"));
            ok(logic.contains("count=3;start=0;base=3;")&&logic.contains("count=3;start=0;base=-3;"),"packed draw signatures include the index base");
        }
    }
    private static void independentTransparency(File base)throws Exception{
        if(nativeChecker==null)return;
        File shared=new File(base,"transparent-shared"),library=new File(shared,BundledLibraries.DIR);
        ok(library.mkdirs(),"create bundled TexFx fixture");
        String projection="namespace = TexFx\n[Constants]\nglobal $alpha\nglobal $_1\nglobal $_2\nglobal $_3\nglobal $back_render\n"
            +"global $back_render_supercide\nglobal $outline_mode_supercide\n[CommandListSetIV]\nw69 = $alpha\n"
            +"[CommandListSetFlags]\n[CommandListSetInstanceValues]\n[CommandListClearIV]\n[CommandListClearInstanceValues]\n"
            +"[CommandListFO.E]\n[CommandListFO.Enable]\n[CommandListForceOutline.Enable]\n[CommandListFO.D]\n[CommandListFO.Disable]\n"
            +"[CommandListForceOutline.Disable]\n[ShaderRegexDiffuseTransparency]\n[ShaderRegexOutlineTransparency]\n"
            +"[CommandListT.1]\nrun = CommandListTransparecny_new\n[CommandListDrawIndexedAutoOrArgs]\nif $_1\n"
            +"drawindexedinstanced = $_1, INSTANCE_COUNT, $_2, $_3, FIRST_INSTANCE\nelse\ndrawindexedinstanced = auto\nendif\n";
        GimiPatternsTest.put(library,"source-0.ini",projection);
        GimiPatternsTest.put(library,TextureMod.FILE,Json.write(Json.of("gpuIncludes",Collections.singletonList(
            Json.of("file","source-0.ini","path","Libraries\\TexFx\\Fixture.ini")))));
        String source=GimiPatternsTest.ini("global persist $layer = 0\n","","drawindexed = 3,0,0\n","")
            .replace("drawindexed = auto\n","")
            .replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ib = ResourceExtraIB\nps-t69 = ResourceOpacity\nif $layer == 0\n"
                +"ps-t0 = ResourceLayerDiffuse\n$\\TexFx\\_1 = 3\n$\\TexFx\\_2 = 3\n$\\TexFx\\_3 = -1\nelse\n"
                +"ps-t0 = ResourceOtherDiffuse\nib = ResourceCitlaliBodyIB\n$\\TexFx\\_1 = 0\nendif\nrun = CommandList\\TexFx\\T.1\n"
                +"ib = ResourceCitlaliBodyIB\nps-t0 = ResourceCitlaliBodyDiffuse\nps-t69 = null\n")
            +"\n[KeyLayer]\nkey = 6\ntype = cycle\n$layer = 0,1\n[ResourceExtraIB]\ntype = Buffer\nformat = DXGI_FORMAT_R16_UINT\nfilename = Extra.ib\n"
            +"[ResourceOpacity]\nfilename = Opacity.dds\n[ResourceLayerDiffuse]\nfilename = LayerDiffuse.dds\n"
            +"[ResourceOtherDiffuse]\nfilename = OtherDiffuse.dds\n";
        File src=GimiPatternsTest.mod(base,"transparent-mod",source),out=new File(base,"transparent-model");
        ByteBuffer indices=ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        for(int index:new int[]{0,2,4,5,3,1})indices.putShort((short)index);
        GimiPatternsTest.put(src,"Extra.ib",indices.array());
        GimiPatternsTest.put(src,"Opacity.dds",new byte[]{63});
        GimiPatternsTest.put(src,"LayerDiffuse.dds",new byte[]{11});
        GimiPatternsTest.put(src,"OtherDiffuse.dds",new byte[]{22});
        ModelConverter.Options options=new ModelConverter.Options().mapping("CitlaliHead=Body;CitlaliBody=Body").variants(true);
        options.indexedVulkan=true;options.shaderLibraryRoot=shared;options.transparencyCore=r->runNative("--draws",r,base);
        StringBuilder log=new StringBuilder();ModelConverter.convert(src,null,out,10000107,options,DECODE,log);
        Map<String,Object> part=Fixtures.part(out,0),layers=Json.obj(part.get("transparency"),log.toString());
        ok(Fixtures.number(part,"indices")==6&&Fixtures.draws(out,0,Fixtures.set("$layer",1)).size()==2,"base model should contain only regular draws");
        List<Object> rows=Json.arr(layers.get("draws"),"transparent draws",2,2);
        Map<String,Object> explicit=Json.obj(rows.get(0),"explicit"),automatic=Json.obj(rows.get(1),"auto");
        ok(((String)explicit.get("key")).contains("count=3;start=3;base=-1;")&&((String)automatic.get("key")).contains("count=auto;start=0;base=0;"),"layer arguments must come from public INI execution");
        ok(Boolean.TRUE.equals(explicit.get("extra"))&&Boolean.FALSE.equals(automatic.get("extra"))&&Fixtures.number(layers,"indices")==3,
           "reuse the regular index range when only the material differs");
        ok(pixel(out,Fixtures.material(out,(String)explicit.get("material")),"main")==11&&
           pixel(out,Fixtures.material(out,(String)automatic.get("material")),"main")==22,"texture changed before T, then restored");
        Map<String,Object> extra=Json.obj(layers.get("data"),"geometry");
        ByteBuffer packedIndices=Fixtures.view(out,extra.get("indices")),positions=Fixtures.view(out,extra.get("positions"));
        for(int i=0;i<3;i++)ok(positions.getFloat(packedIndices.getInt(i*4)*12)==4-i*2,"signed base and layer index buffer "+i);
        ok(new ProcessBuilder(nativeChecker,out.getAbsolutePath()).inheritIO().start().waitFor()==0,"native loader rebases layer geometry after the regular streams");

        String mixed=source.replace("ps-t69 = null\ndrawindexed = 3,0,0\n","ps-t69 = null\n")
            .replace("match_first_index = 3\n","match_first_index = 3\nmatch_index_count = 9\n");
        ok(!mixed.equals(source),"construct a part that draws only through T");
        for(boolean layerOnly:new boolean[]{false,true}){
            String text=layerOnly?mixed.replace("drawindexed = 3,0,0\n",""):mixed;
            GimiPatternsTest.put(src,"Citlali.ini",text);
            File model=new File(base,layerOnly?"only-transparent-layer":"mixed-transparent-layer");
            StringBuilder conversion=new StringBuilder();
            ModelConverter.convert(src,null,model,10000107,options,DECODE,conversion);
            Map<String,Object> modelPart=Fixtures.part(model,0),manifest=Fixtures.manifest(model);
            List<Object> sourceRules=Json.arr(modelPart.get("sourceDraws"),"legacy/transparent routes",layerOnly?1:2,layerOnly?1:2);
            Map<String,Object> sourceRule=Json.obj(sourceRules.get(sourceRules.size()-1),"transparent caller");
            ok(Fixtures.number(sourceRule,"first")==3&&Fixtures.number(sourceRule,"count")==9&&
               Boolean.TRUE.equals(sourceRule.get("texFxOnly")),"T has its own exact game draw range");
            Map<String,Object> transparent=Json.obj(modelPart.get("transparency"),conversion.toString());
            for(Object raw:Json.arr(transparent.get("draws"),"two transparent variants",2,2)){
                Map<String,Object> row=Json.obj(raw,"layer");
                ok(row.get("sourceSlot").equals(sourceRule.get("slot"))&&Boolean.valueOf(!layerOnly).equals(row.get("extra")),
                   "layer uses its own matched slot and valid geometry storage");
            }
            Map<String,Object> bodyDraw=Json.obj(Json.arr(modelPart.get("draws"),"base draws",1,1).get(0),"base draw");
            ok(Fixtures.number(bodyDraw,"count")== (layerOnly?0:3),
               "independent layers never turn into ordinary draws");
            ok(Boolean.TRUE.equals(modelPart.get("vulkanOnly"))==layerOnly&&ModelManifest.read(model).version==5,
               "Vulkan-only groups are excluded from legacy model rendering");
            ok(String.valueOf(manifest.get("logic")).contains("CitlaliBody=hidden")&&
               String.valueOf(manifest.get("logic")).contains("index_count=9"),
               "original INI execution can reach the additional pass with its exact match_index_count");
            ok(new ProcessBuilder(nativeChecker,model.getAbsolutePath()).inheritIO().start().waitFor()==0,"native standalone layer model");
        }
        String present="[Present]\nif $counter % $speed == 0\nif $frame < $last\n$frame = $frame + 1\nelse\n$frame = $first\nendif\nendif\npost $counter = $counter + 1\n";
        String animated=source.replace("global persist $layer = 0\n",
                "global $speed = 0.5\nglobal $counter = 0\nglobal $frame = 0\nglobal $first = 0\nglobal $last = 2\n")
            .replace("[KeyLayer]\nkey = 6\ntype = cycle\n$layer = 0,1\n","")
            .replace("if $layer == 0","if $frame == 0")
            .replace("ps-t0 = ResourceOtherDiffuse\n", "ps-t0 = ResourceOtherDiffuse\nps-t69 = ResourceAlternateOpacity\n")
            +"\n[ResourceAlternateOpacity]\nfilename = AlternateOpacity.dds\n"+present;
        GimiPatternsTest.put(src,"Citlali.ini",animated);
        GimiPatternsTest.put(src,"AlternateOpacity.dds",new byte[]{127});
        File loop=new File(base,"animated-texfx");
        ModelConverter.convert(src,null,loop,10000107,options,DECODE,new StringBuilder());
        Map<String,Object> animationModel=Fixtures.manifest(loop);
        ok(ModelManifest.read(loop).version==6,"TexFx animations store explicit frame states");
        List<Object> animationFrames=Json.arr(Json.obj(animationModel.get("animation"),"animation").get("frames"),"frames",3,3);
        for(int fi=0;fi<animationFrames.size();fi++){
            Map<String,Object> frame=Json.obj(animationFrames.get(fi),"frame");
            ok(Fixtures.number(Json.obj(frame.get("state"),"frame state"),"$frame")==fi,"frame state comes from the converter");
            String mask=(String)Json.arr(frame.get("texFxTextures"),"frame mask",1,1).get(0);
            ok(mask.endsWith(fi==0?"\\opacity":"\\alternateopacity"),"effects were captured from the selected frame");
            Map<String,Object> p=Json.obj(Json.arr(frame.get("parts"),"parts",1,1).get(0),"part");
            Map<String,Object> t=Json.obj(p.get("transparency"),"frame layer");
            Map<String,Object> layer=Json.obj(Json.arr(t.get("draws"),"layer draw",1,1).get(0),"layer draw");
            String key=(String)layer.get("key");
            ok(key.contains(fi==0?"count=3;start=3;base=-1;":"count=auto;start=0;base=0;")&&
               Boolean.valueOf(fi==0).equals(layer.get("extra")),"the frame's layer range uses its own geometry");
        }
        ok(new ProcessBuilder(nativeChecker,loop.getAbsolutePath()).inheritIO().start().waitFor()==0,"native animated TexFx model");

        String component=GimiPatternsTest.ini(
            "global $speed = 0.5\nglobal $counter = 0\nglobal $frame = 0\nglobal $first = 0\nglobal $last = 2\n",
            "","","").replace("drawindexed = auto\n","")
            .replace("ps-t0 = ResourceCitlaliHeadDiffuse\n","ps-t0 = ResourceCitlaliHeadDiffuse\ndrawindexed = 3,0,0\n")
            .replace("ps-t0 = ResourceCitlaliBodyDiffuse\n","ps-t0 = ResourceCitlaliBodyDiffuse\n"
                +"if $frame == 1\nps-t69 = ResourceAlternateOpacity\nelse\nps-t69 = ResourceOpacity\nendif\n"
                +"$\\TexFx\\_1 = 3\n$\\TexFx\\_2 = 0\n$\\TexFx\\_3 = 0\nrun = CommandList\\TexFx\\Component.1\n")
            +"\n[ResourceOpacity]\nfilename = Opacity.dds\n[ResourceAlternateOpacity]\nfilename = AlternateOpacity.dds\n"+present;
        GimiPatternsTest.put(src,"Citlali.ini",component);
        File componentLoop=new File(base,"animated-component");
        log.setLength(0);
        ModelConverter.convert(src,null,componentLoop,10000107,options,DECODE,log);
        Map<String,Object> result=Fixtures.manifest(componentLoop);
        ok(ModelManifest.read(componentLoop).version==6&&result.containsKey("shaderTextures")&&result.containsKey("logic"),
           "Component uses a real draw replay with the default converter: "+log);
        ok(new ProcessBuilder(nativeChecker,componentLoop.getAbsolutePath()).inheritIO().start().waitFor()==0,"native animated Component model");
    }
    private static void modelTextBuffers(File base)throws Exception {
        File source=new File(base,"text-source"),output=new File(base,"text-output");
        ok(source.mkdir()&&output.mkdir(),"create text fixture");
        byte[] text="Shared text\r\nSecond line".getBytes(StandardCharsets.UTF_8);
        File ini=new File(source,"Example.ini");
        GimiPatternsTest.put(source,"guide.md",text);
        Map<String,Object> logic=new LinkedHashMap<>();
        TextureIni.writeModelStages(source,null,null,Collections.singletonList(ini),
            Collections.singletonList("[ResourceGuide]\ntype = Buffer\nformat = R8_UINT\nfilename = guide.md\n"),
            Collections.singletonList("mymod"),output,logic,new StringBuilder());
        Map<String,Object> buffer=Json.obj(Json.arr(logic.get("gpuBuffers"),"gpuBuffers",1,1).get(0),"buffer");
        ok(buffer.get("resource").equals("resource\\mymod\\guide"),"text buffer's original namespace");
        ok(Arrays.equals(text,Files.readAllBytes(new File(output,(String)buffer.get("file")).toPath())),"text buffer bytes");
        byte[] words={3,0,0,0,1,0,0,0,0,0,0,0,0,0,0,0};
        GimiPatternsTest.put(source,"args.bin",words);
        Map<String,Object> indirect=TextureIni.indirectArguments(source,Collections.singletonList(ini),
            Collections.singletonList("[ResourceArgs]\ntype = Buffer\nfilename = args.bin\n[Present]\ndrawinstancedindirect = ResourceArgs, 0\n"),
            Collections.singletonList("mymod"));
        ok("03000000010000000000000000000000".equals(indirect.get("resource\\mymod\\args")),"packed indirect argument byte order");
    }
    private static void dependencyBuffers(File base)throws Exception{
        File root=new File(base,"references"),out=new File(base,"ref-output");
        ok(root.mkdir()&&out.mkdir(),"create dependencies");
        GimiPatternsTest.put(root,"seed.bin",new byte[70560]);
        GimiPatternsTest.put(root,"unused.bin",new byte[24]);
        String entry="[Present]\nif $active\nrun = CommandList\\shared\\Choose\nendif\n";
        StringBuilder refs=new StringBuilder("[CommandListChoose]\nrun = CustomShaderEdit\n[CustomShaderEdit]\n");
        StringBuilder resources=new StringBuilder();
        for(int k=0;k<132;k++){
            refs.append("if $n == ").append(k).append("\ncs-t0 = copy ResourceA").append(k).append("\nendif\n");
            resources.append("[ResourceA").append(k).append("]\ntype = ")
                    .append(k%2==0?"RWBuffer":"RWStructuredBuffer").append("\nstride = 40\nfilename = seed.bin\n");
        }
        resources.append("[ResourceDead]\ntype = RWBuffer\nfilename = unused.bin\n");
        Map<String,Object> doc=new LinkedHashMap<>();
        TextureIni.writeModelStages(root,null,null,Arrays.asList(new File(root,"entry.ini"),new File(root,"common.ini")),
            Arrays.asList(entry,refs.toString()+resources),Arrays.asList("caller","shared"),out,doc,new StringBuilder());
        List<Object> rows=Json.arr(doc.get("gpuBuffers"),"aliased file buffers",132,132);
        for(Object row:rows)ok("buffers/0.bin".equals(Json.obj(row,"row").get("file")),"physical sharing");
        ok(new File(out,"buffers").list().length==1,"unique file count");
        // A sibling model owns its converted VB, but a CommandList invoked on
        // that same hash and a standalone INI still need their file bindings.
        File mesh=new File(root,"mesh.ini"),other=new File(root,"extra.ini"),out2=new File(base,"ref-streams");
        ok(out2.mkdir(),"create streams");
        String main="[TextureOverrideMesh]\nhash = aabbccdd\nvb0 = ResourcePacked\nrun = CommandListMore\n"
            +"[CommandListMore]\ncs-t0 = ResourceLive\n[ResourcePacked]\nfilename = unused.bin\n"
            +"[ResourceLive]\nfilename = seed.bin\ntype = Buffer\n";
        String extra="[TextureOverrideMore]\nhash = 11223344\nvb0 = ResourceFile\n[ResourceFile]\nfilename = unused.bin\n";
        Map<String,Object> streams=new LinkedHashMap<>();
        TextureIni.writeModelStages(root,null,null,Arrays.asList(mesh,other),Arrays.asList(main,extra),Arrays.asList("mesh","independent"),
            out2,streams,new StringBuilder(),Collections.singleton(mesh.getCanonicalFile()));
        List<Object> files=Json.arr(streams.get("gpuBuffers"),"live buffers",2,2);
        Set<Object> names=new HashSet<>();
        for(Object row:files)names.add(Json.obj(row,"live").get("resource"));
        ok(names.contains("resource\\mesh\\live")&&names.contains("resource\\independent\\file"),"independent stream ownership");
        List<String> issues=new ArrayList<>();
        String bad="[Texturerr = command\nureOverrideBad]\nhash = 12345678\n[Present]\n[Present]\n[ResourceNext]\n";
        TextureIni.diagnose(new File(root,"broken.ini"),bad,issues);
        ok(issues.size()==4&&issues.get(0).contains("broken.ini:1")&&issues.get(2).contains(":3")
            &&issues.get(3).contains(":5"),"line diagnostics and recovery "+issues);
    }
    public static void main(String[] args)throws Exception{
        nativeChecker=args.length>0?args[0]:null;File base=Files.createTempDirectory("gibox-compatibility-").toFile();
        try{logicKeys();legacy(base);materialSnapshots(base);modelTextBuffers(base);dependencyBuffers(base);hohe(base);animation(base);rehearsedAnimation(base);drivenOutfits(base);runtimeGeometry(base);staticBackend(base);logicSignature(base);face(base);tolerance(base);thisTextures(base);avatarColorSpace(base);instancedGeometry(base);independentTransparency(base);tier1AndMenu2d(base);textureResolution(base);combinationReduction(base);virtualKeyboard(base);System.out.println("Compatibility: PASS (keyboard, menu, texture resolution, combinations, texture replacements (this =) by PC hash and section name, unpaired if / endif, duplicate sections and auto draws on game geometry as 3DMigoto takes them, 3dm backend for static, outfit and animated models, logic core data for animations and outfits, rehearsed Present programs, driven outfits, switched-off schemes, App keys (every type, presets by position, special presets, back), face texture swap, layout precedence, variants, R16, main INI, duplicates, PC filename casing, TexFx ranges and independent layers, ambiguity, INI schemes, avatar color space, packed text buffers)");}
        finally{ModelConverter.remove(base);}
    }
}
