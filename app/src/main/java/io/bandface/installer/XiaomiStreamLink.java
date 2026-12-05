package io.bandface.installer;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Xiaomi SPP v1/v2 and the same v2 frames carried over GATT (005e/005f). */
final class XiaomiStreamLink implements XiaomiWatchfaces.Link, AutoCloseable {
    interface Stream {
        byte[] read(long remainingNanos) throws IOException, InterruptedException;
        void write(byte[] frame) throws Exception;
    }

    private static final int NACK = 0;
    private static final int ACK = 1;
    private static final int SESSION = 2;
    private static final int DATA = 3;
    private static final int COMMAND_CHANNEL = 1;
    private static final int UPLOAD_CHANNEL = 2;
    private static final int PLAINTEXT = 1;
    private static final int ENCRYPTED = 2;
    private static final int MAX_WINDOW = 32;
    private static final byte[] EMPTY = new byte[0];
    // Start session, version 1.0.0, max frame 64512, 32 frames, 10000 ms.
    private static final byte[] START_SESSION = {
            1, 1, 3, 0, 1, 0, 0, 2, 2, 0, 0, (byte) 0xfc, 3, 2, 0, 32, 0, 4, 2, 0, 0x10, 0x27
    };

    private record Pending(int sequence, byte[] frame) {}

    private final Stream stream;
    private final boolean classic;
    private final XiaomiAuth auth = new XiaomiAuth();
    private final XiaomiSppFrames.Decoder decoder = new XiaomiSppFrames.Decoder();
    private final ArrayDeque<Pending> unacked = new ArrayDeque<>();
    private final ArrayDeque<XiaomiWire.Command> inbox = new ArrayDeque<>();
    private int sequence;
    private int commandCounter;
    private int lastIncomingSequence = -1;
    private int window = MAX_WINDOW;
    private int maximumFrame = 0xfc00;
    private int resendCount;
    private boolean v2;
    private boolean authenticated;

    XiaomiStreamLink(Stream stream, boolean classic) {
        this.stream = stream;
        this.classic = classic;
    }

    void authenticate(byte[] pairingKey) throws Exception {
        authenticate(pairingKey, null);
    }

    void authenticate(byte[] pairingKey, String deviceId) throws Exception {
        openSession();
        auth.authenticate(this, pairingKey, deviceId);
        authenticated = true;
    }

    void openSession() throws Exception {
        // RFCOMM negotiates its framing first. GATT identifies v2 by its characteristics.
        v2 = !classic || negotiateClassicVersion();
        if (!v2) return;

        stream.write(XiaomiSppFrames.v2(SESSION, 0, START_SESSION));
        long deadline = deadline(12);
        while (true) {
            var frame = awaitFrame(deadline);
            if (frame.type() != SESSION) continue;
            configureSession(frame.payload());
            return;
        }
    }

    private boolean negotiateClassicVersion() throws Exception {
        stream.write(XiaomiSppFrames.v1(0, 0xc0, 0, 0, 0, EMPTY));
        long deadline = deadline(5);
        try {
            while (true) {
                var frame = awaitFrame(deadline);
                if (frame.type() == 0) return frame.payload().length > 0 && unsigned(frame.payload()[0]) >= 2;
            }
        } catch (SocketTimeoutException e) {
            // Older SPP devices ignore the version request and use v1.
            return false;
        }
    }

    private void configureSession(byte[] data) throws IOException {
        if (data.length == 0 || data[0] != 2) throw new IOException("手环未接受小米 v2 会话。");
        ByteBuffer fields = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        fields.get();
        while (fields.hasRemaining()) {
            if (fields.remaining() < 3) throw invalidPacket();
            int key = unsigned(fields.get());
            int length = Short.toUnsignedInt(fields.getShort());
            if (length > fields.remaining()) throw invalidPacket();
            int end = fields.position() + length;
            if (key == 2 || key == 3) {
                if (length != 2) throw invalidPacket();
                int value = Short.toUnsignedInt(fields.getShort());
                if (key == 2 && value >= 64) maximumFrame = Math.min(maximumFrame, value);
                if (key == 3 && value > 0) window = Math.min(window, value);
            }
            fields.position(end);
        }
    }

    @Override
    public void sendCommand(byte[] bytes) throws Exception {
        if (v2) {
            byte[] payload = authenticated ? auth.encryptV2(bytes) : bytes;
            sendV2(COMMAND_CHANNEL, authenticated ? ENCRYPTED : PLAINTEXT, payload);
        } else {
            byte[] payload = bytes;
            if (authenticated) {
                int counter = ++commandCounter;
                if (counter > 0xffff) throw new IOException("蓝牙会话计数已用尽。");
                byte[] encrypted = auth.encrypt(bytes, counter);
                payload = ByteBuffer.allocate(encrypted.length + 2).order(ByteOrder.LITTLE_ENDIAN)
                        .putShort((short) counter).put(encrypted).array();
            }
            stream.write(XiaomiSppFrames.v1(2, 0x80, 2, sequence++ & 0xff, authenticated ? 1 : 2, payload));
        }
    }

    @Override
    public void sendPart(byte[] bytes) throws Exception {
        if (!authenticated) throw new IOException("表盘上传需要已认证的蓝牙连接。");
        if (v2) {
            sendV2(UPLOAD_CHANNEL, PLAINTEXT, bytes);
        } else {
            stream.write(XiaomiSppFrames.v1(5, 0x80, 2, sequence++ & 0xff, 1, auth.encrypt(bytes, 0)));
        }
        drainFrames();
    }

    private void sendV2(int channel, int opcode, byte[] bytes) throws Exception {
        if (bytes.length + 2 > maximumFrame) throw new IOException("数据超过手环协商的串口帧大小。");
        if (classic) awaitWindow();
        int serial = sequence++ & 0xff;
        byte[] data = ByteBuffer.allocate(bytes.length + 2).put((byte) channel).put((byte) opcode).put(bytes).array();
        byte[] frame = XiaomiSppFrames.v2(DATA, serial, data);
        if (classic) unacked.addLast(new Pending(serial, frame));
        stream.write(frame);
    }

    private void awaitWindow() throws Exception {
        for (int attempt = 0; unacked.size() >= window; attempt++) {
            long deadline = deadline(10);
            try {
                while (unacked.size() >= window) handle(awaitFrame(deadline));
            } catch (SocketTimeoutException timeout) {
                if (attempt >= 2) throw timeout;
                resendWindow();
            }
        }
    }

    @Override
    public XiaomiWire.Command receive(int type, int subtype) throws Exception {
        for (int attempt = 0; ; attempt++) {
            long deadline = deadline(12);
            try {
                while (true) {
                    while (!inbox.isEmpty()) {
                        var command = inbox.removeFirst();
                        if (command.type() == type && command.subtype() == subtype) return command;
                    }
                    handle(awaitFrame(deadline));
                }
            } catch (SocketTimeoutException timeout) {
                if (attempt >= 1 || unacked.isEmpty()) throw timeout;
                resendWindow();
            }
        }
    }

    private XiaomiSppFrames.Frame awaitFrame(long deadline) throws IOException, InterruptedException {
        while (true) {
            var frame = decoder.take(v2);
            if (frame != null) return frame;
            long remaining = deadline - System.nanoTime();
            byte[] chunk = remaining > 0 ? stream.read(remaining) : null;
            if (chunk == null) throw new SocketTimeoutException("等待手环串口响应超时。");
            decoder.append(chunk);
        }
    }

    private void drainFrames() throws Exception {
        // BLE sends acknowledgements too. Drain notifications during a long upload.
        for (int i = 0; i < 16; i++) {
            var frame = decoder.take(v2);
            if (frame != null) {
                handle(frame);
            } else {
                byte[] chunk = stream.read(0);
                if (chunk == null) return;
                decoder.append(chunk);
            }
        }
    }

    private void handle(XiaomiSppFrames.Frame frame) throws Exception {
        if (!v2) {
            if (frame.type() == 1 || frame.type() == 2) {
                if (frame.contentType() == 1) addCommand(auth.decrypt(frame.payload()));
                else if (!authenticated && (frame.contentType() == 0 || frame.contentType() == 2)) {
                    addCommand(frame.payload());
                }
            }
            return;
        }
        switch (frame.type()) {
            case ACK -> acknowledge(frame.sequence());
            case NACK -> {
                acknowledge((frame.sequence() - 1) & 0xff);
                Pending first = unacked.peekFirst();
                if (first != null && first.sequence() == frame.sequence()) resendWindow();
            }
            case DATA -> acceptData(frame);
            default -> { }
        }
    }

    private void acceptData(XiaomiSppFrames.Frame frame) throws Exception {
        byte[] data = frame.payload();
        if (data.length < 2) throw invalidPacket();
        stream.write(XiaomiSppFrames.v2(ACK, frame.sequence(), EMPTY));
        if (frame.sequence() == lastIncomingSequence) return;
        lastIncomingSequence = frame.sequence();
        if ((data[0] & 0xf) != COMMAND_CHANNEL) return;
        int opcode = unsigned(data[1]);
        if (opcode == ENCRYPTED) addCommand(auth.decryptV2(Arrays.copyOfRange(data, 2, data.length)));
        else if (!authenticated && opcode == PLAINTEXT) addCommand(Arrays.copyOfRange(data, 2, data.length));
    }

    private void acknowledge(int serial) {
        if (unacked.stream().noneMatch(packet -> packet.sequence() == serial)) return;
        while (unacked.removeFirst().sequence() != serial) {
            // A peer ACK covers all earlier frames in the current send window.
        }
        resendCount = 0;
    }

    private void resendWindow() throws Exception {
        if (++resendCount > 3) throw new IOException("手环串口多次请求重传，请重新连接。");
        for (Pending packet : unacked) stream.write(packet.frame());
    }

    private void addCommand(byte[] data) throws IOException {
        if (inbox.size() >= 32) throw invalidPacket();
        inbox.add(XiaomiWire.decode(data));
    }

    private static int unsigned(byte value) {
        return value & 0xff;
    }

    private static long deadline(int seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    private static IOException invalidPacket() {
        return new IOException("手环返回了无效的小米 v2 串口数据。");
    }

    @Override
    public void close() {
        auth.close();
    }
}
