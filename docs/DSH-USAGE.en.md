# DSH Plugin (dsh-sanbuff) Usage

English | [简体中文](DSH-USAGE.md)

`dsh-sanbuff` is the SanBuff / vdesk remote-debug plugin for DeepSeek Harness (DSH, `web` profile). Once installed, the model can directly, from the DSH chat: log in to a SanBuff account, list devices, run SanBuff commands on a phone, expose the PC's DSH web UI to phones on the LAN, and reverse-control the PC's DSH from a phone over a WebRTC DataChannel.

Source directory: [dsh-sanbuff/](../dsh-sanbuff/)

> The companion phone-side DSH plugin (`dsh`, WebRTC DataChannel tunnel) is a separately distributed SanBuff plugin and is not included in this repository; this repository provides the PC-side DSH plugin and its protocol implementation.

## 1. Requirements

- Node.js >= 20
- DSH `>=0.2.2-rc.1 <0.4.0` (`web` profile; tested with `0.2.2-rc.1`)
- A phone with SanBuff installed and meeting the remote-debug conditions (see `/rtc/exec` limits in §4)

## 2. Directory layout

```
dsh-sanbuff/
├── package.json          # plugin metadata and dependencies (node-datachannel, ws)
├── cordis.patch.yml      # default config for DSH web profile (id/baseUrl/gateway etc.)
├── lib/
│   ├── index.js          # entry: tool registration, session, gateway, WebRTC tunnel
│   └── rtc-protocol.js   # RTC-PROTOCOL v1 frame codec
└── README.md
```

## 3. Installation, removal and configuration

Install (on the machine running DSH):

```sh
cd /path/to/sanbuff
dsh plugin --profile web add ./dsh-sanbuff
dsh --profile web --dump-config      # verify the dsh-sanbuff node appears
dsh web                              # restart to apply
```

Remove:

```sh
dsh plugin --profile web remove dsh-sanbuff
```

Default configuration (`cordis.patch.yml`, overridable via DSH configuration):

```yaml
- insert:
    - id: dsh-sanbuff
      name: dsh-sanbuff
      config:
        baseUrl: https://api.sanbuff.com
        gatewayPort: 3088
        gatewayBind: 0.0.0.0
        dshUpstream: http://127.0.0.1:3080
```

Configuration and environment variables:

| Config | Env var | Default | Description |
| --- | --- | --- | --- |
| `baseUrl` | `VDESK_BASE_URL` | `https://api.sanbuff.com` | SanBuff cloud endpoint (use for test/private deployments) |
| `gatewayPort` | — | `3088` | Port of the phone-accessible DSH gateway (override via tool `port` argument) |
| `gatewayBind` | — | `0.0.0.0` | Gateway bind address (`127.0.0.1` for local-only) |
| `dshUpstream` | `VDESK_DSH_UPSTREAM` | `http://127.0.0.1:3080` | Local DSH web upstream |
| — | `DSH_HOME` | `~/.dsh` | Session directory: `$DSH_HOME/vdesk_session.json` (mode 0600) |

## 4. Tools

After installation the model sees 7 `vdesk_*` tools:

| Tool | Parameters | Description |
| --- | --- | --- |
| `vdesk_login` | `account` (uid), `password` | Calls `/agent/auth/login` to log in to the cloud and saves the token in the local session file; password is never echoed in replies |
| `vdesk_status` | `verify` (default true) | Shows login state; `verify=true` calls `/agent/me` to validate the token; 401 asks to log in again |
| `vdesk_logout` | none | Deletes the local session file |
| `vdesk_devices` | `onlineOnly` (default false), `sameIpOnly` (default false) | Lists devices under the account: `device_id/name/online/same_ip/source/last_seen/file_url/app_count`; remote debugging should pick devices with `online && same_ip` |
| `vdesk_exec` | `device_id?`, `cmd`, `timeout?` (1–120 s, default 30), `target?`, `cap?` | Calls cloud `/rtc/exec` to run SanBuff commands on the phone (`targets`, `dump`, `vopen <pkg>`, `click`, `logcat 200`, `lua ...`, etc.); calls are serial and return `{id, ok, out}` |
| `vdesk_dsh_gateway` | `action` (`start`/`stop`/`status`), `port?`, `bind?` | Starts/stops/queries a PC-side DSH web proxy gateway and returns LAN URLs with a random `?k=`; see §5 |
| `vdesk_dsh_webrtc` | `action` (`start`/`stop`/`status`), `device_id?` | Starts/stops the WebRTC DataChannel reverse tunnel: the PC acts as a WebRTC peer via cloud `/rtc/tunnel`, pairing with the phone and proxying the phone's DSH HTTP/WebSocket requests to local `dshUpstream` (injects the DSH login cookie automatically); `start` waits up to 20 s for the phone |

`vdesk_exec` limits: only devices under the same account with the same egress IP (LAN) work; the phone must be online, screen on and unlocked, and not in PC workbench, rental, passcode debug, AI floating window, or task execution modes. If `device_id` is omitted, an online same-IP device is selected automatically.

## 5. Controlling PC DSH Web from a phone

### Option A: LAN proxy gateway (`vdesk_dsh_gateway`)

Ask the model (or invoke from the tool panel):

```json
{"name":"vdesk_dsh_gateway","arguments":{"action":"start"}}
```

- Returns `urls` (e.g. `http://<PC-LAN-IP>:3088/?k=<random-key>`) plus `port/bind/upstream/hasLaunchToken`.
- Open the URL in a phone browser on the same LAN: the gateway validates `?k=` and sets the `vdesk_gw` cookie (HttpOnly/SameSite=Lax/Max-Age 86400); if upstream `/` returns 401, the gateway 302-redirects to the DSH launch-token URL to complete login.
- Pages, SSE and WebSocket are all reverse-proxied to `dshUpstream`; `Host`/`Origin`/`Referer` are rewritten to the upstream, original Host is preserved in `x-forwarded-host`.
- Call `{"action":"stop"}` when done; plugin reload/unload closes the port automatically.
- Security: the key is randomly generated per `start` (16 random bytes, base64url) and valid for that run only; default bind `0.0.0.0` is only for same-LAN phones — never expose it to the public internet.
- WSL2: the gateway listens on the WSL virtual NIC, which phones cannot reach directly; add a Windows port proxy:
  ```powershell
  netsh interface portproxy add v4tov4 listenport=3088 listenaddress=0.0.0.0 connectport=3088 connectaddress=<WSL_IP>
  ```
  Running DSH directly on Windows avoids this.

### Option B: WebRTC reverse tunnel (`vdesk_dsh_webrtc`)

For phones and PCs on different LANs, or when the phone-side DSH plugin requests a phone→PC connection:

1. The phone has the `dsh` plugin installed and logged in to SanBuff; when the phone requests a connection, cloud `/rtc/tunnel/pending?channel=dsh` shows a pending entry.
2. Method 1: call `{"name":"vdesk_dsh_webrtc","arguments":{"action":"start","device_id":"<optional>"}}`:
   - Calls `/dsh/wake` to wake the phone's heartbeat (the phone's next long-poll receives `dsh_wake` and starts a data-only WebRTC handshake);
   - PC connects to cloud signaling `/rtc/tunnel?room=<device_id>&channel=dsh` as a WebRTC peer;
   - Waits up to 20 s for the DataChannel to open; returns `{running, open, device_id, hasCookie}`;
   - The tunnel proxies the phone's DSH HTTP/WebSocket requests to local `dshUpstream` with the DSH login cookie attached.
3. Method 2: the plugin polls `/rtc/tunnel/pending?channel=dsh` every 3 seconds; when a pending phone connection appears it **automatically establishes the tunnel** (logs `[vdesk-webrtc] auto connected`).
4. Call `{"action":"stop"}` when done; plugin unload/reload disconnects and cleans up the DataChannel.

Common reasons the phone rejects `dsh_wake` (returned as `blocked`): PC workbench running, rental mode running, passcode remote debug in progress, AI floating window running, task executing, screen off, screen locked, debug session already connected. Exit those states on the phone first.

## 6. Typical flows

**Log in and list devices**

1. Provide the SanBuff account and password in DSH chat: the model calls `vdesk_login {account, password}`, saving the session to `vdesk_session.json`.
2. Call `vdesk_devices {onlineOnly:true, sameIpOnly:true}` to pick a debuggable phone (`online` and `same_ip` both true).
3. The session persists across DSH restarts; call `vdesk_status` / `vdesk_devices` directly. On 401, log in again.

**Execute commands on the phone**

```json
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"targets"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"dump"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"vopen com.ss.android.ugc.aweme"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"logcat 200"}}
```

**Phone controls PC DSH**

- Same LAN: `vdesk_dsh_gateway {action:"start"}` → open the returned `urls` in a phone browser.
- Remote/tunnel: `vdesk_dsh_webrtc {action:"start", device_id:"<id>"}` → once the phone's DSH plugin establishes the WebRTC tunnel, operate the PC's DSH web from the phone; call `action:"stop"` when done.

## 7. Troubleshooting

- **Plugin missing from `dsh --profile web --dump-config`**: check `dsh.bundle.patch` in `package.json` and that `cordis.patch.yml` exists; restart `dsh web`; verify the DSH version is supported.
- **`vdesk_login` succeeds but later calls return 401**: token expired or password changed; log in again; inspect `verifyError` from `vdesk_status {verify:true}`.
- **`vdesk_devices` shows no debuggable device**: ensure SanBuff is running and logged in on the phone and the phone shares the PC's egress IP (`same_ip=true`); the list only shows devices bound to the current account.
- **`vdesk_exec` returns ERR**: phone is in a blocked state (see §4), screen off/locked, target app not started, or unknown command; do not call concurrently.
- **Phone cannot open the gateway**: confirm same LAN, firewall allows `gatewayPort` (default 3088); on WSL2 add the port proxy in §5; the URL must include `?k=`.
- **`vdesk_dsh_webrtc` times out**: confirm the phone-side `dsh` plugin is installed and online, the phone does not reject `dsh_wake` (see §5), and cloud `/rtc/tunnel` is reachable.
- **Dependency install fails**: `dsh plugin add` installs `node-datachannel`, `ws`, etc.; requires Node 20+ and network access; do not commit `node_modules/`.

## 8. Security and operations notes

- The session file `vdesk_session.json` contains the account token (mode 0600); never commit it or print it in logs.
- The password is only used by `vdesk_login`; its `presentCall` masks it as `***`.
- The gateway key is per-run and LAN-only; never expose `gatewayBind` to the public internet.
- After remote debugging, use `vdesk_logout` or delete the session file; call `vdesk_dsh_gateway {action:"stop"}` / `vdesk_dsh_webrtc {action:"stop"}` when no longer needed on the PC.
