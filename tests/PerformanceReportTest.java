package com.gibox.tool;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class PerformanceReportTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("gibox-reports").toFile();
        try {
            String lines = AppLog.line("runtime",20,"vulkan-skin-match Body",1000)
                + AppLog.line("converter",10,"conversion-log\n详细信息",2000)
                + AppLog.line("importer",20,"key-send abc",3000)
                + AppLog.line("runtime",40,"lod-error problem\nreason",4000);
            Files.write(new File(dir,AppLog.FILE).toPath(), lines.getBytes(StandardCharsets.UTF_8));
            String render = PerformanceReport.logs(dir,"render");
            check(render.contains("Body") && !render.contains("problem") && !render.contains("abc"));
            String convert = PerformanceReport.logs(dir,"import");
            check(convert.contains("详细信息") && !convert.contains("abc"));
            check(PerformanceReport.logs(dir,"input").contains("key-send"));
            check(PerformanceReport.logs(dir,"error").contains("reason"));
            check(PerformanceReport.logs(dir,"unknown").isEmpty());
            check(PerformanceReport.read(dir,null,1000).text.isEmpty());
            String data = "{\"version\":1,\"writtenAtMs\":4000,\"windowMs\":3000,\"enabled\":true,\"ready\":true,"
                + "\"gpuTextureBytes\":2097152,\"gpuGeometryBytes\":1048576,\"queueSubmits\":135,\"gpuEvictions\":0,\"mods\":["
                + "{\"name\":\"A\",\"skinDraws\":30,\"textureDraws\":15,\"hits\":29,\"misses\":1},"
                + "{\"name\":\"B\",\"skinDraws\":0,\"textureDraws\":0,\"hits\":0,\"misses\":0,\"lastDrawAtMs\":1000,"
                + "\"lastWindowMs\":3000,\"lastSkinDraws\":9,\"lastTextureDraws\":6,\"lastHits\":9,\"lastMisses\":0}]}";
            File sample = new File(dir,"mod-perf.json");
            Files.write(sample.toPath(), data.getBytes(StandardCharsets.UTF_8));
            PerformanceReport.Summary a = PerformanceReport.read(dir,"A",5000);
            check(a.detail.contains("10.0 次/秒") && a.detail.contains("5.0 次/秒") && !a.detail.contains("上次绘制"));
            check(a.global.contains("2.0 MiB") && a.global.contains("1.0 MiB"));
            PerformanceReport.Summary b = PerformanceReport.read(dir,"B",20000);
            check(b.time.contains("历史") && b.detail.contains("上次绘制") && !b.detail.contains("10.0 次/秒"));
            check(PerformanceReport.read(dir,null,5000).text.contains("2 个 MOD"));
            check(PerformanceReport.read(dir,"C",5000).detail.isEmpty());
            String measured = data.replace("\"mods\":", "\"availableBytes\":1048576,\"ramBytes\":8388608,\"rssBytes\":524288,"
                + "\"budgetBytes\":536870912,\"budgetUsedBytes\":431069594,\"textureLimitBytes\":1048576,\"textureUsedBytes\":2097152,"
                + "\"frameSamples\":179,\"avgFrameUs\":16667,\"p95FrameUs\":19000,\"p99FrameUs\":25000,\"fpsMilli\":60000,\"mods\":")
                .replace("\"name\":\"A\"", "\"name\":\"A\",\"skips\":2,\"planNs\":200000,\"planCalls\":10,\"lastMiss\":\"bones\"")
                .replace("\"name\":\"B\"", "\"name\":\"B\",\"textureBytes\":1048576,\"geometryBytes\":524288");
            Files.write(sample.toPath(), measured.getBytes(StandardCharsets.UTF_8));
            String report = PerformanceReport.read(dir,null,5000).text;
            check(report.contains("余 100.9 MiB") && report.contains("超出 1.0 MiB"));
            check(report.contains("60.0 FPS") && report.contains("P99 25.0 ms") && report.contains("RSS 0.5 MiB"));
            check(report.contains("1. B\n独占 1.5 MiB") && report.contains("跳过原绘制 2") && report.contains("20.0 µs/次") && report.contains("bones"));
            check(!report.contains("阶段累计"));
            String phases = measured.replace("\"planNs\":200000", "\"planNs\":10000000,\"waitNs\":1000000,\"prepareNs\":2000000,\"logicNs\":6000000,\"assembleNs\":1000000,\"logicSetupNs\":1200000,\"logicEvalNs\":4500000,\"logicFinalizeNs\":300000")
                .replace("\"lastHits\":9", "\"lastHits\":9,\"lastPlanCalls\":9,\"lastPlanNs\":7000000,\"lastWaitNs\":3000000,\"lastPrepareNs\":1000000,\"lastLogicNs\":0,\"lastAssembleNs\":3000000");
            Files.write(sample.toPath(), phases.getBytes(StandardCharsets.UTF_8));
            String current = PerformanceReport.read(dir,"A",5000).detail;
            check(current.contains("INI 阶段拆分 · 准备 1.2 ms · 命令求值 4.5 ms · 结果处理 0.3 ms"));
            check(current.contains("锁等待 1.0 · 准备 2.0 · INI 执行 6.0 · 组装 1.0") && current.contains("耗时最长 · INI 执行"));
            String previous = PerformanceReport.read(dir,"B",5000).detail;
            check(previous.indexOf("上次绘制") >= 0 && previous.indexOf("阶段累计") > previous.indexOf("上次绘制"));
            check(previous.contains("耗时最长 · 锁等待、组装") && !previous.contains("INI 执行 6.0"));
            Files.write(sample.toPath(), new byte[]{123});
            check(PerformanceReport.read(dir,null,5000).text.isEmpty());
            System.out.println("Performance report: PASS (categories, recent window, per-mod isolation, stale and invalid data)");
        } finally { ModelConverter.remove(dir); }
    }
}
