package io.bandface.installer;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.BiFunction;

final class WatchfaceManagerDialog {
    private static final int TEXT = 0xfff1f4ef;
    private static final int MUTED = 0xffa5b3aa;
    private static final int ACCENT = 0xffc3f07d;
    private static final int ERROR = 0xffffb5ad;

    private interface Operation {
        List<XiaomiWatchfaces.InstalledFace> run(XiaomiWatchfaces.Connections connections,
                                                XiaomiWatchfaces.Progress progress) throws Exception;
    }

    private final Activity owner;
    private final ExecutorService worker;
    private final byte[] key;
    private final BiFunction<byte[], XiaomiWatchfaces.Progress, XiaomiWatchfaces.Connections> connections;
    private final TextView current;
    private final TextView status;
    private final LinearLayout rows;
    private final AlertDialog dialog;
    private Future<?> job;
    private List<XiaomiWatchfaces.InstalledFace> faces = Collections.emptyList();
    private boolean closed;

    WatchfaceManagerDialog(Activity owner, ExecutorService worker, byte[] key,
                           BiFunction<byte[], XiaomiWatchfaces.Progress, XiaomiWatchfaces.Connections> connections) {
        this.owner = owner;
        this.worker = worker;
        this.key = key;
        this.connections = connections;

        LinearLayout body = new LinearLayout(owner);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(8), dp(20), dp(4));

        current = new TextView(owner);
        current.setTextSize(16);
        current.setTextColor(ACCENT);
        current.setVisibility(View.GONE);
        body.addView(current, new LinearLayout.LayoutParams(-1, -2));
        status = new TextView(owner);
        status.setTextSize(14);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(owner);
        rows = new LinearLayout(owner);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        int height = Math.min(dp(440), owner.getResources().getDisplayMetrics().heightPixels / 2);
        var scroller = new LinearLayout.LayoutParams(-1, height);
        scroller.topMargin = dp(8);
        body.addView(scroll, scroller);

        dialog = new AlertDialog.Builder(owner)
                .setTitle("已安装表盘")
                .setView(body)
                .setNeutralButton("刷新", null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(ignored -> dispose());
    }

    void show() {
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> refresh());
        refresh();
    }

    void close() {
        dispose();
        dialog.dismiss();
    }

    private void dispose() {
        if (closed) return;
        closed = true;
        if (job != null) job.cancel(true);
        synchronized (key) {
            Arrays.fill(key, (byte) 0);
        }
    }

    private void refresh() {
        run("正在读取手环表盘列表", "请选择要切换的表盘。",
                (links, progress) -> XiaomiWatchfaces.listInstalled(links));
    }

    private void switchFace(XiaomiWatchfaces.InstalledFace face) {
        run("正在连接手环以切换表盘", "已启用 " + face.displayName() + "。",
                (links, progress) -> XiaomiWatchfaces.switchInstalled(links, face.id(), progress));
    }

    private void confirmDelete(XiaomiWatchfaces.InstalledFace face) {
        String message = face.displayName() + " · ID " + face.id() + "\n\n"
                + "移除后，这款表盘的自定义设置可能会丢失。";
        if (face.active()) message += "\n应用会先临时切换到另一款已安装表盘。";
        new AlertDialog.Builder(owner)
                .setTitle("删除这个表盘？")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (ignored, which) ->
                        run("正在核对要删除的表盘", "已删除 " + face.displayName() + "。",
                                (links, progress) -> XiaomiWatchfaces.deleteInstalled(links, face.id(), progress)))
                .show();
    }

    private void run(String working, String success, Operation operation) {
        if (closed || job != null) return;
        showStatus(working + "…", MUTED);
        setBusy(true);
        job = worker.submit(() -> {
            byte[] sessionKey;
            synchronized (key) {
                sessionKey = key.clone();
            }
            try {
                XiaomiWatchfaces.Progress progress = (message, percent) ->
                        owner.runOnUiThread(() -> {
                            if (!closed && job != null) showStatus(message + "…", MUTED);
                        });
                List<XiaomiWatchfaces.InstalledFace> updated =
                        operation.run(connections.apply(sessionKey, progress), progress);
                owner.runOnUiThread(() -> finish(updated, success, ACCENT));
            } catch (Exception e) {
                String reason = e instanceof SecurityException ? "蓝牙权限不可用，请检查系统设置。"
                        : e.getMessage();
                String message = reason == null || reason.isBlank() ? "操作未完成，请刷新核对手环状态。" : reason;
                owner.runOnUiThread(() -> finish(Collections.emptyList(), message, ERROR));
            } finally {
                Arrays.fill(sessionKey, (byte) 0);
            }
        });
    }

    private void finish(List<XiaomiWatchfaces.InstalledFace> updated, String message, int color) {
        if (closed) return;
        job = null;
        faces = updated;
        current.setVisibility(faces.isEmpty() ? View.GONE : View.VISIBLE);
        current.setText(faces.stream().filter(XiaomiWatchfaces.InstalledFace::active).findFirst()
                .map(face -> "当前启用 · " + face.displayName())
                .orElse("手环未报告当前启用的表盘。"));
        showStatus(message, color);
        setBusy(false);
    }

    private void setBusy(boolean busy) {
        dialog.setCancelable(!busy);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!busy);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!busy);
        if (dialog.getWindow() != null) {
            int flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            if (busy) dialog.getWindow().addFlags(flag);
            else dialog.getWindow().clearFlags(flag);
        }
        renderRows(busy);
    }

    private void showStatus(String text, int color) {
        status.setText(text);
        status.setTextColor(color);
    }

    private void renderRows(boolean busy) {
        rows.removeAllViews();
        for (XiaomiWatchfaces.InstalledFace face : faces) {
            LinearLayout row = new LinearLayout(owner);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            Button choose = new Button(owner);
            choose.setAllCaps(false);
            choose.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
            choose.setTextColor(face.active() ? ACCENT : TEXT);
            choose.setText(face.displayName() + "\nID " + face.id() + (face.active() ? " · 当前启用" : ""));
            choose.setEnabled(!busy && !face.active());
            choose.setOnClickListener(view -> switchFace(face));
            row.addView(choose, new LinearLayout.LayoutParams(0, -2, 1));
            if (face.removable()) {
                Button remove = new Button(owner);
                remove.setAllCaps(false);
                remove.setText("删除");
                remove.setTextColor(ERROR);
                remove.setContentDescription("删除 " + face.displayName() + "，ID " + face.id());
                remove.setEnabled(!busy);
                remove.setOnClickListener(view -> confirmDelete(face));
                row.addView(remove, new LinearLayout.LayoutParams(-2, -2));
            }
            rows.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private int dp(float value) {
        return Math.round(value * owner.getResources().getDisplayMetrics().density);
    }
}
