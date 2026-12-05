package io.bandface.installer;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Secure RFCOMM transport for a Xiaomi device already paired with the phone. */
@SuppressLint("MissingPermission")
final class ClassicPipe implements XiaomiStreamLink.Stream, AutoCloseable {
    private static final UUID SERIAL_PORT = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private static final byte[] END = new byte[0];
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final ArrayBlockingQueue<byte[]> received = new ArrayBlockingQueue<>(128);
    private BluetoothSocket socket;
    private OutputStream output;
    private Thread reader;
    private volatile IOException failure;
    private volatile boolean closed;

    void open(BluetoothDevice band) throws Exception {
        if (band.getBondState() != BluetoothDevice.BOND_BONDED) {
            throw new IOException("经典蓝牙需要系统配对。请先在小米运动健康中完成配对，再搜索手环。");
        }
        socket = band.createRfcommSocketToServiceRecord(SERIAL_PORT);
        if (socket == null) throw new IOException("无法打开手环的经典蓝牙串口。");
        runIo(() -> {
            socket.connect();
            return null;
        }, 20, "连接经典蓝牙串口");
        output = socket.getOutputStream();
        InputStream input = socket.getInputStream();
        reader = new Thread(() -> readSocket(input), "BandFace RFCOMM reader");
        reader.start();
    }

    private void readSocket(InputStream input) {
        byte[] chunk = new byte[8192];
        try {
            int count;
            while (!closed && (count = input.read(chunk)) != -1) {
                if (count != 0 && !received.offer(Arrays.copyOf(chunk, count))) {
                    throw new IOException("手环串口响应过多，已结束此次连接。");
                }
            }
        } catch (IOException e) {
            if (!closed) failure = e;
        } finally {
            received.offer(END);
        }
    }

    @Override
    public byte[] read(long remainingNanos) throws IOException, InterruptedException {
        byte[] bytes = remainingNanos > 0 ? received.poll(remainingNanos, TimeUnit.NANOSECONDS) : received.poll();
        if (bytes == END || (bytes == null && failure != null)) {
            throw new IOException("手环的经典蓝牙串口已断开。", failure);
        }
        return bytes;
    }

    @Override
    public void write(byte[] frame) throws Exception {
        runIo(() -> {
            output.write(frame);
            return null;
        }, 10, "写入经典蓝牙串口");
    }

    private <T> T runIo(Callable<T> action, int seconds, String label) throws Exception {
        try {
            return writer.submit(action).get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            close();
            throw new IOException(label + "超时。", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof SecurityException denied) throw denied;
            throw new IOException(label + "失败。请确认系统已配对手环，并暂时退出其他手环应用。", e.getCause());
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
            // The Bluetooth stack may already have closed the socket.
        } finally {
            writer.shutdownNow();
            if (reader != null) reader.interrupt();
        }
    }
}
