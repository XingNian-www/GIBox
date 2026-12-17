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
    static void materialTrial() {
        Host host = new Host();
        KeyboardPanel.State state = new KeyboardPanel.State();
        state.settings = true; state.mode = 2; state.y = 11;
        java.util.List<String> writes = new java.util.ArrayList<>();
        MaterialDiag.Part a = new MaterialDiag.Part("A", "部件甲"), b = new MaterialDiag.Part("B", "部件乙");
        int[] reads = {0};
        KeyboardDiagnostics diag = new KeyboardDiagnostics(pkg -> {
            int times = reads[0]++;
            if (times == 3) throw new java.io.IOException();
            return new MaterialDiag.State(times == 0 ? java.util.Arrays.asList(a,b) : java.util.Arrays.asList(b,a), "", "测试");
        }, (pkg, id, mode) -> writes.add(id + mode));
        Handler main = new Handler(android.os.Looper.getMainLooper());
        java.util.ArrayDeque<Runnable> worker = new java.util.ArrayDeque<>();
        KeyboardPanel[] panel = new KeyboardPanel[1];
        class Window implements Runnable {
            public void run() {
                panel[0] = new KeyboardPanel(host,state,301,new KeyboardSurface.Opacity(),this,()->{},()->{});
                panel[0].settings(diag,host.getPackageName(),worker::add,main,()->state.settings);
            }
            void tap(int row,int col){ ((ViewGroup)panel[0].settingsBox.getChildAt(row)).getChildAt(col).performClick(); }
            void finish(){ worker.removeFirst().run();drain(); }
        }
        Window view = new Window();view.run();view.tap(5,0);
        check(diag.materialPage && panel[0].root.getChildCount()==2 && panel[0].root.getChildAt(1) instanceof android.widget.ScrollView);
        view.tap(2,0);check(writes.isEmpty() && worker.size()==1);
        view.finish(); check(diag.selection().contains("部件甲"));
        view.tap(1,0); check(diag.selection().contains("部件乙"));
        view.tap(1,2);view.finish();check(diag.selection().startsWith("1/2") && diag.selection().contains("部件乙"));
        view.tap(1,1);check(diag.selection().contains("部件甲"));
        for(int row=2;row<=4;row++)for(int col=0;col<2;col++){view.tap(row,col);view.finish();}
        view.tap(5,1);view.finish();
        check(writes.equals(java.util.Arrays.asList("A1","A2","A3","A5","A4","0","A6")));
        view.tap(5,0);view.finish();check(diag.message.contains("未复制"));
        view.tap(1,2);view.finish();check(diag.message.contains("读取失败"));
        view.tap(1,2);view.finish();view.tap(2,1);
        panel[0].header.getChildAt(3).performClick();view.finish();
        check(diag.materialPage && writes.get(writes.size()-1).equals("B2"));
        panel[0].header.getChildAt(1).performClick();view.finish();
        check(state.settings && !diag.materialPage && writes.get(writes.size()-1).equals("0"));
        check(state.mode==2 && state.y==11 && worker.isEmpty());
    }
    static void selectionTrial() {
        class Settings extends org.json.JSONObject {
            boolean on = true;
            String[] names = {"Nicole", "Odette", "Nicole", ""};
            public boolean optBoolean(String key, boolean fallback) { return "enabled".equals(key) && on; }
            public org.json.JSONArray optJSONArray(String key) {
                if (!"selected".equals(key) || names == null) return null;
                return new org.json.JSONArray() {
                    public int length() { return names.length; }
                    public String optString(int i) { return names[i]; }
                };
            }
        }
        Settings ctl = new Settings();
        check(Control.activeMods(ctl).size() == 2);
        ctl.names = new String[]{"Odette"};
        check(Control.activeMods(ctl).equals(java.util.Collections.singleton("Odette")));
        ctl.on = false;
        check(Control.activeMods(ctl).isEmpty());
        ctl.on = true;
        ctl.names = new String[0];
        check(Control.activeMods(ctl).isEmpty());
        ctl.names = null;
        check(Control.activeMods(ctl).isEmpty());
        System.out.println("Overlay active selection and master switch: PASS");
    }
    static void pagingTrial(int width, int capacity) {
        Host host = new Host();
        KeyboardPanel.State state = new KeyboardPanel.State();
        state.select("test");
        KeyBinds.KeySet set = new KeyBinds.KeySet();
        KeyBinds.Entry entry = new KeyBinds.Entry();
        set.entries.add(entry);
        java.util.List<String> expected = new java.util.ArrayList<>(), actual = new java.util.ArrayList<>();
        for (int i=0; i<50; i++) {
            String code = String.valueOf((char)('A'+i%25));
            int mods = i<25 ? KeyBinds.MOD_CTRL : KeyBinds.MOD_ALT;
            expected.add(code+mods);
            entry.binds.add(new KeyBinds.KeyChord(code,mods,0,false,""));
        }
        entry.backBinds.add(entry.binds.get(0));
        entry.binds.add(new KeyBinds.KeyChord("LBUTTON",0,0,true,""));
        int count = (50+capacity-1)/capacity;
        for (int page=0; page<count; page++) {
            KeyboardPanel ui = new KeyboardPanel(host,state,width,new KeyboardSurface.Opacity(),()->{},()->{},()->{});
            ui.finish("",set,null,(code,mods)->actual.add(code+mods));
            check(ui.pages.getChildCount()==count+1 && ui.keys.getChildCount()==3);
            for(int i=0;i<capacity;i++) {
                ViewGroup row = (ViewGroup)ui.keys.getChildAt(i/(capacity/3));
                check(row.getChildAt(i%(capacity/3)).performClick()==(page*capacity+i<50));
                check(state.page==page);
            }
            if(page+1<count) ui.pages.getChildAt(page+1).performClick();
        }
        check(expected.equals(actual));
        state.select("other"); check(state.page==0);
        System.out.println("50 unique keyboard chords, width "+width+", pages "+count+": PASS");
    }
    static void characterTrial() {
        ModelManifest nicole = new ModelManifest(); nicole.id = 10000131;
        ModelManifest odette = new ModelManifest(); odette.learnedId = 10000150;
        KeyboardModLabels single = new KeyboardModLabels();
        single.add("Odette-file", nicole, null);
        single.add("second", odette, null);
        single.add("unmapped", null, "自定义");
        single.finish();
        check(single.title("Odette-file").equals("尼可"));
        check(single.title("second").equals("奥黛塔"));
        check(single.title("unmapped").equals("自定义"));
        Control.Status preview = new Control.Status();
        preview.loaded = true;
        preview.characterId = nicole.id;
        preview.models.add("unmapped"); // an unrelated texture mod
        check(single.match(preview).equals("Odette-file"));
        preview.keyboardSkins.add("second");
        check(single.match(preview).equals("second"));
        preview.keyboardSkins.add("Odette-file");
        check(single.match(preview).equals("Odette-file"));
        preview.keyboardSkins.clear();
        check(single.match(preview).equals("Odette-file"));
        preview.loaded = false;
        check(single.match(preview).isEmpty());
        KeyboardModLabels many = new KeyboardModLabels();
        many.add("Z", nicole, "礼服");
        many.add("Nicole-Bunny-GIBox-fixed", null, null);
        many.add("monsoon-OdetteModToggle-GIBox-fixed", null, null);
        many.finish();
        check(many.title("Nicole-Bunny-GIBox-fixed").equals("尼可 ①"));
        check(many.status("Z").equals("尼可 ② · 礼服"));
        check(many.title("monsoon-OdetteModToggle-GIBox-fixed").equals("奥黛塔"));
        KeyboardPanel.State state = new KeyboardPanel.State();
        KeyboardPanel ui = new KeyboardPanel(new Host(),state,392,new KeyboardSurface.Opacity(),()->{},()->{},()->{});
        for(String id : new String[]{"Nicole-Bunny-GIBox-fixed", "Z"}) ui.chip(many.title(id),false,()->state.select(id));
        ui.strip.getChildAt(1).performClick(); check(state.target.equals("Z"));
        ui.strip.getChildAt(0).performClick(); check(state.target.equals("Nicole-Bunny-GIBox-fixed"));
        System.out.println("Character resolution, numbering and independent targeting: PASS");
    }
    static void panelTrial(){
        characterTrial();
        pagingTrial(392,12);
        pagingTrial(320,12);
        pagingTrial(301,9);
        selectionTrial();
        Host host = new Host();
        KeyboardPanel.State s = new KeyboardPanel.State();
        s.select("example");
        check(s.width(host, 800)==392 && s.width(host, 320)==301);
        check(KeyboardPanel.keyTitle(new KeyBinds.KeyChord("RIGHT",KeyBinds.MOD_SHIFT,0,false,"" )).equals("Shift + →"));
        check(KeyboardPanel.keyTitle(new KeyBinds.KeyChord("UP",KeyBinds.MOD_CTRL,0,false,"" )).equals("Ctrl + ↑"));
        check(KeyboardPanel.keyTitle(new KeyBinds.KeyChord("+",0,0,false,"" )).equals("+"));
        check(KeyboardPanel.columns(10,392)==4 && KeyboardPanel.columns(10,301)==3);
        check(KeyboardPanel.dotLimit(90)==7&&KeyboardPanel.dotLimit(40)==5&&KeyboardPanel.dotLimit(24)==3);
        for(int total:new int[]{2,3,7,8,42,100,1000})for(int index=0;index<total;index++){
            int visible=Math.min(total,7), first=KeyboardPanel.firstDot(index,total,visible);
            check(first>=0&&first<=index&&first+visible>index&&first+visible<=total);
        }
        check(s.dock.width(2656)==850 && s.dock.x(2656,850,24)+850<=885);
        s.dock.side(true);check(s.dock.x(2656,850,24)>=1771);
        check(KeyboardPanel.shortName("Nicole-Bunny-GIBox-fixed").equals("Nicole-Bunny"));
        check(KeyboardPanel.shortName("Nicole-Bunny").equals("Nicole-Bunny"));
        int[] callbacks = new int[3];
        KeyboardPanel ui = new KeyboardPanel(host,s,392,new KeyboardSurface.Opacity(),
            () -> callbacks[0]++, () -> callbacks[1]++, () -> callbacks[2]++);
        KeyBinds.KeySet set = new KeyBinds.KeySet();
        KeyBinds.Entry entry = new KeyBinds.Entry();
        entry.section = "KeyArbitrary";
        entry.binds.add(new KeyBinds.KeyChord("UP",KeyBinds.MOD_CTRL,0,false,""));
        entry.backBinds.add(new KeyBinds.KeyChord("RIGHT",KeyBinds.MOD_SHIFT,0,false,""));
        set.entries.add(entry);
        entry.type="cycle";entry.file=1;
        Control.KeyState live=new Control.KeyState();live.section="keyarbitrary";live.file=1;live.total=42;live.position=17;
        check(s.syncKeys(java.util.Collections.singletonMap("example",java.util.Collections.singletonList(live))));
        check(s.indicator(set,"UP",KeyBinds.MOD_CTRL)==live && s.indicator(set,"RIGHT",KeyBinds.MOD_SHIFT)==live);
        check(s.indicator(set,"RIGHT",0)==null);
        s.dock.dots=false;check(s.indicator(set,"UP",KeyBinds.MOD_CTRL)==null);s.dock.dots=true;
        java.util.List<String> sent = new java.util.ArrayList<>();
        ui.finish("",set,null,(code,mods) -> sent.add(code+mods));
        ViewGroup row = (ViewGroup) ui.keys.getChildAt(0);
        row.getChildAt(0).performClick();
        row.getChildAt(1).performClick();
        check(sent.equals(java.util.Arrays.asList("UP"+KeyBinds.MOD_CTRL,"RIGHT"+KeyBinds.MOD_SHIFT)));
        ui.header.getChildAt(2).performClick();
        check(s.mode==1 && callbacks[0]==1 && s.width(host,800)==504);
        ui.header.getChildAt(4).performClick();
        check(s.settings);
        ui = new KeyboardPanel(host,s,301,new KeyboardSurface.Opacity(),
            () -> callbacks[0]++, () -> callbacks[1]++, () -> callbacks[2]++);
        KeyboardDiagnostics diagnostics = new KeyboardDiagnostics();
        Handler handler = new Handler(android.os.Looper.getMainLooper());
        ui.settings(diagnostics, host.getPackageName(), Runnable::run, handler, () -> s.settings);
        check(ui.header.getChildCount()==4 && ui.root.getChildCount()==3);
        check(ui.root.getChildAt(2) instanceof android.widget.ScrollView);
        check(ui.strip.getChildCount()==0 && ui.keys.getChildCount()==0 && ui.pages.getChildCount()==0);
        for (int index : new int[]{0,1,3,4}) check(((ViewGroup) ui.settingsBox.getChildAt(index)).getChildCount()==2);
        check(KeyboardDiagnostics.matches("#seq=1 char=12",1));
        check(!KeyboardDiagnostics.matches("#seq=10 char=12",1));
        KeyboardDiagnostics.Page page = diagnostics.new Page(host,host.getPackageName(),Runnable::run,handler,()->s.settings,()->{});
        page.report("日志", () -> "   "); drain(); check(diagnostics.message.contains("暂无日志"));
        page.report("测试", () -> "text"); drain(); check(diagnostics.message.contains("写入失败"));
        page.report("过期", () -> "text");
        ui.tools.getChildAt(0).performClick(); ui.header.getChildAt(3).performClick(); drain();
        check(!diagnostics.message.contains("写入失败"));
        check(callbacks[1]==1 && callbacks[2]==1);
        ui.header.getChildAt(1).performClick(); check(!s.settings && s.mode==1);
        ui = new KeyboardPanel(host,s,504,new KeyboardSurface.Opacity(),
            () -> callbacks[0]++, () -> callbacks[1]++, () -> callbacks[2]++);
        java.util.List<String> events = new java.util.ArrayList<>();
        ui.finish("", new KeyBinds.KeySet(), null,(code,mods) -> events.add(code+mods));
        ((ViewGroup)ui.keys.getChildAt(0)).getChildAt(0).performClick();
        ((ViewGroup)ui.keys.getChildAt(2)).getChildAt(0).performClick();
        check(events.equals(java.util.Collections.singletonList("Q"+KeyBinds.MOD_CTRL)));
        ui.header.getChildAt(3).performClick();
        check(s.mode==2 && s.width(host,800)==316);
        s.y=86; s.select("example"); check(s.y==86);
        s.select("next"); check(s.held==0 && s.y==0);
        check(KeyboardPanel.fit(new View(host),316,320,300,8)==266);
        System.out.println("Keyboard panel controls, modifiers and bounds: PASS");
    }
    public static void main(String[] args)throws Exception{
        materialTrial();
        panelTrial();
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
