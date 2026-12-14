package com.gibox.tool;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.*;

public final class ConversionIndexTest {
    private static void ok(boolean pass, String reason) { if (!pass) throw new AssertionError(reason); }
    public static void main(String[] args) throws Exception {
        File base = Files.createTempDirectory("conversion-index").toFile();
        File cache = new File(base,"cache"), bones = new File(base,"skeletons"), source = new File(base,"mod");
        File output = new File(base,"model"), second = new File(base,"client");
        Files.createDirectories(source.toPath()); Files.createDirectories(output.toPath());
        Files.createDirectories(second.toPath()); Files.createDirectories(bones.toPath());
        File ini = new File(source,"mod.ini"), blob = new File(second,"model.bin");
        Files.write(ini.toPath(),new byte[]{1,2});
        List<File> outputs = Arrays.asList(output,second);
        for (File f : outputs) Files.write(new File(f,"model.bin").toPath(),new byte[]{9});
        ConversionIndex index = new ConversionIndex(cache,bones,"app1",true,"auto");
        StringBuilder log = new StringBuilder();
        ConversionIndex.Ticket first = index.inspect(source,10000007,log);
        ok(!first.matches(outputs),"initial miss");
        ModLibrary.setOverride(source,"id","10000007");
        first.save(output,log);
        Files.write(new File(second,"learned.json").toPath(),new byte[]{1});
        ok(index.inspect(source,10000007,log).matches(outputs),"runtime data ignored: " + log);
        ok(!index.inspect(source,10000005,log).matches(outputs),"different target");
        for (ConversionIndex other : Arrays.asList(new ConversionIndex(cache,bones,"app1",true,"4096"),
                new ConversionIndex(cache,bones,"app2",true,"auto"),new ConversionIndex(cache,bones,"app1",false,"auto")))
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
        System.out.println("Conversion index: PASS");
    }
}
