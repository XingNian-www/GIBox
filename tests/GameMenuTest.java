package com.gibox.tool;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class GameMenuTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void write(Path p,String text)throws Exception{Files.write(p,text.getBytes(StandardCharsets.UTF_8));}
    public static void main(String[] args)throws Exception{
        check("left".equals(GameMenuSession.touchButton(499,true,true)));
        check("right".equals(GameMenuSession.touchButton(500,true,true)));
        check("left".equals(GameMenuSession.touchButton(900,true,false)));
        check(GameMenuSession.touchButton(100,false,true)==null);
        check(GameMenuSession.touchButton(600,false,false)==null);
        Path root=Paths.get("build/host/game-menu"),dir=root.resolve("menu2d");Files.createDirectories(dir);
        write(dir.resolve("menu.json"),Json.write(Json.of("main","m","files",Collections.singletonList(Json.of("file","menu2d/test.ini","namespace","m")),"resources",Json.of("resourcepanel","menu2d/panel.dds"))));
        write(dir.resolve("panel.dds"),"fixture");
        write(dir.resolve("test.ini"),"[Constants]\nglobal $menu = 0\nglobal $hat = 0\nglobal $left = 0\nglobal $right = 0\n"
            +"[KeyPanelVisibility]\nkey = P\ntype = cycle\n$menu = 0,1\n"
            +"[KeyLeft]\nkey = VK_LBUTTON\ntype = hold\n$left = 1\n[KeyRight]\nkey = VK_RBUTTON\ntype = hold\n$right = 1\n"
            +"[Present]\nif $menu\nif cursor_x > 0.69 && cursor_x < 0.71 && cursor_y > 0.24 && cursor_y < 0.26\nif $left\n$hat = 2\nelse if $right\n$hat = 0\nendif\nendif\n"
            +"x87 = 0.4\ny87 = 0.3\nz87 = 0.5\nw87 = 0.1\nps-t127 = ResourcePanel\nrun = CustomShaderPanel\nendif\n[CustomShaderPanel]\ndraw = 4,0\n[ResourcePanel]\nfilename = panel.dds\n");
        GameMenuSession.Engine engine=input->{
            Path in=root.resolve("request.json"),out=root.resolve("reply.json");write(in,input);
            check(new ProcessBuilder(args[0],"--menu2d",in.toString()).redirectOutput(out.toFile()).start().waitFor()==0);
            return new String(Files.readAllBytes(out),StandardCharsets.UTF_8);
        };
        Variants v=new Variants();v.values.put("$outfit",Arrays.asList(0,1));KeyBinds.KeySet keys=new KeyBinds.KeySet();
        keys.bundles.put("$outfit",new KeyBinds.Bundle("$outfit",Arrays.asList("$hat"),Arrays.asList(Arrays.asList(0),Arrays.asList(2))));
        GameMenuSession s=new GameMenuSession(root.toFile(),keys,v,Collections.singletonMap("$outfit",0));
        Map<String,Object> initial=s.frame(null,null,engine);check(s.accept(initial,false).isEmpty());
        check(s.texture("resourceMissingDecoration")==null);
        Json.arr(initial.get("quads"),"initially hidden",0,0);
        Map<String,Object> first=s.press("P",0,engine);check(s.accept(first,false).isEmpty());
        String session=(String)s.request.get("keyboardSession");
        for(int n=0;n<4;n++){
            Map<String,Object> next=s.press("P",0,engine);
            Json.arr(next.get("quads"),"cycle visibility",n%2,n%2);
            check(s.accept(next,false).isEmpty()&&session.equals(s.request.get("keyboardSession")));
        }
        Map<String,Object> q=Json.obj(Json.arr(first.get("quads"),"quads",1,1).get(0),"quad");
        check(s.texture((String)q.get("texture")).getName().equals("panel.dds"));
        GameMenuSession.Bounds box=new GameMenuSession.Bounds();
        box.include(2560*Json.finite(q.get("x"),"x"),1440*Json.finite(q.get("y"),"y"),2560*Json.finite(q.get("w"),"w"),1440*Json.finite(q.get("h"),"h"));
        check(s.accept(s.frame(box.click(0.2f,0.5f,false),null,engine),true).isEmpty());
        check(s.accept(s.frame(box.click(0.5f,0.5f,false),null,engine),true).equals(Collections.singletonMap("$outfit",1)));
        check(s.accept(s.frame(box.click(0.5f,0.5f,true),null,engine),true).equals(Collections.singletonMap("$outfit",0)));
        check(s.accept(s.frame(null,Collections.singletonMap("$outfit",1),engine),false).isEmpty());
        check(((Number)s.previous.get("$hat")).intValue()==2);
        // Runtime-logic mods without static variants still propagate changed integer persist variables on click.
        GameMenuSession runtimeOnly=new GameMenuSession(root.toFile(),new KeyBinds.KeySet(),null,Collections.emptyMap());
        check(runtimeOnly.accept(runtimeOnly.press("P",0,engine),false).isEmpty());
        check(runtimeOnly.accept(runtimeOnly.frame(box.click(0.5f,0.5f,false),null,engine),true).equals(Collections.singletonMap("$hat",2)));
        write(root.resolve("morph.json"),Json.write(Json.of("crc32",4294967294L,"defaults",Json.of("$amount",0))));
        GameMenuSession sliders=new GameMenuSession(root.toFile(),keys,v,Collections.emptyMap());
        sliders.publish(Json.of("vars",Json.of("$amount",0.375,"$unrelated",5)));
        Map<String,Object> saved=Json.obj(Json.read(root.resolve("morph-input.json").toFile(),32768),"morph input");
        check(Json.obj(saved.get("values"),"values").equals(Collections.singletonMap("$amount",0.375)));
        GameMenuSession restored=new GameMenuSession(root.toFile(),keys,v,Collections.emptyMap());
        restored.frame(null,null,engine);
        check(Json.obj(restored.request.get("vars"),"seed").get("$amount").equals(0.375));
        Path ini=root.resolve("buttons.ini");
        write(ini,"[Constants]\nglobal persist $coat = 1\nglobal $mx = 0.5\n[Constants]\nglobal $style = 0\nglobal $timer = 0\n"
            +"[CommandListCursor]\nif $mx > 0.2\n$timer = 1\nendif\n"
            +"[KeyMouse]\nkey = VK_LBUTTON\nrun = CommandListClick\n[CommandListClick]\nrun = CommandListNested\n"
            +"[CommandListNested]\n$coat = 1 - $coat\n$style = $style + 1\nif $style > 2\n$style = 0\nendif\n"
            +"[CommandListOther]\n$timer = 1 - $timer\n"
            +"[TextureOverrideCoat]\nif $coat && $style == 0\ndrawindexed = 3,0,0\nendif\n");
        ModelConverter.Ini config=new ModelConverter.Ini(root.toFile(),ini.toFile());
        Map<String,TreeSet<Integer>> controls=MenuPackage.controls(config);
        check(controls.get("$coat").equals(new TreeSet<>(Arrays.asList(0,1))));
        check(controls.get("$style").equals(new TreeSet<>(Arrays.asList(0,1,2))));
        check(config.choices.get("$timer").size()==1);
        // Live Vulkan projection needs the same draw control, without exporting UI-only state.
        check(controls.size()==2&&!controls.containsKey("$timer")&&config.choices.get("$coat").size()==1);
        System.out.println("Game menu PASS: touch mapping, nested toggles, bounded cycles, native frame, bounds, hit/miss, right click, bundles, keyboard refresh, fractional controls");
    }
}
