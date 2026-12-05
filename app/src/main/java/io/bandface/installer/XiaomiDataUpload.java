package io.bandface.installer;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.zip.CRC32;

/** Shared Xiaomi mass-upload framing, adapted from Gadgetbridge's XiaomiDataUploadService. */
final class XiaomiDataUpload {
    static final int WATCHFACE = 16;
    static final int FIRMWARE = 32;
    private static final int DATA = 22;

    static void send(XiaomiWatchfaces.Link link, int type, InputStream source, int size, byte[] md5,
                     boolean fromStart, String label, XiaomiWatchfaces.Progress progress) throws Exception {
        byte[] request = new XiaomiWire.Writer().number(1, type)
                .bytes(2, md5).number(3, size).finish();
        byte[] message = new XiaomiWire.Writer().bytes(1, request).finish();
        link.sendCommand(XiaomiWire.command(DATA, 0, 24, message));
        var reply = link.receive(DATA, 0).fields();
        var upload = reply.message(24);
        if (type == FIRMWARE && upload.messages(2).isEmpty()) {
            throw new IOException("手环未确认固件上传通道。");
        }
        var ack = upload.message(2);
        int status = ack.number(2, reply.number(100, 0));
        int resume = ack.number(4, 0);
        int chunkSize = ack.number(5, 2048);
        byte[] returnedMd5 = ack.bytes(1);
        if (status != 0 || (type == FIRMWARE && reply.number(100, 0) != 0)
                || resume < 0 || resume > size || chunkSize < 64 || chunkSize > 32768
                || (returnedMd5.length != 0 && !MessageDigest.isEqual(md5, returnedMd5))) {
            throw new IOException("手环返回无效的上传参数，状态 " + status + "。");
        }
        if (fromStart && resume != 0) throw new IOException("手环返回了续传偏移，请重新连接后核对状态。");
        DataInputStream input = new DataInputStream(source);
        if (input.skipBytes(resume) != resume) throw new IOException("上传文件长度异常。");

        byte[] prefix = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0).put((byte) type).put(md5).putInt(size).array();
        int remaining = size - resume;
        int partSize = chunkSize - 4;
        int payloadLength = prefix.length + remaining + 4;
        int parts = (payloadLength + partSize - 1) / partSize;
        if (parts > 65535) throw new IOException("手环的分片容量不足。");

        CRC32 crc = new CRC32();
        crc.update(prefix);
        int prefixOffset = 0;
        int checksumOffset = 0;
        byte[] checksum = null;
        int lastPercent = -1;
        for (int index = 1; index <= parts; index++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int count = Math.min(partSize, payloadLength - (index - 1) * partSize);
            byte[] part = ByteBuffer.allocate(4 + count).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort((short) parts).putShort((short) index).array();
            int headerCount = Math.min(count, prefix.length - prefixOffset);
            System.arraycopy(prefix, prefixOffset, part, 4, headerCount);
            prefixOffset += headerCount;

            int fileCount = Math.min(count - headerCount, remaining);
            input.readFully(part, 4 + headerCount, fileCount);
            crc.update(part, 4 + headerCount, fileCount);
            remaining -= fileCount;
            int tail = count - headerCount - fileCount;
            if (tail != 0) {
                if (checksum == null) {
                    if (input.read() != -1) throw new IOException("上传文件长度异常。");
                    checksum = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt((int) crc.getValue()).array();
                }
                System.arraycopy(checksum, checksumOffset, part, part.length - tail, tail);
                checksumOffset += tail;
            }
            link.sendPart(part);
            int percent = index * 100 / parts;
            if (percent != lastPercent) progress.update(label, percent);
            lastPercent = percent;
        }
    }
}
