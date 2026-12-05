package io.bandface.installer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Xiaomi serial frame formats, adapted from Gadgetbridge's XiaomiSppPacketV1 and V2. */
final class XiaomiSppFrames {
    private static final int UINT16_MAX = 0xffff;
    private static final int V2_HEADER = 8;
    private static final int V1_HEADER = 7;
    private static final int V1_DATA_OVERHEAD = 3;
    private static final int V1_END = 0xef;

    record Frame(int type, int sequence, int contentType, byte[] payload) {}

    static byte[] v1(int channel, int flags, int opcode, int serial, int contentType, byte[] data)
            throws IOException {
        if (data.length > UINT16_MAX - V1_DATA_OVERHEAD) throw invalidFrame();
        return buffer(data.length + 11)
                .put((byte) 0xba).put((byte) 0xdc).put((byte) 0xfe)
                .put((byte) channel).put((byte) flags).putShort((short) (data.length + V1_DATA_OVERHEAD))
                .put((byte) opcode).put((byte) serial).put((byte) contentType).put(data).put((byte) V1_END)
                .array();
    }

    static byte[] v2(int type, int sequence, byte[] data) throws IOException {
        if (data.length > UINT16_MAX) throw invalidFrame();
        return buffer(data.length + V2_HEADER)
                .put((byte) 0xa5).put((byte) 0xa5).put((byte) type).put((byte) sequence)
                .putShort((short) data.length).putShort((short) checksum(data, 0, data.length)).put(data)
                .array();
    }

    private static int checksum(byte[] bytes, int start, int end) {
        // Reflected CRC-16/ARC over the frame payload.
        int crc = 0;
        for (int i = start; i < end; i++) {
            crc ^= bytes[i] & 0xff;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0xa001);
            }
        }
        return crc;
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static IOException invalidFrame() {
        return new IOException("手环返回了无效的小米串口帧。");
    }

    static final class Decoder {
        // A complete maximum-size frame, plus one socket read containing any following frames.
        private final byte[] bytes = new byte[UINT16_MAX + V2_HEADER + 8192];
        private int start;
        private int end;

        void append(byte[] chunk) throws IOException {
            if (chunk.length > bytes.length - (end - start)) throw invalidFrame();
            if (chunk.length > bytes.length - end) {
                System.arraycopy(bytes, start, bytes, 0, end - start);
                end -= start;
                start = 0;
            }
            System.arraycopy(chunk, 0, bytes, end, chunk.length);
            end += chunk.length;
        }

        Frame take(boolean v2) throws IOException {
            int header = v2 ? V2_HEADER : V1_HEADER;
            while (end - start >= header) {
                if (!hasPreamble(v2)) {
                    start++;
                    continue;
                }

                int length = v2 ? shortAt(4) : shortAt(5);
                if (!v2 && length < V1_DATA_OVERHEAD) throw invalidFrame();
                int frameEnd = start + header + length + (v2 ? 0 : 1);
                if (frameEnd > end) return null;

                Frame frame = null;
                if (v2) {
                    int payloadStart = start + V2_HEADER;
                    if (checksum(bytes, payloadStart, frameEnd) == shortAt(6)) {
                        frame = new Frame(at(2) & 0xf, at(3), 0, Arrays.copyOfRange(bytes, payloadStart, frameEnd));
                    }
                } else if ((bytes[frameEnd - 1] & 0xff) == V1_END) {
                    frame = new Frame(at(3) & 0xf, at(8), at(9),
                            Arrays.copyOfRange(bytes, start + 10, frameEnd - 1));
                }
                // Drop a complete frame that fails its integrity check and keep any following bytes.
                start = frameEnd;
                if (start == end) start = end = 0;
                if (frame != null) return frame;
            }
            return null;
        }

        private boolean hasPreamble(boolean v2) {
            return v2 ? at(0) == 0xa5 && at(1) == 0xa5 : at(0) == 0xba && at(1) == 0xdc && at(2) == 0xfe;
        }

        private int at(int offset) {
            return bytes[start + offset] & 0xff;
        }

        private int shortAt(int offset) {
            return at(offset) | (at(offset + 1) << 8);
        }
    }
}
