/**
 * dsh-sanbuff
 *
 * 给 DeepSeek Harness (web profile) 提供 vdesk 远程调试的基础工具：
 *   vdesk_login    账号密码登录，换取账号 token 并持久化（远程调试登录态）
 *   vdesk_status   查看当前登录态（校验 token 是否有效）
 *   vdesk_logout   清除本地登录态
 *   vdesk_devices  用登录态列出账号下设备（online / same_ip 用于判断能否远程调试）
 *   vdesk_dsh_gateway  在 PC 上开/关一个 DSH web 代理网关：把当前 dsh web 页面转发到
 *                      手机浏览器（同局域网），网关自带一次性随机 key 并自动带登录态。
 *
 * 登录态文件：$DSH_HOME/vdesk_session.json（未设 DSH_HOME 时 ~/.dsh/vdesk_session.json），权限 0600。
 */
import { defineTool } from "@deepseek-ai/dsh-tools";
import { PeerConnection } from "node-datachannel";
import NodeWs from "ws";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import zlib from "node:zlib";
import os from "node:os";
import path from "node:path";
import * as RtcProto from "./rtc-protocol.js";

export const name = "dsh-sanbuff";
export const inject = ["tools"];

const DEFAULT_BASE = "https://api.sanbuff.com";
const SESSION_FILE = "vdesk_session.json";

function sessionPath() {
  const home = process.env.DSH_HOME && process.env.DSH_HOME.trim()
    ? process.env.DSH_HOME.trim()
    : path.join(os.homedir(), ".dsh");
  return path.join(home, SESSION_FILE);
}

function readSession() {
  try {
    const p = sessionPath();
    if (!fs.existsSync(p)) return null;
    const o = JSON.parse(fs.readFileSync(p, "utf8"));
    if (!o || typeof o.token !== "string" || !o.token) return null;
    return o;
  } catch {
    return null;
  }
}

function writeSession(obj) {
  const p = sessionPath();
  fs.mkdirSync(path.dirname(p), { recursive: true });
  fs.writeFileSync(p, JSON.stringify(obj, null, 2), { encoding: "utf8", mode: 0o600 });
  try { fs.chmodSync(p, 0o600); } catch { /* Windows 忽略 */ }
  return p;
}

function clearSession() {
  try {
    const p = sessionPath();
    if (fs.existsSync(p)) fs.unlinkSync(p);
    return true;
  } catch {
    return false;
  }
}

function baseUrl(config) {
  const raw = (config && typeof config.baseUrl === "string" && config.baseUrl.trim())
    || process.env.VDESK_BASE_URL
    || DEFAULT_BASE;
  return raw.replace(/\/+$/, "");
}

async function api(base, route, { method = "GET", token = "", body } = {}) {
  const headers = { Accept: "application/json" };
  if (token) headers["X-Agent-Token"] = token;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  let resp;
  try {
    resp = await fetch(base + route, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch (e) {
    throw new Error(`vdesk 网络错误：${route} ${e && e.message ? e.message : e}`);
  }
  const text = await resp.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = { raw: text }; }
  if (!resp.ok) {
    const msg = data && (data.error || data.raw) ? (data.error || data.raw) : `HTTP ${resp.status}`;
    const err = new Error(String(msg));
    err.status = resp.status;
    err.data = data;
    throw err;
  }
  return data || {};
}

function textOut(obj) {
  return [{ type: "text", text: typeof obj === "string" ? obj : JSON.stringify(obj, null, 2) }];
}

export function apply(ctx, config) {
  const base = baseUrl(config);

  /* ---------- DSH web 代理网关（手机控制 dsh） ---------- */
  let launchToken = "";
  let gateway = null;
  let webSvc = null;
  const cfg = config && typeof config === "object" ? config : {};

  // 记录 dsh web 启动时打印的登录 token（用于网关自动完成手机端登录）
  // 事件由 web-app 在 webServer 服务上下文上 emit，必须 inject 后在该上下文监听。
  try {
    ctx.on("webserver/entry-url", (_baseUrl, entries) => {
      try {
        for (const e of entries || []) {
          if (!e || typeof e.url !== "string") continue;
          const u = new URL(e.url);
          const t = u.searchParams.get("token");
          if (t) { launchToken = t; }
        }
      } catch { /* ignore */ }
    });
    ctx.inject(["webServer"], (webCtx) => {
      webSvc = webCtx.webServer;
      try {
        webCtx.on("webserver/entry-url", (_baseUrl, entries) => {
          try {
            for (const e of entries || []) {
              if (!e || typeof e.url !== "string") continue;
              const u = new URL(e.url);
              const t = u.searchParams.get("token");
              if (t) { launchToken = t; }
            }
          } catch { /* ignore */ }
        });
      } catch { /* ignore */ }
    });
  } catch { /* ignore */ }

  function upstreamInfo() {
    const raw = (typeof cfg.dshUpstream === "string" && cfg.dshUpstream.trim())
      || process.env.VDESK_DSH_UPSTREAM
      || "http://127.0.0.1:3080";
    const u = new URL(raw);
    const port = Number(u.port || (u.protocol === "https:" ? 443 : 80));
    const origin = `${u.protocol}//${u.hostname}:${port}`;
    return {
      host: u.hostname,
      port,
      origin,
      hostHeader: `${u.hostname}:${port}`,
    };
  }

  function cookieOf(req, name) {
    const raw = req.headers.cookie || "";
    for (const part of raw.split(";")) {
      const i = part.indexOf("=");
      if (i > 0 && part.slice(0, i).trim() === name) return part.slice(i + 1).trim();
    }
    return "";
  }

  function gatewayAuth(req) {
    if (!gateway) return { ok: false, setCookie: false };
    const u = new URL(req.url || "/", "http://gw.invalid");
    if (u.searchParams.get("k") === gateway.key) return { ok: true, setCookie: true };
    if (cookieOf(req, "vdesk_gw") === gateway.key) return { ok: true, setCookie: false };
    return { ok: false, setCookie: false };
  }

  function gwSetCookie() {
    return `vdesk_gw=${gateway.key}; Path=/; HttpOnly; SameSite=Lax; Max-Age=86400`;
  }

  function mergeSetCookie(baseHeaders, extra) {
    const h = { ...baseHeaders };
    const old = h["set-cookie"];
    if (!old) h["set-cookie"] = extra;
    else if (Array.isArray(old)) h["set-cookie"] = [...old, extra];
    else h["set-cookie"] = [old, extra];
    return h;
  }

  function gatewayUrls() {
    const urls = [];
    const ifs = os.networkInterfaces();
    for (const list of Object.values(ifs)) {
      for (const a of list || []) {
        if (a && a.family === "IPv4" && !a.internal) {
          urls.push(`http://${a.address}:${gateway.port}/?k=${gateway.key}`);
        }
      }
    }
    urls.push(`http://127.0.0.1:${gateway.port}/?k=${gateway.key}`);
    return urls;
  }

  function refreshLaunchToken() {
    if (launchToken) return;
    try {
      const web = webSvc || (ctx.get && ctx.get("webServer"));
      const base = web && typeof web.getOrigin === "function"
        ? web.getOrigin() + "/" : "http://127.0.0.1:3080/";
      const entries = [];
      ctx.emit(web, "webserver/entry-url", base, entries);
      for (const e of entries || []) {
        if (!e || typeof e.url !== "string") continue;
        try {
          const t = new URL(e.url).searchParams.get("token");
          if (t) launchToken = t;
        } catch { /* */ }
      }
    } catch { /* ignore */ }
  }

  function gatewayStatus() {
    if (!gateway) return { running: false };
    return {
      running: true,
      port: gateway.port,
      bind: gateway.bind,
      upstream: gateway.upstream,
      hasLaunchToken: !!launchToken,
      urls: gatewayUrls(),
      note: "手机浏览器打开 urls 中的局域网地址即可控制 dsh；网关 key 每次启动随机生成",
    };
  }

  function stopGateway() {
    if (!gateway) return;
    const g = gateway;
    gateway = null;
    try { g.server.close(); } catch { /* ignore */ }
    try { g.server.closeAllConnections?.(); } catch { /* ignore */ }
  }

  async function startGateway({ port, bind } = {}) {
    if (gateway) return gatewayStatus();
    refreshLaunchToken();
    const p = Number(port || cfg.gatewayPort || 3088);
    const b = String(bind || cfg.gatewayBind || "0.0.0.0");
    if (!Number.isInteger(p) || p <= 0 || p > 65535) throw new Error("gateway port 非法");
    const up = upstreamInfo();
    const key = crypto.randomBytes(16).toString("base64url");
    const server = http.createServer((req, res) => {
      const au = gatewayAuth(req);
      if (!au.ok) {
        res.writeHead(403, { "content-type": "text/plain; charset=utf-8" });
        res.end("vdesk gateway forbidden: 请使用带 ?k= 的网关地址\n");
        return;
      }
      const u = new URL(req.url || "/", "http://gw.invalid");
      // 手机未登录时上游 "/" 会回 401：网关自动跳到带 launch token 的地址完成登录
      const wantAutoAuth = !!launchToken && req.method === "GET"
        && u.pathname === "/" && !u.searchParams.has("token");
      const headers = { ...req.headers };
      delete headers["connection"];
      delete headers["keep-alive"];
      // DSH webserver 只认 loopback/trustedHosts 的 Host；统一改写为上游地址，
      // cookie authority 也跟着上游走，浏览器端仍按网关地址存取 cookie。
      if (req.headers.host) headers["x-forwarded-host"] = req.headers.host;
      headers.host = up.hostHeader;
      if (headers.origin) headers.origin = up.origin;
      if (headers.referer) {
        try {
          const ru = new URL(headers.referer);
          headers.referer = up.origin + ru.pathname + ru.search;
        } catch { /* keep */ }
      }
      headers["x-forwarded-for"] = req.socket.remoteAddress || "";
      const upReq = http.request({
        host: up.host, port: up.port, method: req.method, path: req.url, headers,
      }, (upRes) => {
        if (wantAutoAuth && upRes.statusCode === 401) {
          try { upRes.resume(); } catch { /* drain */ }
          const h = {
            location: `/?token=${encodeURIComponent(launchToken)}`,
            "cache-control": "no-store",
          };
          if (au.setCookie) h["set-cookie"] = [gwSetCookie()];
          res.writeHead(302, h);
          res.end();
          return;
        }
        let h = upRes.headers;
        if (au.setCookie) h = mergeSetCookie(h, gwSetCookie());
        res.writeHead(upRes.statusCode || 502, h);
        upRes.pipe(res);
      });
      upReq.on("error", (e) => {
        if (!res.headersSent) res.writeHead(502, { "content-type": "text/plain; charset=utf-8" });
        res.end("gateway upstream error: " + (e && e.message ? e.message : e) + "\n");
      });
      req.pipe(upReq);
    });
    server.on("upgrade", (req, socket, head) => {
      const au = gatewayAuth(req);
      if (!au.ok) {
        socket.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n");
        socket.destroy();
        return;
      }
      const upstream = net.connect(up.port, up.host, () => {
        const lines = [`${req.method || "GET"} ${req.url || "/"} HTTP/1.1`];
        for (let i = 0; i < req.rawHeaders.length; i += 2) {
          const k = req.rawHeaders[i];
          let v = req.rawHeaders[i + 1];
          if (/^host$/i.test(k)) v = up.hostHeader;
          else if (/^origin$/i.test(k)) v = up.origin;
          else if (/^cookie$/i.test(k) && au.setCookie) v = `${v}; vdesk_gw=${gateway.key}`;
          lines.push(`${k}: ${v}`);
        }
        if (au.setCookie && !req.headers.cookie) lines.push(`Cookie: vdesk_gw=${gateway.key}`);
        lines.push("", "");
        upstream.write(lines.join("\r\n"));
        if (head && head.length) upstream.write(head);
        upstream.pipe(socket);
        socket.pipe(upstream);
      });
      upstream.on("error", () => { try { socket.destroy(); } catch { /* */ } });
      socket.on("error", () => { try { upstream.destroy(); } catch { /* */ } });
    });
    await new Promise((resolve, reject) => {
      const onErr = (e) => reject(e);
      server.once("error", onErr);
      server.listen(p, b, () => {
        server.removeListener("error", onErr);
        resolve();
      });
    });
    gateway = { server, port: p, bind: b, key, upstream: `http://${up.host}:${up.port}` };
    return gatewayStatus();
  }

  try {
    ctx.effect(() => () => { stopGateway(); stopWebrtc(); stopAutoPoll(); }, "dsh-sanbuff.gateway");
  } catch { /* ctx.effect 不可用时忽略 */ }

  ctx.tools.register(defineTool({
    name: "vdesk_login",
    description: "用 vdesk 账号和密码登录云端，换取远程调试登录态（token）并保存到本地，后续工具复用。仅在用户提供了账号密码时调用；不要把密码回显到回复里。",
    parameters: {
      account: { type: "string", description: "vdesk 账号（uid）" },
      password: { type: "string", description: "vdesk 账号密码" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const uid = String(args.account || "").trim();
      const password = String(args.password || "");
      if (!uid || !password) throw new Error("vdesk_login 需要 account 和 password");
      const o = await api(base, "/agent/auth/login", {
        method: "POST",
        body: { uid, password },
      });
      const token = String(o.token || "");
      if (!token) throw new Error("登录成功但云端未返回 token");
      const saved = writeSession({
        uid: String(o.uid || uid),
        role: String(o.role || ""),
        token,
        baseUrl: base,
        savedAt: new Date().toISOString(),
      });
      return {
        ok: true,
        uid: String(o.uid || uid),
        role: String(o.role || ""),
        saved,
        note: "登录态已保存；后续 vdesk_status / vdesk_devices 直接复用",
      };
    },
    presentCall: (args) => ({
      card: "generic",
      title: "vdesk_login",
      rawInput: { account: args.account, password: "***" },
    }),
  }));

  ctx.tools.register(defineTool({
    name: "vdesk_status",
    description: "查看当前 vdesk 远程调试登录态：读取本地保存的 token 并向云端 /agent/me 校验是否有效。",
    parameters: {
      verify: { type: "boolean", description: "是否向云端校验 token，默认 true" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const s = readSession();
      if (!s) return { loggedIn: false, note: "尚未登录，请先调用 vdesk_login" };
      const out = {
        loggedIn: true,
        uid: s.uid || "",
        role: s.role || "",
        savedAt: s.savedAt || "",
        file: sessionPath(),
      };
      if (args.verify !== false) {
        try {
          const me = await api(s.baseUrl || base, "/agent/me", { token: s.token });
          out.verified = true;
          out.uid = me.uid || out.uid;
          out.role = me.role || out.role;
          if (me.pair_code) out.pair_code = me.pair_code;
        } catch (e) {
          out.verified = false;
          out.verifyError = e && e.message ? e.message : String(e);
          if (e && e.status === 401) {
            out.loggedIn = false;
            out.note = "token 已失效，请重新调用 vdesk_login";
          }
        }
      }
      return out;
    },
  }));

  ctx.tools.register(defineTool({
    name: "vdesk_logout",
    description: "清除本地保存的 vdesk 远程调试登录态。",
    parameters: {},
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute() {
      const had = !!readSession();
      clearSession();
      return { ok: true, cleared: had };
    },
  }));

  ctx.tools.register(defineTool({
    name: "vdesk_devices",
    description: "用已保存的 vdesk 登录态列出账号下的设备。返回 device_id/name/online/same_ip 等字段；远程调试应选择 online && same_ip 的设备。",
    parameters: {
      onlineOnly: { type: "boolean", description: "只返回 online 的设备，默认 false" },
      sameIpOnly: { type: "boolean", description: "只返回 same_ip 的设备，默认 false" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const s = readSession();
      if (!s) throw new Error("未登录：请先调用 vdesk_login 输入账号密码");
      const o = await api(s.baseUrl || base, "/agent/devices", { token: s.token });
      let devices = Array.isArray(o.devices) ? o.devices : [];
      devices = devices.map((d) => ({
        device_id: d.device_id || "",
        name: d.name || "",
        online: !!d.online,
        same_ip: !!d.same_ip,
        source: d.source || "",
        last_seen: d.last_seen || 0,
        file_url: d.file_url || "",
        app_count: Array.isArray(d.apps) ? d.apps.length : 0,
      }));
      if (args.onlineOnly) devices = devices.filter((d) => d.online);
      if (args.sameIpOnly) devices = devices.filter((d) => d.same_ip);
      return { uid: s.uid || "", count: devices.length, devices };
    },
  }));


  /* ---------- DSH WebRTC DataChannel 反向隧道（手机控制 dsh，跨网络） ---------- */
  let webrtc = null; // { pc, dc, ws, deviceId, open:boolean }

  function dshCookieNeedRefresh() { return false; }

  async function fetchTurnIce() {
    const s = readSession();
    if (!s) return [];
    try {
      const o = await api(s.baseUrl || base, "/agent/turn", { token: s.token });
      const urls = o.urls || [];
      const username = o.username || "";
      const credential = o.credential || "";
      const out = [];
      for (const u of urls) {
        const raw = String(u);
        const stripped = raw.replace(/^turns?:/i, "").split("?")[0];
        const i = stripped.lastIndexOf(":");
        if (i <= 0) continue;
        const relayType = /^turns:/i.test(raw) ? "TurnTls"
          : /transport=tcp/i.test(raw) ? "TurnTcp" : "TurnUdp";
        out.push({
          hostname: stripped.slice(0, i),
          port: Number(stripped.slice(i + 1)) || 3478,
          username,
          password: credential,
          relayType,
        });
      }
      return out;
    } catch { return []; }
  }

  async function pickDebugDevice(deviceId) {
    if (deviceId) return deviceId;
    const s = readSession();
    if (!s) throw new Error("未登录：请先调用 vdesk_login");
    const o = await api(s.baseUrl || base, "/agent/devices", { token: s.token });
    const devs = (o.devices || []).filter(d => d.online);
    const same = devs.find(d => d.same_ip) || devs[0];
    if (!same) throw new Error("没有在线设备，无法建立 WebRTC 隧道");
    return same.device_id;
  }

  async function pickExecDevice(deviceId) {
    if (deviceId) return deviceId;
    const s = readSession();
    if (!s) throw new Error("未登录：请先调用 vdesk_login");
    const o = await api(s.baseUrl || base, "/agent/devices", { token: s.token });
    const devs = (o.devices || []).filter(d => d.online && d.same_ip);
    if (!devs.length) throw new Error("没有在线且同 IP 的设备，无法执行手机命令");
    return devs[0].device_id;
  }

  function decodeWsFrames(buf, id, st) {
    st.buf = Buffer.concat([st.buf, buf]);
    for (;;) {
      if (st.buf.length < 2) return;
      const b0 = st.buf[0], b1 = st.buf[1];
      const op = b0 & 0x0f, masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f, off = 2;
      if (len === 126) { if (st.buf.length < 4) return; len = st.buf.readUInt16BE(2); off = 4; }
      else if (len === 127) { if (st.buf.length < 10) return; len = Number(st.buf.readBigUInt64BE(2)); off = 10; }
      let mask = null;
      if (masked) { if (st.buf.length < off + 4) return; mask = st.buf.slice(off, off + 4); off += 4; }
      if (st.buf.length < off + len) return;
      let payload = st.buf.slice(off, off + len);
      st.buf = st.buf.slice(off + len);
      if (mask) payload = Buffer.from(payload.map((v, i) => v ^ mask[i & 3]));
      if (op === 0x8) { if (st.wire) st.wire.wsClose(); try { st.sock.destroy(); } catch {} wsConns.delete(id); return; }
      if (op === 0x9) { sendWsFrame(st.sock, 0xA, payload); continue; }
      if (op === 0xA || op === 0x0) continue;
      if (op === 0x1) { if (st.wire) st.wire.wsDataText(payload.toString("utf8")); }
      else if (op === 0x2) { if (st.wire) st.wire.wsDataBin(payload); }
    }
  }

  function sendWsFrame(sock, op, payload) {
    const len = payload.length;
    const mk = crypto.randomBytes(4);
    let hdr;
    if (len <= 125) { hdr = Buffer.from([0x80 | op, 0x80 | len]); }
    else if (len <= 65535) { hdr = Buffer.alloc(4); hdr[0] = 0x80 | op; hdr[1] = 0x80 | 126; hdr.writeUInt16BE(len, 2); }
    else { hdr = Buffer.alloc(10); hdr[0] = 0x80 | op; hdr[1] = 0x80 | 127; hdr.writeBigUInt64BE(BigInt(len), 2); }
    const masked = Buffer.from(payload.map((v, i) => v ^ mk[i & 3]));
    try { sock.write(Buffer.concat([hdr, mk, masked])); } catch {}
  }

  function sendHttpResponse(dc, id, status, headers, body) {
    if (!Buffer.isBuffer(body)) body = Buffer.from(body);
    /* 手机原生同步代理（id 前缀 s）大响应走二进制分片：id + '\n' + raw bytes */
    if (String(id).startsWith("s") && body.length > 16000) {
      sendJsonSafe(dc, { t: "resHeadBin", id, status, headers, total: body.length });
      const prefix = Buffer.from(String(id) + "\n", "utf8");
      let step = 32768;
      try {
        const maxSz = dc.maxMessageSize ? Number(dc.maxMessageSize()) : 0;
        if (maxSz > 0 && maxSz < step + prefix.length + 64) {
          step = Math.max(4096, maxSz - prefix.length - 64);
        }
      } catch {}
      for (let i = 0; i < body.length; i += step) {
        try {
          dc.sendMessageBinary(Buffer.concat([prefix, body.subarray(i, i + step)]));
        } catch {}
      }
      sendJsonSafe(dc, { t: "resEnd", id });
      return;
    }
    const b64 = body.toString("base64");
    if (b64.length <= 16000) {
      sendJsonSafe(dc, { t: "res", id, status, headers, bodyB64: b64 });
      return;
    }
    sendJsonSafe(dc, { t: "resHead", id, status, headers, total: b64.length });
    const step = 20000;
    let seq = 0;
    for (let i = 0; i < b64.length; i += step) {
      sendJsonSafe(dc, { t: "resChunk", id, seq: seq++, b64: b64.slice(i, i + step) });
    }
    sendJsonSafe(dc, { t: "resEnd", id });
  }

  function sendJsonSafe(dc, obj) {
    try { dc.sendMessage(JSON.stringify(obj)); } catch {}
  }

  function makeLegacyWire(dc, id) {
    return {
      rpc: false,
      httpResponse(status, headers, body) { sendHttpResponse(dc, id, status, headers, body); },
      err(code, message) { sendJsonSafe(dc, { t: "err", id, error: message || String(code) }); },
      wsOpenOk() { sendJsonSafe(dc, { t: "wsOpenOk", id }); },
      wsDataText(text) { sendJsonSafe(dc, { t: "wsData", id, text }); },
      wsDataBin(buf) { sendJsonSafe(dc, { t: "wsData", id, binB64: buf.toString("base64") }); },
      wsClose() { sendJsonSafe(dc, { t: "wsClose", id }); },
      wsErr(status) { sendJsonSafe(dc, { t: "wsErr", id, status }); },
    };
  }

  function makeRpcWire(dc, stream) {
    const send = (type, payload) => {
      try {
        dc.sendMessageBinary(RtcProto.encode(type, stream, payload));
      } catch {}
    };
    const sendJ = (type, obj) => send(type, Buffer.from(JSON.stringify(obj), "utf8"));
    return {
      rpc: true,
      httpResponse(status, headers, body) {
        if (!Buffer.isBuffer(body)) body = Buffer.from(body || "");
        sendJ(RtcProto.T.RES_HEAD, { status, headers: headers || {} });
        let step = RtcProto.MAX_FRAME - RtcProto.HEADER_SIZE;
        step -= step % 3; /* 手机 JS 端按块独立 base64 后拼接，块长须为 3 的倍数 */
        for (let i = 0; i < body.length; i += step) {
          send(RtcProto.T.RES_BODY, body.subarray(i, i + step));
        }
        send(RtcProto.T.RES_END, Buffer.alloc(0));
      },
      err(code, message) {
        sendJ(RtcProto.T.ERROR, { code: Number(code) || 0, message: String(message || "") });
      },
      wsOpenOk() { send(RtcProto.T.WS_OPEN_OK, Buffer.alloc(0)); },
      wsDataText(text) { send(RtcProto.T.WS_TEXT, Buffer.from(String(text), "utf8")); },
      wsDataBin(buf) { send(RtcProto.T.WS_BIN, buf); },
      wsClose() { sendJ(RtcProto.T.WS_CLOSE, { code: 1000, reason: "" }); },
      wsErr(status) { sendJ(RtcProto.T.ERROR, { code: Number(status) || 0, message: "ws error" }); },
    };
  }

  function openBackendWs(id, f, wire) {
    const up = upstreamInfo();
    const path = f.path || "/";
    const key = crypto.randomBytes(16).toString("base64");
    const lines = [
      `GET ${path} HTTP/1.1`, `Host: ${up.hostHeader}`,
      `Connection: Upgrade`, `Upgrade: websocket`, `Sec-WebSocket-Version: 13`,
      `Sec-WebSocket-Key: ${key}`, `Origin: ${up.origin}`,
    ];
    const extra = f.headers || {};
    for (const k of Object.keys(extra)) {
      if (/^(host|origin|connection|upgrade|sec-websocket-key|sec-websocket-version|cookie)$/i.test(k)) continue;
      lines.push(`${k}: ${extra[k]}`);
    }
    const cookie = (extra.cookie ? extra.cookie + "; " : "") + (webrtc && webrtc.dshCookie ? webrtc.dshCookie : "");
    if (cookie) lines.push(`Cookie: ${cookie}`);
    const sock = net.connect(up.port, up.host);
    const st = { sock, buf: Buffer.alloc(0), wire };
    let upgraded = false, headBuf = Buffer.alloc(0);
    sock.on("connect", () => sock.write(lines.join("\r\n") + "\r\n\r\n"));
    sock.on("data", (chunk) => {
      if (!upgraded) {
        headBuf = Buffer.concat([headBuf, chunk]);
        const idx = headBuf.indexOf("\r\n\r\n");
        if (idx < 0) return;
        const head = headBuf.slice(0, idx).toString("utf8");
        const rest = headBuf.slice(idx + 4);
        if (!/^HTTP\/1\.1 101/.test(head)) {
          const m = head.match(/^HTTP\/1\.1 (\d+)/);
          wire.wsErr(m ? Number(m[1]) : 0);
          try { sock.destroy(); } catch {}
          return;
        }
        upgraded = true;
        wsConns.set(id, st);
        wire.wsOpenOk();
        if (rest.length) decodeWsFrames(rest, id, st);
        return;
      }
      decodeWsFrames(chunk, id, st);
    });
    sock.on("error", () => { wire.wsClose(); wsConns.delete(id); });
    sock.on("close", () => { wire.wsClose(); wsConns.delete(id); });
  }

  const wsConns = new Map(); // ws stream id -> state
  const rpcReqs = new Map(); // RPC stream -> {method,path,headers,chunks}

  function proxyBackendHttp(f, wire) {
    const up = upstreamInfo();
    const headers = { ...(f.headers || {}) };
    const noGzip = String((f.headers && (f.headers["x-vdesk-no-gzip"] || f.headers["X-VDesk-No-Gzip"])) || "") === "1";
    for (const k of Object.keys(headers)) {
      if (/^(host|connection|content-length|origin|referer|cookie|x-vdesk-no-gzip)$/i.test(k)) delete headers[k];
    }
    headers.host = up.hostHeader;
    const cookie = (f.headers && f.headers.cookie ? f.headers.cookie + "; " : "")
      + (webrtc && webrtc.dshCookie ? webrtc.dshCookie : "");
    if (cookie) headers.cookie = cookie;
    const body = f.bodyB64 ? Buffer.from(f.bodyB64, "base64") : null;
    if (body) headers["content-length"] = String(body.length);
    const r = http.request({
      host: up.host, port: up.port, method: f.method || "GET", path: f.path || "/", headers,
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => {
        // 401/403 且无 cookie 时尝试刷新 DSH 登录 cookie 后重试一次
        if ((res.statusCode === 401 || res.statusCode === 403) && !f._retried) {
          refreshDshCookie().then((ok) => {
            if (ok) proxyBackendHttp({ ...f, _retried: true }, wire);
            else wire.httpResponse(res.statusCode, res.headers, Buffer.concat(chunks));
          });
          return;
        }
        const raw = Buffer.concat(chunks);
        let outBody = raw;
        let outHeaders = res.headers;
        if (!noGzip && raw.length > 16000) {
          try {
            outBody = zlib.gzipSync(raw, { level: 6 });
            outHeaders = { ...res.headers, ...(wire.rpc ? { "x-vdesk-encoding": "gzip" } : { "x-vdesk-gzip": "1" }) };
          } catch { /* fallback raw */ }
        }
        wire.httpResponse(res.statusCode, outHeaders, outBody);
      });
    });
    r.on("error", (e) => wire.err(0, String(e && e.message || e)));
    if (body) r.write(body);
    r.end();
  }

  async function refreshDshCookie() {
    refreshLaunchToken();
    if (!launchToken) return false;
    const up = upstreamInfo();
    const cookie = await new Promise((resolve) => {
      const r = http.request({
        host: up.host, port: up.port, method: "GET",
        path: `/?token=${encodeURIComponent(launchToken)}`,
        headers: { Host: up.hostHeader, Accept: "text/html" },
      }, (res) => {
        res.resume();
        const sc = res.headers["set-cookie"] || [];
        const list = Array.isArray(sc) ? sc : [sc];
        const pairs = [];
        for (const c of list) {
          const kv = String(c).split(";")[0];
          if (kv && !/=\s*$/.test(kv)) pairs.push(kv);
        }
        resolve(pairs.join("; "));
      });
      r.on("error", () => resolve(""));
      r.end();
    });
    if (!cookie) return false;
    if (webrtc) webrtc.dshCookie = cookie;
    return true;
  }

  function handleRpcFrame(fr, dc) {
    const P = RtcProto.T;
    try {
      switch (fr.type) {
        case P.HELLO:
          return true;
        case P.PING:
          try { dc.sendMessageBinary(RtcProto.encode(P.PONG, fr.stream, Buffer.alloc(0))); } catch {}
          return true;
        case P.PONG:
          return true;
        case P.REQ: {
          const o = JSON.parse(fr.payload.toString("utf8"));
          rpcReqs.set(fr.stream, {
            method: o.method || "GET", path: o.path || "/",
            headers: o.headers || {}, chunks: [],
          });
          return true;
        }
        case P.REQ_BODY: {
          const r = rpcReqs.get(fr.stream);
          if (r) r.chunks.push(fr.payload);
          return true;
        }
        case P.REQ_END: {
          const r = rpcReqs.get(fr.stream);
          rpcReqs.delete(fr.stream);
          if (!r) return true;
          const body = r.chunks.length ? Buffer.concat(r.chunks) : null;
          proxyBackendHttp({
            id: fr.stream, method: r.method, path: r.path, headers: r.headers,
            bodyB64: body ? body.toString("base64") : "",
          }, makeRpcWire(dc, fr.stream));
          return true;
        }
        case P.ABORT: {
          rpcReqs.delete(fr.stream);
          const st = wsConns.get(fr.stream);
          if (st) { try { st.sock.destroy(); } catch {} wsConns.delete(fr.stream); }
          return true;
        }
        case P.WS_OPEN: {
          const o = JSON.parse(fr.payload.toString("utf8"));
          openBackendWs(fr.stream, { path: o.path || "/", headers: o.headers || {} },
            makeRpcWire(dc, fr.stream));
          return true;
        }
        case P.WS_TEXT: {
          const st = wsConns.get(fr.stream);
          if (st) sendWsFrame(st.sock, 0x1, fr.payload);
          return true;
        }
        case P.WS_BIN: {
          const st = wsConns.get(fr.stream);
          if (st) sendWsFrame(st.sock, 0x2, fr.payload);
          return true;
        }
        case P.WS_CLOSE: {
          const st = wsConns.get(fr.stream);
          if (st) { try { st.sock.destroy(); } catch {} wsConns.delete(fr.stream); }
          return true;
        }
        case P.CTL:
          return true;
        default:
          return false;
      }
    } catch {
      return true;
    }
  }

  function attachDshDataChannel(dc) {
    if (!webrtc) return;
    webrtc.dc = dc;
    dc.onOpen(() => {
      if (!webrtc) return;
      webrtc.open = true;
      console.log("[vdesk-webrtc] datachannel open");
      try {
        dc.sendMessageBinary(RtcProto.encodeJson(RtcProto.T.HELLO, 0,
          { v: 1, proto: "vdesk-rtc", maxFrame: RtcProto.MAX_FRAME }));
      } catch {}
    });
    dc.onClosed(() => {
      console.log("[vdesk-webrtc] datachannel closed");
      if (!webrtc) return;
      if (webrtc.dc === dc) {
        stopWebrtc().catch(() => {});
      } else {
        webrtc.open = false;
      }
    });
    dc.onMessage((raw) => {
      let buf = null;
      if (Buffer.isBuffer(raw)) buf = raw;
      else if (raw instanceof Uint8Array) buf = Buffer.from(raw);
      else if (raw instanceof ArrayBuffer) buf = Buffer.from(raw);
      if (buf && buf.length >= RtcProto.HEADER_SIZE) {
        const fr = RtcProto.decode(buf);
        if (fr && fr.type >= 0x01 && fr.type <= 0x11 && handleRpcFrame(fr, dc)) return;
      }
      const msg = typeof raw === "string" ? raw : buf ? buf.toString("utf8") : String(raw);
      let f;
      try { f = JSON.parse(msg); } catch { return; }
      const t = f.t || "";
      if (t === "req") {
        proxyBackendHttp(f, makeLegacyWire(dc, f.id));
      } else if (t === "wsOpen") {
        openBackendWs(f.id, f, makeLegacyWire(dc, f.id));
      } else if (t === "wsData") {
        const st = wsConns.get(f.id);
        if (!st) return;
        const payload = f.text !== undefined ? Buffer.from(String(f.text), "utf8")
          : Buffer.from(String(f.binB64 || ""), "base64");
        sendWsFrame(st.sock, f.text !== undefined ? 0x1 : 0x2, payload);
      } else if (t === "wsClose") {
        const st = wsConns.get(f.id);
        if (st) { try { st.sock.destroy(); } catch {} wsConns.delete(f.id); }
      } else if (t === "ping") {
        sendJsonSafe(dc, { t: "pong" });
      }
    });
  }

  function signalingUrl(deviceId) {
    const s = readSession();
    const origin = (s && s.baseUrl) || base;
    const wsOrigin = origin.replace(/^https:/i, "wss:").replace(/^http:/i, "ws:");
    return `${wsOrigin}/rtc/tunnel?room=${encodeURIComponent(deviceId)}&channel=dsh`;
  }

  async function stopWebrtc() {
    const w = webrtc;
    webrtc = null;
    for (const [, st] of wsConns) { try { st.sock.destroy(); } catch {} }
    wsConns.clear();
    if (w) {
      try { w.dc && w.dc.close && w.dc.close(); } catch {}
      try { w.pc && w.pc.close && w.pc.close(); } catch {}
      try { w.ws && w.ws.close && w.ws.close(); } catch {}
    }
  }

  async function startWebrtc({ device_id, skipWake = false } = {}) {
    if (webrtc) return { running: true, open: !!webrtc.open, device_id: webrtc.deviceId };
    const s = readSession();
    if (!s) throw new Error("未登录：请先调用 vdesk_login");
    const deviceId = await pickDebugDevice(device_id);
    await stopWebrtc();
    // 唤醒手机：下一条心跳长轮询收到 dsh_wake 后会启动 data-only WebRTC 握手
    const wakeSince = Date.now() / 1000;
    if (!skipWake) {
      try {
        await api(s.baseUrl || base, "/agent/dsh/wake", {
          method: "POST", token: s.token, body: { device_id: deviceId },
        });
      } catch { /* 手机可能已在等待连接，继续建信令 */ }
    }
    refreshLaunchToken();
    const ice = await fetchTurnIce();
    const pc = new PeerConnection("vdesk-dsh-" + Date.now(), { iceServers: ice });
    webrtc = { pc, ws: null, dc: null, deviceId, open: false, dshCookie: "", connecting: true };
    await refreshDshCookie();
    /* ws 必须在 refreshDshCookie 之后创建：ws 连接极快，先建后 await 可能错过 open 事件丢 hello */
    const ws = new NodeWs(signalingUrl(deviceId));
    webrtc.ws = ws;
    pc.onDataChannel((dc) => {
      console.log("[vdesk-webrtc] remote data channel:", dc.getLabel());
      attachDshDataChannel(dc);
    });
    pc.onLocalDescription((sdp, type) => {
      let out = String(sdp || "");
      // libdatachannel 的 SDP 属性经 libwebrtc 解析时会 abort，这里做兼容清洗
      out = out.replace(/a=ice-options:[^\r\n]*\r?\n/g, "");
      out = out.replace(/a=msid-semantic:WMS \*/g, "a=msid-semantic:WMS");
      out = out.replace(/a=sendrecv\r?\n/g, "");
      try { ws.send(JSON.stringify({ type: "answer", sdp: out })); } catch {}
    });
    pc.onLocalCandidate((cand, mid) => {
      try {
        const c = String(cand || "").replace(/^a=/, "");
        ws.send(JSON.stringify({ type: "ice", candidate: c, mid }));
      } catch {}
    });
    const wlog = () => {};
    ws.on("open", () => {
      wlog("sig open");
      ws.send(JSON.stringify({ type: "hello", v: 1, role: "pc", device_id: deviceId, channel: "dsh", token: s.token }));
    });
    ws.on("close", (c, r) => wlog("sig close " + c + " " + String(r)));
    ws.on("message", (raw) => {
      let msg;
      try { msg = JSON.parse(String(raw)); } catch { return; }
      wlog("sig msg type=" + msg.type + " len=" + String(raw).length);
      if (msg.type === "offer" && msg.sdp) {
          try { pc.setRemoteDescription(String(msg.sdp), "offer"); } catch (e) { wlog("setRemote err " + String(e)); }
      } else if (msg.type === "ice" && msg.candidate) {
        try { pc.addRemoteCandidate(String(msg.candidate), String(msg.mid || "")); } catch {}
      } else if (msg.type === "error") {
        console.log("[vdesk-webrtc] signaling error:", msg.reason);
      }
    });
    ws.on("error", () => console.log("[vdesk-webrtc] signaling ws error"));
    // 等待 DataChannel 打开（最多 20s）；轮询手机拒绝原因；2.5s 未连上补发一次 wake
    const t0 = Date.now();
    let rewoke = false;
    let nextRejectAt = 1200;
    while (Date.now() - t0 < 20000) {
      if (webrtc && webrtc.open) break;
      const el = Date.now() - t0;
      if (el > nextRejectAt) {
        nextRejectAt = el + 1500;
        let reason = "";
        try {
          const r = await api(s.baseUrl || base, "/agent/dsh/last-reject", {
            method: "POST", token: s.token,
            body: { device_id: deviceId, since: wakeSince },
          });
          reason = (r && r.reason) || "";
        } catch { /* ignore */ }
        if (reason) {
          await stopWebrtc();
          throw new Error("手机拒绝 DSH 连接：" + reason);
        }
      }
      if (!rewoke && !skipWake && el > 2500) {
        rewoke = true;
        try {
          await api(s.baseUrl || base, "/agent/dsh/wake", {
            method: "POST", token: s.token, body: { device_id: deviceId },
          });
        } catch { /* ignore */ }
      }
      await new Promise((r) => setTimeout(r, 200));
    }
    if (webrtc) webrtc.connecting = false;
    if (!webrtc) throw new Error("隧道已关闭");
    return {
      running: true,
      open: webrtc.open,
      device_id: deviceId,
      signaling: signalingUrl(deviceId),
      hasCookie: !!webrtc.dshCookie,
    };
  }

  ctx.tools.register(defineTool({
    name: "vdesk_dsh_gateway",
    description: "在 PC 上开启/关闭/查看 DSH web 代理网关，使同一局域网的手机浏览器可以打开并控制当前 dsh web（自动带登录态）。action=start 返回手机可访问的 urls（含随机 key，仅本次运行有效）；用完可 action=stop 关闭。",
    parameters: {
      action: { type: "string", description: "start | stop | status，默认 status" },
      port: { type: "number", description: "网关监听端口，默认 3088" },
      bind: { type: "string", description: "网关监听地址，默认 0.0.0.0（局域网可访问）" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const act = String(args.action || "status").toLowerCase();
      if (act === "start") return await startGateway(args);
      if (act === "stop") {
        stopGateway();
        return { running: false, note: "网关已关闭" };
      }
      return gatewayStatus();
    },
  }));

  ctx.tools.register(defineTool({
    name: "vdesk_dsh_webrtc",
    description: "启动/停止 WebRTC DataChannel 反向隧道：PC 作为 WebRTC Peer 通过云端 /rtc/tunnel 信令与手机配对，DataChannel 上执行手机发来的 DSH HTTP/WebSocket 请求并代理到本地 127.0.0.1:3080（自动注入 DSH 登录 Cookie）。action=start 会等待手机连上（最多 20s）。",
    parameters: {
      action: { type: "string", description: "start | stop | status，默认 status" },
      device_id: { type: "string", description: "目标手机 device_id（不传则取在线设备）" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const act = String(args.action || "status").toLowerCase();
      if (act === "start") return await startWebrtc(args);
      if (act === "stop") { await stopWebrtc(); return { running: false }; }
      return webrtc ? { running: true, open: !!webrtc.open, device_id: webrtc.deviceId } : { running: false };
    },
  }));

  ctx.tools.register(defineTool({
    name: "vdesk_exec",
    description: "在手机端执行 vdesk 控制命令（与端侧 AgentRuntime 命令一致：targets、dump、vopen <pkg>、click、logcat、lua ... 等）。仅同账号且同出口 IP（局域网）的设备可用；手机必须在线、亮屏解锁，且未处于 PC 工作台/出租/口令调试/AI 浮窗/任务执行中。串行调用，勿并发；成功返回 {id, ok, out}，ok=false 时 out 以 ERR 开头。",
    parameters: {
      device_id: { type: "string", description: "目标手机 device_id（不传则取在线且同 IP 的设备）" },
      cmd: { type: "string", description: "端侧命令字符串，如 targets / dump / vopen <pkg> / logcat 200 / lua ..." },
      timeout: { type: "number", description: "等待回包超时秒数（1~120），默认 30" },
      target: { type: "string", description: "可选：目标 key/包名/应用名，不填走默认目标" },
      cap: { type: "string", description: "可选：能力凭证" },
    },
    output: {
      schema: { type: "object", additionalProperties: true },
      render: (_args, value) => textOut(value),
    },
    async execute(args) {
      const s = readSession();
      if (!s) throw new Error("未登录：请先调用 vdesk_login");
      const cmd = String(args.cmd || "").trim();
      if (!cmd) throw new Error("cmd 不能为空");
      const deviceId = await pickExecDevice(args.device_id);
      let timeout = Number(args.timeout || 30);
      if (!Number.isFinite(timeout)) timeout = 30;
      timeout = Math.max(1, Math.min(120, Math.floor(timeout)));
      const body = { device: deviceId, cmd, timeout };
      if (args.target) body.target = String(args.target);
      if (args.cap) body.cap = String(args.cap);
      const r = await api(s.baseUrl || base, "/rtc/exec", { method: "POST", token: s.token, body });
      return { device_id: deviceId, ...r };
    },
  }));

  /* ---------- 轮询手机发起的 DSH 连接请求，自动建立隧道 ---------- */
  let autoTimer = null;
  let autoConnecting = false;
  const AUTO_POLL_MS = 3000;

  async function autoConnectTick() {
    if (autoConnecting) return;
    const s = readSession();
    if (!s) return;
    if (webrtc) return;
    autoConnecting = true;
    try {
      const o = await api(s.baseUrl || base, "/rtc/tunnel/pending?channel=dsh", {
        token: s.token,
      });
      const pend = o && Array.isArray(o.pending) ? o.pending[0] : null;
      if (!pend || !pend.device_id || webrtc) return;
      console.log("[vdesk-webrtc] pending device=" + pend.device_id + ", auto connecting");
      try {
        const r = await startWebrtc({ device_id: pend.device_id, skipWake: true });
        console.log("[vdesk-webrtc] auto connected open=" + !!(r && r.open));
      } catch (e) {
        console.log("[vdesk-webrtc] auto connect failed: "
          + (e && e.message ? e.message : e));
      }
    } catch {
      /* 未登录/网络错误：下轮再试 */
    } finally {
      autoConnecting = false;
    }
  }

  function startAutoPoll() {
    if (autoTimer) return;
    autoTimer = setInterval(() => { autoConnectTick(); }, AUTO_POLL_MS);
    if (autoTimer.unref) autoTimer.unref();
  }

  function stopAutoPoll() {
    if (autoTimer) {
      clearInterval(autoTimer);
      autoTimer = null;
    }
  }

  startAutoPoll();
}
