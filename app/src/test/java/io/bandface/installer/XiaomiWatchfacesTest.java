package io.bandface.installer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

public class XiaomiWatchfacesTest {
    @Test
    public void resumesUploadThenChecksThatDeviceActivatedTheFace() throws Exception {
        byte[] bytes = new byte[150];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        WatchfaceFile file = new WatchfaceFile(bytes, "81234", "Test", 122, 310, null);
        SimulatedBand band = new SimulatedBand(file.id(), 0, 12);
        List<Integer> progress = new ArrayList<>();
        XiaomiWatchfaces.install(band, file, (status, percent) -> progress.add(percent));

        assertEquals(List.of(4, 0, 1, 0), band.sent.stream().map(XiaomiWire.Command::subtype).toList());
        assertEquals(3, band.parts.size());
        assertEquals(Integer.valueOf(100), progress.get(progress.size() - 1));
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        for (int i = 0; i < band.parts.size(); i++) {
            ByteBuffer part = ByteBuffer.wrap(band.parts.get(i)).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(band.parts.size(), part.getShort());
            assertEquals(i + 1, part.getShort());
            assembled.write(part.array(), 4, part.remaining());
        }
        byte[] fullPayload = assembled.toByteArray();
        ByteBuffer payload = ByteBuffer.wrap(fullPayload).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, payload.get());
        assertEquals(16, payload.get());
        byte[] md5 = new byte[16];
        payload.get(md5);
        assertArrayEquals(MessageDigest.getInstance("MD5").digest(bytes), md5);
        assertEquals(bytes.length, payload.getInt());
        byte[] suffix = new byte[bytes.length - 12];
        payload.get(suffix);
        assertArrayEquals(java.util.Arrays.copyOfRange(bytes, 12, bytes.length), suffix);
        CRC32 crc = new CRC32();
        crc.update(fullPayload, 0, fullPayload.length - 4);
        assertEquals((int) crc.getValue(), payload.getInt());
    }

    @Test
    public void duplicateIdNeverTriggersUploadOrDeletion() throws Exception {
        SimulatedBand band = new SimulatedBand("1", 2, 0);
        WatchfaceFile file = new WatchfaceFile(new byte[50], "1", "Test", 122, 310, null);
        IOException error = assertThrows(XiaomiWatchfaces.AlreadyInstalled.class,
                () -> XiaomiWatchfaces.install(band, file, (s, p) -> {}));
        assertTrue(error.getMessage().contains("同 ID"));
        assertEquals(1, band.sent.size());
        assertTrue(band.parts.isEmpty());
    }

    @Test
    public void invalidResumeOffsetNeverSendsADataChunk() throws Exception {
        SimulatedBand band = new SimulatedBand("1", 0, 51);
        WatchfaceFile file = new WatchfaceFile(new byte[50], "1", "Test", 122, 310, null);
        assertThrows(IOException.class, () -> XiaomiWatchfaces.install(band, file, (s, p) -> {}));
        assertEquals(2, band.sent.size());
        assertTrue(band.parts.isEmpty());
    }

    @Test
    public void reinstallSwitchesAwayFromActiveCopyAndUploadsOnANewSession() throws Exception {
        ReinstallBand band = new ReinstallBand();
        band.active = "42";
        XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {});

        assertEquals(List.of("activate:99", "delete:42", "install:42", "activate:42"), band.mutations);
        assertEquals(2, band.connections);
        assertEquals(1, band.removalSession);
        assertEquals(2, band.uploadSession);
        assertEquals("42", band.active);
        assertEquals(2, band.parts.size());
        assertEquals(50 + 26, band.parts.stream().mapToInt(part -> part.length - 4).sum());
    }

    @Test
    public void reinstallChecksRemovalOnTheNewSessionWhenTheAckIsLost() throws Exception {
        ReinstallBand band = new ReinstallBand();
        band.loseDeleteReceipt = true;
        XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {});

        assertEquals(List.of("delete:42", "install:42", "activate:42"), band.mutations);
        assertEquals(2, band.connections);
        assertEquals(2, band.uploadSession);
    }

    @Test
    public void reinstallChecksTheActiveFaceOnANewSessionWhenSwitchDisconnects() throws Exception {
        ReinstallBand band = new ReinstallBand();
        band.active = "42";
        band.loseSwitchReceipt = true;
        band.loseDeleteReceipt = true;
        XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {});

        assertEquals(List.of("activate:99", "delete:42", "install:42", "activate:42"), band.mutations);
        assertEquals(3, band.connections);
        assertEquals(2, band.removalSession);
        assertEquals(3, band.uploadSession);
    }

    @Test
    public void reinstallDoesNotDeleteIfReconnectStillShowsTheOldFaceActive() {
        ReinstallBand band = new ReinstallBand();
        band.active = "42";
        band.loseSwitchReceipt = true;
        band.keepOldActive = true;
        assertThrows(IOException.class, () -> XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {}));

        assertEquals(List.of("activate:99"), band.mutations);
        assertEquals(2, band.connections);
        assertTrue(band.parts.isEmpty());
    }

    @Test
    public void reinstallLeavesProtectedCopiesInPlace() {
        ReinstallBand band = new ReinstallBand();
        band.faces.put("42", false);
        assertThrows(IOException.class, () -> XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {}));

        assertTrue(band.mutations.isEmpty());
        assertEquals(1, band.connections);
    }

    @Test
    public void reinstallStopsIfTheOldCopyReappearsAfterReconnect() {
        ReinstallBand band = new ReinstallBand();
        band.loseDeleteReceipt = true;
        band.restoreOldCopyOnReconnect = true;
        assertThrows(IOException.class, () -> XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {}));

        assertEquals(List.of("delete:42"), band.mutations);
        assertTrue(band.parts.isEmpty());
    }

    @Test
    public void reinstallRequiresAnUploadFromByteZero() {
        ReinstallBand band = new ReinstallBand();
        band.loseDeleteReceipt = true;
        band.resume = 1;
        assertThrows(IOException.class, () -> XiaomiWatchfaces.reinstall(band, replacement(), (s, p) -> {}));

        assertEquals(List.of("delete:42", "install:42"), band.mutations);
        assertTrue(band.parts.isEmpty());
    }

    @Test
    public void managementListsNamesAndSwitchesBetweenInstalledFaces() throws Exception {
        ReinstallBand band = new ReinstallBand();
        var initial = XiaomiWatchfaces.listInstalled(band);
        assertEquals(List.of(new XiaomiWatchfaces.InstalledFace("42", "墨刻·龙藏", false, true),
                new XiaomiWatchfaces.InstalledFace("50", "", false, true),
                new XiaomiWatchfaces.InstalledFace("99", "", true, false)), initial);
        assertEquals("表盘 50", initial.get(1).displayName());

        var standard = XiaomiWatchfaces.switchInstalled(band, "42", (s, p) -> {});
        var large = XiaomiWatchfaces.switchInstalled(band, "50", (s, p) -> {});
        var back = XiaomiWatchfaces.switchInstalled(band, "42", (s, p) -> {});
        assertEquals(List.of("42"), activeIds(standard));
        assertEquals(List.of("50"), activeIds(large));
        assertEquals(List.of("42"), activeIds(back));
        XiaomiWatchfaces.switchInstalled(band, "42", (s, p) -> {});
        assertThrows(IOException.class, () -> XiaomiWatchfaces.switchInstalled(band, "88", (s, p) -> {}));
        assertEquals(List.of("activate:42", "activate:50", "activate:42"), band.mutations);
    }

    @Test
    public void managementChecksSwitchAfterDisconnectWithoutResendingIt() throws Exception {
        ReinstallBand band = new ReinstallBand();
        band.loseSwitchReceipt = true;

        var updated = XiaomiWatchfaces.switchInstalled(band, "50", (s, p) -> {});

        assertEquals(List.of("50"), activeIds(updated));
        assertEquals(List.of("activate:50"), band.mutations);
        assertEquals(2, band.connections);
    }

    @Test
    public void managementRemovesOnlyTheSelectedRemovableFaceAndChecksAfterReconnect() throws Exception {
        ReinstallBand band = new ReinstallBand();
        band.active = "42";
        band.loseDeleteReceipt = true;
        assertThrows(IOException.class, () -> XiaomiWatchfaces.deleteInstalled(band, "99", (s, p) -> {}));
        assertEquals(List.of(), band.mutations);

        var updated = XiaomiWatchfaces.deleteInstalled(band, "42", (s, p) -> {});

        assertEquals(List.of("50", "99"), updated.stream().map(XiaomiWatchfaces.InstalledFace::id).toList());
        assertEquals(List.of("99"), activeIds(updated));
        assertEquals(List.of("activate:99", "delete:42"), band.mutations);
        assertEquals(3, band.connections);
    }

    private static List<String> activeIds(List<XiaomiWatchfaces.InstalledFace> faces) {
        return faces.stream().filter(XiaomiWatchfaces.InstalledFace::active)
                .map(XiaomiWatchfaces.InstalledFace::id).toList();
    }

    private static WatchfaceFile replacement() {
        return new WatchfaceFile(new byte[50], "42", "Replacement", 122, 310, null);
    }

    private static final class ReinstallBand implements XiaomiWatchfaces.Connections {
        final Map<String, Boolean> faces = new LinkedHashMap<>();
        final List<String> mutations = new ArrayList<>();
        final List<byte[]> parts = new ArrayList<>();
        String active = "99";
        boolean loseSwitchReceipt;
        boolean keepOldActive;
        boolean loseDeleteReceipt;
        boolean restoreOldCopyOnReconnect;
        int resume;
        int connections;
        int removalSession;
        int uploadSession;

        ReinstallBand() {
            faces.put("42", true);
            faces.put("50", true);
            faces.put("99", false);
        }

        @Override
        public <T> T withLink(XiaomiWatchfaces.Operation<T> operation) throws Exception {
            int session = ++connections;
            if (session == 2 && restoreOldCopyOnReconnect) faces.put("42", true);
            return operation.run(new XiaomiWatchfaces.Link() {
                private XiaomiWire.Command sent;

                @Override
                public void sendCommand(byte[] bytes) throws IOException {
                    sent = XiaomiWire.decode(bytes);
                    if (sent.type() != 4) return;
                    var body = sent.fields().message(6);
                    String id = body.text(2);
                    switch (sent.subtype()) {
                        case 1 -> {
                            if (id.equals("42")) faces.put(id, true);
                            assertTrue(faces.containsKey(id));
                            if (!keepOldActive) active = id;
                            mutations.add("activate:" + id);
                        }
                        case 2 -> {
                            assertTrue(!id.equals(active) && Boolean.TRUE.equals(faces.get(id)));
                            faces.remove(id);
                            mutations.add("delete:" + id);
                            removalSession = session;
                        }
                        case 4 -> {
                            assertTrue(session > 1);
                            mutations.add("install:" + body.message(6).text(1));
                        }
                        default -> { }
                    }
                }

                @Override
                public XiaomiWire.Command receive(int type, int subtype) throws IOException {
                    assertEquals(type, sent.type());
                    assertEquals(subtype, sent.subtype());
                    var response = new XiaomiWire.Writer();
                    if (type == 22) {
                        byte[] ack = new XiaomiWire.Writer().number(4, resume).number(5, 64).finish();
                        response.bytes(2, ack);
                    } else if (subtype == 0) {
                        var list = new XiaomiWire.Writer();
                        for (var face : faces.entrySet()) {
                            byte[] entry = new XiaomiWire.Writer().text(1, face.getKey())
                                    .text(2, face.getKey().equals("42") ? "墨刻·龙藏" : "")
                                    .number(3, face.getKey().equals(active) ? 1 : 0)
                                    .number(4, face.getValue() ? 1 : 0).finish();
                            list.bytes(1, entry);
                        }
                        response.bytes(1, list.finish());
                    } else if (subtype == 1) {
                        if (loseSwitchReceipt) throw new IOException("Link lost after switching.");
                        response.number(4, 1);
                    } else if (subtype == 2) {
                        if (loseDeleteReceipt) throw new IOException("Link lost after removal.");
                        response.number(4, 1);
                    } else if (subtype == 4) {
                        response.number(5, 0);
                    }
                    return XiaomiWire.decode(XiaomiWire.command(type, subtype, type == 22 ? 24 : 6,
                            response.finish()));
                }

                @Override
                public void sendPart(byte[] bytes) {
                    uploadSession = session;
                    parts.add(bytes);
                }
            });
        }
    }

    private static final class SimulatedBand implements XiaomiWatchfaces.Link {
        private final String id;
        private final int status;
        private final int resume;
        final List<XiaomiWire.Command> sent = new ArrayList<>();
        final List<byte[]> parts = new ArrayList<>();

        SimulatedBand(String id, int status, int resume) {
            this.id = id;
            this.status = status;
            this.resume = resume;
        }

        @Override
        public void sendCommand(byte[] bytes) throws IOException {
            sent.add(XiaomiWire.decode(bytes));
        }

        @Override
        public XiaomiWire.Command receive(int type, int subtype) throws IOException {
            assertEquals(type, sent.get(sent.size() - 1).type());
            assertEquals(subtype, sent.get(sent.size() - 1).subtype());
            if (type == 22) {
                byte[] ack = new XiaomiWire.Writer().number(2, 0).number(4, resume).number(5, 64).finish();
                return XiaomiWire.decode(XiaomiWire.command(type, subtype, 24,
                        new XiaomiWire.Writer().bytes(2, ack).finish()));
            }
            byte[] body;
            if (subtype == 4) {
                body = new XiaomiWire.Writer().number(5, status).finish();
            } else {
                byte[] entry = new XiaomiWire.Writer().text(1, id).number(3, 1).finish();
                byte[] list = new XiaomiWire.Writer().bytes(1, entry).finish();
                body = new XiaomiWire.Writer().bytes(1, list).finish();
            }
            return XiaomiWire.decode(XiaomiWire.command(type, subtype, 6, body));
        }

        @Override
        public void sendPart(byte[] bytes) {
            parts.add(bytes);
        }
    }
}
