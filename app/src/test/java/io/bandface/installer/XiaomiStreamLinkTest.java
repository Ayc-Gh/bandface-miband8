package io.bandface.installer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.modes.CCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class XiaomiStreamLinkTest {
    private static final byte[] EMPTY = {};
    private static final byte[] TEST_KEY = new byte[16];
    private static final String ID = "81543";

    @Test
    public void serialDecoderHandlesPartialAndCombinedFramesAndValidatesCrc() throws Exception {
        byte[] payload = "123456789".getBytes(StandardCharsets.US_ASCII);
        byte[] first = XiaomiSppFrames.v2(3, 254, payload);
        byte[] second = XiaomiSppFrames.v2(1, 255, EMPTY);
        assertEquals(0x3d, first[6] & 0xff);
        assertEquals(0xbb, first[7] & 0xff);
        var decoder = new XiaomiSppFrames.Decoder();
        decoder.append(Arrays.copyOf(first, 5));
        assertNull(decoder.take(true));
        decoder.append(join(Arrays.copyOfRange(first, 5, first.length), second));
        assertArrayEquals(payload, decoder.take(true).payload());
        assertEquals(255, decoder.take(true).sequence());
        assertNull(decoder.take(true));
        first[first.length - 1] ^= 1;
        decoder.append(join(first, Arrays.copyOf(second, 3)));
        assertNull(decoder.take(true));
        decoder.append(Arrays.copyOfRange(second, 3, second.length));
        assertEquals(255, decoder.take(true).sequence());
        assertNull(decoder.take(true));
    }

    @Test
    public void serialDecoderSkipsBadV1TrailerAndPreservesTheNextFrame() throws Exception {
        byte[] damaged = XiaomiSppFrames.v1(1, 0x80, 2, 4, 2, new byte[]{42});
        damaged[damaged.length - 1] = 0;
        byte[] intact = XiaomiSppFrames.v1(1, 0x80, 2, 5, 2, new byte[]{43});
        var decoder = new XiaomiSppFrames.Decoder();

        decoder.append(join(damaged, intact));

        var frame = decoder.take(false);
        assertEquals(1, frame.type());
        assertEquals(5, frame.sequence());
        assertEquals(2, frame.contentType());
        assertArrayEquals(new byte[]{43}, frame.payload());
        assertNull(decoder.take(false));
    }

    @Test
    public void classicV1NegotiatesAuthenticatesAndReadsInstalledFaces() throws Exception {
        SimulatedBand band = new SimulatedBand(true, false);
        try (var link = new XiaomiStreamLink(band, true)) {
            link.authenticate(TEST_KEY);
            var response = queryFaces(link);
            assertEquals(ID, response.fields().message(6).message(1).messages(1).get(0).text(1));
            assertTrue(band.versionRequested);
        }
    }

    @Test
    public void classicV2ResendsFromNackAndCompletesWatchfaceUploadAndActivation() throws Exception {
        SimulatedBand band = new SimulatedBand(true, true);
        band.rejectFirstPart = true;
        try (var link = new XiaomiStreamLink(band, true)) {
            link.authenticate(TEST_KEY);
            WatchfaceFile face = new WatchfaceFile(new byte[120], ID, "模拟表盘", 212, 520, null);
            XiaomiWatchfaces.install(link, face, (message, percent) -> {});
        }
        assertTrue(band.versionRequested);
        assertTrue(band.sessionRequested);
        assertEquals(1, band.nacks);
        assertEquals(3, band.parts);
        assertEquals(ID, band.active);
    }

    @Test
    public void gattV2StartsSessionDirectlyAndUsesTheSameEncryptedCommands() throws Exception {
        SimulatedBand band = new SimulatedBand(false, true);
        try (var link = new XiaomiStreamLink(band, false)) {
            link.authenticate(TEST_KEY);
            var response = queryFaces(link);
            assertEquals(ID, response.fields().message(6).message(1).messages(1).get(0).text(1));
        }
        assertTrue(band.sessionRequested);
    }

    private static XiaomiWire.Command queryFaces(XiaomiStreamLink link) throws Exception {
        link.sendCommand(XiaomiWire.command(4, 0, 0, null));
        return link.receive(4, 0);
    }

    private static final class SimulatedBand implements XiaomiStreamLink.Stream {
        private final ArrayDeque<byte[]> replies = new ArrayDeque<>();
        private final XiaomiSppFrames.Decoder decoder = new XiaomiSppFrames.Decoder();
        private final boolean classic;
        private final boolean v2;
        private final byte[] bandNonce = new byte[16];
        private byte[] phoneNonce;
        private byte[] keyMaterial;
        private byte[] prefixes;
        private int sequence;
        boolean versionRequested;
        boolean sessionRequested;
        boolean authenticated;
        boolean rejectFirstPart;
        int nacks;
        int parts;
        String active;

        SimulatedBand(boolean classic, boolean v2) {
            this.classic = classic;
            this.v2 = v2;
            bandNonce[0] = 0x2a;
        }

        @Override
        public byte[] read(long remainingNanos) {
            return replies.pollFirst();
        }

        @Override
        public void write(byte[] frame) throws Exception {
            decoder.append(frame);
            if (classic && !versionRequested) {
                assertEquals(0, decoder.take(false).type());
                versionRequested = true;
                enqueue(XiaomiSppFrames.v1(0, 0x80, 2, 0, 0, new byte[]{(byte) (v2 ? 3 : 1)}));
                return;
            }
            var packet = decoder.take(v2);
            byte[] data = packet.payload();
            if (v2) {
                if (packet.type() == 1) return;
                if (packet.type() == 2) {
                    assertEquals(1, data[0]);
                    sessionRequested = true;
                    enqueue(XiaomiSppFrames.v2(2, 0, new byte[]{2, 3, 2, 0, 2, 0}));
                    return;
                }
                assertEquals(3, packet.type());
                if (data[0] == 2 && rejectFirstPart) {
                    rejectFirstPart = false;
                    nacks++;
                    enqueue(XiaomiSppFrames.v2(0, packet.sequence(), EMPTY));
                    return;
                }
                enqueue(XiaomiSppFrames.v2(1, packet.sequence(), EMPTY));
                byte[] body = Arrays.copyOfRange(data, 2, data.length);
                if (data[0] == 2) {
                    assertEquals(1, data[1]);
                    assertEquals(++parts, ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getShort(2));
                } else {
                    assertEquals(1, data[0]);
                    assertEquals(authenticated ? 2 : 1, data[1]);
                    handle(authenticated ? ctr(Cipher.DECRYPT_MODE, 16, body) : body);
                }
            } else {
                assertEquals(2, packet.type());
                assertEquals(authenticated ? 1 : 2, packet.contentType());
                if (authenticated) {
                    int counter = Short.toUnsignedInt(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getShort());
                    handle(ccm(false, 16, 4, counter, Arrays.copyOfRange(data, 2, data.length)));
                } else {
                    handle(data);
                }
            }
        }

        private void handle(byte[] data) throws Exception {
            var command = XiaomiWire.decode(data);
            if (!authenticated && command.type() == 1 && command.subtype() == 26) {
                phoneNonce = command.fields().message(3).message(30).bytes(1);
                byte[] salt = hmac(join(phoneNonce, bandNonce), TEST_KEY);
                byte[] label = "miwear-auth".getBytes(StandardCharsets.US_ASCII);
                keyMaterial = hmac(salt, join(label, new byte[]{1}));
                prefixes = hmac(salt, join(join(keyMaterial, label), new byte[]{2}));
                byte[] verify = new XiaomiWire.Writer().bytes(1, bandNonce)
                        .bytes(2, hmac(Arrays.copyOf(keyMaterial, 16), join(bandNonce, phoneNonce))).finish();
                respond(1, 26, 3, new XiaomiWire.Writer().bytes(31, verify).finish());
                return;
            }
            if (!authenticated && command.type() == 1 && command.subtype() == 27) {
                byte[] confirmation = command.fields().message(3).message(32).bytes(1);
                assertArrayEquals(hmac(Arrays.copyOfRange(keyMaterial, 16, 32), join(phoneNonce, bandNonce)),
                        confirmation);
                respond(1, 27, 0, null);
                authenticated = true;
                return;
            }
            assertTrue(authenticated);
            if (command.type() == 22) {
                byte[] ack = new XiaomiWire.Writer().number(5, 64).finish();
                respond(22, 0, 24, new XiaomiWire.Writer().bytes(2, ack).finish());
                return;
            }
            assertEquals(4, command.type());
            switch (command.subtype()) {
                case 0 -> {
                    byte[] face = new XiaomiWire.Writer().text(1, ID).number(3, ID.equals(active) ? 1 : 0).finish();
                    byte[] list = new XiaomiWire.Writer().bytes(1, face).finish();
                    respond(4, 0, 6, new XiaomiWire.Writer().bytes(1, list).finish());
                }
                case 1 -> {
                    assertEquals(3, parts);
                    active = command.fields().message(6).text(2);
                }
                case 4 -> respond(4, 4, 6, new XiaomiWire.Writer().bytes(6, EMPTY).finish());
                default -> throw new AssertionError("Unexpected watchface command");
            }
        }

        private void respond(int type, int subtype, int field, byte[] body) throws Exception {
            byte[] command = XiaomiWire.command(type, subtype, field, body);
            if (v2) {
                byte[] payload = authenticated ? ctr(Cipher.ENCRYPT_MODE, 0, command) : command;
                enqueue(XiaomiSppFrames.v2(3, sequence++, join(new byte[]{1, (byte) (authenticated ? 2 : 1)}, payload)));
            } else {
                byte[] payload = authenticated ? ccm(true, 0, 0, 0, command) : command;
                enqueue(XiaomiSppFrames.v1(1, 0x80, 2, sequence++, authenticated ? 1 : 2, payload));
            }
        }

        private void enqueue(byte[] frame) {
            replies.addLast(Arrays.copyOf(frame, 3));
            replies.addLast(Arrays.copyOfRange(frame, 3, frame.length));
        }

        private byte[] ctr(int mode, int keyOffset, byte[] bytes) throws Exception {
            byte[] key = Arrays.copyOfRange(keyMaterial, keyOffset, keyOffset + 16);
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
            return cipher.doFinal(bytes);
        }

        private byte[] ccm(boolean encrypt, int keyOffset, int nonceOffset, int counter, byte[] bytes) throws Exception {
            byte[] nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .put(prefixes, nonceOffset, 4).putInt(0).putInt(counter).array();
            var ccm = CCMBlockCipher.newInstance(AESEngine.newInstance());
            ccm.init(encrypt, new AEADParameters(new KeyParameter(keyMaterial, keyOffset, 16), 32, nonce));
            byte[] out = new byte[ccm.getOutputSize(bytes.length)];
            int used = ccm.processBytes(bytes, 0, bytes.length, out, 0);
            ccm.doFinal(out, used);
            return out;
        }
    }

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] join(byte[] first, byte[] second) {
        return ByteBuffer.allocate(first.length + second.length).put(first).put(second).array();
    }
}
