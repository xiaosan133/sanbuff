package com.sanbuff.virtual.capture;

 
public final class CaptureDecoder {
    private final long h;

    CaptureDecoder() {
        h = nativeNew();
    }

    public boolean ok() {
        return h != 0;
    }

    public void close() {
        if (h != 0) nativeFree(h);
    }

     
    public byte[] feed(long key, int dir, byte[] body, long ts) {
        if (h == 0 || body == null || body.length == 0) return null;
        try {
            return nativeFeed(h, key, dir, body, ts);
        } catch (Throwable t) {
            return null;
        }
    }

    private static native long nativeNew();

    private static native void nativeFree(long h);

    private static native byte[] nativeFeed(long h, long key, int dir, byte[] body, long ts);
}
