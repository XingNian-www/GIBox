package com.gibox.tool;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared, off-main-thread readers for both keyboards and the app. */
final class PerformanceReport {
    private static final Pattern RECORD = Pattern.compile(
        "(?m)^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d,\\d{3}) (\\d+) (\\S+) (DEBUG|INFO|WARNING|ERROR) ([^\\n]*+(?:\\n    [^\\n]*+)*+)");

    static String logs(String pkg, String kind) {
        return logs(Control.shared(pkg), kind);
    }

    static String logs(File dir, String kind) {
        String title;
        switch (kind) {
            case "render": title = "渲染"; break;
            case "import": title = "导入与转换"; break;
            case "input": title = "键盘与菜单"; break;
            case "error": title = "警告与错误"; break;
            default: return "";
        }
        ArrayDeque<String> rows = new ArrayDeque<>();
        int length = 0;
        Matcher m = RECORD.matcher(AppLog.tail(new File(dir, AppLog.FILE), 512 * 1024));
        while (m.find()) {
            String logger = m.group(3), level = m.group(4), msg = m.group(5);
            String tag = msg.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            boolean input = tag.contains("keyboard") || tag.startsWith("key-") || tag.startsWith("menu")
                || tag.startsWith("vulkan-key-") || logger.contains("keyboard") || logger.contains("menu");
            boolean conversion = !input && (logger.equals("converter") || logger.equals("importer") &&
                (tag.contains("convert") || tag.contains("import") || tag.startsWith("hash-update") || tag.startsWith("hash-history") ||
                 tag.startsWith("导入") || tag.startsWith("转换") || tag.startsWith("编译")));
            boolean render = !input && !conversion && !tag.contains("perf") && !tag.contains("lod-") &&
                (logger.equals("vulkan") || tag.startsWith("vulkan-") || tag.startsWith("texture-") || tag.startsWith("skin-"));
            if (!(kind.equals("input") && input || kind.equals("import") && conversion || kind.equals("render") && render ||
                  kind.equals("error") && (level.equals("WARNING") || level.equals("ERROR")))) continue;
            if (msg.length() > 2000) msg = msg.substring(0, 950) + "\n    … 已省略中段 …\n    " + msg.substring(msg.length() - 950);
            String line = m.group(1).substring(5) + " [" + m.group(2) + "] " + logger + " " + level + "  " + msg + "\n";
            rows.addLast(line);
            length += line.length();
            while (rows.size() > 60 || length > 24000) length -= rows.removeFirst().length();
        }
        String keyboard = kind.equals("input") ? AppLog.tail(new File(dir, "keyboard.txt"), 4096).trim() : "";
        if (rows.isEmpty() && keyboard.isEmpty()) return "";
        StringBuilder out = new StringBuilder("GIBox · ").append(title).append("\n");
        if (!rows.isEmpty()) out.append("最近 ").append(rows.size()).append(" 条 · 按时间升序\n");
        for (String row : rows) out.append(row);
        if (!keyboard.isEmpty()) out.append("\n悬浮窗事件\n").append(keyboard);
        return out.toString().trim();
    }

    static String storage(File model) {
        if (model == null || !model.isDirectory()) return "暂无转换产物";
        long total = 0, gpu = 0;
        int count = 0, visited = 0;
        ArrayDeque<File> queue = new ArrayDeque<>();
        queue.add(model);
        while (!queue.isEmpty()) {
            File dir = queue.removeFirst();
            File[] files = dir.listFiles();
            if (files == null) return "无法读取转换目录";
            for (File file : files) {
                if (++visited > 30000) return "目录过大，已停止统计";
                if (java.nio.file.Files.isSymbolicLink(file.toPath())) continue;
                if (file.isDirectory()) queue.add(file);
                else if (file.isFile()) {
                    long bytes = file.length();
                    total += bytes;
                    count++;
                    if (dir.getName().equals("gpu") && file.getName().endsWith(".bin")) gpu += bytes;
                }
            }
        }
        return "磁盘 " + decimal(total/1048576.0) + " MiB · " + count + " 个文件 · 含 GPU 贴图 " + decimal(gpu/1048576.0) + " MiB";
    }

    static String all(String pkg) { return read(Control.shared(pkg), null, System.currentTimeMillis()).text; }
    static Summary one(String pkg, String name) { return read(Control.shared(pkg), name, System.currentTimeMillis()); }

    static final class Summary {
        final String time, activity, detail, global, text;
        Summary(String time, String activity, String detail, String global) {
            this.time = time; this.activity = activity; this.detail = detail; this.global = global;
            text = global.isEmpty() ? "" : "GIBox · 性能采样\n" + time + "\n" + global + "\n\n" + activity + "\n" + detail;
        }
    }

    private static long number(Map<String,Object> data, String key) {
        return Json.integer(data.get(key), key, 0, 9007199254740991L);
    }
    private static String decimal(double d) { return String.format(Locale.ROOT, "%.1f", d); }
    private static String stamp(long ms) { return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(new Date(ms)); }
    private static long opt(Map<String,Object> row, String field) {
        return row.containsKey(field) ? number(row, field) : 0;
    }
    private static String mib(long bytes) { return decimal(bytes / 1048576.0) + " MiB"; }
    private static String room(long used, long limit) {
        String amount = used > limit ? "超出 " + mib(used-limit) : "余 " + mib(limit-used);
        return amount + "（已用 " + mib(used) + " / " + mib(limit) + "）";
    }
    private static String overview(Map<String,Object> data) {
        StringBuilder out = new StringBuilder();
        if (data.containsKey("availableBytes") && opt(data,"ramBytes") > 0) {
            out.append("系统可用 ").append(mib(number(data,"availableBytes"))).append(" / ").append(mib(number(data,"ramBytes")));
        } else out.append("系统可用内存暂无数据");
        if (opt(data,"rssBytes") > 0) out.append("\n游戏进程 RSS ").append(mib(number(data,"rssBytes")));
        long limit = opt(data,"budgetBytes");
        if (limit > 0) {
            out.append("\nGIBox 总预算 · ").append(room(number(data,"budgetUsedBytes"),limit));
            out.append("\n其中贴图额度 · ").append(room(number(data,"textureUsedBytes"),number(data,"textureLimitBytes")));
        } else out.append("\nGIBox 预算暂无数据");
        long samples = opt(data,"frameSamples");
        if (samples >= 2) {
            out.append("\n呈现 ").append(decimal(number(data,"fpsMilli") / 1000.0)).append(" FPS · ").append(samples).append(" 个帧间隔")
                .append("\n平均 ").append(decimal(number(data,"avgFrameUs") / 1000.0))
                .append(" ms · P95 ").append(decimal(number(data,"p95FrameUs") / 1000.0))
                .append(" ms · P99 ").append(decimal(number(data,"p99FrameUs") / 1000.0)).append(" ms");
        } else out.append("\n呈现帧间隔样本不足");
        out.append("\n全局贴图 ").append(mib(number(data,"gpuTextureBytes"))).append(" · 模型 ").append(mib(number(data,"gpuGeometryBytes")));
        long shared = opt(data,"sharedTextureBytes") + opt(data,"sharedGeometryBytes");
        if (shared > 0) out.append("\n其中共享资源 ").append(mib(shared));
        return out.append("\n队列提交 ").append(number(data,"queueSubmits")).append(" · 资源驱逐 ").append(number(data,"gpuEvictions")).toString();
    }
    private static final String[] PHASE_NAMES = {"锁等待", "准备", "INI 执行", "组装"};
    private static final String[] PHASE_KEYS = {"waitNs", "prepareNs", "logicNs", "assembleNs"};
    private static final String[] LAST_PHASE_KEYS = {"lastWaitNs", "lastPrepareNs", "lastLogicNs", "lastAssembleNs"};
    private static void phases(StringBuilder out, Map<String,Object> row, boolean last) {
        String[] keys = last ? LAST_PHASE_KEYS : PHASE_KEYS;
        long[] ns = new long[keys.length];
        long peak = 0;
        for (int i = 0; i < keys.length; i++) {
            if (!row.containsKey(keys[i])) return;
            ns[i] = number(row, keys[i]);
            peak = Math.max(peak, ns[i]);
        }
        if (peak == 0) return;
        StringBuilder slowest = new StringBuilder();
        out.append("\n阶段累计（ms）");
        for (int i = 0; i < ns.length; i++) {
            if (ns[i] == peak) {
                if (slowest.length() > 0) slowest.append('、');
                slowest.append(PHASE_NAMES[i]);
            }
            out.append(i == 0 ? " " : " · ").append(PHASE_NAMES[i]).append(' ')
                .append(ns[i] > 0 && ns[i] < 50000 ? "<0.05" : decimal(ns[i] / 1000000.0));
        }
        out.append("\n耗时最长 · ").append(slowest);
        String[] nested = last
            ? new String[]{"lastLogicSetupNs","lastLogicEvalNs","lastLogicFinalizeNs"}
            : new String[]{"logicSetupNs","logicEvalNs","logicFinalizeNs"};
        if (row.containsKey(nested[0]) && row.containsKey(nested[1]) && row.containsKey(nested[2])) {
            out.append("\nINI 阶段拆分 · 准备 ").append(decimal(number(row,nested[0])/1000000.0))
                .append(" ms · 命令求值 ").append(decimal(number(row,nested[1])/1000000.0))
                .append(" ms · 结果处理 ").append(decimal(number(row,nested[2])/1000000.0)).append(" ms");
        }
    }
    private static void planner(StringBuilder out, Map<String,Object> row, boolean last) {
        long calls=opt(row,last?"lastPlanCalls":"planCalls"), ns=opt(row,last?"lastPlanNs":"planNs");
        if (calls > 0) {
            out.append("\n跳过原绘制 ").append(opt(row,last?"lastSkips":"skips"))
                .append(" · 计划耗时 ").append(decimal(ns/1000000.0)).append(" ms（均 ").append(decimal(ns/1000.0/calls)).append(" µs/次）");
            phases(out, row, last);
        }
        if (!last && row.get("lastMiss") instanceof String) out.append("\n最近失败原因 · ").append(row.get("lastMiss"));
    }
    private static long resident(Map<String,Object> row) { return opt(row,"geometryBytes") + opt(row,"textureBytes"); }
    private static String stats(long skin, long textures, long hits, long misses, long ms) {
        return "蒙皮 " + skin + " · 贴图 " + textures + " · 命中 " + hits + " · 未命中 " + misses +
            (ms > 0 ? "\n蒙皮 " + decimal(skin * 1000.0 / ms) + " 次/秒 · 贴图 " + decimal(textures * 1000.0 / ms) + " 次/秒" : "");
    }
    static Summary read(File dir, String name, long now) {
        File file = new File(dir, "mod-perf.json");
        if (!file.isFile()) return new Summary("暂无采样", "请在游戏中启用 MOD 并显示目标角色或场景", "", "");
        try {
            Map<String,Object> data = Json.obj(Json.read(file, 2L << 20), "性能采样");
            Json.integer(data.get("version"), "version", 1, 1);
            long at = number(data, "writtenAtMs"), ms = number(data, "windowMs");
            boolean enabled = Json.bool(data.get("enabled"), "enabled", false);
            boolean ready = Json.bool(data.get("ready"), "ready", false);
            String time = (at > now || now - at > 12000 ? "历史记录" : "最近采样") + " · " + stamp(at) + " · " + decimal(ms / 1000.0) + " 秒";
            String global = overview(data);
            StringBuilder rows = new StringBuilder();
            int found = 0;
            java.util.List<Map<String,Object>> mods = new java.util.ArrayList<>();
            for (Object o : Json.arr(data.get("mods"), "mods", 0, 16384)) mods.add(Json.obj(o,"MOD"));
            if (name == null) mods.sort((a,b) -> Long.compare(resident(b), resident(a)));
            for (Map<String,Object> mod : mods) {
                String key = Json.str(mod.get("name"), "name", 1024);
                if (name != null && !key.equals(name)) continue;
                long skin = number(mod,"skinDraws"), tex = number(mod,"textureDraws");
                long hits = number(mod,"hits"), misses = number(mod,"misses");
                if (rows.length() > 32000) { rows.append("\n… 其余 MOD 已省略"); break; }
                if (found++ > 0) rows.append("\n\n");
                if (name == null) rows.append(found).append(". ").append(key).append('\n');
                if (mod.containsKey("geometryBytes")) rows.append("独占 ").append(mib(resident(mod))).append(" · 模型 ")
                    .append(mib(number(mod,"geometryBytes"))).append(" · 贴图 ").append(mib(number(mod,"textureBytes"))).append('\n');
                else rows.append("独占资源暂无归属数据\n");
                rows.append(stats(skin, tex, hits, misses, ms));
                planner(rows,mod,false);
                if (skin == 0 && tex == 0 && mod.containsKey("lastDrawAtMs") && number(mod,"lastDrawAtMs") > 0) {
                    long last = number(mod,"lastWindowMs");
                    rows.append("\n上次绘制 · ").append(stamp(number(mod,"lastDrawAtMs"))).append(" · ").append(decimal(last/1000.0)).append(" 秒\n")
                        .append(stats(number(mod,"lastSkinDraws"), number(mod,"lastTextureDraws"), number(mod,"lastHits"), number(mod,"lastMisses"), last));
                    planner(rows,mod,true);
                }
            }
            String activity = !enabled ? "MOD 总开关已关闭" : !ready || ms == 0 ? "正在等待完整采样" : found == 0 ? "本次采样未记录 MOD" :
                name == null ? "共 " + mods.size() + " 个 MOD · 按可归属独占资源降序" : "本次绘制与蒙皮匹配";
            return new Summary(time, activity, rows.toString(), global);
        } catch (Exception invalid) {
            return new Summary("采样不可用", "请等待下一次采样", "", "");
        }
    }
}
