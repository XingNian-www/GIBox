package com.gibox.tool;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.*;

final class GpuTextures {
    static final int VERSION=1;
    static final int MODEL_VERSION=2;
    static final int COLOR=0,NORMAL=1,EXACT=2,UI=3;
    // Persisted settings and NativeBridge.encodeGpuTexture ABI.
    static final int HIGH=0, BALANCED=1, FAST=2, OFF=3;
    private GpuTextures() {}

    static int use(String role) {
        if("diffuse".equals(role))return COLOR;
        if("normal".equals(role))return NORMAL;
        return EXACT;
    }

    private static int pngColor(byte[] input,int fallback) {
        if(input.length<8)return fallback;
        ByteBuffer png=ByteBuffer.wrap(input);
        if(png.getLong()!=0x89504e470d0a1a0aL)return fallback;
        int color=fallback;
        while(png.remaining()>=12){
            int length=png.getInt(),type=png.getInt();
            if(length<0||length>png.remaining()-4||type==0x49444154)break;
            if(type==0x73524742)return 2;
            if(type==0x67414d41&&length==4){
                int gamma=png.getInt(png.position());
                if(gamma==100000)color=1;
                else if(Math.abs(gamma-45455)<5)color=2;
            }
            png.position(png.position()+length+4);
        }
        return color;
    }

    static void write(File root,String key,Map<String,Object> row,ModelConverter.TextureDecoder decoder,
                      byte[] source,byte[] png,boolean linear,int color,int use,
                      boolean flip,boolean circle,float aspect,boolean preserveBc) throws Exception {
        final boolean dds=png==null;
        if(!dds&&color==0)color=pngColor(source,0);
        List<Object> variants=new ArrayList<>();
        if(dds&&preserveBc&&!flip&&!circle&&aspect==0){
            byte[] blocks=decoder.packDdsBlocks(source);
            append(root,key,row,variants,blocks,-1,color);
        }
        for(int mode=0;mode<(aspect>0?3:1);mode++){
            int fit=aspect>0?mode:-1;
            byte[] converted;
            try {
                converted=decoder.encodeGpu(dds?source:png,dds,linear,color,use,flip,circle,aspect,fit);
            }catch(IllegalArgumentException e){
                // The baseline decoder already validated the texture. An optional GPU encoding may be unavailable.
                continue;
            }
            append(root,key,row,variants,converted,fit,0);
        }
        if(!variants.isEmpty())row.put("gpu",variants);
    }

    static void writeModel(File root,String key,Map<String,Object> row,ModelConverter.TextureDecoder decoder,
                           byte[] source,boolean dds,byte[] pixels,int offset,int width,int height,int mips,
                           int color,boolean linear,int use,boolean flip) throws Exception {
        if(!dds&&color==0)color=pngColor(source,0);
        if(color!=0)row.put("colorSpace",color==1?"linear":"srgb");
        List<Object> variants=new ArrayList<>();
        if(dds&&!flip&&source.length>=20){
            ByteBuffer header=ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN);
            if(header.getInt(16)<=width&&header.getInt(12)<=height){
                appendModel(root,key,row,variants,decoder.packDdsBlocks(source),width,height,color);
            }
        }
        // Only the model path already owns the complete transformed RGBA mip chain.
        if(use!=EXACT && decoder.astcQuality()!=OFF){
            // DDS decoder output already has the exact model header consumed by JNI.
            byte[] bounded=pixels;
            if(offset!=16||ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN).getInt(12)!=color){
                bounded=ByteBuffer.allocate(16+pixels.length-offset).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(width).putInt(height).putInt(mips).putInt(color).put(pixels,offset,pixels.length-offset).array();
            }
            try{
                appendModel(root,key,row,variants,
                    decoder.encodeGpu(bounded,false,linear,color,use,false,false,0,-1),width,height,0);
            }catch(IllegalArgumentException ignored){
                // model.bin already contains the bounded RGBA mip chain.
            }
        }
        if(!variants.isEmpty())row.put("gpu",variants);
    }

    private static void appendModel(File root,String key,Map<String,Object> row,List<Object> variants,
                                    byte[] result,int width,int height,int color) throws Exception {
        if(result==null||result.length<20)return;
        ByteBuffer header=ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN);
        if(header.getInt(0)>width||header.getInt(4)>height||header.getInt(16)==0)return;
        append(root,key,row,variants,result,-1,color);
    }

    static boolean upgradeModel(File directory) throws Exception {
        File file=new File(directory,"model.json");
        if(!file.isFile())return false;
        Map<String,Object> model=Json.obj(Json.read(file,16L<<20),file.getName());
        Object version=model.get("gpuTextureVersion");
        if(version instanceof Number&&((Number)version).intValue()>=MODEL_VERSION)return false;
        if(model.get("materials") instanceof List<?>)for(Object item:(List<?>)model.get("materials")){
            Map<String,Object> material=Json.obj(item,"material");
            for(String role:new String[]{"main","lightmap","normalmap"}){
                if(!material.containsKey(role))continue;
                Map<String,Object> texture=Json.obj(material.get(role),role);
                if(!(texture.get("gpu") instanceof List<?>))continue;
                List<Object> usable=new ArrayList<>();
                int width=((Number)texture.get("width")).intValue(),height=((Number)texture.get("height")).intValue();
                for(Object raw:(List<?>)texture.get("gpu")){
                    Map<String,Object> variant=Json.obj(raw,"gpu");
                    if(((Number)variant.get("width")).intValue()<=width&&((Number)variant.get("height")).intValue()<=height){
                        usable.add(raw);
                    }
                }
                if(usable.isEmpty())texture.remove("gpu");else texture.put("gpu",usable);
            }
        }
        model.put("gpuTextureVersion",MODEL_VERSION);
        java.nio.file.Path temp=Files.createTempFile(directory.toPath(),".gpu-textures-",".tmp");
        try{
            Files.write(temp,Json.write(model).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.move(temp,file.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
        return true;
    }

    private static void append(File dir,String key,Map<String,Object> row,List<Object> variants,byte[] result,int fit,int colorOverride) throws Exception {
        if(result==null)return;
        Json.check(result.length>=20,"GPU 贴图文件头无效");
        ByteBuffer head=ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN);
        int w=head.getInt(),h=head.getInt(),mips=head.getInt(),color=head.getInt(),format=head.getInt();
        if(colorOverride!=0&&(format<=3||format==8))color=colorOverride;
        Json.check(w>0&&h>0&&w<=8192&&h<=8192&&mips>0&&mips<=32-Integer.numberOfLeadingZeros(Math.max(w,h))&&
                   color>=0&&color<=2&&format>=0&&format<=10&&result.length==20+bytes(w,h,mips,format),"GPU 贴图数据不完整");
        if(format==0&&fit<0&&w==((Number)row.get("width")).intValue()&&h==((Number)row.get("height")).intValue()&&
           mips==(row.get("mips") instanceof Number?((Number)row.get("mips")).intValue():1)&&
           (ddColor(row.get("colorSpace"))==color||!row.containsKey("colorSpace"))&&
           !key.startsWith("ui-")){
            // The common RGBA fallback already stores these pixels.
            if(color!=0&&!row.containsKey("colorSpace"))row.put("colorSpace",row.containsKey("data")?(color==1?"linear":"srgb"):color);
            return;
        }
        String file="gpu/"+key+"-"+format+(fit<0?"":"-"+fit)+".bin";
        Files.createDirectories(new File(dir,"gpu").toPath());
        try(java.io.OutputStream out=Files.newOutputStream(new File(dir,file).toPath())){
            out.write(result,20,result.length-20);
        }
        Map<String,Object> spec=Json.of("file",file,"width",w,"height",h,"mips",mips,"colorSpace",color,"format",format);
        if(fit>=0)spec.put("fit",fit);
        variants.add(spec);
    }

    private static int ddColor(Object value) {
        if(value instanceof Number)return ((Number)value).intValue();
        return "linear".equals(value)?1:"srgb".equals(value)?2:0;
    }

    static boolean validPayload(byte[] result) {
        if(result==null||result.length<20)return false;
        ByteBuffer head=ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN);
        int w=head.getInt(),h=head.getInt(),mips=head.getInt(),color=head.getInt(),format=head.getInt();
        return w>0&&h>0&&w<=8192&&h<=8192&&mips>0&&mips<=32-Integer.numberOfLeadingZeros(Math.max(w,h))&&
               color>=0&&color<=2&&format>=0&&format<=10&&result.length==20+bytes(w,h,mips,format);
    }

    static long bytes(int w,int h,int mips,int format) {
        int side=format==10?6:4;
        long result=0;
        for(int i=0;i<mips;i++,w=Math.max(1,w/2),h=Math.max(1,h/2)){
            result+=format==0?4L*w*h:(long)((w+side-1)/side)*((h+side-1)/side)*(format==1||format==4?8:16);
        }
        return result;
    }
}
