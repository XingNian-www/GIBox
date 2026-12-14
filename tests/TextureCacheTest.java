package com.gibox.tool;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

public final class TextureCacheTest {
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    static byte[] dds(int id,int side){
        byte[] bytes=new byte[128];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0,0x20534444).putInt(12,side).putInt(16,side);
        bytes[127]=(byte)id;return bytes;
    }
    static byte[] pixels(byte[] image){
        ByteBuffer b=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2);
        for(int i=0;i<4;i++)b.putInt(image[127]*100+i);
        return b.array();
    }
    public static void main(String[] args)throws Exception {
        File root=Files.createTempDirectory("texture-cache-test").toFile();
        File dir=new File(root,"cache");
        byte[] a=dds(1,2),b=dds(2,2);
        AtomicInteger calls=new AtomicInteger();
        ModelConverter.SizedTextureDecoder raw=(data,limit)->{calls.incrementAndGet();return pixels(data);};
        TextureCache cache=new TextureCache(dir,raw,false);
        byte[] first=cache.decode(a,1024);
        first[8]=0; // mutating the returned bytes must not affect subsequent conversions
        check(Arrays.equals(new TextureCache(dir,raw,false).decode(a,1024),pixels(a))&&calls.get()==1,"persistent hit");
        File entry=dir.listFiles()[0];
        byte[] damaged=Files.readAllBytes(entry.toPath());damaged[damaged.length-1]^=1;Files.write(entry.toPath(),damaged);
        check(Arrays.equals(cache.decode(a,1024),pixels(a))&&calls.get()==2,"corrupted bytes rejected");
        Files.write(entry.toPath(),new byte[3]);
        check(Arrays.equals(cache.decode(a,1024),pixels(a))&&calls.get()==3,"truncated bytes rejected");
        cache.decode(a,2048);cache.decode(b,1024);check(calls.get()==5,"key includes resolution and content");
        new TextureCache(dir,raw,true).decode(a,1024);check(calls.get()==6,"force bypasses reads");
        new TextureCache(entry,raw,false).decode(a,1024);check(calls.get()==7,"unusable cache directory ignored");
        File fa=new File(root,"a.dds"),fb=new File(root,"b.dds"),fc=new File(root,"huge.dds");
        Files.write(fa.toPath(),a);Files.write(fb.toPath(),b);Files.write(fc.toPath(),dds(3,8192));
        ModelConverter.TextureJob j1=new ModelConverter.TextureJob(fa,true,1024,false);
        ModelConverter.TextureJob j2=new ModelConverter.TextureJob(fb,false,1024,false);
        ModelConverter.TextureJob huge=new ModelConverter.TextureJob(fc,false,1024,false);
        check(huge.cost()>(256L<<20),"large source cannot run in parallel");
        Runtime rt=Runtime.getRuntime();
        boolean parallel=rt.availableProcessors()>1&&rt.maxMemory()-rt.totalMemory()+rt.freeMemory()>(32L<<20);
        CyclicBarrier barrier=new CyclicBarrier(2);
        TextureCache concurrent=new TextureCache(new File(root,"pair"),(data,limit)->{
            if(parallel)barrier.await(5,TimeUnit.SECONDS);
            return pixels(data);
        },false);
        File blob=new File(root,"blob");StringBuilder log=new StringBuilder();
        byte[] expected=ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(102).putInt(103).putInt(100).putInt(101).putInt(200).putInt(201).putInt(202).putInt(203).array();
        CRC32 crc=new CRC32();crc.update(expected);
        try(ModelConverter.BlobWriter out=new ModelConverter.BlobWriter(blob)){
            check(ModelConverter.writeTextures(Arrays.asList(j1,j2),concurrent,out,log)==32,"byte count");
            check(crc.getValue()==out.crc.getValue(),"ordered CRC");
        }
        check(Arrays.equals(expected,Files.readAllBytes(blob.toPath())),"ordered pixels and row flip");
        check(j1.view.get("data").equals(Arrays.asList(0L,16L))&&j2.view.get("data").equals(Arrays.asList(16L,16L)),"views");
        if(parallel)check(log.toString().contains("并行 1 对"),"independent decoding");
        System.out.println("Texture cache, corruption, invalidation, bounded decode and exact RGBA ordering: PASS (parallel="+parallel+")");
    }
}
