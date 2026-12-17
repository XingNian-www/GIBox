package com.gibox.tool;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.*;

public final class ConversionIndexTest {
    private static void ok(boolean pass, String reason) { if (!pass) throw new AssertionError(reason); }
    public static void main(String[] args) throws Exception {
        ok(Control.astcQuality(new org.json.JSONObject())==1,"balanced if unset");
        for(final int mode : new int[]{-1,0,1,2,3,4}) {
            org.json.JSONObject control = new org.json.JSONObject(){
                @Override public int optInt(String key,int fallback){return key.equals("astcQuality") ? mode : fallback;}
            };
            ok(Control.astcQuality(control)==(mode>=0&&mode<=3?mode:1),"ASTC preference " + mode);
        }
        java.lang.reflect.Method encode = NativeBridge.class.getDeclaredMethod("encodeGpuTexture",byte[].class,
            boolean.class,boolean.class,int.class,int.class,boolean.class,boolean.class,float.class,int.class,int.class);
        ok(java.lang.reflect.Modifier.isNative(encode.getModifiers())&&encode.getReturnType()==byte[].class,"quality JNI ABI");
        File base = Files.createTempDirectory("conversion-index").toFile();
        File cache = new File(base,"cache"), bones = new File(base,"skeletons"), source = new File(base,"mod");
        File output = new File(base,"model"), second = new File(base,"client");
        Files.createDirectories(source.toPath()); Files.createDirectories(output.toPath());
        Files.createDirectories(second.toPath()); Files.createDirectories(bones.toPath());
        File ini = new File(source,"mod.ini"), blob = new File(second,"model.bin");
        Files.write(ini.toPath(),new byte[]{1,2});
        List<File> outputs = Arrays.asList(output,second);
        for (File f : outputs) Files.write(new File(f,"model.bin").toPath(),new byte[]{9});
        ConversionIndex index = new ConversionIndex(cache,bones,"app1",true,"auto",GpuTextures.BALANCED);
        StringBuilder log = new StringBuilder();
        ConversionIndex.Ticket auto = index.inspect(source,0,log);
        auto.save(output,log);
        ok(index.inspect(source,0,log).matches(outputs),"automatic package without id");
        // UI categorization metadata (.gibox-targets.json) must not invalidate conversion receipts.
        Files.write(new File(source,ModTargets.FILE).toPath(),"{\"version\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ok(index.inspect(source,0,log).matches(outputs),"targets metadata ignored");
        ModLibrary.setOverride(source,"id","0");
        ok(!index.inspect(source,0,log).matches(outputs),"explicit zero must differ from no override");
        ModLibrary.setOverride(source,"id",null);
        for (String library : Arrays.asList("Libraries", BundledLibraries.DIR, ".vulkan-libraries")) {
            index.inspect(source,0,log).save(output,log);
            File root = new File(base,library);
            Files.createDirectories(root.toPath());
            Files.write(new File(root,"shader.ini").toPath(),new byte[]{5});
            ok(!index.inspect(source,0,log).matches(outputs),"library added: "+library);
        }
        File managedSource = new File(Control.mods(base), "auto");
        Files.createDirectories(managedSource.toPath());
        index.inspect(managedSource,0,log).save(output,log);
        ok(index.inspect(managedSource,0,log).matches(outputs),"managed initial hit");
        File managed = new ExternalLibraries(base).sources();
        Files.createDirectories(managed.toPath());
        Files.write(new File(managed,"shader.ini").toPath(),new byte[]{5});
        ok(!index.inspect(managedSource,0,log).matches(outputs),"managed library added");
        ConversionIndex.Ticket first = index.inspect(source,10000007,log);
        ok(!first.matches(outputs),"initial miss");
        ModLibrary.setOverride(source,"id","10000007");
        first.save(output,log);
        Files.write(new File(second,"learned.json").toPath(),new byte[]{1});
        ok(index.inspect(source,10000007,log).matches(outputs),"runtime data ignored: " + log);
        ok(!index.inspect(source,10000005,log).matches(outputs),"different target");
        for (int quality = 0; quality <= 3; ++quality) {
            ConversionIndex other = new ConversionIndex(cache,bones,"app1",true,"auto",quality);
            ok(other.inspect(source,10000007,log).matches(outputs) == (quality == 1),"ASTC quality receipt " + quality);
        }
        for (ConversionIndex other : Arrays.asList(new ConversionIndex(cache,bones,"app1",true,"4096",GpuTextures.BALANCED),
                new ConversionIndex(cache,bones,"app2",true,"auto",GpuTextures.BALANCED),new ConversionIndex(cache,bones,"app1",false,"auto",GpuTextures.BALANCED)))
            ok(!other.inspect(source,10000007,log).matches(outputs),"changed converter, settings or resolution");
        Files.write(blob.toPath(),new byte[]{8});
        ok(!first.matches(outputs),"damaged remote output");
        Files.write(blob.toPath(),new byte[]{9});
        FileTime original = Files.getLastModifiedTime(ini.toPath());
        Files.write(ini.toPath(),new byte[]{2,1}); Files.setLastModifiedTime(ini.toPath(),original);
        ok(!index.inspect(source,10000007,log).matches(outputs),"same size/time input edit");
        Files.write(ini.toPath(),new byte[]{1,2});
        ok(index.inspect(source,10000007,log).matches(outputs),"original input restored");
        Files.write(new File(bones,"skeleton.json").toPath(),new byte[]{3});
        ok(!index.inspect(source,10000007,log).matches(outputs),"new bones");
        ConversionIndex.Ticket next = index.inspect(source,10000007,log);
        next.save(output,log);
        Files.write(new File(base,"hash-map.json").toPath(),new byte[]{4});
        ok(!index.inspect(source,10000007,log).matches(outputs),"new hashes");
        next = index.inspect(source,10000007,log); next.save(output,log);
        ModLibrary.setOverride(source,"outfit","test");
        ok(!index.inspect(source,10000007,log).matches(outputs),"changed outfit");
        fileDigests(new File(base,"digest-test"));
        roundTrip(new File(base,"integration"));
        System.out.println("Conversion index: PASS");
    }

    private static void editKeepingTime(File file, byte marker)throws Exception {
        FileTime time=Files.getLastModifiedTime(file.toPath());
        try(java.io.RandomAccessFile data=new java.io.RandomAccessFile(file,"rw")){
            data.seek(file.length()/2);
            data.write(marker);
        }
        Files.setLastModifiedTime(file.toPath(),time);
    }

    private static void fileDigests(File base)throws Exception {
        File priv=new File(base,"private"), cache=new File(priv,"cache/conversion-index"),
             bones=new File(priv,"files/skeletons"), source=new File(priv,"files/library/Model"),
             out=new File(priv,"files/converted/Model"), external=new File(base,"media/models/Model");
        for(File f:Arrays.asList(bones,source,out,external))Files.createDirectories(f.toPath());
        File buffer=new File(source,"positions.buf"), asset=new File(bones,"bone-map"),
             blob=new File(out,"model.bin"), other=new File(external,"model.bin");
        int bytes=1024*1024;
        for(File file:Arrays.asList(buffer,asset,blob,other))Files.write(file.toPath(),new byte[bytes]);
        // Ensure a committed file is older than the filesystem write tick.
        Thread.sleep(150);
        StringBuilder log=new StringBuilder();
        List<File> outputs=Arrays.asList(out,external);
        ConversionIndex cold=new ConversionIndex(cache,bones,"v",true,"auto",1);
        cold.inspect(source,0,log).save(out,log);
        ConversionIndex hot=new ConversionIndex(cache,bones,"v",true,"auto",1);
        ConversionIndex.Ticket ticket=hot.inspect(source,0,log);
        ok(ticket.matches(outputs),"stable cross-process cache hit: "+log);
        ok(hot.bytesRead>=bytes,"external output must be read in full");
        File digests=new File(cache,"file-digests-v1");
        if(digests.isFile()){
            ok(hot.bytesReused>=bytes,"reuse a private digest across batches");
            ok(digests.length()<=4096*64+32,"bounded cache");
            System.out.println("Digest hit: read="+hot.bytesRead+" reused="+hot.bytesReused);
            editKeepingTime(digests,(byte)(Files.readAllBytes(digests.toPath())[(int)digests.length()/2]^1));
            ConversionIndex repair=new ConversionIndex(cache,bones,"v",true,"auto",1);
            ok(repair.inspect(source,0,log).matches(outputs)&&repair.bytesRead>=4L*bytes,"corrupt digest cache rehashed");
            ok(digests.isFile(),"rebuilt digest cache");
        }else ok(hot.bytesRead>=4L*bytes,"untrusted metadata must force a full read");
        File isolated=new File(base,"other/cache/conversion-index");
        ConversionIndex full=new ConversionIndex(isolated,bones,"v",true,"auto",1);
        full.inspect(source,0,log).save(out,log);
        long start=full.bytesRead;
        ok(full.inspect(source,0,log).matches(outputs),"external hit");
        ok(full.bytesRead-start==4L*bytes && full.bytesReused==0,"read external inputs, dependencies and both outputs once");
        editKeepingTime(asset,(byte)4);
        ok(!full.inspect(source,0,log).matches(outputs),"untrusted dependency changed, same length/time");
        editKeepingTime(asset,(byte)0);
        for(File f:Arrays.asList(buffer,asset,blob,other)){
            editKeepingTime(f,(byte)1);
            if(f.equals(blob)||f.equals(other))ok(!ticket.matches(outputs),"output edit after inspection: "+f);
            ok(!hot.inspect(source,0,log).matches(outputs),"same mtime change in batch: "+f);
            ok(!new ConversionIndex(cache,bones,"v",true,"auto",1).inspect(source,0,log).matches(outputs),"same mtime across batches: "+f);
            editKeepingTime(f,(byte)0);
            ok(hot.inspect(source,0,log).matches(outputs),"restore original: "+f);
        }
        File replacement=new File(source,"new.buf");
        Files.write(replacement.toPath(),new byte[bytes]);editKeepingTime(replacement,(byte)8);
        Files.setLastModifiedTime(replacement.toPath(),Files.getLastModifiedTime(buffer.toPath()));
        Files.move(replacement.toPath(),buffer.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        ok(!hot.inspect(source,0,log).matches(outputs),"same timestamp and length replacement");
        for(File f:Objects.requireNonNull(cache.listFiles())){
            ok(f.isFile(),"cache must be flat");
            Files.delete(f.toPath());
        }
        ConversionIndex reset=new ConversionIndex(cache,bones,"v",true,"auto",1);
        ConversionIndex.Ticket first=reset.inspect(source,0,log);
        ok(!first.matches(outputs) && reset.bytesReused==0,"cache clearance invalidates receipts");
        first.save(out,log);
        ok(reset.inspect(source,0,log).matches(outputs),"rebuild after clearing cache");
    }

    private static void roundTrip(File files) throws Exception {
        File mods=Control.mods(files), game=new File(files,"game"), other=new File(files,"other");
        File models=new File(game,"models"), bones=new File(game,"skeletons"), cache=new File(files,"receipts");
        Files.createDirectories(mods.toPath());
        File src=GimiPatternsTest.mod(mods,"Sample",GimiPatternsTest.ini("global $creditinfo = 0\n","","",""));
        Map<String,File> games=new LinkedHashMap<>();games.put("a",game);games.put("b",other);
        SharedMods shared=new SharedMods(files,games);
        shared.initialize("a");
        StringBuilder log=new StringBuilder();
        ModelConverter.TextureDecoder decoder=bytes->new byte[]{1,0,0,0,1,0,0,0,1,2,3,-1};
        ConversionIndex index=new ConversionIndex(cache,bones,"app",false,"1024",GpuTextures.BALANCED);
        ConversionIndex.Ticket ticket=index.inspect(src,0,log);
        Importer.Result result=Importer.convertAuto(src,models,bones,decoder,log,false);
        ok(shared.publish(result.model).isEmpty(),"publish");
        ticket.save(result.model,log);
        shared.prepare("a");
        Importer.Mod mod=Importer.list(mods,models).get(0);
        ok(!mod.outdated && mod.converted,"relisted model");
        List<File> copies=shared.outputs(mod.name);
        ConversionIndex fresh=new ConversionIndex(cache,bones,"app",false,"1024",GpuTextures.BALANCED);
        ok(fresh.inspect(mod.source,0,log).matches(copies),"first smart build: "+log);
        KeyBinds.load(mod.model,mod.source);
        ok(new File(mod.model,KeyBinds.FILE).isFile(),"keyboard refresh");
        ok(fresh.inspect(mod.source,0,log).matches(copies),"smart build after keyboard refresh");
        Files.write(new File(copies.get(2),"morph-input.json").toPath(),new byte[]{1});
        ok(fresh.inspect(mod.source,0,log).matches(copies),"smart build after menu edit");
        Files.write(new File(copies.get(2),"model.bin").toPath(),new byte[]{1});
        ConversionIndex.Ticket repair=fresh.inspect(mod.source,0,log);
        ok("转换产物内容变化".equals(repair.missReason(copies,log)) && log.toString().contains(copies.get(2).getPath()),
                "damaged client must rebuild with diagnostic");
        Importer.Result rebuilt=Importer.reconvert(mod,models,bones,decoder,log,false);
        ok(shared.publish(rebuilt.model).isEmpty(),"republish");
        repair.save(rebuilt.model,log);
        KeyBinds.load(rebuilt.model,mod.source);
        ok(index.inspect(mod.source,0,log).matches(copies),"reuse after rebuild");
    }
}
