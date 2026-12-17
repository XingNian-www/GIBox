package com.gibox.tool;

import java.io.*;
import java.nio.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import static com.gibox.tool.ModelConverter.*;

/** Reserve before decode, keep handles alive through ordered blob writes and release on every exit. */
final class NativeTextureBatch {
    static final long M = 1L<<20;
    private static long reserved;
    private static synchronized boolean claim(long bytes,long cap,long room) {
        if(bytes>Math.min(cap,room)-reserved)return false;
        reserved+=bytes;
        return true;
    }
    private static synchronized void release(long bytes){reserved-=bytes;}
    static boolean supports(List<TextureJob> jobs){
        for(TextureJob j:jobs)if(j.file.getName().toLowerCase(Locale.ROOT).endsWith(".dds"))return true;
        return false;
    }

    static long estimate(TextureJob j)throws IOException {
        long length=j.file.length();
        if(!j.file.getName().toLowerCase(Locale.ROOT).endsWith(".dds")||length<128||length>256*M)return 0;
        byte[] header=new byte[20];
        try(DataInputStream in=new DataInputStream(new FileInputStream(j.file))){in.readFully(header);}
        ByteBuffer h=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int w=h.getInt(16),y=h.getInt(12);
        if(h.getInt(0)!=0x20534444||w<1||y<1||w>8192||y>8192||
                (j.limit!=1024&&j.limit!=2048&&j.limit!=4096))return 0;
        // Worst-case full RGBA decode plus filter scratch, bounded mip chain and encoder staging.
        long raw=4L*w*y;
        while(w>j.limit||y>j.limit){w=Math.max(1,w/2);y=Math.max(1,y/2);}
        long chain=GpuTextures.bytes(w,y,32-Integer.numberOfLeadingZeros(Math.max(w,y)),0);
        return 8*M+length+raw+raw/2+3*chain;
    }

    private static final class Item {
        final TextureJob job;
        final long bytes;
        byte[] source;
        long handle;
        Future<Void> task;
        Item(TextureJob j,long bytes){job=j;this.bytes=bytes;}
        void decode(TextureCache cache)throws Exception {
            final byte[] data=Files.readAllBytes(job.file.toPath());
            if(!job.flip)source=data;
            final int color=job.resource.colorSpace;
            try {
                handle=cache.directDecode(data,job.linear,color,job.limit,
                    n->n<=bytes?NativeBridge.nativePixels(null,job.linear,color,job.limit,n):0,
                    NativeBridge::pixelBuffer,NativeBridge::freePixels,
                    ()->NativeBridge.nativePixels(data,job.linear,color,job.limit,0));
            } catch(UnsatisfiedLinkError unavailable){handle=0;}
        }
        void await()throws Exception {
            try{task.get();}catch(ExecutionException failure){
                Throwable t=failure.getCause();
                if(t instanceof Exception)throw (Exception)t;
                if(t instanceof Error)throw (Error)t;
                throw failure;
            }
        }
        long write(TextureCache cache,BlobWriter blob)throws Exception {
            if(job.flip)NativeBridge.flipPixels(handle);
            ByteBuffer pixels=NativeBridge.pixelBuffer(handle).order(ByteOrder.LITTLE_ENDIAN);
            int w=pixels.getInt(0),h=pixels.getInt(4),levels=pixels.getInt(8),color=pixels.getInt(12);
            if(w<1||h<1||w>job.limit||h>job.limit||color<0||color>2||
                    levels!=32-Integer.numberOfLeadingZeros(Math.max(w,h))||pixels.remaining()!=16+GpuTextures.bytes(w,h,levels,0))
                throw new IOException("原生贴图数据无效："+job.file);
            ByteBuffer body=pixels.duplicate();body.position(16);job.pixelBytes=body.remaining();
            List<Object> loc=blob.putDirect(body);
            Map<String,Object> row=Json.of("width",w,"height",h,"data",loc);
            if(levels>1)row.put("mips",levels);
            if(color!=0)row.put("colorSpace",color==1?"linear":"srgb");
            String key="m-"+loc.get(0);List<Object> variants=new ArrayList<>();
            if(source!=null){
                ByteBuffer hdr=ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN);
                if(hdr.getInt(16)<=w&&hdr.getInt(12)<=h)
                    GpuTextures.appendModel(blob.dir,key,row,variants,cache.packDdsBlocks(source),w,h,color);
                source=null;
            }
            if(job.use!=GpuTextures.EXACT&&cache.astcQuality()!=GpuTextures.OFF){
                try {
                    byte[] variant=cache.directEncode(pixels,job.linear,color,job.use,()->
                        cache.underlying().allowNativeEncoding()?NativeBridge.encodePixels(handle,job.linear,job.use,cache.astcQuality()):null);
                    GpuTextures.appendModel(blob.dir,key,row,variants,variant,w,h,0);
                }catch(IllegalArgumentException ignored){ /* Exact RGBA is already in the blob. */ }
            }
            if(!variants.isEmpty())row.put("gpu",variants);
            job.view.putAll(row);return job.pixelBytes;
        }
        void close(){
            try{if(handle!=0)NativeBridge.freePixels(handle);}finally{release(bytes);}
        }
    }

    static long write(List<TextureJob> jobs,TextureCache cache,BlobWriter blob,StringBuilder log)throws Exception {
        TextureDecoder base=cache.underlying();Runtime rt=Runtime.getRuntime();
        final long cap=base.nativeBudget(),start=System.nanoTime();
        int width=Math.min(4,Math.max(1,rt.availableProcessors()/2));
        ExecutorService workers=Executors.newFixedThreadPool(Math.min(2,width));
        ArrayDeque<Item> queue=new ArrayDeque<>();
        long total=0,peak=0,live=0,heap=0;
        int index=0,done=0,depth=0,refused=0;
        try {
            while(index<jobs.size()||!queue.isEmpty()){
                while(index<jobs.size()&&queue.size()<width){
                    TextureJob job=jobs.get(index);long cost=estimate(job);
                    long free=rt.maxMemory()-rt.totalMemory()+rt.freeMemory();
                    long input=job.file.length()+4*M;
                    if(cost==0||heap+input+32*M>free||!claim(cost,cap,base.nativeHeadroom()))break;
                    Item item=new Item(job,cost);queue.add(item);live+=cost;heap+=input;index++;
                    peak=Math.max(peak,live);depth=Math.max(depth,queue.size());
                    item.task=workers.submit(()->{item.decode(cache);return null;});
                }
                if(queue.isEmpty()){
                    TextureJob job=jobs.get(index++);refused++;
                    total+=job.write(job.decode(cache),blob,cache);
                    continue;
                }
                Item first=queue.element();first.await();
                if(first.handle!=0){total+=first.write(cache,blob);done++;}
                else{
                    // Return to the ordinary decoder only after outstanding native work drains.
                    for(Item item:queue)item.await();
                    for(Item item:queue)item.close();
                    index-=queue.size();queue.clear();live=heap=0;
                    refused+=jobs.size()-index;
                    total+=ModelConverter.writeHeapTextures(jobs.subList(index,jobs.size()),cache,blob,log);
                    break;
                }
                queue.remove();first.close();live-=first.bytes;heap-=first.job.file.length()+4*M;
            }
        }finally{
            workers.shutdownNow();boolean interrupted=false;
            while(!workers.isTerminated())try{workers.awaitTermination(1,TimeUnit.SECONDS);}catch(InterruptedException ex){interrupted=true;}
            for(Item item:queue)item.close();
            if(interrupted)Thread.currentThread().interrupt();
        }
        if(log!=null)log.append("贴图处理：").append((System.nanoTime()-start)/1000000).append(" ms，原生 DDS ").append(done)
            .append("，兼容路径 ").append(refused).append("，最大在途 ").append(depth)
            .append("，原生预算 ").append(cap/M).append(" MiB，估算预留峰值 ").append((peak+M-1)/M).append(" MiB\n");
        return total;
    }
}
