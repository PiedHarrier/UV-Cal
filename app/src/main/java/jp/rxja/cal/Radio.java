package jp.rxja.cal;

import android.hardware.usb.*;
import com.hoho.android.usbserial.driver.*;
import java.io.*;
import java.util.Arrays;

/** F4HWN serial protocol. Calibration = logical 0xB000..0xB1FF. */
final class Radio implements Closeable {
    static final int BASE = 0xB000, SIZE = 512;
    private static final int[] KEY = {0x16,0x6C,0x14,0xE6,0x2E,0x91,0x0D,0x40,0x21,0x35,0xD5,0x40,0x13,0x03,0xE9,0x80};
    private static final int TS = 0x12345678;
    private final UsbSerialPort port;
    String version = "";

    Radio(UsbSerialDriver driver, UsbDeviceConnection c) throws IOException {
        port = driver.getPorts().get(0);
        port.open(c);
        port.setParameters(38400, 8, 1, UsbSerialPort.PARITY_NONE);
        try { port.setDTR(true); port.setRTS(true); } catch (Exception ignored) { }
        byte[] r = call(0x0514, le(TS, 4), 0x0515);
        version = new String(r, 4, Math.min(16, r.length - 4), "US-ASCII").split("\0")[0];
    }

    private static byte[] le(long v, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (v >> (8 * i));
        return b;
    }

    private static int crc(byte[] d, int n) {
        int c = 0;
        for (int i = 0; i < n; i++) {
            c ^= (d[i] & 255) << 8;
            for (int j = 0; j < 8; j++) c = ((c & 0x8000) != 0 ? (c << 1) ^ 0x1021 : c << 1) & 0xFFFF;
        }
        return c;
    }

    private byte[] call(int id, byte[] payload, int replyId) throws IOException {
        int n = 4 + payload.length;
        byte[] body = new byte[n + 2];
        System.arraycopy(le(id, 2), 0, body, 0, 2);
        System.arraycopy(le(payload.length, 2), 0, body, 2, 2);
        System.arraycopy(payload, 0, body, 4, payload.length);
        System.arraycopy(le(crc(body, n), 2), 0, body, n, 2);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xAB); out.write(0xCD); out.write(n); out.write(n >> 8);
        for (int i = 0; i < body.length; i++) out.write(body[i] ^ KEY[i % 16]);
        out.write(0xDC); out.write(0xBA);
        port.write(out.toByteArray(), 1000);

        byte[] in = new byte[1024], chunk = new byte[256];
        int len = 0;
        long end = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < end) {
            int got = port.read(chunk, 200);
            if (len + got > in.length) len = 0;
            System.arraycopy(chunk, 0, in, len, got);
            len += got;
            for (int s = 0; s + 8 <= len; s++) {
                if ((in[s] & 255) != 0xAB || (in[s + 1] & 255) != 0xCD) continue;
                int size = (in[s + 2] & 255) | (in[s + 3] & 255) << 8;
                if (size < 4 || size > 300 || s + size + 8 > len) continue;
                if ((in[s + size + 6] & 255) != 0xDC || (in[s + size + 7] & 255) != 0xBA) continue;
                byte[] r = new byte[size];
                for (int i = 0; i < size; i++) r[i] = (byte) (in[s + 4 + i] ^ KEY[i % 16]);
                if (((r[0] & 255) | (r[1] & 255) << 8) == replyId)
                    return Arrays.copyOfRange(r, 4, size);
            }
        }
        throw new IOException("本体から応答がありません。通常モードで起動しているか確認してください");
    }

    private byte[] request(int offset, int len, byte[] data) {
        byte[] p = new byte[8 + (data == null ? 0 : data.length)];
        System.arraycopy(le(BASE + offset, 2), 0, p, 0, 2);
        p[2] = (byte) len;
        System.arraycopy(le(TS, 4), 0, p, 4, 4);
        if (data != null) System.arraycopy(data, 0, p, 8, data.length);
        return p;
    }

    byte[] readAll() throws IOException {
        byte[] all = new byte[SIZE];
        for (int o = 0; o < SIZE; o += 64) {
            byte[] r = call(0x051B, request(o, 64, null), 0x051C);
            if (r.length < 68) throw new IOException("読み出しデータが不足しています");
            System.arraycopy(r, 4, all, o, 64);
        }
        return all;
    }

    void write8(int offset, byte[] eight) throws IOException {
        call(0x051D, request(offset, 8, eight), 0x051E);
    }

    public void close() { try { port.close(); } catch (IOException ignored) { } }
}
