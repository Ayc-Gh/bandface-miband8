package io.bandface.installer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The subset of the Xiaomi protobuf messages used for authentication and watchfaces. */
final class XiaomiWire {
    record Command(int type, int subtype, Fields fields) {}

    static byte[] command(int type, int subtype, int field, byte[] body) {
        Writer writer = new Writer().number(1, type).number(2, subtype);
        if (body != null) writer.bytes(field, body);
        return writer.finish();
    }

    static Command decode(byte[] data) throws IOException {
        Fields fields = Fields.read(data);
        return new Command(fields.number(1, -1), fields.number(2, -1), fields);
    }

    static final class Writer {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        Writer number(int field, int value) {
            varint(field << 3);
            varint(Integer.toUnsignedLong(value));
            return this;
        }

        Writer decimal(int field, float value) {
            varint((field << 3) | 5);
            int bits = Float.floatToIntBits(value);
            for (int shift = 0; shift < 32; shift += 8) bytes.write(bits >>> shift);
            return this;
        }

        Writer text(int field, String value) {
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Writer bytes(int field, byte[] value) {
            varint((field << 3) | 2);
            varint(value.length);
            bytes.write(value, 0, value.length);
            return this;
        }

        private void varint(long value) {
            while (value > 127) {
                bytes.write(((int) value & 127) | 128);
                value >>>= 7;
            }
            bytes.write((int) value);
        }

        byte[] finish() {
            return bytes.toByteArray();
        }
    }

    static final class Fields {
        private record Field(int id, long number, byte[] bytes) {}
        private final List<Field> values = new ArrayList<>();

        static Fields read(byte[] data) throws IOException {
            Fields result = new Fields();
            Cursor input = new Cursor(data);
            while (input.remaining() > 0) {
                long tag = input.varint();
                int field = (int) (tag >>> 3);
                if (tag <= 0 || tag > 0xffff_ffffL || field == 0) throw malformed();
                switch ((int) tag & 7) {
                    case 0 -> result.values.add(new Field(field, input.varint(), null));
                    case 1 -> input.skip(8);
                    case 2 -> {
                        long length = input.varint();
                        if (length < 0 || length > input.remaining()) throw malformed();
                        int start = input.position;
                        input.skip((int) length);
                        result.values.add(new Field(field, 0, Arrays.copyOfRange(data, start, input.position)));
                    }
                    case 5 -> input.skip(4);
                    default -> throw malformed();
                }
            }
            return result;
        }

        int number(int id, int fallback) {
            for (int i = values.size() - 1; i >= 0; i--) {
                Field field = values.get(i);
                if (field.id == id && field.bytes == null) return (int) field.number;
            }
            return fallback;
        }

        byte[] bytes(int id) {
            for (int i = values.size() - 1; i >= 0; i--) {
                Field field = values.get(i);
                if (field.id == id && field.bytes != null) return field.bytes;
            }
            return new byte[0];
        }

        String text(int id) {
            return new String(bytes(id), StandardCharsets.UTF_8);
        }

        Fields message(int id) throws IOException {
            return read(bytes(id));
        }

        List<Fields> messages(int id) throws IOException {
            List<Fields> result = new ArrayList<>();
            for (Field field : values) {
                if (field.id == id && field.bytes != null) result.add(read(field.bytes));
            }
            return result;
        }
    }

    private static final class Cursor {
        private final byte[] data;
        private int position;

        Cursor(byte[] data) {
            this.data = data;
        }

        int remaining() {
            return data.length - position;
        }

        void skip(int length) throws IOException {
            if (length > remaining()) throw malformed();
            position += length;
        }

        long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64 && remaining() > 0; shift += 7) {
                int value = data[position++] & 255;
                if (shift == 63 && value > 1) throw malformed();
                result |= (long) (value & 127) << shift;
                if (value < 128) return result;
            }
            throw malformed();
        }
    }

    private static IOException malformed() {
        return new IOException("手环返回了无效的协议数据。");
    }
}
