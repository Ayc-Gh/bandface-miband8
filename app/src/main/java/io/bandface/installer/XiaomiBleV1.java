package io.bandface.installer;

import static io.bandface.installer.GattPipe.COMMAND_IN;
import static io.bandface.installer.GattPipe.COMMAND_OUT;
import static io.bandface.installer.GattPipe.UPLOAD;

import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Xiaomi BLE v1 framing and acknowledgements, based on Gadgetbridge XiaomiCharacteristicV1. */
final class XiaomiBleV1 implements XiaomiWatchfaces.Link, AutoCloseable {
    private static final byte[] ACK = {0, 0, 3, 0};
    private static final byte[] CHUNK_START_ACK = {0, 0, 1, 1};
    private static final byte[] CHUNK_END_ACK = {0, 0, 1, 0};
    private static final int RESPONSE_TIMEOUT = 12;

    private final GattPipe pipe;
    private final XiaomiAuth auth = new XiaomiAuth();
    private final ArrayDeque<XiaomiWire.Command> inbox = new ArrayDeque<>();
    private byte[][] incomingParts;
    private int partsReceived;
    private boolean incomingEncrypted;
    private boolean authenticated;
    private int commandIndex = 1;

    XiaomiBleV1(GattPipe pipe) {
        this.pipe = pipe;
    }

    void authenticate(byte[] pairingKey) throws Exception {
        sendCommand(auth.hello());
        var challenge = receive(1, 26);
        var verify = challenge.fields().message(3).message(31);
        String language = Locale.getDefault().getLanguage().toUpperCase(Locale.ROOT);
        language = language.length() >= 2 ? language.substring(0, 2) : "EN";
        sendCommand(auth.confirm(pairingKey, verify, Build.VERSION.SDK_INT, Build.MODEL, language));
        var result = receive(1, 27).fields();
        if (result.number(100, 0) != 0) {
            throw new IOException("手环拒绝认证，请核对配对状态和认证密钥。");
        }
        authenticated = true;
    }

    @Override
    public void sendCommand(byte[] bytes) throws Exception {
        if (commandIndex > 65535) throw new IOException("蓝牙会话计数已用尽。");
        int counter = authenticated ? commandIndex++ : 0;
        send(COMMAND_OUT, bytes, counter);
    }

    @Override
    public void sendPart(byte[] bytes) throws Exception {
        if (!authenticated) throw new IOException("表盘上传需要已认证的蓝牙连接。");
        send(UPLOAD, bytes, 0);
    }

    private void send(UUID channel, byte[] bytes, int counter) throws Exception {
        byte[] payload = authenticated ? auth.encrypt(bytes, counter) : bytes;
        int limit = pipe.packetSize();
        if (payload.length + 6 <= limit) {
            ByteBuffer packet = littleEndian(payload.length + (authenticated ? 6 : 4));
            packet.putShort((short) 0).put((byte) 2).put((byte) (authenticated ? 1 : 2));
            if (authenticated) packet.putShort((short) counter);
            pipe.write(channel, packet.put(payload).array());
            byte[] ack = waitForAck(channel, 3);
            if (ack[3] != 0) throw rejected();
            return;
        }

        byte[] chunks = authenticated && channel.equals(COMMAND_OUT)
                ? littleEndian(payload.length + 2).putShort((short) counter).put(payload).array()
                : payload;
        int stride = limit - 2;
        int total = (chunks.length + stride - 1) / stride;
        byte[] start = littleEndian(6).putShort((short) 0).put((byte) 0)
                .put((byte) (authenticated ? 1 : 0)).putShort((short) total).array();
        pipe.write(channel, start);
        byte[] ack = waitForAck(channel, 1);
        if (ack[3] != 1) throw rejected();
        for (int i = 1; i <= total; i++) writeChunk(channel, chunks, stride, i);

        for (int attempt = 0; attempt < 4; attempt++) {
            ack = waitForAck(channel, 1);
            if (ack[3] == 0) return;
            if (ack[3] != 5 || ack.length <= 4 || (ack.length & 1) != 0) throw rejected();
            for (int i = 4; i < ack.length; i += 2) {
                int part = unsignedShort(ack, i);
                if (part < 1 || part > total) throw rejected();
                writeChunk(channel, chunks, stride, part);
            }
        }
        throw new IOException("手环重复请求重传，请重新连接后重试。");
    }

    private void writeChunk(UUID channel, byte[] chunks, int stride, int part) throws Exception {
        int offset = (part - 1) * stride;
        int length = Math.min(stride, chunks.length - offset);
        byte[] data = littleEndian(length + 2).putShort((short) part).put(chunks, offset, length).array();
        pipe.write(channel, data);
    }

    private byte[] waitForAck(UUID channel, int kind) throws Exception {
        long deadline = deadline();
        while (true) {
            GattPipe.Frame frame = readFrame(deadline);
            byte[] bytes = frame.bytes();
            if (frame.characteristic().equals(channel) && bytes.length >= 4
                    && unsignedShort(bytes, 0) == 0 && bytes[2] == kind) return bytes;
            consume(frame);
        }
    }

    @Override
    public XiaomiWire.Command receive(int type, int subtype) throws Exception {
        long deadline = deadline();
        while (true) {
            while (!inbox.isEmpty()) {
                var command = inbox.removeFirst();
                if (command.type() == type && command.subtype() == subtype) return command;
            }
            consume(readFrame(deadline));
        }
    }

    private GattPipe.Frame readFrame(long deadline) throws IOException, InterruptedException {
        var frame = pipe.next(deadline - System.nanoTime());
        if (frame == null) throw new IOException("等待手环响应超时。请检查蓝牙距离和其他手环应用的连接。");
        return frame;
    }

    private void consume(GattPipe.Frame frame) throws Exception {
        if (!COMMAND_IN.equals(frame.characteristic())) return;
        byte[] bytes = frame.bytes();
        if (bytes.length < 3) throw malformed();
        int part = unsignedShort(bytes, 0);
        if (part != 0) {
            consumeChunk(part, bytes);
            return;
        }
        if (bytes.length < 4) throw malformed();
        switch (bytes[2]) {
            case 0 -> {
                if (bytes.length != 6 || (bytes[3] != 0 && bytes[3] != 1)) throw malformed();
                int count = unsignedShort(bytes, 4);
                if (count == 0 || count > 128 || incomingParts != null) throw malformed();
                incomingParts = new byte[count][];
                partsReceived = 0;
                incomingEncrypted = bytes[3] == 1;
                pipe.write(COMMAND_IN, CHUNK_START_ACK);
            }
            case 2 -> {
                if (bytes[3] != 0 && bytes[3] != 1 && bytes[3] != 2) throw malformed();
                pipe.write(COMMAND_IN, ACK);
                accept(Arrays.copyOfRange(bytes, 4, bytes.length), bytes[3] == 1);
            }
            default -> { }
        }
    }

    private void consumeChunk(int part, byte[] bytes) throws Exception {
        if (incomingParts == null || part > incomingParts.length) throw malformed();
        if (incomingParts[part - 1] == null) partsReceived++;
        incomingParts[part - 1] = Arrays.copyOfRange(bytes, 2, bytes.length);
        if (partsReceived == incomingParts.length) {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            for (byte[] fragment : incomingParts) payload.write(fragment, 0, fragment.length);
            incomingParts = null;
            pipe.write(COMMAND_IN, CHUNK_END_ACK);
            accept(payload.toByteArray(), incomingEncrypted);
        }
    }

    private void accept(byte[] bytes, boolean encrypted) throws Exception {
        if (authenticated && !encrypted) return;
        if (inbox.size() >= 32) throw malformed();
        inbox.add(XiaomiWire.decode(encrypted ? auth.decrypt(bytes) : bytes));
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(RESPONSE_TIMEOUT);
    }

    private static ByteBuffer littleEndian(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int unsignedShort(byte[] bytes, int offset) {
        return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
    }

    private static IOException malformed() {
        return new IOException("手环返回了无效的蓝牙分帧。");
    }

    private static IOException rejected() {
        return new IOException("手环拒绝了此次蓝牙传输。");
    }

    @Override
    public void close() {
        auth.close();
    }
}
