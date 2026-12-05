package io.bandface.installer;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Xiaomi watchface v2 container and its bounded preview decoder. */
record WatchfaceFile(byte[] bytes, String id, String title, int width, int height, Bitmap preview) {
    private static final int MAX_FILE_SIZE = 10 * 1024 * 1024;
    private static final int HEADER_SIZE = 0x7c;
    private static final byte[] V3_HEADER = {0, 0, 6, 7, 0, 2, 0, 1};

    static WatchfaceFile load(InputStream input, String filename) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] block = new byte[16384];
        int count;
        while ((count = input.read(block)) != -1) {
            if (count > MAX_FILE_SIZE - bytes.size()) throw new IOException("表盘文件超过 10 MiB。");
            bytes.write(block, 0, count);
        }
        return parse(bytes.toByteArray(), filename);
    }

    static WatchfaceFile parse(byte[] bytes, String filename) throws IOException {
        if (bytes.length >= V3_HEADER.length && Arrays.equals(Arrays.copyOf(bytes, V3_HEADER.length), V3_HEADER)) {
            throw new IOException("此文件是小米 v3 表盘。此版本仅支持带数字 ID 的 v2 表盘。");
        }
        if (bytes.length < HEADER_SIZE || bytes[0] != 0x5a || bytes[1] != (byte) 0xa5) {
            throw new IOException("请选择小米 v2 表盘文件（.bin 或 .face）。");
        }
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        String id = terminated(bytes, 0x28, 0x68, StandardCharsets.US_ASCII);
        if (!id.matches("[0-9]{1,32}")) throw new IOException("表盘文件缺少有效的数字 ID。");

        int position = header.getInt(0x20);
        if (position < HEADER_SIZE || position > bytes.length - 12) {
            throw new IOException("表盘缺少可校验尺寸的预览头。");
        }
        int width = Short.toUnsignedInt(header.getShort(position + 4));
        int height = Short.toUnsignedInt(header.getShort(position + 6));
        if (!BandModel.matchesSupportedPreview(width, height)) {
            throw new IOException("预览尺寸 " + width + " × " + height + " 与已支持机型的屏幕比例不符。");
        }
        int dataSize = header.getInt(position + 8);
        if (dataSize <= 0 || dataSize > bytes.length - position - 12) {
            throw new IOException("表盘预览数据不完整。");
        }
        String title = header.getInt(0x68) == -1
                ? localizedTitle(bytes, header.getInt(0x74), header.getInt(0x78))
                : terminated(bytes, 0x68, position, StandardCharsets.UTF_8);
        title = title.replaceAll("\\p{Cntrl}", " ").trim();
        if (title.isBlank()) title = filename;
        Bitmap preview = decodePreview(bytes, position, dataSize, width, height);
        return new WatchfaceFile(bytes, id, title, width, height, preview);
    }

    boolean matches(BandModel model) {
        return model.acceptsPreview(width, height);
    }

    private static String terminated(byte[] bytes, int offset, int limit, java.nio.charset.Charset encoding) {
        int end = offset;
        while (end < limit && bytes[end] != 0) end++;
        if (end == limit) return "";
        return new String(bytes, offset, end - offset, encoding);
    }

    private static String localizedTitle(byte[] bytes, int offset, int size) {
        if (offset < HEADER_SIZE || size < 12 || offset > bytes.length - size) return "";
        ByteBuffer table = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.LITTLE_ENDIAN);
        long locales = table.getLong();
        int count = Long.bitCount(locales);
        if (count == 0 || table.remaining() < count * 4) return "";
        int[] lengths = new int[count];
        for (int i = 0; i < count; i++) lengths[i] = table.getInt();
        String fallback = "";
        for (int i = 0; i < count; i++, locales &= locales - 1) {
            int length = lengths[i];
            if (length < 0 || length > table.remaining()) return "";
            if (length > 0 && length <= 512) {
                String title = new String(bytes, table.position(), length, StandardCharsets.UTF_8);
                if (Long.numberOfTrailingZeros(locales) == 1) return title;
                if (fallback.isEmpty()) fallback = title;
            }
            table.position(table.position() + length);
        }
        return fallback;
    }

    private static Bitmap decodePreview(byte[] file, int offset, int size, int width, int height) {
        int format = file[offset] & 255;
        int compression = file[offset + 1] & 255;
        int pixelCount = width * height;
        int length = switch (format) {
            case 0 -> pixelCount * 4;
            case 1, 3, 4, 7 -> pixelCount * 2;
            case 6 -> pixelCount * 3;
            case 16 -> 1024 + pixelCount;
            default -> 0;
        };
        if (length == 0) return null;
        int start = offset + 12;
        byte[] pixels = switch (compression) {
            case 0 -> size >= length ? Arrays.copyOfRange(file, start, start + length) : null;
            case 4, 8 -> decompress(file, start, size, length, compression == 4);
            default -> null;
        };
        if (pixels == null) return null;
        ByteBuffer data = ByteBuffer.wrap(pixels)
                .order(format == 7 ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
        int[] colors = new int[pixelCount];
        int[] palette = new int[256];
        if (format == 16) {
            for (int i = 0; i < palette.length; i++) palette[i] = data.getInt();
        }
        for (int i = 0; i < colors.length; i++) {
            colors[i] = switch (format) {
                case 0 -> data.getInt();
                case 6 -> rgb565(data.getShort()) | ((data.get() & 255) << 24);
                case 16 -> palette[data.get() & 255];
                default -> rgb565(data.getShort()) | 0xff000000;
            };
        }
        return Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888);
    }

    private static int rgb565(short color) {
        return ((color & 0xf800) << 8) | ((color & 0x07e0) << 5) | ((color & 0x001f) << 3);
    }

    private static byte[] decompress(byte[] file, int start, int size, int minimum, boolean version2) {
        if (size < 8) return null;
        ByteBuffer data = ByteBuffer.wrap(file, start, size).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt() != 0x5aa521e0) return null;
        int metadata = data.getInt();
        int stride = Math.max(1, metadata & 15);
        int outputSize = metadata >>> 4;
        if (outputSize < minimum || outputSize > 1024 * 1024) return null;
        byte[] output = new byte[outputSize];
        int cursor = 0;
        while (data.hasRemaining()) {
            int flags = data.get() & 255;
            int count = (flags & 127) + (version2 ? 0 : 1);
            boolean literal = ((flags & 128) != 0) == version2;
            int produced = count * stride;
            int consumed = literal ? produced : stride;
            if (consumed > data.remaining() || produced > output.length - cursor) return null;
            if (literal) {
                data.get(output, cursor, produced);
            } else {
                for (int i = 0; i < count; i++) {
                    System.arraycopy(file, data.position(), output, cursor + i * stride, stride);
                }
                data.position(data.position() + stride);
            }
            cursor += produced;
        }
        return cursor == output.length ? output : null;
    }
}
