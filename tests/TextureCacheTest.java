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
        ModelConverter.TextureDecoder raw=data->{calls.incrementAndGet();return pixels(data);};
        TextureCache cache=new TextureCache(dir,raw,false);
        byte[] first=cache.decode(a);
        first[8]=0; // mutating the returned bytes must not affect subsequent conversions
        check(Arrays.equals(new TextureCache(dir,raw,false).decode(a),pixels(a))&&calls.get()==1,"persistent hit");
        File entry=dir.listFiles()[0];
        byte[] damaged=Files.readAllBytes(entry.toPath());damaged[damaged.length-1]^=1;Files.write(entry.toPath(),damaged);
        check(Arrays.equals(cache.decode(a),pixels(a))&&calls.get()==2,"corrupted bytes rejected");
        Files.write(entry.toPath(),new byte[3]);
        check(Arrays.equals(cache.decode(a),pixels(a))&&calls.get()==3,"truncated bytes rejected");
        ModelConverter.TextureDecoder high=new ModelConverter.TextureDecoder(){
            @Override public int modelTextureLimit(){return 2048;}
            @Override public byte[] decode(byte[] data)throws Exception{return raw.decode(data);}
            @Override public byte[] decodeMaterial(byte[] data,boolean linear,int color){
                calls.incrementAndGet();
                return ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putInt(2).putInt(2).putInt(color).putInt(linear?1:0).array();
            }
        };
        TextureCache highCache=new TextureCache(dir,high,false);
        highCache.decode(a);cache.decode(b);check(calls.get()==5,"key includes resolution and content");
        new TextureCache(dir,raw,true).decode(a);check(calls.get()==6,"force bypasses reads");
        new TextureCache(entry,raw,false).decode(a);check(calls.get()==7,"unusable cache directory ignored");
        byte[] mips=highCache.decodeMaterial(a,true,1);
        check(Arrays.equals(mips,new TextureCache(dir,high,false).decodeMaterial(a,true,1))&&calls.get()==8,"persistent mip chain");
        check(!Arrays.equals(mips,highCache.decodeMaterial(a,false,1))&&calls.get()==9,"linear flag isolated");
        check(!Arrays.equals(mips,highCache.decodeMaterial(a,true,2))&&calls.get()==10,"color space isolated");
        check(Arrays.equals(highCache.decodeModel(a,true,1),pixels(a))&&calls.get()==11,"model and material decoders isolated");
        // GPU texture encoding and DDS block packing must also persist across TextureCache instances.
        AtomicInteger gpuCalls=new AtomicInteger(),packCalls=new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean returnNull=new java.util.concurrent.atomic.AtomicBoolean(false);
        ModelConverter.TextureDecoder gpuRaw=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] data)throws Exception{return raw.decode(data);}
            @Override public byte[] packDdsBlocks(byte[] data){
                packCalls.incrementAndGet();
                if(returnNull.get())return null;
                ByteBuffer out=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(4).putInt(4).putInt(1).putInt(0).putInt(9);
                for(int i=0;i<16;i++)out.put((byte)(data[127]+i));
                return out.array();
            }
            @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                              boolean flip,boolean circle,float aspect,int fit){
                gpuCalls.incrementAndGet();
                if(returnNull.get())return null;
                ByteBuffer out=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(4).putInt(4).putInt(1).putInt(color).putInt(9);
                out.put((byte)(dds?1:0)).put((byte)(linear?1:0)).put((byte)role).put((byte)(flip?1:0))
                   .put((byte)(circle?1:0)).put((byte)fit).putShort((short)Float.floatToIntBits(aspect))
                   .putLong(data[127]);
                return out.array();
            }
        };
        File gpuDir=new File(root,"gpu-cache");
        TextureCache gpuCache=new TextureCache(gpuDir,gpuRaw,false);
        byte[] encoded=gpuCache.encodeGpu(a,true,false,2,GpuTextures.COLOR,false,false,0f,-1);
        check(encoded!=null&&gpuCalls.get()==1,"initial GPU encode");
        check(Arrays.equals(new TextureCache(gpuDir,gpuRaw,false).encodeGpu(a,true,false,2,GpuTextures.COLOR,false,false,-0.0f,-1),encoded)&&gpuCalls.get()==1,"persistent GPU hit");
        check(!Arrays.equals(gpuCache.encodeGpu(a,true,true,2,GpuTextures.COLOR,false,false,0f,-1),encoded)&&gpuCalls.get()==2,"GPU linear flag isolated");
        check(!Arrays.equals(gpuCache.encodeGpu(a,true,false,2,GpuTextures.NORMAL,false,false,0f,-1),encoded)&&gpuCalls.get()==3,"GPU role isolated");
        new TextureCache(gpuDir,gpuRaw,true).encodeGpu(a,true,false,2,GpuTextures.COLOR,false,false,0f,-1);
        check(gpuCalls.get()==4,"force bypasses GPU cache reads");
        File[] gpuFiles=gpuDir.listFiles((p,n)->n.endsWith(".gpu"));
        check(gpuFiles!=null&&gpuFiles.length>=1,"gpu cache files created");
        for(File f:gpuFiles){byte[] bad=Files.readAllBytes(f.toPath());bad[bad.length-1]^=1;Files.write(f.toPath(),bad);}
        check(Arrays.equals(gpuCache.encodeGpu(a,true,false,2,GpuTextures.COLOR,false,false,0f,-1),encoded)&&gpuCalls.get()==5,"corrupted GPU cache rejected");
        byte[] packed=gpuCache.packDdsBlocks(a);
        check(packed!=null&&packCalls.get()==1,"initial packDdsBlocks");
        check(Arrays.equals(new TextureCache(gpuDir,gpuRaw,false).packDdsBlocks(a),packed)&&packCalls.get()==1,"persistent packDdsBlocks hit");
        returnNull.set(true);
        check(gpuCache.encodeGpu(b,true,false,2,GpuTextures.COLOR,false,false,0f,-1)==null&&gpuCalls.get()==6,"null GPU encode not cached");
        check(gpuCache.packDdsBlocks(b)==null&&packCalls.get()==2,"null packDdsBlocks not cached");
        returnNull.set(false);
        check(gpuCache.encodeGpu(b,true,false,2,GpuTextures.COLOR,false,false,0f,-1)!=null&&gpuCalls.get()==7,"subsequent GPU encode succeeds after null");
        check(gpuCache.packDdsBlocks(b)!=null&&packCalls.get()==3,"subsequent packDdsBlocks succeeds after null");
        // Model mip-chain input returning format==0 (uncompressed RGBA fallback) must cache a 20-byte sentinel, not full RGBA.
        AtomicInteger fallbackCalls=new AtomicInteger();
        ModelConverter.TextureDecoder fallbackRaw=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] data)throws Exception{return raw.decode(data);}
            @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                              boolean flip,boolean circle,float aspect,int fit){
                fallbackCalls.incrementAndGet();
                return ByteBuffer.allocate(20+64).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(4).putInt(4).putInt(1).putInt(color).putInt(0).array();
            }
        };
        File fbDir=new File(root,"fb-cache");
        byte[] mipInput=ByteBuffer.allocate(16+64).order(ByteOrder.LITTLE_ENDIAN).putInt(4).putInt(4).putInt(1).putInt(2).array();
        TextureCache fbCache=new TextureCache(fbDir,fallbackRaw,false);
        check(fbCache.encodeGpu(mipInput,false,false,2,GpuTextures.COLOR,false,false,0f,-1)==null&&fallbackCalls.get()==1,"format==0 fallback returns null");
        check(new TextureCache(fbDir,fallbackRaw,false).encodeGpu(mipInput,false,false,2,GpuTextures.COLOR,false,false,0f,-1)==null&&fallbackCalls.get()==1,"format==0 sentinel hit avoids re-encoding");
        File[] fbFiles=fbDir.listFiles((p,n)->n.endsWith(".gpu"));
        check(fbFiles!=null&&fbFiles.length==1&&fbFiles[0].length()==52,"sentinel file is 32B checksum + 20B header");
        File fa=new File(root,"a.dds"),fb=new File(root,"b.dds"),fc=new File(root,"huge.dds");
        Files.write(fa.toPath(),a);Files.write(fb.toPath(),b);Files.write(fc.toPath(),dds(3,8192));
        ModelConverter.TextureJob j1=new ModelConverter.TextureJob(fa,true,1024,false);
        ModelConverter.TextureJob j2=new ModelConverter.TextureJob(fb,false,1024,false);
        ModelConverter.TextureJob huge=new ModelConverter.TextureJob(fc,false,1024,false);
        check(huge.cost()>(256L<<20),"large source cannot run in parallel");
        Runtime rt=Runtime.getRuntime();
        boolean parallel=rt.availableProcessors()>1&&rt.maxMemory()-rt.totalMemory()+rt.freeMemory()>(32L<<20);
        CyclicBarrier barrier=new CyclicBarrier(2);
        TextureCache concurrent=new TextureCache(new File(root,"pair"),data->{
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
