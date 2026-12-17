package com.gibox.tool;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import static com.gibox.tool.ModelConverter.*;

/** Run with tests/vertex_pack_test.sh; optional model path prefix benchmarks the real packRange. */
public final class VertexPackTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    static ByteBuffer le(byte[] b){return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);}
    static Resource res(String name,int stride){return new Resource(new File(name),stride,"");}
    static final Resource pos=res("pos",40),blend=res("blend",32);
    static void same(PackedVertices a,PackedVertices b){
        check(a.size()==b.size()&&a.extras==b.extras&&a.requiredBones==b.requiredBones&&a.trimmed==b.trimmed);
        check(Arrays.deepEquals(a.chunks.toArray(),b.chunks.toArray()));
    }
    static void layouts(boolean loaded){
        int n=128;
        byte[] p=new byte[n*40],b=new byte[n*32];int[] ids=new int[n];
        for(int j=0;j<n;j++){
            ids[j]=(j*37)%n;
            for(int k=0;k<10;k++)le(p).putFloat(40*j+4*k,(j-k)*0.3f);
            le(b).putFloat(j*32,j==0?0:0.75f).putInt(j*32+16,j).putInt(j*32+20,-1);
        }
        for(int stride:new int[]{8,12,20,28,36})for(boolean flip:new boolean[]{false,true}){
            byte[] t=new byte[n*stride];Resource tex=res("tex",stride);
            for(int i=0;i<t.length;i+=4)le(t).putFloat(i,i*0.003f-2);
            PackedVertices actual=new PackedVertices(),base=new PackedVertices();
            for(int j=0;j<n;j++)base.addIndexed(pos,blend,tex,p,b,t,new int[]{ids[j]},1,512,flip,null,0);
            check(actual.addIndexed(pos,blend,tex,p,b,t,ids,n,512,flip,null,0)==loaded);
            same(actual,base);
        }
        if(!loaded)return;
        byte[] t=new byte[n*12],out=new byte[112*n];Arrays.fill(out,(byte)42);byte[] original=out.clone();
        le(b).putFloat(127*32+4,.25f).putInt(127*32+20,0);
        check(NativeBridge.tryPackIndexed(p,b,t,12,true,127,ids,n,out,0)==0&&Arrays.equals(original,out));
        BoneReview review=new BoneReview();PackedVertices repaired=new PackedVertices();
        check(!repaired.addIndexed(pos,blend,res("tex",12),p,b,t,ids,n,127,true,review,127));
        check(review.ignoredLinks()==1&&repaired.requiredBones==127);
        check(NativeBridge.tryPackIndexed(p,b,t,12,true,0,ids,n,out,112)==0);
        check(NativeBridge.tryPackIndexed(p,b,t,12,true,0,ids,n+1,out,0)==0);
        check(NativeBridge.tryPackIndexed(p,b,t,12,true,0,ids,32,out,0)==0); // sparse
        ids[0]=-1;check(NativeBridge.tryPackIndexed(p,b,t,12,true,0,ids,n,out,0)==0);ids[0]=0;
        for(byte[] a:new byte[][]{p,b,t}){
            int k=a==t?4:0;int bits=le(a).getInt(k);le(a).putFloat(k,Float.NaN);
            check(NativeBridge.tryPackIndexed(p,b,t,12,true,0,ids,n,out,0)==0&&Arrays.equals(original,out));
            le(a).putInt(k,bits);
        }
        le(b).putFloat(0,-1);check(NativeBridge.tryPackIndexed(p,b,t,12,false,0,ids,n,out,0)==0);
        le(b).putFloat(0,Float.MAX_VALUE).putFloat(4,Float.MAX_VALUE);
        check(NativeBridge.tryPackIndexed(p,b,t,12,false,0,ids,n,out,0)==0);
    }
    static void measure(String prefix)throws Exception{
        Resource tex=res("uv",28),indices=res("indices",4);
        Build b=new Build();b.resourceOnly=true;
        String[] names={"Position","Blend","Texcoord"};int name=0;
        for(Resource r:new Resource[]{pos,blend,tex})b.cache.put(r.file,Files.readAllBytes(new File(prefix+names[name++]+".buf").toPath()));
        java.io.ByteArrayOutputStream ib=new java.io.ByteArrayOutputStream();
        for(char c='A';c<='D';c++)ib.write(Files.readAllBytes(new File(prefix+c+".ib").toPath()));
        b.cache.put(indices.file,ib.toByteArray());
        check(b.cache.size()==4);
        Method range=ModelConverter.class.getDeclaredMethod("packRange",Group.class,Build.class,Draw.class,
            Resource.class,Resource.class,Resource.class,Resource.class,int.class,boolean.class,BoneReview.class,int.class);
        range.setAccessible(true);
        Field off=NativeBridge.class.getDeclaredField("noVertexPacker");off.setAccessible(true);
        Group ref=null;long[][] times=new long[2][21];
        for(int j=0;j<32;j++)for(int k=0;k<2;k++){
            int mode=(j+k)%2;off.setBoolean(null,mode==0);
            Group g=new Group(new Bones("test"),"test");
            long start=System.nanoTime();
            for(int first=0;first<ib.size()/4;first+=24003){
                Draw d=new Draw("test",Collections.emptyMap(),Math.min(24003,ib.size()/4-first),first);
                range.invoke(null,g,b,d,pos,blend,tex,indices,512,true,null,0);
            }
            if(j>=11)times[mode][j-11]=System.nanoTime()-start;
            if(ref==null)ref=g;
            same(ref.vertices,g.vertices);
            check(ref.indices.size()==g.indices.size()&&Arrays.equals(ref.indices.data,g.indices.data));
        }
        System.out.println(ref.vertices.size()+" vertices, "+ref.indices.size()+" indices");
        for(int i=0;i<2;i++){Arrays.sort(times[i]);System.out.printf("%s median %.3f ms p90 %.3f ms%n",i==0?"Java":"JNI",times[i][10]/1e6,times[i][18]/1e6);}
    }
    public static void main(String[] args)throws Exception{
        boolean loaded=!args[0].equals("fallback");
        if(loaded)NativeBridge.loadModule(new File(args[0]).getAbsolutePath());
        layouts(loaded);
        if(args.length>1)measure(args[1]);
        System.out.println("Vertex pack "+(loaded?"JNI":"fallback")+" PASS");
    }
}
