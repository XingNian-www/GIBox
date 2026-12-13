// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** One JSON array of [path,text] pairs per input line; snapshots preserve insertion order. */
public final class IniDump {
    public static void main(String[] args) throws Exception {
        BufferedReader input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        PrintWriter output=new PrintWriter(new OutputStreamWriter(System.out,StandardCharsets.UTF_8),true);
        for (String row;(row=input.readLine())!=null;) {
            MigotoIni ini=new MigotoIni(true);
            for (Object item:(List<?>)Json.parse(row)) {
                List<?> file=(List<?>)item;
                ini.add((String)file.get(0),(String)file.get(1));
            }
            List<Object> sections=new ArrayList<>();
            for (MigotoIni.Section s:ini.sections.values()) {
                List<Object> lines=new ArrayList<>();
                for (MigotoIni.Line l:s.lines) lines.add(Arrays.asList(l.number,l.file,l.ns,l.raw,l.hasEquals,l.key,l.val));
                sections.add(Json.of("name",s.name,"ns",s.ns,"path",s.path,"lines",lines));
            }
            output.println(Json.write(Json.of("sections",sections,"warnings",new ArrayList<>(ini.warnings))).replace("\n",""));
        }
    }
}
