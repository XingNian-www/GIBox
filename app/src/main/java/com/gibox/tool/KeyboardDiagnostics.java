package com.gibox.tool;

import android.content.Context;
import android.os.Handler;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Shared between panel rebuilds. Only the latest request in the current window can copy. */
final class KeyboardDiagnostics {
    private String client;
    private int request;
    String message = "选择要复制的诊断内容";
    String snapshot = "";
    boolean materialPage;
    private boolean refreshOnOpen, applied;
    private MaterialDiag.State data;
    private int index;
    interface Reader { MaterialDiag.State read(String pkg) throws Exception; }
    interface Writer { void apply(String pkg, String id, int mode) throws Exception; }
    private final Reader reader;
    private final Writer writer;

    KeyboardDiagnostics() { this(MaterialDiag::read, MaterialDiag::apply); }
    KeyboardDiagnostics(Reader reader, Writer writer) { this.reader = reader; this.writer = writer; }

    private int count() { return data == null ? 0 : data.parts.size(); }
    private MaterialDiag.Part part() { return count() == 0 ? null : data.parts.get(index); }
    String selection() {
        return part() == null ? "暂无部件，显示角色后点刷新" : (index + 1) + "/" + count() + "  " + part().label;
    }
    String materialStatus() { return data == null ? "" : data.status; }

    void bind(String pkg) {
        if (!pkg.equals(client)) {
            client = pkg;
            snapshot = "";
            materialPage = applied = refreshOnOpen = false;
            data = null;
            cancel();
        }
    }

    void cancel() {
        ++request;
        refreshOnOpen = materialPage;
        message = "选择要复制的诊断内容";
    }

    static boolean matches(String text, long seq) {
        return seq > 0 && text != null && text.startsWith("#seq=" + seq + " ");
    }

    static boolean copy(Context context, String label, String text) {
        if (text == null || text.trim().isEmpty()) return false;
        try {
            Object service = Context.class.getMethod("getSystemService", String.class).invoke(context, "clipboard");
            if (service == null) return false;
            Class<?> data = Class.forName("android.content.ClipData");
            Object clip = data.getMethod("newPlainText", CharSequence.class, CharSequence.class)
                .invoke(null, "GIBox " + label, text);
            Class.forName("android.content.ClipboardManager").getMethod("setPrimaryClip", data).invoke(service, clip);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    interface Report { String read() throws Exception; }

    final class Page {
        final Context context;
        final String pkg;
        final Executor worker;
        final Handler main;
        final BooleanSupplier visible;
        final Runnable refresh;

        Page(Context context, String pkg, Executor worker, Handler main, BooleanSupplier visible, Runnable refresh) {
            this.context = context;
            this.pkg = pkg;
            this.worker = worker;
            this.main = main;
            this.visible = visible;
            this.refresh = refresh;
        }

        private boolean current(int ticket) {
            return request == ticket && pkg.equals(client) && visible.getAsBoolean();
        }

        private void show(String status) {
            message = status;
            refresh.run();
        }

        private void deliver(String label, String text) {
            if (text == null || text.trim().isEmpty()) show("暂无" + label + "，未复制");
            else show(copy(context, label, text) ? "已复制" + label : "剪贴板写入失败，请重试");
        }

        void openMaterial() {
            materialPage = true;
            refreshOnOpen = true;
            ++request;
            refresh.run();
        }

        void onMaterialPage() {
            if (!refreshOnOpen) return;
            refreshOnOpen = false;
            message = "正在读取近期部件…";
            loadMaterial(false);
        }

        void choose(int step) {
            if (count() == 0) { show("请先显示角色并刷新"); return; }
            index = (index + count() + step) % count();
            show("已选择部件，点按下方模式试用");
        }

        void loadMaterial(boolean copyReport) {
            readMaterial(copyReport, ++request, 6);
        }

        private void readMaterial(boolean copyReport, int ticket, int retries) {
            if (!current(ticket) || !materialPage) return;
            worker.execute(() -> {
                try {
                    MaterialDiag.State state = reader.read(pkg);
                    main.post(() -> {
                        if (!current(ticket) || !materialPage) return;
                        if (state != null && state.pending && retries > 0) {
                            main.postDelayed(() -> readMaterial(copyReport, ticket, retries - 1), 300);
                            return;
                        }
                        String target = part() == null ? "" : part().id;
                        data = state;
                        index = 0;
                        for (int i = 0; i < count(); i++) if (target.equals(data.parts.get(i).id)) { index = i; break; }
                        if (data != null && data.pending && data.report.isEmpty()) show("未收到本次回执，未复制旧报告");
                        else if (copyReport) deliver("材质报告", data == null ? "" : data.report);
                        else show(count() == 0 ? "暂无近期部件" : "已刷新 · 选择部件后点按模式");
                    });
                } catch (Exception e) {
                    main.post(() -> { if (current(ticket)) { data = null; show("材质信息读取失败，请刷新"); } });
                }
            });
        }

        void apply(int mode) {
            if (mode != 0 && part() == null) { show("请先显示角色并刷新"); return; }
            String id = mode == 0 ? "" : part().id;
            int ticket = ++request;
            // Serial worker: leaving while the write is pending queues a reset after it.
            if (mode != 0) applied = true;
            show(mode == 0 ? "正在恢复…" : "正在发送诊断请求…");
            worker.execute(() -> {
                try {
                    writer.apply(pkg, id, mode);
                    main.post(() -> {
                        if (!current(ticket)) return;
                        applied = mode != 0;
                        show(mode == 0 ? "已发送恢复请求" : "已发送请求，等待游戏刷新");
                        main.postDelayed(() -> { if (current(ticket)) loadMaterial(false); }, 1000);
                    });
                } catch (Exception e) {
                    main.post(() -> { if (current(ticket)) show("请求失败，请重试或恢复"); });
                }
            });
        }

        void leaveMaterial() {
            materialPage = false;
            cancel();
            if (applied) {
                int ticket = request;
                applied = false;
                message = "正在恢复材质…";
                worker.execute(() -> {
                    try {
                        writer.apply(pkg, "", 0);
                        main.post(() -> { if (current(ticket)) show("已发送恢复请求"); });
                    } catch (Exception e) {
                        main.post(() -> { if (current(ticket)) show("恢复失败，临时模式将在 60 秒内过期"); });
                    }
                });
            }
            refresh.run();
        }

        void report(String label, Report source) {
            int ticket = ++request;
            show("正在读取" + label + "…");
            worker.execute(() -> {
                try {
                    String text = source.read();
                    main.post(() -> { if (current(ticket)) deliver(label, text); });
                } catch (Exception e) {
                    main.post(() -> { if (current(ticket)) show(label + "读取失败"); });
                }
            });
        }

        void copyLast() {
            ++request;
            if (snapshot.isEmpty()) show("请先抓取 LOD 诊断");
            else deliver("上次 LOD 诊断", snapshot);
        }

        void capture() {
            int ticket = ++request;
            snapshot = "";
            show("正在抓取 LOD 诊断…");
            worker.execute(() -> {
                try {
                    String previous = Control.readLodDiag(pkg);
                    long seq = Control.requestLodDiag(pkg);
                    main.post(() -> poll(ticket, seq, previous, 16));
                } catch (Exception e) {
                    main.post(() -> { if (current(ticket)) show("无法发起 LOD 诊断"); });
                }
            });
        }

        private void poll(int ticket, long seq, String previous, int attempts) {
            if (!current(ticket)) return;
            worker.execute(() -> {
                String text = Control.readLodDiag(pkg);
                main.post(() -> {
                    if (!current(ticket)) return;
                    if (matches(text, seq) && !text.equals(previous)) {
                        snapshot = text;
                        deliver("LOD 诊断", text);
                    } else if (attempts > 0) {
                        main.postDelayed(() -> poll(ticket, seq, previous, attempts - 1), 150);
                    } else show("LOD 抓取超时，未复制旧记录");
                });
            });
        }
    }
}
