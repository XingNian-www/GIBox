package com.gibox.tool;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class NativePixelsTest {
    static void check(boolean ok) { if(!ok)throw new AssertionError(); }
    static void invalid(Runnable test){try{test.run();}catch(IllegalArgumentException ok){return;}throw new AssertionError("not rejected");}
    static byte[] dds(int w,int h,int levels) {
        int bytes=128;
        for(int i=0;i<levels;i++)bytes+=4*Math.max(1,w>>i)*Math.max(1,h>>i);
        byte[] data=new byte[bytes];new Random(42).nextBytes(data);Arrays.fill(data,0,128,(byte)0);
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x20534444).putInt(124).putInt(0x2100f).putInt(h).putInt(w).putInt(w*4).putInt(0).putInt(levels);
        b.position(76);b.putInt(32).putInt(65).putInt(0).putInt(32).putInt(255).putInt(65280).putInt(0xff0000).putInt(0xff000000).putInt(4096);
        return data;
    }
    static void flip(byte[] data){
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int width=b.getInt(),height=b.getInt(),levels=b.getInt(),base=16;
        for(int i=0;i<levels;i++){
            for(int y=0;y<height/2;y++)for(int k=0;k<4*width;k++){
                int l=base+4*width*y+k,r=base+4*width*(height-1-y)+k;
                byte tmp=data[l];data[l]=data[r];data[r]=tmp;
            }
            base+=4*width*height;width=Math.max(1,width/2);height=Math.max(1,height/2);
        }
        check(base==data.length);
    }
    static void test(byte[] bytes,int limit,boolean linear,int color){
        byte[] old=NativeBridge.decodeModelTexture(bytes,linear,color,limit);
        long id=NativeBridge.nativePixels(bytes,linear,color,limit,0);
        try {
            ByteBuffer data=NativeBridge.pixelBuffer(id);
            check(data.isDirect()&&data.order()==ByteOrder.LITTLE_ENDIAN&&data.equals(ByteBuffer.wrap(old)));
            NativeBridge.flipPixels(id);flip(old);check(data.equals(ByteBuffer.wrap(old)));
            byte[] encoded=NativeBridge.encodePixels(id,linear,0,0);
            check(ByteBuffer.wrap(encoded,20,encoded.length-20).equals(ByteBuffer.wrap(old,16,old.length-16)));
            invalid(()->NativeBridge.pixelBuffer(id));
        } finally {NativeBridge.freePixels(id);NativeBridge.freePixels(id);}
        long cached=NativeBridge.nativePixels(null,linear,color,limit,old.length);
        try{
            ByteBuffer data=NativeBridge.pixelBuffer(cached);data.put(old);data.rewind();
            NativeBridge.flipPixels(cached);flip(old);check(data.equals(ByteBuffer.wrap(old)));
            byte[] receipt=NativeBridge.encodePixels(cached,linear,0,1);
            check(receipt.length==20&&ByteBuffer.wrap(receipt,0,16).equals(ByteBuffer.wrap(old,0,16)));
        }finally{NativeBridge.freePixels(cached);}
    }
    public static void main(String[] args)throws Exception {
        NativeBridge.loadModule(args[0]);
        for(int[] s:new int[][]{{1,1,1},{1,19,3},{17,17,3},{125,7,1},{2051,65,1},{4099,17,2}})
            for(boolean linear:new boolean[]{true,false})for(int limit:new int[]{1024,2048,4096})test(dds(s[0],s[1],s[2]),limit,linear,linear?1:2);
        invalid(()->NativeBridge.nativePixels(new byte[128],true,1,1024,0));
        invalid(()->NativeBridge.nativePixels(null,true,1,1024,Integer.MAX_VALUE));
        invalid(()->NativeBridge.nativePixels(null,true,1,8192,20));
        long id=NativeBridge.nativePixels(null,true,1,1024,20);
        try { invalid(()->NativeBridge.flipPixels(id));invalid(()->NativeBridge.encodePixels(id,true,0,1)); }
        finally {NativeBridge.freePixels(id);}
        invalid(()->NativeBridge.flipPixels(id));
        ExecutorService pool=Executors.newFixedThreadPool(4);
        try{
            List<Future<?>> calls=new ArrayList<>();
            for(int i=0;i<32;i++)calls.add(pool.submit(()->test(dds(81,65,3),1024,true,0)));
            for(Future<?> f:calls)f.get();
        }finally{pool.shutdownNow();}
        for(int i=1;i<args.length;i++)for(int limit:new int[]{1024,2048,4096})test(Files.readAllBytes(Paths.get(args[i])),limit,false,0);
        System.out.println("Native pixels JNI PASS: mip chain, direct/cache, flip, encode input, lifetime, concurrency, DDS assets="+(args.length-1));
    }
}
