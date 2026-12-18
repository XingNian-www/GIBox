// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import android.app.Activity;
import android.graphics.*;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.nio.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.Executor;

/** Independent application sub-window: shrinking the keyboard does not hide the guide. */
final class InGameMenu {
    interface Listener {
        void changed(Map<String,Integer> changes);
        void dismissed();
    }
    final String name;
    private final Activity activity;
    private final Handler main;
    private final Executor worker;
    private final Listener listener;
    private final WindowManager wm;
    private final WindowManager.LayoutParams lp;
    private final LinearLayout root;
    private final TextView title;
    private final Surface image;
    private final int sw,sh,bar;
    private final String pkg;
    private volatile boolean closed;
    private volatile boolean busy;
    private boolean leftBound,rightBound,mounted;
    private float downX,downY;
    private float pressX,pressY;
    private boolean dragging;
    private GameMenuSession.Bounds gesture;
    private final java.util.concurrent.atomic.AtomicReference<Map<String,Object>> pendingMove=new java.util.concurrent.atomic.AtomicReference<>();
    private int startX,startY;
    private GameMenuSession.Bounds bounds;
    // Worker only, serialized with keyboard control writes.
    private GameMenuSession session;
    private final Map<File,Bitmap> cache=new LinkedHashMap<>();
    private long cacheBytes;
    private volatile long modsCheckedAt;
    // Worker-owned reusable frame bitmap and main-thread-safe retirement list.
    private Bitmap frameBitmap;
    private int frameWidth,frameHeight;
    private final List<Bitmap> staleFrames=new ArrayList<>();
    private int viewW=-1,viewH=-1;
    private int appliedX=Integer.MIN_VALUE,appliedY=Integer.MIN_VALUE,appliedW=Integer.MIN_VALUE,appliedH=Integer.MIN_VALUE;
    private static final java.lang.reflect.Method BITMAP_ERASE;
    static {
        java.lang.reflect.Method erase=null;
        try{erase=Bitmap.class.getMethod("eraseColor",int.class);}catch(Throwable ignored){}
        BITMAP_ERASE=erase;
    }
    private static void clearBitmap(Bitmap bitmap){
        if(bitmap==null||BITMAP_ERASE==null)return;
        try{BITMAP_ERASE.invoke(bitmap,0);}catch(Throwable ignored){}
    }

    private static final class Surface extends View {
        Bitmap picture;
        final Paint paint=new Paint(Paint.FILTER_BITMAP_FLAG);
        Surface(Activity a){super(a);}
        @Override protected void onDraw(Canvas c){
            if(picture!=null)c.drawBitmap(picture,null,new RectF(0,0,getWidth(),getHeight()),paint);
        }
    }
    InGameMenu(Activity a,String pkg,String name,Handler main,Executor worker,Listener listener){
        this.activity=a;this.pkg=pkg;this.name=name;this.main=main;this.worker=worker;this.listener=listener;
        DisplayMetrics dm=a.getResources().getDisplayMetrics();sw=dm.widthPixels;sh=dm.heightPixels;
        bar=Math.round(32*dm.density);wm=a.getWindowManager();
        lp=new WindowManager.LayoutParams(Math.min(sw,bar*7),bar,WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE|WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL|WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT);
        lp.token=a.getWindow().getDecorView().getWindowToken();lp.gravity=Gravity.TOP|Gravity.LEFT;
        lp.x=sw/5;lp.y=bar;
        root=new LinearLayout(a);root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header=new LinearLayout(a);header.setOrientation(LinearLayout.HORIZONTAL);header.setBackgroundColor(0xd0243146);
        title=label("⋮ 加载菜单…");title.setOnTouchListener(this::drag);
        header.addView(title,new LinearLayout.LayoutParams(0,bar,1f));
        TextView reset=label("↻");reset.setOnClickListener(v->{if(!busy){busy=true;worker.execute(()->{
            if(session!=null){session.previous=null;session.request.remove("allVars");session.request.remove("cursor");}
            render(null,null,0);
        });}});header.addView(reset,new LinearLayout.LayoutParams(bar,bar));
        TextView close=label("×");close.setOnClickListener(v->close());header.addView(close,new LinearLayout.LayoutParams(bar,bar));
        root.addView(header,new LinearLayout.LayoutParams(-1,bar));
        image=new Surface(a);image.setOnTouchListener(this::touch);
        root.addView(image,new LinearLayout.LayoutParams(-1,0,1f));
    }
    private TextView label(String s){
        TextView t=new TextView(activity);t.setText(s);t.setTextColor(Color.WHITE);t.setTextSize(12f);t.setSingleLine(true);t.setGravity(Gravity.CENTER);return t;
    }
    boolean visible(){return mounted;}
    private void mount(){
        if(mounted||closed)return;
        wm.addView(root,lp);mounted=true;
        appliedX=lp.x;appliedY=lp.y;appliedW=lp.width;appliedH=lp.height;
    }
    private final Runnable rightHint=this::showRightHint;
    private void showRightHint(){
        if(!closed && gesture!=null && !dragging)title.setText("⋮ 松开 → 右键");
    }
    private String touchHint(){
        return leftBound?(rightBound?"轻点左键 · 长按右键":"轻点左键"):rightBound?"仅长按右键":"按键参考";
    }
    private void hide(){
        main.removeCallbacks(rightHint);
        if(mounted){
            try{wm.removeViewImmediate(root);}catch(RuntimeException ignored){}
            mounted=false;
        }
        appliedX=appliedY=appliedW=appliedH=Integer.MIN_VALUE;
        image.picture=null;image.invalidate();bounds=null;
        drainStale();
        releaseFrameAsync();
    }
    private void releaseFrameAsync(){
        worker.execute(()->{
            Bitmap current=frameBitmap;frameBitmap=null;frameWidth=frameHeight=0;
            List<Bitmap> all=new ArrayList<>();
            if(current!=null)all.add(current);
            synchronized(staleFrames){if(!staleFrames.isEmpty()){all.addAll(staleFrames);staleFrames.clear();}}
            if(all.isEmpty())return;
            main.post(()->{
                for(Bitmap bitmap:all){
                    if(bitmap==image.picture){synchronized(staleFrames){staleFrames.add(bitmap);}continue;}
                    try{bitmap.recycle();}catch(Throwable ignored){}
                }
                drainStale();
            });
        });
    }
    private void retireFrame(Bitmap bitmap){
        if(bitmap==null)return;
        synchronized(staleFrames){staleFrames.add(bitmap);}
    }
    private void drainStale(){
        synchronized(staleFrames){
            Iterator<Bitmap> it=staleFrames.iterator();
            while(it.hasNext()){
                Bitmap bitmap=it.next();
                if(bitmap==image.picture)continue;
                it.remove();
                try{bitmap.recycle();}catch(Throwable ignored){}
            }
        }
    }
    void open(KeyBinds.KeySet keys,Variants variants,Map<String,Integer> initial,String code,int mods){
        if(code==null)mount();
        busy=true;
        modsCheckedAt=0;
        worker.execute(()->{
            if(closed)return;
            try{
                session=new GameMenuSession(new File(Control.models(pkg),name),keys,variants,initial);
                session.openFromPanel=code==null;
                if(session.guide && code!=null){main.post(this::close);return;}
                render(null,code,mods);
            }
            catch(Throwable e){fail(e);}
        });
    }
    void close(){
        if(closed)return;closed=true;
        hide();listener.dismissed();
    }
    void press(String code,int mods){
        if(!closed)worker.execute(()->{if(session!=null && !session.guide)render(null,code,mods);});
    }
    private boolean drag(View v,MotionEvent e){
        if(e.getAction()==MotionEvent.ACTION_DOWN){downX=e.getRawX();downY=e.getRawY();startX=lp.x;startY=lp.y;}
        if(e.getAction()==MotionEvent.ACTION_MOVE){lp.x=startX+Math.round(e.getRawX()-downX);lp.y=startY+Math.round(e.getRawY()-downY);layout();}
        return true;
    }
    private void layout(){
        lp.x=Math.max(0,Math.min(sw-lp.width,lp.x));lp.y=Math.max(0,Math.min(sh-lp.height,lp.y));
        if(mounted&&lp.x==appliedX&&lp.y==appliedY&&lp.width==appliedW&&lp.height==appliedH)return;
        try{wm.updateViewLayout(root,lp);appliedX=lp.x;appliedY=lp.y;appliedW=lp.width;appliedH=lp.height;}catch(RuntimeException e){close();}
    }
    private boolean touch(View v,MotionEvent e){
        if(!leftBound && !rightBound)return false;
        int action=e.getAction();
        if(action==MotionEvent.ACTION_DOWN){
            if(busy||bounds==null)return false;
            gesture=bounds;pressX=e.getX();pressY=e.getY();dragging=false;
            if(rightBound)main.postDelayed(rightHint,GameMenuSession.RIGHT_MS);
            return true;
        }
        if(gesture==null)return true;
        float u=e.getX()/Math.max(1,v.getWidth()),w=e.getY()/Math.max(1,v.getHeight());
        if(action==MotionEvent.ACTION_MOVE && leftBound){
            if(!dragging && Math.hypot(e.getX()-pressX,e.getY()-pressY)<bar/4f)return true;
            Map<String,Object> move=gesture.click(u,w,false);
            if(!dragging){
                Map<String,Object> origin=gesture.click(pressX/v.getWidth(),pressY/v.getHeight(),false);
                move.put("type","grab");move.put("x0",origin.get("x"));move.put("y0",origin.get("y"));
                main.removeCallbacks(rightHint);
                dragging=true;worker.execute(()->render(move,null,0));
            }else{
                move.put("type","move");
                if(pendingMove.getAndSet(move)==null)worker.execute(()->{
                    Map<String,Object> latest=pendingMove.getAndSet(null);
                    if(latest!=null)render(latest,null,0);
                });
            }
        }else if(action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_CANCEL){
            GameMenuSession.Bounds box=gesture;gesture=null;
            main.removeCallbacks(rightHint);
            String button=GameMenuSession.touchButton(e.getEventTime()-e.getDownTime(),leftBound,rightBound);
            if(!dragging && (action==MotionEvent.ACTION_CANCEL||u<0||u>1||w<0||w>1||button==null)){
                title.setText("⋮ "+touchHint());return true;
            }
            // Anchor a stationary touch at DOWN so finger jitter won't change slots.
            Map<String,Object> click=dragging?box.click(u,w,false):box.click(pressX/Math.max(1,v.getWidth()),pressY/Math.max(1,v.getHeight()),"right".equals(button));
            if(dragging)click.put("type","release");
            dragging=false;busy=true;worker.execute(()->render(click,null,0));
        }
        return true;
    }
    private void fail(Throwable e){
        android.util.Log.e("GIBox","menu: "+name,e);
        main.post(()->{if(!closed){busy=false;title.setText("⋮ "+e.getMessage());}});
    }
    private void render(Map<String,Object> click,String code,int mods){
        if(closed)return;
        try{
            if(session==null)throw new IllegalStateException("请重新转换 MOD 并重开");
            GameMenuSession.Bounds box=new GameMenuSession.Bounds();
            Map<String,Integer> updates=Collections.emptyMap();Bitmap picture;
            boolean left=false,right=false;
            if(session.guide){picture=load(session.texture("guide"));box.include(0,0,picture.getWidth(),picture.getHeight());}
            else{
                Map<String,Object> result=code==null ? session.frame(click,null,NativeBridge::menu2d)
                    : session.press(code,mods,NativeBridge::menu2d);
                if(closed)return;
                long now=System.currentTimeMillis();
                if(modsCheckedAt==0L||now-modsCheckedAt>=1000L){
                    modsCheckedAt=now;
                    if (!Control.activeMods(Control.load(pkg)).contains(name)) {
                        main.post(this::close);
                        return;
                    }
                }
                try{session.publish(result);}catch(Exception err){android.util.Log.e("GIBox","形变参数写入失败",err);}
                for(Object item:Json.arr(result.get("keys"),"keys",0,8192)){
                    Map<String,Object> key=Json.obj(item,"key");
                    if(!Boolean.TRUE.equals(key.get("mouse")))continue;
                    for(Object bind:Json.arr(key.get("binds"),"binds",0,1024)){
                        String chord=String.valueOf(bind).toLowerCase(Locale.ROOT);
                        left|=chord.contains("lbutton");right|=chord.contains("rbutton");
                    }
                }
                List<Object> quads=Json.arr(result.get("quads"),"quads",0,1024);
                if(quads.isEmpty()){
                    // Zero draws is a normal hidden frame, not the end of the INI session.
                    boolean manual=click==null && code==null;
                    // A selection can also close the menu in the same Present.
                    final Map<String,Integer> finalChanges=session.accept(result,click!=null);
                    if(!closed&&!finalChanges.isEmpty())Control.overlayVariables(pkg,name,finalChanges);
                    main.post(()->{
                        if(closed)return;
                        busy=false;
                        if(!finalChanges.isEmpty())listener.changed(finalChanges);
                        if(manual){image.picture=null;image.invalidate();bounds=null;releaseFrameAsync();title.setText("⋮ 请按 MOD 原显隐键");}
                        else hide();
                    });
                    return;
                }
                List<RectF> rects=new ArrayList<>();
                for(Object item:quads){
                    Map<String,Object> q=Json.obj(item,"quad");
                    float x=Json.finite(q.get("x"),"x")*GameMenuSession.WIDTH,y=Json.finite(q.get("y"),"y")*GameMenuSession.HEIGHT;
                    float w=Json.finite(q.get("w"),"w")*GameMenuSession.WIDTH,h=Json.finite(q.get("h"),"h")*GameMenuSession.HEIGHT;
                    box.include(x,y,w,h);rects.add(new RectF(x,y,x+w,y+h));
                }
                float scale=Math.min(1536f/box.width(),1536f/box.height());
                Json.check(scale>0 && Float.isFinite(scale),"菜单范围无效");
                int targetW=Math.max(1,Math.round(box.width()*scale)),targetH=Math.max(1,Math.round(box.height()*scale));
                if(frameBitmap!=null&&frameWidth==targetW&&frameHeight==targetH){
                    picture=frameBitmap;
                }else{
                    if(frameBitmap!=null)retireFrame(frameBitmap);
                    frameBitmap=Bitmap.createBitmap(targetW,targetH,Bitmap.Config.ARGB_8888);
                    frameWidth=targetW;frameHeight=targetH;
                    picture=frameBitmap;
                }
                clearBitmap(picture);
                Canvas c=new Canvas(picture);c.scale(picture.getWidth()/box.width(),picture.getHeight()/box.height());c.translate(-box.left,-box.top);
                Paint p=new Paint(Paint.FILTER_BITMAP_FLAG);
                Paint shapePaint=new Paint(Paint.ANTI_ALIAS_FLAG);
                boolean painted=false;
                for(int i=0;i<quads.size();i++){
                    if(closed)return;
                    Map<String,Object> q=Json.obj(quads.get(i),"quad");
                    String key=Json.str(q.get("texture"),"texture",1024);
                    File layer=session.texture(key);
                    if(layer==null)continue;
                    Bitmap bmp=load(layer);
                    RectF dst=rects.get(i);
                    Object atlasObj=q.get("atlas");
                    if(atlasObj instanceof Map){
                        Map<String,Object> a=Json.obj(atlasObj,"atlas");
                        int slot=(int)Json.integer(a.get("slot"),"slot",1,256);
                        int cols=(int)Json.integer(a.get("cols"),"cols",1,32);
                        int rows=(int)Json.integer(a.get("rows"),"rows",1,32);
                        int selected=(int)Json.integer(a.get("selected"),"selected",-1,256);
                        int count=(int)Json.integer(a.get("count"),"count",0,256);
                        boolean hovered=Boolean.TRUE.equals(a.get("hovered"));
                        if(hovered){
                            float r=Math.min(dst.width(),dst.height())*0.16f;
                            shapePaint.setStyle(Paint.Style.FILL);shapePaint.setColor(0x22ffc043);
                            c.drawRoundRect(dst,r,r,shapePaint);
                            shapePaint.setStyle(Paint.Style.STROKE);shapePaint.setStrokeWidth(Math.max(1.5f,dst.width()*0.015f));
                            shapePaint.setColor(0xd0ffc043);c.drawRoundRect(dst,r,r,shapePaint);
                        }
                        int cw=Math.max(1,bmp.getWidth()/cols),ch=Math.max(1,bmp.getHeight()/rows);
                        int col=(slot-1)%cols,row=(slot-1)/cols;
                        Rect src=new Rect(col*cw,row*ch,Math.min(bmp.getWidth(),(col+1)*cw),Math.min(bmp.getHeight(),(row+1)*ch));
                        float side=Math.min(dst.width(),dst.height())*0.76f;
                        float cx=dst.centerX(),cy=dst.top+dst.height()*0.41f;
                        c.drawBitmap(bmp,src,new RectF(cx-side*0.5f,cy-side*0.5f,cx+side*0.5f,cy+side*0.5f),p);
                        if(count>=2){
                            float stride=Math.min(dst.width()*0.81f/count,dst.width()*0.14f);
                            float dotY=dst.top+dst.height()*0.853f;
                            float baseR=Math.max(2f,dst.width()*0.028f);
                            shapePaint.setStyle(Paint.Style.FILL);
                            for(int idx=0;idx<count;idx++){
                                float dotX=cx+(idx-(count-1)*0.5f)*stride;
                                boolean active=idx==selected;
                                shapePaint.setColor(active?0xffffc043:0xffa7bddb);
                                c.drawCircle(dotX,dotY,active?baseR*1.32f:baseR,shapePaint);
                            }
                        }
                    }else{
                        c.drawBitmap(bmp,null,dst,p);
                    }
                    painted=true;
                }
                Json.check(painted,"未找到菜单图层，请检查 MOD 资源");
                updates=session.accept(result,click!=null);
                if(!closed&&!updates.isEmpty())Control.overlayVariables(pkg,name,updates);
            }
            final Bitmap frame=picture;final boolean canLeft=left,canRight=right;final Map<String,Integer> changed=updates;
            main.post(()->{
                if(closed)return;
                busy=false;leftBound=canLeft;rightBound=canRight;bounds=box;
                float scale=Math.min(sw*0.68f/box.width(),sh*0.72f/box.height());
                int w=Math.max(1,Math.round(box.width()*scale)),h=Math.max(1,Math.round(box.height()*scale));
                int panelW=Math.max(w,Math.min(sw,bar*5));
                boolean resize=lp.width!=panelW||lp.height!=h+bar||viewW!=w||viewH!=h;
                if(resize){
                    lp.width=panelW;lp.height=h+bar;
                    int padding=(lp.width-w)/2;
                    LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(w,h);size.leftMargin=padding;image.setLayoutParams(size);
                    viewW=w;viewH=h;
                    try{mount();layout();}catch(RuntimeException e){fail(e);close();return;}
                }else if(!mounted){
                    try{mount();}catch(RuntimeException e){fail(e);close();return;}
                }
                image.picture=frame;image.invalidate();
                drainStale();
                String hint=touchHint();
                if(click!=null){
                    hint="click".equals(click.get("type"))?("right".equals(click.get("button"))?"右键":"左键"):"左键拖动";
                    if(!changed.isEmpty())hint+=" · 已切换";
                }
                title.setText("⋮ "+hint);
                if(!changed.isEmpty())listener.changed(changed);
            });
        }catch(Throwable e){fail(e);}
    }
    private Bitmap load(File file) throws Exception {
        Bitmap b=cache.get(file);if(b!=null)return b;
        Json.check(file.length()<=64L<<20,"菜单贴图过大");byte[] data=Files.readAllBytes(file.toPath());
        if(file.getName().endsWith(".dds")){
            ByteBuffer buf=ByteBuffer.wrap(NativeBridge.decodeTexture(data)).order(ByteOrder.LITTLE_ENDIAN);
            int w=buf.getInt(),h=buf.getInt();Json.check(w>0&&h>0&&4L*w*h==buf.remaining(),"DDS 尺寸无效");
            int[] pixels=new int[w*h];
            for(int i=0;i<pixels.length;i++){int rgba=buf.getInt();pixels[i]=(rgba&0xff00ff00)|((rgba&255)<<16)|((rgba>>>16)&255);}
            b=Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888);
        }else{
            BitmapFactory.Options opts=new BitmapFactory.Options();opts.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(data,0,data.length,opts);
            opts.inJustDecodeBounds=false;opts.inSampleSize=1;
            while(Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize>1536)opts.inSampleSize*=2;
            b=BitmapFactory.decodeByteArray(data,0,data.length,opts);
        }
        Json.check(b!=null,"贴图解码失败");long bytes=4L*b.getWidth()*b.getHeight();
        if(cacheBytes+bytes>24L<<20){cache.clear();cacheBytes=0;}
        cache.put(file,b);cacheBytes+=bytes;return b;
    }
}
