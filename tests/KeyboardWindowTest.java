package com.gibox.tool;

import android.app.Activity;
import android.app.Application;
import android.content.res.Resources;
import android.os.Handler;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;

/** Host-only window/lifecycle test. No Android device or game data required. */
public final class KeyboardWindowTest {
    static class App extends Application {
        ActivityLifecycleCallbacks callback;
        public String getPackageName(){return Control.GAMES[0];}
        public void registerActivityLifecycleCallbacks(ActivityLifecycleCallbacks c){check(callback==null);callback=c;}
    }
    static class Host extends Activity implements WindowManager {
        IBinder token;
        View attached;
        int adds, updates;
        boolean reject;
        DisplayMetrics dm=new DisplayMetrics();
        Host(){dm.widthPixels=1920;dm.heightPixels=1080;}
        public String getPackageName(){return Control.GAMES[0];}
        public Resources getResources(){return new Resources(){public DisplayMetrics getDisplayMetrics(){return dm;}};}
        public WindowManager getWindowManager(){return this;}
        public Window getWindow(){return new Window(){public View getDecorView(){return new View(Host.this){public IBinder getWindowToken(){return token;}};}};}
        public void addView(View view,ViewGroup.LayoutParams raw){
            if(reject)throw new IllegalStateException("rejected token");
            LayoutParams p=(LayoutParams)raw;
            check(attached==null && p.token==token && token!=null && p.type==LayoutParams.TYPE_APPLICATION_PANEL);
            check(p.width==46 && p.height==46 && p.x>=0 && p.x+p.width<=dm.widthPixels);
            attached=view;adds++;
        }
        public void updateViewLayout(View v,ViewGroup.LayoutParams p){check(attached==v);updates++;}
        public void removeView(View v){check(attached==v);attached=null;}
        public void removeViewImmediate(View v){removeView(v);}
    }
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static Field field(String name)throws Exception{Field f=InGameKeyboard.class.getDeclaredField(name);f.setAccessible(true);return f;}
    static void drain(){Runnable r;while((r=Handler.queue.poll())!=null)r.run();}
    public static void main(String[] args)throws Exception{
        App app=new App();InGameKeyboard.register(app);InGameKeyboard.register(app);
        Object kb=field("INSTANCE").get(null);
        ExecutorService worker=(ExecutorService)field("worker").get(kb);
        Method attach=InGameKeyboard.class.getDeclaredMethod("ensureAttached");attach.setAccessible(true);
        try {
            Host a=new Host(), b=new Host();
            app.callback.onActivityResumed(a);InGameKeyboard.onActivityResumed(a);drain();
            check(field("generation").getInt(kb)==1);
            field("enabledByControl").setBoolean(kb,true);
            attach.invoke(kb);check(a.adds==0);
            a.token=new IBinder(){};a.reject=true;attach.invoke(kb);check(a.attached==null);
            a.reject=false;attach.invoke(kb);attach.invoke(kb);check(a.adds==1);
            b.token=new IBinder(){};app.callback.onActivityResumed(b);drain();attach.invoke(kb);
            check(a.attached==null && b.attached!=null);
            app.callback.onActivityDestroyed(a);drain();check(field("rootView").get(kb)==b.attached);
            b.token=new IBinder(){};attach.invoke(kb);check(b.adds==2);
            View stable=b.attached;
            b.dm.widthPixels=720;attach.invoke(kb);check(b.adds==2 && b.updates==1 && stable==b.attached);
            Method rebuild=InGameKeyboard.class.getDeclaredMethod("rebuildView");rebuild.setAccessible(true);
            field("expanded").setBoolean(kb,true);
            for(int i=0;i<12;i++)rebuild.invoke(kb);
            check(b.adds==2 && b.updates==2 && stable==b.attached);
            app.callback.onActivityPaused(b);drain();attach.invoke(kb);check(b.attached==null);
            app.callback.onActivityDestroyed(b);drain();check(field("rootView").get(kb)==null);
            System.out.println("Keyboard window lifecycle: PASS");
        } finally {worker.shutdownNow();}
    }
}
