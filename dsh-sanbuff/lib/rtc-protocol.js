/**
 * vdesk RTC DataChannel 传输层 v1 帧编解码（与 RTC-PROTOCOL.md 对照）。
 * 帧头 12 字节：type u8, flags u8, reserved u16, stream u32, length u32（大端）。
 */
export const T = {
  HELLO: 0x01,
  REQ: 0x02,
  REQ_BODY: 0x03,
  REQ_END: 0x04,
  RES_HEAD: 0x05,
  RES_BODY: 0x06,
  RES_END: 0x07,
  ERROR: 0x08,
  ABORT: 0x09,
  WS_OPEN: 0x0a,
  WS_OPEN_OK: 0x0b,
  WS_TEXT: 0x0c,
  WS_BIN: 0x0d,
  WS_CLOSE: 0x0e,
  PING: 0x0f,
  PONG: 0x10,
  CTL: 0x11,
};

export const HEADER_SIZE = 12;
export const MAX_FRAME = 32768;

export function encode(type, stream, payload, flags = 0) {
  const p = payload == null ? Buffer.alloc(0)
    : Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  const out = Buffer.allocUnsafe(HEADER_SIZE + p.length);
  out[0] = type & 0xff;
  out[1] = flags & 0xff;
  out[2] = 0;
  out[3] = 0;
  out.writeUInt32BE(stream >>> 0, 4);
  out.writeUInt32BE(p.length, 8);
  p.copy(out, HEADER_SIZE);
  return out;
}

export function encodeJson(type, stream, obj) {
  return encode(type, stream, Buffer.from(JSON.stringify(obj), "utf8"));
}

export function decode(buf) {
  if (!buf || buf.length < HEADER_SIZE) return null;
  const len = buf.readUInt32BE(8);
  if (buf.length !== HEADER_SIZE + len) return null;
  return {
    type: buf[0] & 0xff,
    flags: buf[1] & 0xff,
    stream: buf.readUInt32BE(4),
    payload: buf.subarray(HEADER_SIZE),
  };
}
