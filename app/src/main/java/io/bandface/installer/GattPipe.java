package io.bandface.installer;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A single GATT connection. All operations are issued serially by its worker. */
@SuppressLint("MissingPermission")
final class GattPipe implements AutoCloseable {
    static final UUID SERVICE = uuid("fe95");
    static final UUID COMMAND_IN = uuid("0051");
    static final UUID COMMAND_OUT = uuid("0052");
    static final UUID UPLOAD = uuid("0055");
    private static final UUID V2_READ = uuid("005e");
    private static final UUID V2_WRITE = uuid("005f");
    private static final UUID CCCD = uuid("2902");

    record Frame(UUID characteristic, byte[] bytes) {}
    private enum Operation { CONNECT, DISCOVER, MTU, SUBSCRIBE, WRITE }
    private record Pending(Operation operation, UUID characteristic, CompletableFuture<Integer> future) {}

    private final BlockingQueue<Frame> notifications = new ArrayBlockingQueue<>(512);
    private volatile Pending current;
    private volatile IOException failed;
    private BluetoothGatt gatt;
    private BluetoothGattService service;
    private int packetSize;

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt connection, int status, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                complete(Operation.CONNECT, null, status);
            } else if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                fail(new IOException("与手环的蓝牙连接已断开（" + status + "）。"));
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt connection, int status) {
            complete(Operation.DISCOVER, null, status);
        }

        @Override
        public void onMtuChanged(BluetoothGatt connection, int mtu, int status) {
            complete(Operation.MTU, null, status == BluetoothGatt.GATT_SUCCESS ? mtu : 23);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt connection, BluetoothGattDescriptor descriptor, int status) {
            if (CCCD.equals(descriptor.getUuid())) {
                complete(Operation.SUBSCRIBE, descriptor.getCharacteristic().getUuid(), status);
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt connection, BluetoothGattCharacteristic characteristic, int status) {
            complete(Operation.WRITE, characteristic.getUuid(), status);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt connection, BluetoothGattCharacteristic characteristic, byte[] value) {
            enqueue(characteristic.getUuid(), value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt connection, BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT < 33) enqueue(characteristic.getUuid(), characteristic.getValue());
        }
    };

    boolean open(Context context, BluetoothDevice device, boolean requireV2) throws Exception {
        Pending request = begin(Operation.CONNECT, null);
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) throw new IOException("无法建立蓝牙连接。");
        await(request, 20, "连接手环");

        request = begin(Operation.DISCOVER, null);
        if (!gatt.discoverServices()) throw new IOException("无法读取手环的蓝牙服务。");
        checkStatus(await(request, 12, "发现蓝牙服务"), "发现蓝牙服务");
        service = gatt.getService(SERVICE);
        boolean v1 = hasCharacteristic(COMMAND_IN) && hasCharacteristic(COMMAND_OUT) && hasCharacteristic(UPLOAD);
        boolean hasV2 = hasCharacteristic(V2_READ) && hasCharacteristic(V2_WRITE);
        if (requireV2 && !hasV2) {
            throw new IOException("手环未提供 BLE v2 通道。请在连接设置中选择经典蓝牙。");
        }
        if (!v1 && !hasV2) {
            throw new IOException("手环未提供兼容的小米 BLE 表盘传输通道。");
        }
        boolean v2 = hasV2 && (requireV2 || !v1);

        request = begin(Operation.MTU, null);
        if (!gatt.requestMtu(512)) throw new IOException("无法请求蓝牙传输大小。");
        int mtu = await(request, 8, "协商蓝牙传输大小");
        if (mtu < (v2 ? 23 : 64)) throw new IOException("蓝牙传输大小协商失败，请断开后重新连接。");
        packetSize = Math.min(512, mtu - 3);

        if (v2) {
            subscribe(V2_READ);
        } else {
            subscribe(COMMAND_OUT);
            subscribe(COMMAND_IN);
            subscribe(UPLOAD);
        }
        return v2;
    }

    private boolean hasCharacteristic(UUID uuid) {
        return service != null && service.getCharacteristic(uuid) != null;
    }

    XiaomiStreamLink.Stream v2Stream() {
        return new XiaomiStreamLink.Stream() {
            @Override
            public byte[] read(long remainingNanos) throws IOException, InterruptedException {
                Frame frame = next(remainingNanos);
                if (frame == null) return null;
                if (!V2_READ.equals(frame.characteristic())) throw new IOException("BLE v2 通道返回了意外通知。");
                return frame.bytes();
            }

            @Override
            public void write(byte[] frame) throws Exception {
                for (int offset = 0; offset < frame.length; offset += packetSize) {
                    GattPipe.this.write(V2_WRITE, Arrays.copyOfRange(frame, offset,
                            Math.min(frame.length, offset + packetSize)));
                }
            }
        };
    }

    int packetSize() {
        return packetSize;
    }

    @SuppressWarnings("deprecation")
    void write(UUID uuid, byte[] bytes) throws Exception {
        if (bytes.length > packetSize) throw new IOException("蓝牙数据超过已协商的传输大小。");
        BluetoothGattCharacteristic characteristic = service.getCharacteristic(uuid);
        int flags = characteristic.getProperties();
        int writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if ((flags & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
            if ((flags & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0) {
                throw new IOException("手环通道不可写。");
            }
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        }
        Pending request = begin(Operation.WRITE, uuid);
        boolean queued;
        if (Build.VERSION.SDK_INT >= 33) {
            queued = gatt.writeCharacteristic(characteristic, bytes, writeType) == BluetoothStatusCodes.SUCCESS;
        } else {
            characteristic.setWriteType(writeType);
            queued = characteristic.setValue(bytes) && gatt.writeCharacteristic(characteristic);
        }
        if (!queued) throw new IOException("Android 未接受蓝牙写入。");
        checkStatus(await(request, 8, "蓝牙写入"), "蓝牙写入");
    }

    Frame next(long remainingNanos) throws IOException, InterruptedException {
        checkFailure();
        Frame frame = remainingNanos > 0 ? notifications.poll(remainingNanos, TimeUnit.NANOSECONDS) : notifications.poll();
        checkFailure();
        return frame;
    }

    @SuppressWarnings("deprecation")
    private void subscribe(UUID uuid) throws Exception {
        BluetoothGattCharacteristic characteristic = service.getCharacteristic(uuid);
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD);
        int flags = characteristic.getProperties();
        boolean notifies = (flags & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
        boolean indicates = (flags & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
        if (descriptor == null || (!notifies && !indicates)
                || !gatt.setCharacteristicNotification(characteristic, true)) {
            throw new IOException("无法订阅手环传输确认。");
        }
        byte[] value = notifies ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        Pending request = begin(Operation.SUBSCRIBE, uuid);
        boolean queued;
        if (Build.VERSION.SDK_INT >= 33) {
            queued = gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
        } else {
            queued = descriptor.setValue(value) && gatt.writeDescriptor(descriptor);
        }
        if (!queued) throw new IOException("Android 未接受通知订阅请求。");
        checkStatus(await(request, 8, "开启蓝牙通知"), "开启蓝牙通知");
    }

    private Pending begin(Operation op, UUID uuid) throws IOException {
        checkFailure();
        Pending request = new Pending(op, uuid, new CompletableFuture<>());
        current = request;
        checkFailure();
        return request;
    }

    private int await(Pending request, int seconds, String label) throws IOException, InterruptedException {
        try {
            return request.future.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException(label + "超时。");
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } finally {
            current = null;
        }
    }

    private void complete(Operation op, UUID uuid, int result) {
        Pending request = current;
        if (request != null && request.operation == op && java.util.Objects.equals(request.characteristic, uuid)) {
            request.future.complete(result);
        }
    }

    private void enqueue(UUID uuid, byte[] bytes) {
        if (bytes != null && !notifications.offer(new Frame(uuid, bytes.clone()))) {
            fail(new IOException("手环发出的蓝牙通知过多，已结束此次连接。"));
        }
    }

    private void fail(IOException error) {
        failed = error;
        Pending request = current;
        if (request != null) request.future.completeExceptionally(error);
        notifications.offer(new Frame(COMMAND_IN, new byte[0]));
    }

    private void checkFailure() throws IOException {
        if (failed != null) throw failed;
    }

    private static void checkStatus(int status, String label) throws IOException {
        if (status != BluetoothGatt.GATT_SUCCESS) throw new IOException(label + "失败（" + status + "）。");
    }

    private static UUID uuid(String shortId) {
        return UUID.fromString("0000" + shortId + "-0000-1000-8000-00805f9b34fb");
    }

    @Override
    public void close() {
        if (gatt == null) return;
        try {
            gatt.disconnect();
        } finally {
            gatt.close();
            gatt = null;
        }
    }
}
