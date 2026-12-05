package io.bandface.installer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;

public class XiaomiBandInfoTest {
    @Test
    public void readsModelVersionSerialAndBatteryOverReadOnlyCommands() throws Exception {
        var link = new ReplyLink(deviceInfo("M2240B1", "1.4.178", "test-serial"), battery(20));
        var info = XiaomiBandInfo.read(link);

        assertEquals(new XiaomiBandInfo.Identity("M2240B1", "1.4.178", "test-serial"), info.identity());
        assertEquals(20, info.batteryLevel());
        info.requireUpgradeTo("1.4.179");
    }

    @Test
    public void blocksStandardModelLowBatteryEqualAndOlderFirmware() {
        var standard = new XiaomiBandInfo(new XiaomiBandInfo.Identity("M2239B1", "1.4.178", ""), 80);
        var lowBattery = new XiaomiBandInfo(new XiaomiBandInfo.Identity("M2240B1", "1.4.178", ""), 19);
        var ready = new XiaomiBandInfo(new XiaomiBandInfo.Identity("M2240B1", "1.4.178", ""), 80);

        assertThrows(IOException.class, () -> standard.requireUpgradeTo("1.4.179"));
        assertThrows(IOException.class, () -> lowBattery.requireUpgradeTo("1.4.179"));
        assertThrows(IOException.class, () -> ready.requireUpgradeTo("1.4.178.0"));
        assertThrows(IOException.class, () -> ready.requireUpgradeTo("1.4.99"));
    }

    @Test
    public void comparesFirmwareNumericallyAndRejectsMalformedVersion() throws Exception {
        assertTrue(XiaomiBandInfo.compareVersions("1.4.178", "1.4.99") > 0);
        assertTrue(XiaomiBandInfo.compareVersions("1.4.178.1", "1.4.178") > 0);
        assertEquals(0, XiaomiBandInfo.compareVersions("1.4.178", "1.4.178.0"));
        assertThrows(IOException.class, () -> XiaomiBandInfo.compareVersions("v1.4.178", "1.4.178"));
        assertThrows(IOException.class, () -> XiaomiBandInfo.compareVersions("1.4.178.0.1", "1.4.178"));
    }

    @Test
    public void rejectsMissingOrMalformedSystemDetails() throws Exception {
        byte[] device = deviceInfo("M2240B1", "1.4.178", "");
        assertThrows(IOException.class, () -> XiaomiBandInfo.read(new ReplyLink(device, battery(-1))));
        assertThrows(IOException.class, () -> XiaomiBandInfo.read(new ReplyLink(device, battery(101))));
        assertThrows(IOException.class, () -> XiaomiBandInfo.readIdentity(new ReplyLink(deviceInfo("", "1.4.178", ""))));
        assertThrows(IOException.class, () -> XiaomiBandInfo.readIdentity(new ReplyLink(deviceInfo("M2240B1", "", ""))));
        byte[] denied = new XiaomiWire.Writer().number(1, 2).number(2, 2)
                .bytes(4, XiaomiWire.decode(device).fields().bytes(4)).number(100, 1).finish();
        assertThrows(IOException.class, () -> XiaomiBandInfo.readIdentity(new ReplyLink(denied)));
    }

    @Test
    public void detectsADifferentDeviceAfterReconnect() throws Exception {
        var initial = new XiaomiBandInfo.Identity("M2240B1", "1.4.178", "test-serial");
        initial.requireSameDevice(new XiaomiBandInfo.Identity("M2240B1", "1.4.179", "test-serial"));
        assertThrows(IOException.class, () -> initial.requireSameDevice(
                new XiaomiBandInfo.Identity("M2240B1", "1.4.179", "different-serial")));
        assertThrows(IOException.class, () -> initial.requireSameDevice(
                new XiaomiBandInfo.Identity("M2240B1", "1.4.179", "")));
        assertThrows(IOException.class, () -> initial.requireSameDevice(
                new XiaomiBandInfo.Identity("M2239B1", "1.4.179", "test-serial")));
    }

    private static byte[] deviceInfo(String model, String firmware, String serial) {
        byte[] device = new XiaomiWire.Writer().text(4, model).text(2, firmware).text(1, serial).finish();
        return XiaomiWire.command(2, 2, 4, new XiaomiWire.Writer().bytes(3, device).finish());
    }

    private static byte[] battery(int level) {
        var battery = new XiaomiWire.Writer();
        if (level >= 0) battery.number(1, level);
        byte[] power = new XiaomiWire.Writer().bytes(1, battery.finish()).finish();
        return XiaomiWire.command(2, 1, 4, new XiaomiWire.Writer().bytes(2, power).finish());
    }

    private static final class ReplyLink implements XiaomiWatchfaces.Link {
        private final ArrayDeque<byte[]> replies;
        private byte[] sent;

        ReplyLink(byte[]... responses) {
            replies = new ArrayDeque<>(List.of(responses));
        }

        @Override
        public void sendCommand(byte[] bytes) {
            sent = bytes;
        }

        @Override
        public XiaomiWire.Command receive(int type, int subtype) throws IOException {
            assertEquals(2, type);
            assertArrayEquals(XiaomiWire.command(2, subtype, 0, null), sent);
            return XiaomiWire.decode(replies.remove());
        }

        @Override
        public void sendPart(byte[] bytes) {
            throw new AssertionError("System queries must never upload data");
        }
    }
}
