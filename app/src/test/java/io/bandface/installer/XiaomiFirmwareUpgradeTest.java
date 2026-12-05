package io.bandface.installer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

public class XiaomiFirmwareUpgradeTest {
    private static final String VERSION = "1.8.124";
    private static final byte[] MD5 = {
            0x00, 0x01, 0x0a, 0x0f, 0x10, 0x4c, 0x45, 0x67, (byte) 0x89, (byte) 0xab,
            (byte) 0xcd, (byte) 0xef, (byte) 0xf0, (byte) 0xf1, (byte) 0xf2, (byte) 0xff
    };

    @Test
    public void installCommandUsesVersionAndLowercaseMd5() throws Exception {
        RecordingLink link = new RecordingLink(installReply(0));

        XiaomiFirmwareUpgrade.requestInstall(link, VERSION, MD5);

        var command = link.sent.get(0);
        assertEquals(2, command.type());
        assertEquals(5, command.subtype());
        var request = command.fields().message(4).message(16);
        assertEquals(0, request.number(1, -1));
        assertEquals(0, request.number(2, -1));
        assertEquals(VERSION, request.text(3));
        assertEquals("00010a0f104c456789abcdeff0f1f2ff", request.text(4));
        assertTrue(link.parts.isEmpty());
    }

    @Test
    public void installCommandRejectsFailureAndMissingInstallReply() throws Exception {
        RecordingLink denied = new RecordingLink(installReply(7));
        assertThrows(IOException.class, () -> XiaomiFirmwareUpgrade.requestInstall(denied, VERSION, MD5));
        assertTrue(denied.parts.isEmpty());

        var missing = XiaomiWire.decode(XiaomiWire.command(2, 5, 4, new byte[0]));
        RecordingLink withoutInstallReply = new RecordingLink(missing);
        assertThrows(IOException.class,
                () -> XiaomiFirmwareUpgrade.requestInstall(withoutInstallReply, VERSION, MD5));
        assertTrue(withoutInstallReply.parts.isEmpty());
    }

    @Test
    public void streamsMassType32WithLittleEndianCrcAcrossPartBoundary() throws Exception {
        byte[] firmware = new byte[97];
        for (int i = 0; i < firmware.length; i++) firmware[i] = (byte) (i * 3);
        byte[] md5 = MessageDigest.getInstance("MD5").digest(firmware);
        RecordingLink link = new RecordingLink(uploadReply(md5, 0));
        List<Integer> progress = new ArrayList<>();

        XiaomiDataUpload.send(link, XiaomiDataUpload.FIRMWARE, new ByteArrayInputStream(firmware),
                firmware.length, md5, true, "Firmware", (message, percent) -> progress.add(percent));

        var command = link.sent.get(0);
        assertEquals(22, command.type());
        assertEquals(0, command.subtype());
        var request = command.fields().message(24).message(1);
        assertEquals(32, request.number(1, -1));
        assertArrayEquals(md5, request.bytes(2));
        assertEquals(firmware.length, request.number(3, -1));
        assertEquals(List.of(64, 64, 7), link.parts.stream().map(part -> part.length).toList());
        assertEquals(List.of(33, 66, 100), progress);

        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        for (int i = 0; i < link.parts.size(); i++) {
            byte[] bytes = link.parts.get(i);
            ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(3, header.getShort());
            assertEquals(i + 1, header.getShort());
            sent.write(bytes, 4, header.remaining());
        }

        byte[] payload = sent.toByteArray();
        ByteBuffer assembled = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, assembled.get());
        assertEquals(32, assembled.get());
        byte[] sentMd5 = new byte[16];
        assembled.get(sentMd5);
        assertArrayEquals(md5, sentMd5);
        assertEquals(firmware.length, assembled.getInt());
        byte[] sentFirmware = new byte[firmware.length];
        assembled.get(sentFirmware);
        assertArrayEquals(firmware, sentFirmware);
        CRC32 crc = new CRC32();
        crc.update(payload, 0, payload.length - 4);
        assertEquals((int) crc.getValue(), assembled.getInt());
    }

    @Test
    public void rejectsMissingMassAckAndAnyFirmwareResumeBeforeSendingData() throws Exception {
        byte[] firmware = new byte[97];
        var missing = XiaomiWire.decode(XiaomiWire.command(22, 0, 24, new byte[0]));
        for (var reply : List.of(missing, uploadReply(MD5, 1), uploadReply(MD5, firmware.length + 1))) {
            RecordingLink link = new RecordingLink(reply);
            assertThrows(IOException.class, () -> XiaomiDataUpload.send(link, XiaomiDataUpload.FIRMWARE,
                    new ByteArrayInputStream(firmware), firmware.length, MD5, true, "Firmware", (msg, percent) -> {}));
            assertEquals(1, link.sent.size());
            assertTrue(link.parts.isEmpty());
        }
    }

    private static XiaomiWire.Command installReply(int status) throws IOException {
        byte[] response = new XiaomiWire.Writer().number(1, status).finish();
        return XiaomiWire.decode(XiaomiWire.command(2, 5, 4, new XiaomiWire.Writer().bytes(17, response).finish()));
    }

    private static XiaomiWire.Command uploadReply(byte[] md5, int resume) throws IOException {
        byte[] ack = new XiaomiWire.Writer().bytes(1, md5).number(2, 0).number(4, resume).number(5, 64).finish();
        return XiaomiWire.decode(XiaomiWire.command(22, 0, 24, new XiaomiWire.Writer().bytes(2, ack).finish()));
    }

    private static final class RecordingLink implements XiaomiWatchfaces.Link {
        final List<XiaomiWire.Command> sent = new ArrayList<>();
        final List<byte[]> parts = new ArrayList<>();
        private final XiaomiWire.Command reply;

        RecordingLink(XiaomiWire.Command reply) {
            this.reply = reply;
        }

        @Override
        public void sendCommand(byte[] bytes) throws IOException {
            sent.add(XiaomiWire.decode(bytes));
        }

        @Override
        public XiaomiWire.Command receive(int type, int subtype) {
            assertEquals(reply.type(), type);
            assertEquals(reply.subtype(), subtype);
            return reply;
        }

        @Override
        public void sendPart(byte[] bytes) {
            parts.add(bytes);
        }
    }
}
