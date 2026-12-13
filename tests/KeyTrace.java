// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;
import java.util.*;
import java.io.File;
import java.nio.file.Files;

public class KeyTrace {
    static class Session {
        KeyBinds.KeySet keys;
        Map<String,Integer> vars=new HashMap<>(), state=new HashMap<>();
        Set<String> held=new HashSet<>();
        Session(String text)throws Exception {
            File f=Files.createTempFile("key-trace", ".json").toFile();
            try {
                KeyBinds.writeJson(f,KeyBinds.extractFromTexts(Collections.singletonList(text),null,null));
                keys=KeyBinds.readJson(f);
            } finally {Files.delete(f.toPath());}
            vars.putAll(keys.defaults);
        }
        void tap(String key) {
            KeyBinds.TriggerResult r=KeyBinds.trigger(keys,key,0,vars,null,null,keys.defaults,state,held);
            vars.putAll(r.rawState);
        }
    }
    public static void main(String[] args)throws Exception {
        for(int flags=0;flags<4;flags++) for(int init:new int[]{0,1,9}) for(String seq:new String[]{"AAABBBAB","BBBAAABA"}) {
            Session s=new Session("[Constants]\nglobal $x = "+init+"\nglobal $y = 3\n[KeyPick]\nkey = A\nback = B\ntype = cycle\nsmart = "+(flags&1)+"\nwrap = "+(flags>>1)+"\n$x = 0,1,2,\n$y = 3,4\ncondition = 1,0,1\n");
            KeyBinds.Entry e=s.keys.entries.get(0);
            for(char k:seq.toCharArray()) {
                s.tap(String.valueOf(k));
                System.out.println(s.state.getOrDefault(e.stateKey(),-1)+" "+s.vars.get("$x")+" "+s.vars.get("$y"));
            }
        }
        Session h=new Session("[Constants]\nglobal $x = 0\n[KeyHold]\nkey = H\ntype = hold\ncondition = $x == 7\n$x = 1\n[KeyToggle]\nkey = T\ntype = toggle\n$x = 3\n");
        h.vars.put("$x",7);
        for(String k:new String[]{"H","T","H","T","T","T"}){h.tap(k);System.out.println(h.vars.get("$x"));}
    }
}
