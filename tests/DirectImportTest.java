package com.gibox.tool;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public final class DirectImportTest {
    private static void require(boolean value,String message) {
        if(!value)throw new AssertionError(message);
    }
    private static File write(File dir,String name,String value) throws IOException {
        File f=new File(dir,name);
        Files.createDirectories(f.getParentFile().toPath());
        Files.write(f.toPath(),value.getBytes(StandardCharsets.UTF_8));
        return f;
    }
    private static void allIb(File assets) throws Exception {
        ModTargets.Index index=ModTargets.index(assets);
        Map<String,Object> db=Json.obj(Json.read(new File(assets,"pc-hashes.json"),8L<<20),"PC");
        Set<String> hashes=new HashSet<>();
        int parts=0,roles=0,outfits=0,ambiguous=0,shared=0,unknown=0,correct=0,entries=0;
        for(Object raw:Json.arr(db.get("characters"),"characters",1,1024)){
            Map<String,Object> avatar=Json.obj(raw,"avatar");
            int intended=((Number)avatar.get("avatar")).intValue();
            boolean entry=false;
            Outfits.Outfit skin=Outfits.current().byPc((String)avatar.get("name"));
            for(Object p:Json.arr(avatar.get("components"),"components",1,32)){
                Map<String,Object> comp=Json.obj(p,"part");
                String h=(String)comp.get("ib");
                if(h.isEmpty())continue;
                parts++;hashes.add(h);
                List<Object> starts=Json.arr(comp.get("indexes"),"indexes",0,64);
                ModTargets.Rule match=new ModTargets.Rule();
                match.hash=h;match.resource="ib";
                Set<ModTargets.Target> all=new LinkedHashSet<>();
                for(Object value:starts.isEmpty()?Collections.singletonList(-1):starts){
                    match.first=((Number)value).longValue();
                    Set<ModTargets.Target> targets=index.match(match);
                    require(!targets.isEmpty(),"Missing PC component "+h+" at "+value);
                    all.addAll(targets);
                }
                boolean hit=all.stream().anyMatch(t->t.id==intended&&(skin==null||skin.prefab.equals(t.outfit)));
                if(hit){correct++;entry=true;}
                Set<Integer> ids=new HashSet<>();Set<String> skins=new HashSet<>();
                for(ModTargets.Target t:all){if(t.id>0){ids.add(t.id);if(!t.outfit.isEmpty())skins.add(t.outfit);} }
                if(ids.size()==1&&all.stream().allMatch(t->t.id>0))roles++;
                if(ids.size()==1&&skins.size()==1&&all.stream().allMatch(t->t.id>0))outfits++;
                if(all.size()>1)shared++;
                if(ids.size()>1||skins.size()>1||all.size()>1&&all.stream().anyMatch(t->t.id==0))ambiguous++;
                if(ids.isEmpty())unknown++;
            }
            if(entry)entries++;
        }
        require(parts==314&&hashes.size()==312&&entries==146&&correct==parts,"PC evidence coverage changed");
        System.out.printf(Locale.ROOT,"Direct import database: %d entries, %d IB hashes, %d parts, %d expected targets retained; " +
            "unique character %d, unique official skin %d, multiple candidates %d, shared %d, unrecognized role %d%n",
            entries,hashes.size(),parts,correct,roles,outfits,ambiguous,shared,unknown);
    }
    private static Map<String,List<String>> streams(File dir) throws Exception {
        byte[] blob=Files.readAllBytes(new File(dir,"model.bin").toPath());
        Map<String,Object> manifest=Fixtures.manifest(dir);
        Map<String,List<String>> out=new TreeMap<>();
        for(Object row:Json.arr(manifest.get("parts"),"parts",1,64)){
            Map<String,Object> part=Json.obj(row,"part");
            Map<String,Object> views=Json.obj(part.get("data"),"data");
            for(String field:Arrays.asList("positions","normals","tangents","indices","uv","weights")){
                List<Object> view=Json.arr(views.get(field),field,2,2);
                int offset=((Number)view.get(0)).intValue(),length=((Number)view.get(1)).intValue();
                out.computeIfAbsent(field,k->new ArrayList<>()).add(Base64.getEncoder().encodeToString(Arrays.copyOfRange(blob,offset,offset+length)));
            }
        }
        out.values().forEach(Collections::sort);
        return out;
    }
    public static void main(String[] args) throws Exception {
        File assets=new File(args[0]);
        Outfits.use(Outfits.load(new File(assets,"outfits.json")));
        allIb(assets);
        File root=Files.createTempDirectory("gibox-direct-import").toFile();
        try {
            File mod=new File(root,"Arbitrary label");
            write(mod,"a.ini","[TextureOverrideFirst]\nhash = 24a33401\n");
            File costumes=new File(root,"Classification");
            write(costumes,"a.ini","[TextureOverrideOutfit]\nhash = 83a9116d\n[TextureOverrideBase]\nhash = 33a92492\n");
            ModTargets.refresh(costumes,assets);
            ModTargets.Labels labels=ModTargets.read(costumes);
            require(labels.automatic.size()==1&&labels.automatic.iterator().next().outfit.isEmpty(),"auto classification inferred an outfit");
            String prefab=Outfits.current().byPc("ShenheFrostFlower").prefab;
            ModTargets.setManual(costumes,10000063,prefab);
            ModTargets.refresh(costumes,assets);
            require(prefab.equals(ModTargets.read(costumes).manual.outfit),"refresh lost the manual outfit");
            write(costumes,ModTargets.FILE,"{\"automatic\":[{\"id\":10000063,\"kind\":\"角色\",\"outfit\":\""+prefab+"\"}]}");
            require(ModTargets.read(costumes).automatic.iterator().next().outfit.isEmpty(),"legacy label still suggested a skin");
            String original=ModLibrary.signature(mod);
            ModTargets.refresh(mod,assets);
            ModTargets.setManual(mod,10000003,"");
            require(ModTargets.read(mod).manual.id==10000003&&original.equals(ModLibrary.signature(mod)),
                "manual category changed the conversion signature");

            File source=GimiPatternsTest.mod(root,"Unlabelled GPU model",GimiPatternsTest.ini("global $creditinfo = 0\n","","",""));
            File emptyBones=new File(root,"no-skeleton-library"),models=new File(root,"models");
            ModelConverter.TextureDecoder decoder=bytes->new byte[]{1,0,0,0,1,0,0,0,1,2,3,-1};
            for(int mode=0;mode<4;mode++){
                String base=GimiPatternsTest.ini("global $creditinfo = 0\n","","","")
                    .replace("handling = skip\ndrawindexed = auto",mode==1?"":"handling = skip")
                    .replace("ib = ResourceCitlaliHeadIB","ib = ResourceCitlaliHeadIB\ndrawindexed = auto")
                    .replace("ib = ResourceCitlaliBodyIB","ib = ResourceCitlaliBodyIB\ndrawindexed = auto");
                String extra="\n[TextureOverrideHidden]\nhash = "+(mode==2?"55555555":"44444444")+"\nmatch_first_index = 6\n"
                    +(mode==3?"if $creditinfo == 0\nib = null\nendif\n":"ib = null\n");
                File fixture=GimiPatternsTest.mod(root,"HiddenRange"+mode,base+extra);
                File converted=Importer.convertAuto(fixture,models,emptyBones,decoder,new StringBuilder(),false).model;
                Map<String,Object> doc=Json.obj(Json.read(new File(converted,"model.json"),4L<<20),"model");
                Map<String,Object> logic=Json.obj(doc.get("logic"),"logic");
                boolean registered=Json.obj(logic.get("fields"),"fields").containsKey("Hidden");
                require(registered==(mode!=2),"unexpected input range, mode="+mode);
                for(Object variant:Json.arr(logic.get("variants"),"variants",1,256)){
                    Object state=Json.obj(Json.obj(variant,"variant").get("draws"),"draws").get("Hidden");
                    require(Objects.equals(state,mode==2?null:mode==1?"original":"hidden"),"skip decision, mode="+mode);
                }
                int routes=0;
                for(Object part:Json.arr(doc.get("parts"),"parts",1,64))
                    for(Object rule:Json.arr(Json.obj(part,"part").get("sourceDraws"),"rules",1,64))
                        if(Double.valueOf(6).equals(Json.obj(rule,"rule").get("first")))routes++;
                require(routes==(mode==2?0:1),"input slot count, mode="+mode);
            }
            Importer.Result result=Importer.convertAuto(source,models,emptyBones,decoder,new StringBuilder(),false);
            ModelManifest manifest=ModelManifest.read(result.model);
            require(manifest.character()==0&&manifest.names.isEmpty(),"direct model inherited a character identity");
            require(!emptyBones.exists(),"direct model required a skeleton directory");
            File stockBones=GimiPatternsTest.bones(root);
            ModelConverter.Options stockOptions=new ModelConverter.Options().variants(true).fallback("Body");
            stockOptions.indexedVulkan=true;
            File stock=ModelConverter.convert(source,stockBones,new File(models,"stock"),10000107,stockOptions,decoder,new StringBuilder());
            require(streams(stock).equals(streams(result.model)),
                "the same valid geometry with and without skeleton data differs");

            byte[] packed=Files.readAllBytes(new File(result.model,"model.bin").toPath());
            ModTargets.setManual(source,10000003,"");
            Importer.Result relabelled=Importer.convertAuto(source,models,emptyBones,decoder,new StringBuilder(),false);
            require(Arrays.equals(packed,Files.readAllBytes(new File(relabelled.model,"model.bin").toPath())),
                "manual classification altered Vulkan geometry");

            File library=new File(root,"android/data/library");
            File nestedMod=new File(library,"Aliased import (2)");
            File nestedIni=new File(nestedMod,"Merged");
            Importer.copy(source,nestedIni,0);
            File aliasedLibrary=new File(root,"user-library");
            Files.createSymbolicLink(aliasedLibrary.toPath(),library.toPath());
            File archivedIni=new File(nestedIni,"Citlali.ini");
            String layout=new String(Files.readAllBytes(archivedIni.toPath()),StandardCharsets.UTF_8)
                .replace("filename = CitlaliPosition.buf","filename = .\\CitlaliPosition.buf");
            write(nestedIni,archivedIni.getName(),layout);
            File aliasMod=new File(aliasedLibrary,nestedMod.getName());
            // Simulate two distinct mount names that survive canonicalization on Android.
            require("Merged/Citlali.ini".equals(ModConfig.relativeInside(aliasMod,archivedIni)),
                "same directory through another mount lost the nested INI path");
            require("".equals(ModConfig.relativeInside(aliasMod,nestedMod)),
                "the MOD root through another mount was not recognized");
            require(ModConfig.relativeInside(aliasMod,new File(library,"OutsidePosition.buf"))==null,
                "a sibling of the MOD was accepted through an alias");
            File aliasedOutput=Importer.convertAuto(aliasMod,models,emptyBones,decoder,new StringBuilder(),false).model;
            require(streams(aliasedOutput).equals(streams(result.model)),"aliased root changed nested geometry paths");
            Files.copy(new File(nestedIni,"CitlaliPosition.buf").toPath(),new File(library,"OutsidePosition.buf").toPath());
            write(nestedIni,archivedIni.getName(),layout.replace(".\\CitlaliPosition.buf","..\\..\\OutsidePosition.buf"));
            try {
                Importer.convertAuto(aliasMod,models,emptyBones,decoder,new StringBuilder(),false);
                throw new AssertionError("accepted a resource outside the aliased MOD root");
            } catch(IllegalArgumentException expected) {
                require(expected.getMessage().contains("资源超出 MOD 目录"),expected.toString());
            }
            File escape=new File(nestedIni,"Redirect.buf");
            Files.createSymbolicLink(escape.toPath(),new File(library,"OutsidePosition.buf").toPath());
            write(nestedIni,archivedIni.getName(),layout.replace(".\\CitlaliPosition.buf","redirect.buf"));
            try {
                Importer.convertAuto(aliasMod,models,emptyBones,decoder,new StringBuilder(),false);
                throw new AssertionError("case-insensitive lookup accepted an external symlink");
            } catch(IllegalArgumentException expected) {
                require(expected.getMessage().contains("资源超出 MOD 目录"),expected.toString());
            }
            Files.delete(escape.toPath());
            Files.delete(aliasedLibrary.toPath());

            File combined=new File(root,"Combined collection");
            Files.createDirectories(combined.toPath());
            Importer.copy(source,new File(combined,"base"),0);
            Importer.copy(source,new File(combined,"another"),0);
            File second=ModConfig.geometryInis(new File(combined,"another")).get(0);
            String body=new String(Files.readAllBytes(second.toPath()),StandardCharsets.UTF_8);
            body=body.replaceAll("(?m)(hash\\s*=\\s*)([0-9a-fA-F]{8})", "$1b$2").replaceAll("(?m)(hash\\s*=\\s*)(b[0-9a-fA-F]{7})[0-9a-fA-F]", "$1$2");
            Files.write(second.toPath(),body.getBytes(StandardCharsets.UTF_8));
            File combinedOutput=Importer.convertAuto(combined,models,emptyBones,decoder,new StringBuilder(),false).model;
            require(ModelManifest.bundleParts(combinedOutput).size()==2,"converted two meshes as separate MODs");
            require(Importer.list(root,models).stream().filter(m->m.name.equals(combined.getName())).count()==1,
                "the collection does not have one stable App identity");
            for(File part:ModelManifest.bundleParts(combinedOutput)){
                Map<String,Object> json=Json.obj(Json.read(new File(part,"model.json"),4L<<20),"model");
                Map<String,Object> logic=Json.obj(json.get("logic"),"logic");
                require(Json.arr(logic.get("files"),"files",2,2).size()==2,"original INI scope was split");
            }

            File palettes=new File(root,"recorded-palettes");
            write(palettes,"device-hashes.json",Json.write(Json.of("meshes",Arrays.asList(
                Json.of("ib","44444444","bones",2),Json.of("ib","b4444444","bones",2)))));
            File paletteRoot=new File(palettes,"skeletons");
            try(ModelConverter.BoneReview review=new ModelConverter.BoneReview()){
                Importer.convertAuto(combined,models,paletteRoot,decoder,new StringBuilder(),false,review);
                require(!review.needsConfirmation(),"ordinary bundle should publish without a warning");
            }
            File manifestFile=new File(combinedOutput,ModelManifest.BUNDLE);
            byte[] previous=Files.readAllBytes(manifestFile.toPath());
            for(String folder:Arrays.asList("base","another")){
                File blendFile=new File(combined,folder+"/CitlaliBlend.buf");
                java.nio.ByteBuffer blend=java.nio.ByteBuffer.wrap(Files.readAllBytes(blendFile.toPath()))
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                blend.putFloat(4,.25f).putInt(20,12);
                Files.write(blendFile.toPath(),blend.array());
            }
            try(ModelConverter.BoneReview review=new ModelConverter.BoneReview()){
                Importer.convertAuto(combined,models,paletteRoot,decoder,new StringBuilder(),false,review);
                require(review.needsConfirmation()&&review.ignoredLinks()==2,"bundle needs one combined review");
                require(Arrays.equals(previous,Files.readAllBytes(manifestFile.toPath())),"bundle changed before approval");
                review.accept();
                require(!Arrays.equals(previous,Files.readAllBytes(manifestFile.toPath())),"accepted bundle not installed");
                require(ModelManifest.bundleParts(combinedOutput).size()==2,"lost a bundle member");
            }

            File malformed=new File(root,"Section boundary");
            write(malformed,"mixed.ini","[TextureOverrideMesh]\nhash = 12121212\n[Broken\nhash = 32323232\n");
            ModelConverter.Ini parsed=new ModelConverter.Ini(malformed,new File(malformed,"mixed.ini"));
            require(parsed.section("TextureOverrideMesh").lines.equals(Collections.singletonList("hash = 12121212")),
                "broken header changed the preceding hash");

            // A controller owns an absolute selector shared by independent mesh files.
            File switched=new File(root,"Switched models");
            write(switched,"controller.ini","namespace = Menu\\Current\n[Constants]\nglobal persist $choice = -1\n"+
                "[KeyChoose]\nkey = x\ntype = cycle\n$choice = 2,7\n");
            for(int value:new int[]{2,7}){
                String guard="if $\\Menu\\Current\\choice == "+value+"\n";
                StringBuilder guarded=new StringBuilder();
                boolean inside=false;
                for(String line:GimiPatternsTest.ini("","","","").split("\n")){
                    if(inside&&line.startsWith("[")){guarded.append("endif\n");inside=false;}
                    guarded.append(line).append('\n');
                    if(line.startsWith("hash = ")){guarded.append(guard);inside=true;}
                }
                String otherMesh=guarded.substring(guarded.indexOf("[TextureOverride"))
                    .replace("Citlali","Accessory").replace("11111111","11111112").replace("22222222","22222223")
                    .replace("33333333","33333334").replace("44444444","44444445");
                File folder=GimiPatternsTest.mod(switched,"part"+value,guarded+"\n"+otherMesh);
                for(File asset:folder.listFiles())if(!asset.getName().endsWith(".ini"))
                    Files.copy(asset.toPath(),new File(folder,asset.getName().replace("Citlali","Accessory")).toPath());
            }
            require(Importer.schemes(switched).isEmpty(),"linked geometry branches offered as exclusive conversion schemes");
            File selectedOutput=Importer.convertAuto(switched,models,emptyBones,decoder,new StringBuilder(),false).model;
            Set<Integer> enabled=new HashSet<>();
            for(File child:ModelManifest.bundleParts(selectedOutput)){
                Map<String,Object> manifestPart=Json.obj(Json.read(new File(child,"model.json"),4L<<20),"model");
                Map<String,Object> logic=Json.obj(manifestPart.get("logic"),"logic");
                Map<String,Object> selector=Json.obj(logic.get("geometrySelector"),"selector");
                require("$\\menu\\current\\choice".equals(selector.get("variable")),"qualified reference truncated");
                enabled.add(((Number)selector.get("value")).intValue());
                Set<String> inputs=new HashSet<>();
                for(Object rawPass:Json.arr(logic.get("passes"),"passes",1,32)){
                    Map<String,Object> bindings=Json.obj(Json.obj(rawPass,"pass").get("bindings"),"bindings");
                    if(!bindings.containsKey("ib"))inputs.add(bindings.get("vb0")+":"+bindings.get("vb1"));
                }
                require(inputs.equals(new HashSet<>(Arrays.asList("11111111:22222222","11111112:22222223"))),
                    "mixed independent skin sources "+inputs);
                require(Json.arr(logic.get("files"),"files",3,3).size()==3,"lost controller or sibling INI");
            }
            require(enabled.equals(new HashSet<>(Arrays.asList(2,7))),"wrong gated models "+enabled);
            require(new ModelConverter.Expr("$\\Menu\\Current\\choice == 7",
                Collections.singletonMap("$\\menu\\current\\choice",7)).eval()==1,"qualified expression");
            try{
                new ModelConverter.Expr("$\\missing\\choice",Collections.emptyMap()).eval();
                throw new AssertionError("undefined reference silently accepted");
            }catch(IllegalArgumentException expected){
                require(expected.getMessage().contains("$\\missing\\choice"),expected.toString());
            }

            File uiCollection=new File(root,"Texture and profile");
            write(uiCollection,"Texture.ini","[TextureOverrideDiffuse]\nhash = 1d1a05b8\nthis = ResourceDiffuse\n[ResourceDiffuse]\nfilename = Diffuse.png\n");
            write(uiCollection,"Profile.ini","[ShaderOverrideAvatar]\nhash = 683a3517523f9dee\nps-t0 = ResourceAvatar\n[ResourceAvatar]\nfilename = Avatar.png\n");
            byte[] png=java.nio.ByteBuffer.allocate(20).putLong(0x89504e470d0a1a0aL).putInt(0).putInt(0x49444154).putInt(0).array();
            Files.write(new File(uiCollection,"Diffuse.png").toPath(),png);
            Files.write(new File(uiCollection,"Avatar.png").toPath(),png);
            File uiOutput=Importer.convertAuto(uiCollection,models,emptyBones,decoder,new StringBuilder(),false).model;
            List<File> uiParts=ModelManifest.bundleParts(uiOutput);
            require(uiParts.size()==2&&TextureMod.is(uiParts.get(0))&&LoadingImages.Profile.is(uiParts.get(1)),
                "independent texture and dedicated UI were not retained together");

            float[] weights={1.0f,1.0e-8f,0f,0f};
            ModelConverter.validateIndexedWeights(weights);
            require(weights[0]==1.0f&&weights[1]==1.0e-8f,"positive author weight was rewritten");
            try {
                ModelConverter.validateIndexedWeights(new float[]{1f,Float.NaN,0f,0f});
                throw new AssertionError("non-finite author weight accepted");
            } catch(IllegalArgumentException expected) {}
            System.out.println("Direct import: role-free geometry equals full skeleton conversion, one identity for multiple active INIs, manual labels leave blob bytes intact");
        } finally { ModelConverter.remove(root); }
    }
}
