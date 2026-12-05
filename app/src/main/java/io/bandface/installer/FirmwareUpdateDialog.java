package io.bandface.installer;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import java.util.function.Consumer;

final class FirmwareUpdateDialog {
    private interface BandTask<T> {
        T run(XiaomiWatchfaces.Connections connections) throws Exception;
    }

    private final Activity owner;
    private final ExecutorService worker;
    private final byte[] key;
    private final BiFunction<byte[], XiaomiWatchfaces.Progress, XiaomiWatchfaces.Connections> connections;
    private final AlertDialog dialog;
    private final TextView packageDetails;
    private final TextView deviceDetails;
    private final TextView status;
    private final ProgressBar progress;
    private final Button check;
    private AlertDialog confirmation;
    private Future<?> job;
    private XiaomiBandInfo checked;
    private M66NfcFirmware firmware;
    private boolean ready;
    private boolean closed;

    FirmwareUpdateDialog(Activity owner, ExecutorService worker, byte[] key,
                         BiFunction<byte[], XiaomiWatchfaces.Progress, XiaomiWatchfaces.Connections> connections,
                         Runnable selectDocument) {
        this.owner = owner;
        this.worker = worker;
        this.key = key;
        this.connections = connections;
        LinearLayout body = new LinearLayout(owner);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(8), dp(24), dp(4));
        packageDetails = addLabel(body, "导入小米手环 8 NFC 的 1.8.124 全量固件。", 0);
        deviceDetails = addLabel(body, "手环 · 未读取", 10);
        status = addLabel(body, connections == null
                ? "选中手环 8 并填入配对密钥后，可核对手环并升级。"
                : "导入固件后，核对手环型号、版本和电量。", 10);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        progress = new ProgressBar(owner, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        body.addView(progress);
        check = new Button(owner);
        check.setText("核对手环");
        check.setOnClickListener(view -> checkDevice());
        body.addView(check, new LinearLayout.LayoutParams(-1, -2));
        dialog = new AlertDialog.Builder(owner)
                .setTitle("手环固件升级")
                .setView(body)
                .setNegativeButton("关闭", null)
                .setNeutralButton("导入固件", null)
                .setPositiveButton("刷入固件", null)
                .create();
        dialog.setOnDismissListener(ignored -> dispose());
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> selectDocument.run());
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> confirm());
        updateButtons(false);
    }

    void load(Uri uri) {
        if (closed || job != null) return;
        closeFirmware(firmware);
        firmware = null;
        ready = false;
        packageDetails.setText("固件 · 正在核验");
        run("正在校验固件内容…", () -> {
            try (InputStream input = owner.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("无法打开所选固件文件。");
                return M66NfcFirmware.importFile(input, owner.getCacheDir());
            }
        }, result -> {
            firmware = result;
            packageDetails.setText("固件 · " + M66NfcFirmware.MODEL + " / " + firmware.version() + "\n全量 OTA · SHA-256 已核对");
            showReadiness();
        }, () -> packageDetails.setText("固件 · 请重新导入"));
    }

    private void checkDevice() {
        checked = null;
        ready = false;
        deviceDetails.setText("手环 · 正在读取");
        run("正在连接手环并核对型号、版本和电量…",
                () -> withKey(link -> link.withLink(XiaomiBandInfo::read)), result -> {
                    checked = result;
                    deviceDetails.setText("手环 · " + result.identity().model() + " / "
                            + result.identity().firmwareVersion() + " · 电量 " + result.batteryLevel() + "%");
                    showReadiness();
                }, () -> deviceDetails.setText("手环 · 未读取"));
    }

    private void showReadiness() {
        ready = false;
        if (checked == null) {
            status.setText(connections == null ? "选中手环 8 并填入配对密钥后，可核对并升级。"
                    : "点击「核对手环」读取型号、版本和电量。");
            return;
        }
        try {
            checked.identity().requireBand8Nfc();
            if (firmware == null) {
                status.setText("型号已核对。请导入对应的全量固件。");
                return;
            }
            checked.requireUpgradeTo(firmware.version());
            ready = true;
            status.setText("型号、版本和电量已核对。");
        } catch (IOException e) {
            status.setText(e.getMessage());
        }
    }

    private void confirm() {
        if (!ready || job != null) return;
        XiaomiBandInfo before = checked;
        M66NfcFirmware selected = firmware;
        confirmation = new AlertDialog.Builder(owner)
                .setTitle("升级小米手环 8 NFC？")
                .setMessage("M2240B1 · " + before.identity().firmwareVersion() + " → " + selected.version()
                        + "\n\n传输需要较长时间。请保持手环靠近手机，并保持应用打开。升级后手环会重启。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认升级", (ignored, which) -> {
                    checked = null;
                    ready = false;
                    run("正在准备固件升级…",
                            () -> withKey(link -> XiaomiFirmwareUpgrade.upgrade(link, before, selected, this::postProgress)),
                            after -> {
                                deviceDetails.setText("手环 · " + after.model() + " / " + after.firmwareVersion());
                                status.setText("已从手环读回版本 " + after.firmwareVersion() + "，升级完成。");
                                closeFirmware(firmware);
                                firmware = null;
                                packageDetails.setText("固件 · 已传输并核对");
                            }, () -> deviceDetails.setText("手环 · 请重新核对"));
                })
                .show();
    }

    private <T> T withKey(BandTask<T> task) throws Exception {
        byte[] sessionKey;
        synchronized (key) {
            sessionKey = key.clone();
        }
        try {
            return task.run(connections.apply(sessionKey, this::postProgress));
        } finally {
            Arrays.fill(sessionKey, (byte) 0);
        }
    }

    private <T> void run(String working, Callable<T> action, Consumer<T> success, Runnable failure) {
        if (closed || job != null) return;
        status.setText(working);
        progress.setVisibility(View.GONE);
        updateButtons(true);
        job = worker.submit(() -> {
            try {
                T result = action.call();
                owner.runOnUiThread(() -> {
                    if (closed) {
                        if (result instanceof M66NfcFirmware imported) closeFirmware(imported);
                        return;
                    }
                    job = null;
                    success.accept(result);
                    updateButtons(false);
                });
            } catch (Exception e) {
                owner.runOnUiThread(() -> {
                    if (closed) return;
                    job = null;
                    progress.setVisibility(View.GONE);
                    failure.run();
                    String message = e instanceof SecurityException ? "请在系统设置中核对蓝牙或文件访问权限。"
                            : e.getMessage();
                    status.setText(message == null || message.isBlank() ? "操作未完成，请重新核对手环状态。" : message);
                    updateButtons(false);
                });
            }
        });
    }

    private void postProgress(String message, int percent) {
        owner.runOnUiThread(() -> {
            if (closed || job == null) return;
            status.setText(percent <= 0 || percent >= 100 ? message : message + " · " + percent + "%");
            if (percent > 0) {
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(percent);
            }
        });
    }

    private void updateButtons(boolean busy) {
        check.setEnabled(!busy && connections != null);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!busy && ready);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!busy);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!busy);
        dialog.setCancelable(!busy);
        if (dialog.getWindow() != null) {
            if (busy) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    void close() {
        dispose();
        dialog.dismiss();
    }

    private void dispose() {
        if (closed) return;
        closed = true;
        if (confirmation != null) confirmation.dismiss();
        if (job != null) job.cancel(true);
        if (key != null) {
            synchronized (key) {
                Arrays.fill(key, (byte) 0);
            }
        }
        closeFirmware(firmware);
        firmware = null;
    }

    private static void closeFirmware(M66NfcFirmware cached) {
        if (cached == null) return;
        try {
            cached.close();
        } catch (IOException ignored) {
            // Android can reclaim this file from the private cache.
        }
    }

    private TextView addLabel(LinearLayout body, String content, int top) {
        TextView label = new TextView(owner);
        label.setText(content);
        label.setTextSize(14);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        body.addView(label, params);
        return label;
    }

    private int dp(int value) {
        return Math.round(value * owner.getResources().getDisplayMetrics().density);
    }
}
