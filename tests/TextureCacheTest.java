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
    private static File sparse(File dir, int key, String suffix, int size, long stamp)throws Exception {
        File file=new File(dir,String.format(Locale.ROOT,"%064x%s",key,suffix));
        try(RandomAccessFile raf=new RandomAccessFile(file,"rw")){raf.setLength((long)size<<20);}
        check(file.setLastModified(stamp),"cache fixture age");
        return file;
    }
    private static void diskTrial(File root)throws Exception {
        final long mib=1L<<20;
        check(TextureDiskStore.limit(0,256*mib,0)==0,"low-space protection");
        check(TextureDiskStore.limit(4096,300*mib,100*mib)==144*mib,"manual cap under pressure");
        check(TextureDiskStore.limit(0,8192*mib,256*mib)==1024*mib,"auto cap");
        check(TextureDiskStore.limit(0,100000*mib,0)==8192*mib,"auto maximum");
        File dir=Files.createDirectory(root.toPath().resolve("disk")).toFile();
        long now=System.currentTimeMillis();
        File expensive=sparse(dir,1,".gpu",64,now-3600000);
        File cold=sparse(dir,2,".rgba",64,now-900000);
        File hot=sparse(dir,3,".rgba",64,now-1200000);
        for(int k=4;k<=9;k++)sparse(dir,k,".rgba",64,now-600000);
        TextureCache.configure(dir,1024);
        check(TextureCache.usage(dir)==576*mib,"legacy files indexed");
        TextureDiskStore.get(dir).touched(hot,hot.length());
        TextureCache.configure(dir,512);
        check(TextureCache.budget(dir)==512*mib&&TextureCache.usage(dir)==512*mib,"budget shrink");
        check(hot.exists()&&!cold.exists()&&expensive.exists(),"GPU priority and recent hit");
        File unrelated=new File(dir,"other.rgba");Files.write(unrelated.toPath(),new byte[]{123});
        check(TextureCache.clear(dir)==512*mib&&TextureCache.usage(dir)==0&&unrelated.isFile(),"safe clear");
        TextureCache.configure(dir,-1);
        AtomicInteger calls=new AtomicInteger();
        TextureCache cache=new TextureCache(dir,data->{calls.incrementAndGet();return pixels(data);},false);
        for(int k=0;k<2;k++)cache.decode(dds(8,2));
        check(calls.get()==2&&TextureCache.budget(dir)==0&&TextureCache.usage(dir)==0,"disabled writes");
        TextureCache.configure(dir,0);
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try {
            List<Future<byte[]>> tasks=new ArrayList<>();
            for(int k=0;k<64;k++){
                final int id=k%16;
                tasks.add(pool.submit(()->cache.decode(dds(id,2))));
            }
            for(int k=0;k<tasks.size();k++)check(Arrays.equals(tasks.get(k).get(),pixels(dds(k%16,2))),"parallel cache values");
        }finally{pool.shutdownNow();}
        check(calls.get()==18&&TextureCache.usage(dir)==16*56,"concurrent coalescing");
        TextureCache.configure(dir,-1);cache.decode(dds(8,2));
        check(calls.get()==19&&TextureCache.usage(dir)==16*56,"disabled reads keep cache");
        TextureCache.configure(dir,512);
        new TextureCache(dir,cache,true).decode(dds(8,2));
        check(TextureCache.clear(dir)==16*56,"replace does not double count");
        TextureCache clearing=new TextureCache(dir,data->{TextureCache.clear(dir);return pixels(data);},false);
        check(Arrays.equals(clearing.decode(dds(9,2)),pixels(dds(9,2)))&&TextureCache.usage(dir)==0,"clear during decode");
        System.out.println("Texture disk store: PASS (auto/manual, pressure, legacy, hot/cold, GPU, concurrent, disabled, clear)");
    }
    private static void directTrial(File root)throws Exception {
        File dir=new File(root,"direct");
        byte[] mip=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(2).putInt(2).putInt(1).putInt(0x12345678).array();
        byte[] compact=ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(2).putInt(2).putInt(1).putInt(0).array();
        byte[] gpu=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4).putInt(4).putInt(1).putInt(1).putInt(9).array();
        class Memory {
            final Map<Long,ByteBuffer> active=new ConcurrentHashMap<>();
            final AtomicInteger ids=new AtomicInteger(),calls=new AtomicInteger();
            long allocate(int length){
                long id=ids.incrementAndGet();
                ByteBuffer pixels=ByteBuffer.allocateDirect(length+8);
                pixels.position(4);pixels.limit(4+length);
                active.put(id,pixels);return id;
            }
            long decode(){
                calls.incrementAndGet();long id=allocate(mip.length);
                active.get(id).duplicate().put(mip);return id;
            }
            void release(long id){check(active.remove(id)!=null,"unexpected double release");}
            void verify(TextureCache cache,int limit,byte[] image)throws Exception {
                long id=cache.directDecode(image,true,1,limit,this::allocate,active::get,this::release,this::decode);
                ByteBuffer pixels=active.get(id);
                check(pixels.position()==4&&pixels.remaining()==mip.length&&pixels.equals(ByteBuffer.wrap(mip)),"handle unchanged");
                release(id);
            }
        }
        Memory memory=new Memory();
        AtomicInteger legacy=new AtomicInteger();
        ModelConverter.TextureDecoder decoder=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] source){legacy.incrementAndGet();return mip;}
            @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                              boolean flip,boolean circle,float aspect,int fit){
                legacy.incrementAndGet();return role==GpuTextures.NORMAL?compact:gpu;
            }
        };
        TextureCache cache=new TextureCache(dir,decoder,false),force=new TextureCache(dir,decoder,true);
        check(cache.underlying()==decoder,"decoder access");
        byte[] input=dds(64,2);
        cache.decodeModel(input,true,1);memory.verify(cache,1024,input);
        check(legacy.get()==1&&memory.calls.get()==0,"array to direct hit");
        File entry=dir.listFiles()[0];
        byte[] bad=Files.readAllBytes(entry.toPath());bad[bad.length-1]^=1;Files.write(entry.toPath(),bad);
        memory.verify(cache,1024,input);
        check(memory.calls.get()==1&&memory.active.isEmpty(),"direct checksum rejection releases handle");
        check(Arrays.equals(mip,cache.decodeModel(input,true,1))&&legacy.get()==1,"direct to array hit");
        memory.verify(force,1024,input);check(memory.calls.get()==2,"direct forced");
        memory.verify(cache,2048,input);memory.verify(cache,2048,input);
        check(memory.calls.get()==3,"limit and kind isolation");
        ModelConverter.TextureDecoder high=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] source){throw new AssertionError("expected material hit");}
            @Override public int modelTextureLimit(){return 2048;}
        };
        check(Arrays.equals(new TextureCache(dir,high,false).decodeMaterial(input,true,1),mip),"direct to 2K material hit");
        check(cache.directDecode(input,true,1,1024,n->0,memory.active::get,memory::release,()->0)==0,"native allocation failure");
        check(cache.directDecode(input,false,1,1024,memory::allocate,memory.active::get,memory::release,()->memory.allocate(36))==0&&memory.active.isEmpty(),"bad direct chain");
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> tasks=new ArrayList<>();
            for(int i=0;i<24;i++)tasks.add(pool.submit(()->{memory.verify(cache,4096,input);return null;}));
            for(Future<Void> task:tasks)task.get();
        }finally{pool.shutdownNow();}
        check(memory.calls.get()==4&&memory.active.isEmpty(),"parallel direct coalescing");
        long id=memory.decode();ByteBuffer pixels=memory.active.get(id);
        check(Arrays.equals(gpu,cache.directEncode(pixels,false,1,GpuTextures.COLOR,()->gpu)),"direct GPU result");
        check(Arrays.equals(gpu,cache.encodeGpu(mip,false,false,1,GpuTextures.COLOR,false,false,0,-1))&&legacy.get()==1,"direct to legacy GPU hit");
        check(cache.encodeGpu(mip,true,false,1,GpuTextures.NORMAL,false,false,0,-1)==compact,"DDS key isolation");
        check(cache.encodeGpu(mip,false,true,1,GpuTextures.NORMAL,false,false,0,-1)==null,"compact fallback");
        check(cache.directEncode(pixels,true,1,GpuTextures.NORMAL,()->{throw new AssertionError("expected sentinel");})==null,"direct fallback hit");
        check(cache.directEncode(pixels,false,1,GpuTextures.NORMAL,()->compact)==null,"direct compact");
        check(cache.encodeGpu(mip,false,false,1,GpuTextures.NORMAL,false,false,0,-1)==null&&legacy.get()==3,"legacy fallback hit");
        check(force.directEncode(pixels,true,1,GpuTextures.NORMAL,()->gpu)==gpu,"force bypass GPU");
        check(cache.directEncode(pixels,true,1,GpuTextures.NORMAL,()->null)!=null,"force refresh GPU");
        check(pixels.position()==4&&pixels.remaining()==mip.length,"GPU position unchanged");
        long used=TextureCache.usage(dir);TextureCache.configure(dir,-1);
        memory.verify(cache,1024,input);memory.verify(cache,1024,dds(75,2));
        check(memory.calls.get()==7&&cache.directEncode(pixels,false,1,GpuTextures.COLOR,()->null)==null&&TextureCache.usage(dir)==used,"direct disabled");
        memory.release(id);
        check(cache.stats().contains("直接缓冲区：命中 25，解码 5，回退 2"),cache.stats());
        TextureCache.configure(dir,0);
        long fresh=cache.directDecode(dds(90,2),true,1,1024,memory::allocate,memory.active::get,memory::release,()->{TextureCache.clear(dir);return memory.decode();});
        memory.release(fresh);
        check(memory.active.isEmpty()&&TextureCache.usage(dir)==0,"direct clear fence");
        System.out.println("Direct DDS cache: PASS (interop, checksum, fallback, concurrent, GPU sentinel, force, disabled, clear)");
    }
    // Optional smoke test with -Xmx32m -XX:MaxDirectMemorySize=96m. A complete
    // 4096-square RGBA mip chain cannot fit in this Java heap, even once.
    private static void largeDirect(File root)throws Exception {
        File dir=new File(root,"large-direct");
        int bytes=(int)GpuTextures.bytes(4096,4096,13,0)+16;
        ByteBuffer nativePixels=ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        byte[] input=dds(99,4096);
        TextureCache cache=new TextureCache(dir,source->{throw new AssertionError("heap decode");},false);
        long a=cache.directDecode(input,false,2,4096,n->0,h->nativePixels,h->{throw new AssertionError();},()->{
            nativePixels.putInt(0,4096).putInt(4,4096).putInt(8,13).putInt(12,2).putInt(bytes-4,761);
            return 1;
        });
        check(a==1&&TextureCache.usage(dir)==bytes+32L,"4K direct chain stored");
        nativePixels.putInt(bytes-4,0);
        long b=cache.directDecode(input,false,2,4096,n->n==bytes?2:0,h->nativePixels,h->{throw new AssertionError();},()->0);
        check(b==2&&nativePixels.getInt(bytes-4)==761&&nativePixels.position()==0,"4K direct hit");
        check(cache.directEncode(nativePixels,false,2,GpuTextures.COLOR,()->null)==null,"4K direct GPU hash");
        check(TextureCache.clear(dir)==bytes+32L,"4K cleanup");
        System.out.println("Direct DDS low heap: PASS ("+bytes+"-byte chain, heap="+Runtime.getRuntime().maxMemory()+")");
    }
    private static void pipelineTrial(File root)throws Exception {
        long mib=1L<<20;
        check(ModelConverter.textureBudget(15*mib)==0,"reserve under pressure");
        check(ModelConverter.textureBudget(160*mib)==136*mib,"available heap less reserve");
        check(ModelConverter.textureBudget(512*mib)==448*mib,"large heap scaling");
        check(ModelConverter.geometryBudget(256*mib,256*mib)==160*mib,"geometry raised");
        check(ModelConverter.geometryBudget(512*mib,512*mib)==320*mib,"geometry not capped at 160");
        check(ModelConverter.geometryBudget(256*mib,64*mib)==128*mib,"old geometry compatibility floor");
        List<Integer> encoded=Collections.synchronizedList(new ArrayList<>());
        List<ModelConverter.TextureJob> batch=new ArrayList<>();
        ByteArrayOutputStream expected=new ByteArrayOutputStream();
        for(int i=1;i<=7;i++){
            File file=new File(root,"pipe"+i+".dds");
            byte[] d=dds(i,i==4?8192:2);Files.write(file.toPath(),d);
            batch.add(new ModelConverter.TextureJob(file,false,2048,false));
            expected.write(pixels(d),8,16);
        }
        ModelConverter.TextureDecoder raw=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] data){return pixels(data);}
            @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                    boolean flip,boolean circle,float aspect,int fit){
                int id=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(16)/100;
                encoded.add(id);
                return null;
            }
        };
        File blob=new File(root,"pipeline");StringBuilder log=new StringBuilder();
        TextureCache decoder=new TextureCache(new File(root,"pipeline-cache"),raw,true);
        try(ModelConverter.BlobWriter out=new ModelConverter.BlobWriter(blob)){
            ModelConverter.writeTextures(batch,decoder,out,log);
        }
        check(Arrays.equals(Files.readAllBytes(blob.toPath()),expected.toByteArray()),"stable pipeline bytes");
        check(encoded.equals(Arrays.asList(1,2,3,4,5,6,7)),"material order for all encodes");
        check(log.toString().contains("贴图调度")&&log.toString().contains("串行原因"),"scheduling telemetry");
        if(Runtime.getRuntime().availableProcessors()>1)
            check(log.toString().contains("超限或未知 2"),"oversize blocks adjacent pairs");
        TextureCache broken=new TextureCache(new File(root,"broken"),data->{
            if(data[127]==2)throw new IOException("decode failed");
            return pixels(data);
        },true);
        try(ModelConverter.BlobWriter out=new ModelConverter.BlobWriter(new File(root,"failed"))){
            ModelConverter.writeTextures(batch,broken,out,log);
            throw new AssertionError("decode exception lost");
        }catch(IOException e){check(e.getMessage().equals("decode failed"),"original decode failure");}
        System.out.println("Texture scheduling and ordered encoding: PASS "+log.toString().trim());
    }
    public static void main(String[] args)throws Exception {
        File root=Files.createTempDirectory("texture-cache-test").toFile();
        if(args.length>0&&args[0].equals("direct4k")){largeDirect(root);return;}
        diskTrial(root);
        directTrial(root);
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
        // Seed a checksum-valid v2 encode entry. Decoder and BC keys stay at v2.
        java.security.MessageDigest sha=java.security.MessageDigest.getInstance("SHA-256");
        sha.update(ByteBuffer.allocate(40).putInt(2).putInt(4).putInt(1).putInt(0).putInt(2)
            .putInt(GpuTextures.COLOR).putInt(0).putInt(0).putInt(0).putInt(-1).array());
        byte[] oldKey=sha.digest(a),oldPayload=ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4).putInt(4).putInt(1).putInt(2).putInt(9).array();
        StringBuilder oldName=new StringBuilder();
        for(byte value:oldKey)oldName.append(String.format(Locale.ROOT,"%02x",value));
        sha.update(oldKey);
        Files.createDirectories(gpuDir.toPath());
        Files.write(new File(gpuDir,oldName+".gpu").toPath(),ByteBuffer.allocate(68).put(sha.digest(oldPayload)).put(oldPayload).array());
        byte[] encoded=gpuCache.encodeGpu(a,true,false,2,GpuTextures.COLOR,false,false,0f,-1);
        check(!Arrays.equals(encoded,oldPayload),"old GPU decision bypassed");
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
        // Native compact returns are valid only for untransformed model mip inputs.
        AtomicInteger compactCalls=new AtomicInteger();
        byte[] compact=ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4).putInt(4).putInt(1).putInt(2).putInt(0).array();
        byte[] full=Arrays.copyOf(compact,84);full[83]=42;
        byte[] png=ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN).putInt(4).putInt(4).array();
        ModelConverter.TextureDecoder compactRaw=new ModelConverter.TextureDecoder(){
            @Override public byte[] decode(byte[] data){return data;}
            @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                              boolean flip,boolean circle,float aspect,int fit){
                compactCalls.incrementAndGet();
                return data==mipInput&&!flip?compact:full;
            }
        };
        File compactDir=new File(root,"compact");
        TextureCache compactCache=new TextureCache(compactDir,compactRaw,false);
        for(int i=0;i<2;i++){
            check(compactCache.encodeGpu(mipInput,false,false,2,0,false,false,0,-1)==null,"compact model return");
            check(Arrays.equals(full,compactCache.encodeGpu(png,false,false,2,0,false,false,0,-1)),"raw png RGBA retained");
            check(Arrays.equals(full,compactCache.encodeGpu(a,true,false,2,0,false,false,0,-1)),"raw DDS RGBA retained");
            check(Arrays.equals(full,compactCache.encodeGpu(mipInput,false,false,2,0,true,false,0,-1)),"transformed RGBA retained");
        }
        check(compactCalls.get()==4&&compactCache.stats().contains("GPU 缓存命中 4（含模型回退 1）")&&
            compactCache.stats().contains("产出 ASTC 0，RGBA 4"),"cache hits and actual payloads counted separately");
        check(gpuCache.stats().contains("产出 ASTC 5，RGBA 0，无结果 1")&&gpuCache.stats().contains("打包成功/调用 2/3"),"BC and ASTC counters");
        File fa=new File(root,"a.dds"),fb=new File(root,"b.dds"),fc=new File(root,"huge.dds");
        Files.write(fa.toPath(),a);Files.write(fb.toPath(),b);Files.write(fc.toPath(),dds(3,8192));
        check(cache.astcQuality()==1,"balanced by default");
        File qualityDir=new File(root,"quality");
        AtomicInteger variants=new AtomicInteger(),transforms=new AtomicInteger(),decodes=new AtomicInteger(),packs=new AtomicInteger();
        for(int pass=0;pass<2;++pass)for(int quality=0;quality<=3;++quality){
            final int mode=quality;
            TextureCache q=new TextureCache(qualityDir,new ModelConverter.TextureDecoder(){
                @Override public int astcQuality(){return mode;}
                @Override public byte[] decode(byte[] data){decodes.incrementAndGet();return pixels(data);}
                @Override public byte[] packDdsBlocks(byte[] data){packs.incrementAndGet();return packed;}
                @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                                  boolean flip,boolean circle,float aspect,int fit){
                    if(fit>=0){
                        check(mode==3&&flip&&circle&&aspect==1&&data==png,"disabled ASTC preserves ordinary transform input");
                        transforms.incrementAndGet();return full;
                    }
                    variants.incrementAndGet();
                    return mode==0||mode==3 ? compact : encoded;
                }
            },false);
            check(q.astcQuality()==mode,"forwarded quality");
            check(Arrays.equals(q.decode(a),pixels(a))&&Arrays.equals(q.packDdsBlocks(a),packed),"quality-independent inputs");
            byte[] output=q.encodeGpu(mipInput,false,false,2,GpuTextures.COLOR,false,false,0,-1);
            check((output==null)==(mode==0||mode==3),"quality-specific ASTC and fallback decisions");
            if(mode==3){
                Map<String,Object> row=new HashMap<>();
                GpuTextures.write(root,"ui-off",row,q,a,png,false,2,GpuTextures.UI,true,true,1,false);
                check(((List<?>)row.get("gpu")).size()==3,"RGBA fit variants retained");
                GpuTextures.writeModel(root,"m-off",new HashMap<>(),q,a,false,png,8,4,4,1,2,false,GpuTextures.NORMAL,false);
            }
        }
        check(variants.get()==4&&transforms.get()==3&&decodes.get()==1&&packs.get()==1,"quality keys, model bypass, shared RGBA and BC cache");
        ModelConverter.TextureJob deferred=new ModelConverter.TextureJob(fa,false,1024,false);
        File deferredBlob=new File(root,"deferred");
        Callable<Void> finish;
        try(ModelConverter.BlobWriter out=new ModelConverter.BlobWriter(deferredBlob)){
            out.put(new byte[]{7});
            finish=deferred.prepareWrite(new byte[][]{a,mips},out,new ModelConverter.TextureDecoder(){
                @Override public byte[] decode(byte[] data){return data;}
                @Override public byte[] encodeGpu(byte[] data,boolean dds,boolean linear,int color,int role,
                                                  boolean flip,boolean circle,float aspect,int fit){
                    check(data==mips,"native mip chain reused without repacking");
                    return null;
                }
            });
            check(deferred.pixelBytes==20&&out.size==36&&deferred.view.isEmpty(),"prepare writes only aligned pixels");
        }
        finish.call();
        check(deferred.view.get("data").equals(Arrays.asList(16L,20L))&&
            Arrays.equals(Arrays.copyOfRange(Files.readAllBytes(deferredBlob.toPath()),16,36),Arrays.copyOfRange(mips,16,36)),
            "deferred view and header-free bytes");
        ModelConverter.TextureJob j1=new ModelConverter.TextureJob(fa,true,1024,false);
        ModelConverter.TextureJob j2=new ModelConverter.TextureJob(fb,false,1024,false);
        ModelConverter.TextureJob huge=new ModelConverter.TextureJob(fc,false,1024,false);
        check(huge.cost()>(256L<<20),"large source cannot run in parallel");
        File fourK=new File(root,"4k.dds");
        Files.write(fourK.toPath(),dds(4,4096));
        try(RandomAccessFile data=new RandomAccessFile(fourK,"rw")){data.setLength((16L<<20)+128);}
        long reduced=new ModelConverter.TextureJob(fourK,true,2048,false).cost();
        check(reduced*2<(192L<<20)&&reduced>(64L<<20),"bounded 4K to 2K pair");
        long pair=reduced+new ModelConverter.TextureJob(fourK,true,2048,false).cost(true);
        check(pair<ModelConverter.textureBudget(144L<<20)&&pair>ModelConverter.textureBudget(128L<<20),"2K pair budget crossover");
        ModelConverter.TextureJob fullSize=new ModelConverter.TextureJob(fourK,true,4096,false);
        check(fullSize.cost()+fullSize.cost(true)>ModelConverter.textureBudget(256L<<20),"two full 4K chains serialize on a 256 MiB heap");
        pipelineTrial(root);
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
