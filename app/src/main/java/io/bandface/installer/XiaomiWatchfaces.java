package io.bandface.installer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/** Watchface install and activation commands, adapted from Gadgetbridge's Xiaomi services. */
final class XiaomiWatchfaces {
    private static final int WATCHFACE = 4;
    private static final int DATA = 22;
    private static final int WATCHFACE_DATA_TYPE = 16;

    interface Link {
        void sendCommand(byte[] bytes) throws Exception;
        XiaomiWire.Command receive(int type, int subtype) throws Exception;
        void sendPart(byte[] bytes) throws Exception;
    }

    interface Progress {
        void update(String text, int percent);
    }

    interface Operation<T> {
        T run(Link link) throws Exception;
    }

    interface Connections {
        <T> T withLink(Operation<T> operation) throws Exception;
    }

    static final class AlreadyInstalled extends IOException {
        AlreadyInstalled() {
            super("手环上已有同 ID 的表盘。");
        }
    }

    private static final class RemovalUnconfirmed extends IOException {
        RemovalUnconfirmed(Exception cause) {
            super(cause);
        }
    }

    private static final class SwitchUnconfirmed extends IOException {
        private final String fallbackId;

        SwitchUnconfirmed(String fallbackId, Exception cause) {
            super(cause);
            this.fallbackId = fallbackId;
        }
    }

    record InstalledFace(String id, String name, boolean active, boolean removable) {
        String displayName() {
            return name.trim().isEmpty() ? "表盘 " + id : name;
        }
    }

    static void install(Link link, WatchfaceFile face, Progress progress) throws Exception {
        install(link, face, progress, false);
    }

    static void reinstall(Connections connections, WatchfaceFile face, Progress progress) throws Exception {
        removeAndReconnect(connections, face.id(), progress);
        connections.withLink(link -> {
            requireRemoved(link, face.id());
            install(link, face, progress, true);
            return null;
        });
    }

    static List<InstalledFace> listInstalled(Connections connections) throws Exception {
        return connections.withLink(XiaomiWatchfaces::requireInstalledFaces);
    }

    static List<InstalledFace> switchInstalled(Connections connections, String id, Progress progress)
            throws Exception {
        try {
            return connections.withLink(link -> {
                List<InstalledFace> faces = requireInstalledFaces(link);
                InstalledFace selected = find(faces, id);
                if (selected == null) throw new IOException("手环上找不到所选表盘，请刷新列表。");
                if (selected.active()) return faces;
                progress.update("正在切换表盘", 0);
                try {
                    setActive(link, id);
                    link.receive(WATCHFACE, 1);
                    return verifySwitch(link, id);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    throw new SwitchUnconfirmed(id, e);
                }
            });
        } catch (SwitchUnconfirmed e) {
            progress.update("正在重新连接以核对当前表盘", 0);
            Thread.sleep(2500);
            return connections.withLink(link -> verifySwitch(link, id));
        }
    }

    static List<InstalledFace> deleteInstalled(Connections connections, String id, Progress progress)
            throws Exception {
        removeAndReconnect(connections, id, progress);
        return connections.withLink(link -> requireRemoved(link, id));
    }

    private static void removeAndReconnect(Connections connections, String id, Progress progress)
            throws Exception {
        try {
            try {
                connections.withLink(link -> {
                    removePreviousCopy(link, id, null, progress);
                    return null;
                });
            } catch (SwitchUnconfirmed e) {
                progress.update("正在重新连接以核对临时切换", 0);
                Thread.sleep(2500);
                connections.withLink(link -> {
                    removePreviousCopy(link, id, e.fallbackId, progress);
                    return null;
                });
            }
            progress.update("旧副本已移除，正在重新连接", 0);
        } catch (RemovalUnconfirmed e) {
            // A lost reply may follow a successful removal. Check on a new link before uploading.
            progress.update("正在重新连接以核对旧副本", 0);
        }
        Thread.sleep(2500);
    }

    private static List<InstalledFace> requireRemoved(Link link, String id) throws Exception {
        List<InstalledFace> faces = requireInstalledFaces(link);
        if (find(faces, id) != null) throw new IOException("手环仍报告该表盘已安装，请刷新列表后重试。");
        return faces;
    }

    private static void install(Link link, WatchfaceFile face, Progress progress, boolean fromStart)
            throws Exception {
        progress.update("请求手环分配表盘空间", 0);
        byte[] request = new XiaomiWire.Writer().text(1, face.id()).number(2, face.bytes().length).finish();
        link.sendCommand(watchfaceCommand(4, new XiaomiWire.Writer().bytes(6, request)));
        XiaomiWire.Fields reply = link.receive(WATCHFACE, 4).fields();
        int installStatus = reply.message(6).number(5, reply.number(100, 0));
        if (installStatus == 2) {
            if (!fromStart) throw new AlreadyInstalled();
            throw new IOException("手环仍记录该表盘已安装，请重新确认重装。");
        }
        if (installStatus != 0) throw new IOException("手环拒绝安装，状态 " + installStatus + "。");

        upload(link, face.bytes(), progress, fromStart);
        progress.update("正在启用并核对表盘", 100);
        if (!activate(link, face.id())) {
            throw new IOException("表盘数据已传输，但手环未确认启用。请在手环的表盘列表中检查。");
        }
    }

    private static void removePreviousCopy(Link link, String id, String expectedActive, Progress progress)
            throws Exception {
        progress.update("正在核对手环上的旧副本", 0);
        List<InstalledFace> installed = requireInstalledFaces(link);
        InstalledFace old = find(installed, id);
        if (old == null) return;
        if (!old.removable()) throw new IOException("手环没有将旧表盘标记为可移除。");

        if (expectedActive != null) {
            requireSwitched(installed, old, expectedActive);
        } else if (old.active()) {
            InstalledFace fallback = null;
            for (InstalledFace candidate : installed) {
                if (!id.equals(candidate.id())
                        && (fallback == null || (fallback.removable() && !candidate.removable()))) {
                    fallback = candidate;
                }
            }
            if (fallback == null) throw new IOException("手环上没有可临时切换的其他表盘。");
            progress.update("正在临时切换到另一款表盘", 0);
            try {
                setActive(link, fallback.id());
                link.receive(WATCHFACE, 1);
                installed = verifySwitch(link, fallback.id());
                old = find(installed, id);
                if (old == null) return;
                requireSwitched(installed, old, fallback.id());
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                throw new SwitchUnconfirmed(fallback.id(), e);
            }
        } else if (installed.stream().noneMatch(InstalledFace::active)) {
            throw new IOException("手环未报告当前启用的表盘，暂时无法安全移除旧副本。");
        }

        progress.update("正在移除手环上的旧副本", 0);
        try {
            link.sendCommand(watchfaceCommand(2, new XiaomiWire.Writer().text(2, id)));
            var response = link.receive(WATCHFACE, 2).fields().message(6);
            if (response.number(4, 0) != 1) throw new IOException("手环未确认移除指令。");
            // Give the band time to commit its watchface list before starting a new session.
            Thread.sleep(2500);
            if (find(requireInstalledFaces(link), id) != null) throw new IOException("旧副本仍在手环上。");
            Thread.sleep(3000);
            if (find(requireInstalledFaces(link), id) != null) throw new IOException("旧副本移除状态不稳定。");
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new RemovalUnconfirmed(e);
        }
    }

    private static boolean activate(Link link, String id) throws Exception {
        setActive(link, id);
        return readActive(link, id) != null;
    }

    private static void setActive(Link link, String id) throws Exception {
        link.sendCommand(watchfaceCommand(1, new XiaomiWire.Writer().text(2, id)));
    }

    private static List<InstalledFace> verifySwitch(Link link, String id) throws Exception {
        List<InstalledFace> faces = readActive(link, id);
        if (faces == null) throw new IOException("手环未确认已切换到所选表盘。");
        return faces;
    }

    private static List<InstalledFace> readActive(Link link, String id) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            List<InstalledFace> faces = installedFaces(link);
            InstalledFace current = find(faces, id);
            if (current != null && current.active()) return faces;
            if (attempt < 2) Thread.sleep(750);
        }
        return null;
    }

    private static void requireSwitched(List<InstalledFace> faces, InstalledFace old, String fallbackId)
            throws IOException {
        InstalledFace active = find(faces, fallbackId);
        if (active == null || !active.active() || old.active() || !old.removable()) {
            throw new IOException("手环未确认临时切换成功，旧副本仍保留。");
        }
    }

    private static List<InstalledFace> installedFaces(Link link) throws Exception {
        link.sendCommand(XiaomiWire.command(WATCHFACE, 0, 0, null));
        var list = link.receive(WATCHFACE, 0).fields().message(6).message(1);
        List<InstalledFace> faces = new ArrayList<>();
        for (var info : list.messages(1)) {
            String id = info.text(1);
            if (id.isEmpty()) throw new IOException("手环返回了无效的表盘 ID。");
            faces.add(new InstalledFace(id, info.text(2), info.number(3, 0) == 1, info.number(4, 0) == 1));
        }
        return faces;
    }

    private static List<InstalledFace> requireInstalledFaces(Link link) throws Exception {
        List<InstalledFace> faces = installedFaces(link);
        if (faces.isEmpty()) throw new IOException("手环未返回可核对的表盘列表。");
        return faces;
    }

    private static InstalledFace find(List<InstalledFace> faces, String id) {
        for (InstalledFace face : faces) {
            if (id.equals(face.id())) return face;
        }
        return null;
    }

    private static void upload(Link link, byte[] bytes, Progress progress, boolean fromStart) throws Exception {
        byte[] md5 = MessageDigest.getInstance("MD5").digest(bytes);
        byte[] request = new XiaomiWire.Writer().number(1, WATCHFACE_DATA_TYPE)
                .bytes(2, md5).number(3, bytes.length).finish();
        byte[] message = new XiaomiWire.Writer().bytes(1, request).finish();
        link.sendCommand(XiaomiWire.command(DATA, 0, 24, message));
        var response = link.receive(DATA, 0).fields();
        var ack = response.message(24).message(2);
        int status = ack.number(2, response.number(100, 0));
        int resume = ack.number(4, 0);
        int chunkSize = ack.number(5, 2048);
        byte[] returnedMd5 = ack.bytes(1);
        if (status != 0 || resume < 0 || resume > bytes.length || chunkSize < 64 || chunkSize > 32768
                || (returnedMd5.length != 0 && !MessageDigest.isEqual(md5, returnedMd5))) {
            throw new IOException("手环返回无效的上传参数，状态 " + status + "。");
        }
        if (fromStart && resume != 0) throw new IOException("手环返回了续传偏移，请稍后重试完整上传。");

        ByteBuffer payload = ByteBuffer.allocate(26 + bytes.length - resume).order(ByteOrder.LITTLE_ENDIAN);
        payload.put((byte) 0).put((byte) WATCHFACE_DATA_TYPE).put(md5)
                .putInt(bytes.length).put(bytes, resume, bytes.length - resume);
        CRC32 crc = new CRC32();
        crc.update(payload.array(), 0, payload.position());
        payload.putInt((int) crc.getValue());

        int partSize = chunkSize - 4;
        int parts = (payload.capacity() + partSize - 1) / partSize;
        if (parts > 65535) throw new IOException("手环的分片容量不足。");
        String uploading = fromStart ? "正在从头上传表盘" : "正在传输表盘";
        for (int i = 0; i < parts; i++) {
            int offset = i * partSize;
            int length = Math.min(partSize, payload.capacity() - offset);
            byte[] part = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort((short) parts).putShort((short) (i + 1)).put(payload.array(), offset, length).array();
            link.sendPart(part);
            progress.update(uploading, (i + 1) * 100 / parts);
        }
    }

    private static byte[] watchfaceCommand(int subtype, XiaomiWire.Writer message) {
        return XiaomiWire.command(WATCHFACE, subtype, 6, message.finish());
    }
}
