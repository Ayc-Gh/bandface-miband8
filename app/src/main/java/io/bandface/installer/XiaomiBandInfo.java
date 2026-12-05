package io.bandface.installer;

import java.io.IOException;
import java.util.regex.Pattern;

/** Device information reported by the authenticated Xiaomi system service. */
record XiaomiBandInfo(XiaomiBandInfo.Identity identity, int batteryLevel) {
    static final String BAND_8_NFC_MODEL = "M2240B1";
    static final int MINIMUM_BATTERY = 20;
    private static final int SYSTEM = 2;
    private static final int SYSTEM_FIELD = 4;
    private static final int DEVICE_INFO = 2;
    private static final int BATTERY = 1;
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,9}(?:\\.[0-9]{1,9}){2,3}");

    record Identity(String model, String firmwareVersion, String serialNumber) {
        void requireBand8Nfc() throws IOException {
            if (!BAND_8_NFC_MODEL.equals(model)) {
                throw new IOException("固件升级仅适用于小米手环 8 NFC（M2240B1）。");
            }
        }

        void requireSameDevice(Identity current) throws IOException {
            if (!model.equals(current.model) || (!serialNumber.isEmpty() && !serialNumber.equals(current.serialNumber))) {
                throw new IOException("重连后的手环与升级前的设备身份不一致。");
            }
        }
    }

    static Identity readIdentity(XiaomiWatchfaces.Link link) throws Exception {
        var device = requestSystem(link, DEVICE_INFO).message(3);
        String model = device.text(4).trim();
        String firmware = device.text(2).trim();
        if (model.isEmpty()) throw new IOException("手环未返回硬件型号。");
        versionParts(firmware);
        return new Identity(model, firmware, device.text(1).trim());
    }

    static XiaomiBandInfo read(XiaomiWatchfaces.Link link) throws Exception {
        Identity identity = readIdentity(link);
        int battery = requestSystem(link, BATTERY).message(2).message(1).number(1, -1);
        if (battery < 0 || battery > 100) throw new IOException("手环未返回有效电量。");
        return new XiaomiBandInfo(identity, battery);
    }

    void requireUpgradeTo(String targetVersion) throws IOException {
        identity.requireBand8Nfc();
        if (batteryLevel < MINIMUM_BATTERY || batteryLevel > 100) {
            throw new IOException("升级前请确保手环电量至少为 20%。");
        }
        if (compareVersions(targetVersion, identity.firmwareVersion) <= 0) {
            throw new IOException("目标固件版本必须高于手环当前版本。");
        }
    }

    static int compareVersions(String left, String right) throws IOException {
        int[] first = versionParts(left);
        int[] second = versionParts(right);
        for (int i = 0; i < first.length; i++) {
            int order = Integer.compare(first[i], second[i]);
            if (order != 0) return order;
        }
        return 0;
    }

    private static int[] versionParts(String version) throws IOException {
        if (version == null || !VERSION.matcher(version).matches()) {
            throw new IOException("固件版本格式无效。");
        }
        int[] parts = new int[4];
        String[] values = version.split("\\.");
        for (int i = 0; i < values.length; i++) parts[i] = Integer.parseInt(values[i]);
        return parts;
    }

    private static XiaomiWire.Fields requestSystem(XiaomiWatchfaces.Link link, int subtype) throws Exception {
        link.sendCommand(XiaomiWire.command(SYSTEM, subtype, 0, null));
        var reply = link.receive(SYSTEM, subtype);
        if (reply.type() != SYSTEM || reply.subtype() != subtype || reply.fields().number(100, 0) != 0) {
            throw new IOException("手环拒绝返回系统信息。");
        }
        return reply.fields().message(SYSTEM_FIELD);
    }
}
