package com.sanbuff.vdesk.rtc;

/**
 * vdesk RTC DataChannel 传输层 v1 帧编解码（见 RTC-PROTOCOL.md）。
 * 帧头 12 字节：type u8, flags u8, reserved u16, stream u32, length u32（大端）。
 */
public final class RtcFrameCodec {
    public static final int HEADER_SIZE = 12;
    public static final int MAX_FRAME_DEFAULT = 32768;

    public static final int T_HELLO = 0x01;
    public static final int T_REQ = 0x02;
    public static final int T_REQ_BODY = 0x03;
    public static final int T_REQ_END = 0x04;
    public static final int T_RES_HEAD = 0x05;
    public static final int T_RES_BODY = 0x06;
    public static final int T_RES_END = 0x07;
    public static final int T_ERROR = 0x08;
    public static final int T_ABORT = 0x09;
    public static final int T_WS_OPEN = 0x0A;
    public static final int T_WS_OPEN_OK = 0x0B;
    public static final int T_WS_TEXT = 0x0C;
    public static final int T_WS_BIN = 0x0D;
    public static final int T_WS_CLOSE = 0x0E;
    public static final int T_PING = 0x0F;
    public static final int T_PONG = 0x10;
    public static final int T_CTL = 0x11;

    public static final class Frame {
        public int type;
        public int flags;
        public int stream;
        public byte[] payload;
    }

    private RtcFrameCodec() {
    }

    public static byte[] encode(int type, int stream, byte[] payload) {
        return encode(type, 0, stream, payload);
    }

    public static byte[] encode(int type, int flags, int stream, byte[] payload) {
        byte[] p = payload == null ? new byte[0] : payload;
        byte[] out = new byte[HEADER_SIZE + p.length];
        out[0] = (byte) (type & 0xff);
        out[1] = (byte) (flags & 0xff);
        out[2] = 0;
        out[3] = 0;
        putInt(out, 4, stream);
        putInt(out, 8, p.length);
        System.arraycopy(p, 0, out, HEADER_SIZE, p.length);
        return out;
    }

    public static Frame decode(byte[] data) {
        if (data == null || data.length < HEADER_SIZE) return null;
        int len = getInt(data, 8);
        if (len < 0 || data.length != HEADER_SIZE + len) return null;
        Frame f = new Frame();
        f.type = data[0] & 0xff;
        f.flags = data[1] & 0xff;
        f.stream = getInt(data, 4);
        f.payload = new byte[len];
        System.arraycopy(data, HEADER_SIZE, f.payload, 0, len);
        return f;
    }

    public static byte[] utf8(String s) {
        try {
            return s == null ? new byte[0] : s.getBytes("UTF-8");
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xff);
        b[off + 1] = (byte) ((v >>> 16) & 0xff);
        b[off + 2] = (byte) ((v >>> 8) & 0xff);
        b[off + 3] = (byte) (v & 0xff);
    }

    private static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }
}
