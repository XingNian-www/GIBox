// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.io.*;
import java.util.*;

public final class ExprDump {
    public static void main(String[] args) throws Exception {
        Map<String,Integer> env=Collections.singletonMap("$a",3);
        java.nio.file.Path sample=java.nio.file.Files.createTempFile("expr-probe-", ".ini");
        ModelConverter.Ini ini;
        try { ini=new ModelConverter.Ini(sample.getParent().toFile(),sample.toFile()); }
        finally { java.nio.file.Files.delete(sample); }
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in,"UTF-8"));
        for (String text;(text=in.readLine())!=null;) {
            float value=new ModelConverter.Expr(text,env).eval();
            boolean enabled=KeyBinds.evalCondition(text,env);
            if(enabled!=(value!=0)) throw new AssertionError("keyboard vs converter: "+text);
            ModelConverter.Section section=new ModelConverter.Section("CommandListProbe");
            section.lines.addAll(Arrays.asList("if "+text,"$pre = 11","post $post = 12","else","$pre = 21","post $post = 22","endif"));
            List<String> active=ini.active(section,env,0);
            if(active.size()!=2) throw new AssertionError("branch: "+text+" -> "+active);
            String draw=value>=Integer.MIN_VALUE && value<2147483648f ? " "+new ModelConverter.Expr(text,env).drawInt() : "";
            System.out.println(Integer.toUnsignedString(Float.floatToRawIntBits(value))+" "+active.get(0).split(" = ")[1]+" "+active.get(1).split(" = ")[1]+draw);
        }
    }
}
