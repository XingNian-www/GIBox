// SPDX-License-Identifier: GPL-3.0-only
package com.gibox.tool;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic scalar subset of XXMI CommandList.cpp. Never short-circuit parsing the RHS. */
final class MigotoExpr {
    private static final Pattern NUMBER=Pattern.compile("0x[0-9a-f]+|0b[01]+|(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:e[+-]?[0-9]+)?");
    private static final Pattern NAME=Pattern.compile("\\$(?:\\\\[^\\\\]+\\\\[a-z0-9_.\\\\]+|[a-z0-9_.]+)|[pvchdg]s-(?:cb|[tus])[0-9]+|[a-z_][a-z0-9_]*");
    private static final Pattern SLOT=Pattern.compile("vb[0-9]+|ib|[pvchdg]s-(?:cb|[tus])[0-9]+|o[0-9]+|od|bb|backbuffer|swapchain|realswapchain|fakeswapchain");
    private static final Pattern INI_PARAM=Pattern.compile("[xyzw][0-9]*");
    private static final String[] OPS={"===","!==","<<",">>","==","!=","//","<=",">=","&&","||","**","&","|","^","*","/","%","+","-","<",">"};
    private final String text;
    private final Map<String,Integer> vars;
    private final int filter;
    private final boolean keyboard;
    private int pos;

    MigotoExpr(String text,Map<String,Integer> vars,int filter,boolean keyboard) {
        this.text=MigotoIni.lower(text); this.vars=vars; this.filter=filter; this.keyboard=keyboard;
    }
    private IllegalArgumentException error() { return new IllegalArgumentException("不支持的表达式："+text+" @"+pos); }
    private void ws() { while(pos<text.length() && Character.isWhitespace(text.charAt(pos))) pos++; }
    private boolean take(char c) {
        ws(); if(pos>=text.length() || text.charAt(pos)!=c) return false;
        pos++; return true;
    }
    float eval() {
        float v=expression(1,0); ws();
        if(pos!=text.length()) throw error();
        return v;
    }
    private static int priority(String op) {
        switch(op) {
            case "||":return 1; case "&&":return 2; case "|":return 3; case "^":return 4; case "&":return 5;
            case "==":case "!=":case "===":case "!==":return 6;
            case "<":case ">":case "<=":case ">=":return 7;
            case "<<":case ">>":return 8;
            case "+":case "-":return 9;
            case "*":case "/":case "//":case "%":return 10;
            case "**":return 11;
            default:throw new AssertionError(op);
        }
    }
    private float expression(int min,int depth) {
        float left=atom(depth);
        while(true) {
            ws(); if(pos==text.length() || text.charAt(pos)==')') return left;
            String op=null;
            for(String candidate:OPS) if(text.startsWith(candidate,pos)){ op=candidate; break; }
            if(op==null) throw error();
            int prec=priority(op);
            if(prec<min) return left;
            pos+=op.length();
            float right=expression(op.equals("**")?prec:prec+1,depth+1);
            left=binary(op,left,right);
        }
    }
    private static int integer(float f) {
        return Float.isNaN(f) || f>=2147483648f ? Integer.MIN_VALUE : (int)f;
    }
    private static float binary(String op,float a,float b) {
        switch(op) {
            case "**":return (float)Math.pow(a,b);
            case "*":return a*b; case "/":return a/b; case "//":return (float)Math.floor(a/b); case "%":return a%b;
            case "+":return a+b; case "-":return a-b;
            case "<<":return integer(a)<<integer(b); case ">>":return integer(a)>>integer(b);
            case "<":return a<b?1:0; case ">":return a>b?1:0; case "<=":return a<=b?1:0; case ">=":return a>=b?1:0;
            case "==":return a==b?1:0; case "!=":return a!=b?1:0;
            case "===":return Float.floatToRawIntBits(a)==Float.floatToRawIntBits(b)?1:0;
            case "!==":return Float.floatToRawIntBits(a)!=Float.floatToRawIntBits(b)?1:0;
            case "&":return integer(a)&integer(b); case "^":return integer(a)^integer(b); case "|":return integer(a)|integer(b);
            case "&&":return a!=0 && b!=0?1:0; case "||":return a!=0 || b!=0?1:0;
            default:throw new AssertionError(op);
        }
    }
    private float atom(int depth) {
        if(depth>96) throw error();
        if(take('!')) return atom(depth+1)==0?1:0;
        if(take('~')) return ~integer(atom(depth+1));
        if(take('-')) return -atom(depth+1);
        if(take('+')) return atom(depth+1);
        if(take('(')) {
            float v=expression(1,depth+1);
            if(!take(')')) throw error();
            return v;
        }
        Matcher m=NUMBER.matcher(text).region(pos,text.length());
        if(m.lookingAt()) {
            String token=m.group(); pos=m.end();
            if(token.startsWith("0x")) return Long.parseLong(token.substring(2),16);
            if(token.startsWith("0b")) return Long.parseLong(token.substring(2),2);
            return Float.parseFloat(token);
        }
        m=NAME.matcher(text).region(pos,text.length());
        if(!m.lookingAt()) throw error();
        String id=m.group(); pos=m.end();
        if(id.startsWith("$")) {
            Integer value=vars.get(id);
            if(value==null && keyboard && id.contains("\\")) value=vars.get("$"+id.substring(id.lastIndexOf('\\')+1));
            if(value!=null) return value;
            if(keyboard) return 0;
            throw new IllegalArgumentException("未知变量："+id);
        }
        if(id.equals("draw_type")) return 1;
        if(id.equals("null")) return -0.0f;
        if(SLOT.matcher(id).matches()) return filter;
        if(isZeroKeyword(id) || INI_PARAM.matcher(id).matches()) return 0;
        if(id.equals("inf")) return Float.POSITIVE_INFINITY;
        if(id.equals("nan")) return Float.NaN;
        float r=atom(depth+1);
        switch(id) {
            case "abs":return Math.abs(r); case "sign":return r>0?1:r<0?-1:0;
            case "floor":return (float)Math.floor(r); case "ceil":return (float)Math.ceil(r);
            case "trunc":return (float)(r<0?Math.ceil(r):Math.floor(r));
            case "round":return Math.copySign((float)Math.floor(Math.abs((double)r)+0.5),r);
            case "frac":return r-(float)Math.floor(r);
            case "sqrt":return (float)Math.sqrt(r); case "rsqrt":return 1f/(float)Math.sqrt(r);
            case "saturate":return r>0?Math.min(r,1):0;
            case "countbits":return Integer.bitCount(Math.abs(r)>=0x1p63f?0:(int)(long)r);
            case "sin":return (float)Math.sin(r); case "cos":return (float)Math.cos(r); case "tan":return (float)Math.tan(r);
            case "asin":return (float)Math.asin(r); case "acos":return (float)Math.acos(r); case "atan":return (float)Math.atan(r);
            case "exp":return (float)Math.exp(r); case "exp2":return (float)Math.pow(2,r);
            case "log":return (float)Math.log(r); case "log2":return (float)(Math.log(r)/Math.log(2));
            case "random":return 0;
            default:throw error();
        }
    }
    private static boolean isZeroKeyword(String id) {
        switch(id) {
            case "vs":case "hs":case "ds":case "gs":case "ps":case "cs":
            case "vertex_count":case "index_count":case "instance_count":
            case "first_vertex":case "first_index":case "first_instance":
            case "indirect_offset":
            case "thread_group_count_x":case "thread_group_count_y":case "thread_group_count_z":
            case "rt_width":case "rt_height":case "res_width":case "res_height":
            case "window_width":case "window_height":
            case "cursor_showing":case "cursor_screen_x":case "cursor_screen_y":
            case "cursor_window_x":case "cursor_window_y":case "cursor_x":case "cursor_y":
            case "cursor_hotspot_x":case "cursor_hotspot_y":
            case "scissor_left":case "scissor_top":case "scissor_right":case "scissor_bottom":
            case "time":case "frame_number":case "frame_time":case "fps":
            case "hunting":case "frame_analysis":case "effective_dpi":case "sli":
            case "stereo_active":case "stereo_available":
            case "draw_number":case "dispatch_number":
                return true;
            default:return false;
        }
    }
}
