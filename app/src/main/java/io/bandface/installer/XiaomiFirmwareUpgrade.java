package io.bandface.installer;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Signed firmware transport using Gadgetbridge's Xiaomi system and mass-upload services. */
final class XiaomiFirmwareUpgrade {
    private static final int SYSTEM = 2;
    private static final int INSTALL = 5;
    private static final int SYSTEM_FIELD = 4;

    private static final class TransferUnconfirmed extends IOException {
        TransferUnconfirmed(Exception cause) {
            super(cause);
        }
    }

    static XiaomiBandInfo.Identity upgrade(XiaomiWatchfaces.Connections connections,
                                            XiaomiBandInfo checked, M66NfcFirmware firmware,
                                            XiaomiWatchfaces.Progress progress) throws Exception {
        checked.requireUpgradeTo(firmware.version());
        Exception transferFailure = null;
        try {
            connections.withLink(link -> {
                progress.update("正在重新核对手环状态", 0);
                XiaomiBandInfo current = XiaomiBandInfo.read(link);
                checked.identity().requireSameDevice(current.identity());
                current.requireUpgradeTo(firmware.version());
                if (XiaomiBandInfo.compareVersions(current.identity().firmwareVersion(),
                        checked.identity().firmwareVersion()) != 0) {
                    throw new IOException("手环固件版本已变化，请重新核对后确认升级。");
                }
                progress.update("正在请求手环接受官方固件", 0);
                byte[] md5 = firmware.md5();
                try (InputStream payload = firmware.open()) {
                    requestInstall(link, firmware.version(), md5);
                    try {
                        XiaomiDataUpload.send(link, XiaomiDataUpload.FIRMWARE, payload, firmware.size(), md5,
                                true, "正在传输固件", progress);
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new TransferUnconfirmed(e);
                    }
                }
                return null;
            });
        } catch (TransferUnconfirmed e) {
            // A disconnect can follow delivery of the last packet. Only read status on a new link.
            transferFailure = e.getCause() instanceof Exception failure ? failure : e;
        }
        progress.update(transferFailure == null ? "正在等待手环重启并核对版本"
                : "传输未确认，正在重新连接核对手环版本", transferFailure == null ? 100 : 0);
        return awaitVersion(connections, checked.identity(), firmware.version(), transferFailure);
    }

    static void requestInstall(XiaomiWatchfaces.Link link, String version, byte[] md5) throws Exception {
        StringBuilder digest = new StringBuilder(md5.length * 2);
        for (byte b : md5) {
            digest.append(Character.forDigit((b & 0xff) >> 4, 16));
            digest.append(Character.forDigit(b & 0xf, 16));
        }
        byte[] request = new XiaomiWire.Writer().number(1, 0).number(2, 0)
                .text(3, version).text(4, digest.toString()).finish();
        link.sendCommand(XiaomiWire.command(SYSTEM, INSTALL, SYSTEM_FIELD,
                new XiaomiWire.Writer().bytes(16, request).finish()));
        var command = link.receive(SYSTEM, INSTALL);
        var reply = command.fields();
        var statuses = reply.message(SYSTEM_FIELD).messages(17);
        if (command.type() != SYSTEM || command.subtype() != INSTALL || statuses.size() != 1) {
            throw new IOException("手环未返回明确的固件升级应答。");
        }
        int status = reply.number(100, 0);
        if (status == 0) status = statuses.get(0).number(1, 0);
        if (status != 0) throw new IOException("手环拒绝固件升级请求，状态 " + status + "。");
    }

    private static XiaomiBandInfo.Identity awaitVersion(XiaomiWatchfaces.Connections connections,
                                                       XiaomiBandInfo.Identity previous, String target,
                                                       Exception failure) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        Thread.sleep(5000);
        while (System.nanoTime() - deadline < 0) {
            XiaomiBandInfo.Identity device = null;
            try {
                device = connections.withLink(XiaomiBandInfo::readIdentity);
            } catch (InterruptedException e) {
                throw e;
            } catch (SecurityException e) {
                throw e;
            } catch (Exception e) {
                if (failure == null) failure = e;
            }
            if (device != null) {
                previous.requireSameDevice(device);
                device.requireBand8Nfc();
                if (XiaomiBandInfo.compareVersions(device.firmwareVersion(), target) == 0) return device;
                if (XiaomiBandInfo.compareVersions(device.firmwareVersion(), previous.firmwareVersion()) != 0) {
                    throw new IOException("手环回报版本 " + device.firmwareVersion() + "，与目标 " + target + " 不符。");
                }
            }
            Thread.sleep(8000);
        }
        String message = "尚未确认手环已升级至 " + target + "。请在手环「设置 → 关于」中核对。";
        if (failure != null && failure.getMessage() != null && !failure.getMessage().isBlank()) {
            message += "\n" + failure.getMessage();
        }
        throw new IOException(message, failure);
    }
}
