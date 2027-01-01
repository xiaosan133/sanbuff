# DSH 插件（dsh-sanbuff）使用文档

[English](DSH-USAGE.en.md) | 简体中文


`dsh-sanbuff` 是 DeepSeek Harness（DSH，`web` profile）的 SanBuff / vdesk 远程调试插件。安装后，模型可在 DSH 对话中直接完成：账号登录、查看设备、在手机端执行 SanBuff 指令、把 PC 的 DSH Web 开放给局域网手机浏览器、以及通过 WebRTC DataChannel 让手机反向控制 PC 上的 DSH。

源码目录：[dsh-sanbuff/](../dsh-sanbuff/)

> 配套的手机端 DSH 插件（`dsh`，WebRTC DataChannel 隧道）为单独分发的 SanBuff 插件，不在本仓库内；本仓库提供 PC 侧 DSH 插件及其协议实现。

## 1. 环境要求

- Node.js >= 20
- DSH `>=0.2.2-rc.1 <0.4.0`（`web` profile，实测版本 `0.2.2-rc.1`）
- 手机已安装 SanBuff 并开启远程调试条件（见 §4 `/rtc/exec` 限制）

## 2. 目录结构

```
dsh-sanbuff/
├── package.json          # 插件元信息与依赖（node-datachannel、ws）
├── cordis.patch.yml      # DSH web profile 的默认配置（id/baseUrl/gateway 等）
├── lib/
│   ├── index.js          # 插件入口：工具注册、登录态、网关、WebRTC 隧道
│   └── rtc-protocol.js   # RTC-PROTOCOL v1 帧编解码
└── README.md
```

## 3. 安装、卸载与配置

安装（在 DSH 所在机器执行）：

```sh
cd /path/to/sanbuff
dsh plugin --profile web add ./dsh-sanbuff
dsh --profile web --dump-config      # 确认出现 dsh-sanbuff 节点
dsh web                              # 重启生效
```

卸载：

```sh
dsh plugin --profile web remove dsh-sanbuff
```

默认配置（`cordis.patch.yml`，可按 DSH 方式覆盖）：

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

配置项与环境变量：

| 配置 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `baseUrl` | `VDESK_BASE_URL` | `https://api.sanbuff.com` | SanBuff 云端地址（测试/私有环境可改） |
| `gatewayPort` | — | `3088` | 手机访问 DSH 的代理网关端口（调用工具时可传 `port` 覆盖） |
| `gatewayBind` | — | `0.0.0.0` | 代理网关监听地址（仅本机可改 `127.0.0.1`） |
| `dshUpstream` | `VDESK_DSH_UPSTREAM` | `http://127.0.0.1:3080` | 本机 DSH Web 上游地址 |
| — | `DSH_HOME` | `~/.dsh` | 登录态文件目录：`$DSH_HOME/vdesk_session.json`（权限 0600） |

## 4. 工具说明

安装后模型会看到 7 个 `vdesk_*` 工具：

| 工具 | 参数 | 说明 |
| --- | --- | --- |
| `vdesk_login` | `account`（uid）, `password` | 调 `/agent/auth/login` 登录云端，保存 token 到本地会话文件；密码不会回显到回复里 |
| `vdesk_status` | `verify`（默认 true） | 查看登录态；`verify=true` 时调 `/agent/me` 校验 token，401 提示重新登录 |
| `vdesk_logout` | 无 | 删除本地登录态文件 |
| `vdesk_devices` | `onlineOnly`（默认 false）, `sameIpOnly`（默认 false） | 列出账号下设备：`device_id/name/online/same_ip/source/last_seen/file_url/app_count`；远程调试应选 `online && same_ip` 的设备 |
| `vdesk_exec` | `device_id?`, `cmd`, `timeout?`（1~120 秒，默认 30）, `target?`, `cap?` | 调云端 `/rtc/exec` 在手机端执行 SanBuff 命令（`targets`、`dump`、`vopen <pkg>`、`click`、`logcat 200`、`lua ...` 等）；串行调用，成功返回 `{id, ok, out}` |
| `vdesk_dsh_gateway` | `action`（`start`/`stop`/`status`）, `port?`, `bind?` | PC 上启动/关闭/查看 DSH Web 代理网关，返回手机可访问的局域网 URL（带随机 `?k=`）；详见 §5 |
| `vdesk_dsh_webrtc` | `action`（`start`/`stop`/`status`）, `device_id?` | 启动/停止 WebRTC DataChannel 反向隧道：PC 作为 Peer 经云端 `/rtc/tunnel` 与手机配对，把手机发来的 DSH HTTP/WebSocket 请求代理到本地 `dshUpstream`（自动注入 DSH 登录 Cookie）；`start` 最多等待 20 秒手机连上 |

`vdesk_exec` 使用限制：仅同账号且同出口 IP（局域网）的设备可用；手机必须在线、亮屏解锁，且未处于 PC 工作台、出租、口令调试、AI 浮窗、任务执行中。`device_id` 不传时自动选择在线且同 IP 的设备。

## 5. 手机控制 PC 上的 DSH Web

### 方式 A：局域网代理网关（`vdesk_dsh_gateway`）

在 DSH 对话中让模型调用（或工具面板手动调用）：

```json
{"name":"vdesk_dsh_gateway","arguments":{"action":"start"}}
```

- 返回 `urls`（如 `http://<PC局域网IP>:3088/?k=<随机key>`）和 `port/bind/upstream/hasLaunchToken`。
- 手机浏览器打开该 URL：网关校验 `?k=` 后种下 `vdesk_gw` cookie（HttpOnly/SameSite=Lax/Max-Age 86400）；若上游 `/` 返回 401，网关自动 302 到带 DSH launch token 的地址完成登录。
- 页面、SSE、WebSocket 均反代到 `dshUpstream`；`Host`/`Origin`/`Referer` 改写为上游地址，外部 `x-forwarded-host` 保留原始 Host。
- 用完调用 `{"action":"stop"}` 关闭；插件重载/卸载自动关闭端口。
- 安全：key 每次 start 随机生成（base64url 16 字节），仅本次运行有效；默认监听 `0.0.0.0` 仅用于同一局域网手机访问，请勿暴露到公网。
- WSL2 环境：网关监听 WSL 虚拟网卡，手机无法直接访问，需要在 Windows 做端口转发：
  ```powershell
  netsh interface portproxy add v4tov4 listenport=3088 listenaddress=0.0.0.0 connectport=3088 connectaddress=<WSL_IP>
  ```
  直接在 Windows 上运行 DSH 则不需要转连。

### 方式 B：WebRTC 反向隧道（`vdesk_dsh_webrtc`）

适用于手机和 PC 不在同一局域网、或通过 SanBuff 手机端 DSH 插件发起「手机远控 PC」的场景：

1. 手机端已安装 `dsh` 插件并登录 SanBuff；手机请求连接时云端 `/rtc/tunnel/pending?channel=dsh` 会出现待处理记录。
2. 方案一：在对话里调用 `{"name":"vdesk_dsh_webrtc","arguments":{"action":"start","device_id":"<可选>"}}`：
   - 调用 `/dsh/wake` 唤醒手机心跳（手机下一条心跳长轮询收到 `dsh_wake` 后启动 data-only WebRTC 握手）；
   - PC 作为 WebRTC Peer 连接云端信令 `/rtc/tunnel?room=<device_id>&channel=dsh`；
   - 最长等待 20 秒 DataChannel 打开，返回 `{running, open, device_id, hasCookie}`；
   - 隧道会把手机端 DSH 的 HTTP/WebSocket 请求代理到本机 `dshUpstream`，并自动带上 DSH 登录 Cookie。
3. 方案二：插件每 3 秒自动轮询 `/rtc/tunnel/pending?channel=dsh`；一旦发现待处理的手机连接会**自动建立隧道**（日志输出 `[vdesk-webrtc] auto connected`）。
4. 用完调用 `{"action":"stop"}`；插件卸载/重载自动断开并清理 DataChannel。

手机端 `dsh_wake` 被拒绝的常见原因（返回 `blocked` 原因）：PC 工作台运行中、出租模式运行中、口令远程调试进行中、AI 浮窗运行中、任务执行中、屏幕已熄灭、屏幕已锁定、调试连接已建立。需要先在手机上退出这些状态。

## 6. 典型对话流程

**登录并查看设备**

1. 在 DSH 对话中提供 SanBuff 账号密码：模型调用 `vdesk_login {account, password}`，登录态写入 `vdesk_session.json`。
2. 调用 `vdesk_devices {onlineOnly:true, sameIpOnly:true}` 选择可调试手机（返回 `online` 与 `same_ip` 均为 true 的 `device_id`）。
3. DSH 重启后登录态仍在，可直接 `vdesk_status` / `vdesk_devices`；返回 401 时重新 `vdesk_login`。

**在手机端执行命令**

```json
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"targets"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"dump"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"vopen com.ss.android.ugc.aweme"}}
{"name":"vdesk_exec","arguments":{"device_id":"<id>","cmd":"logcat 200"}}
```

**手机控制 PC DSH**

- 同局域网：`vdesk_dsh_gateway {action:"start"}` → 手机浏览器打开返回的 `urls`。
- 远程/隧道：`vdesk_dsh_webrtc {action:"start", device_id:"<id>"}` → 手机端 DSH 插件打通 WebRTC 隧道后即可在手机上操作 PC 的 DSH Web；结束时 `action:"stop"`。

## 7. 常见问题

- **`dsh --profile web --dump-config` 看不到插件**：确认 `package.json` 中有 `dsh.bundle.patch` 且 `cordis.patch.yml` 存在；修改后需重启 `dsh web`；确认 DSH 版本在支持范围内。
- **`vdesk_login` 成功但后续 401**：token 过期或账号在别处改密，重新 `vdesk_login`；检查 `vdesk_status {verify:true}` 的 `verifyError`。
- **`vdesk_devices` 没有可调试设备**：确认手机已打开 SanBuff 并保持账号在线、与 PC 处于同一出口 IP（`same_ip=true`）；设备列表只显示当前账号绑定的设备。
- **`vdesk_exec` 返回 ERR**：手机端处于禁止状态（见 §4）、未亮屏解锁、目标应用未启动或命令不存在；串行调用不要并发。
- **手机打不开代理网关**：确认手机与 PC 同一局域网、防火墙放行 `gatewayPort`（默认 3088）；WSL2 需参考 §5 做端口转发；URL 必须带 `?k=`。
- **`vdesk_dsh_webrtc` 超时**：确认手机端 `dsh` 插件已安装且在线、手机未被 `dsh_wake` 拒绝（见 §5 原因列表）、云端 `/rtc/tunnel` 可连通。
- **安装依赖失败**：`dsh plugin add` 会安装 `node-datachannel`、`ws` 等依赖，需要 Node 20+ 与可用网络；不要提交 `node_modules/`。

## 8. 安全与运维提示

- 登录态文件 `vdesk_session.json` 含账号 token，权限 0600，不要提交到仓库或日志。
- 密码只在 `vdesk_login` 调用时使用，工具 `presentCall` 已把密码显示为 `***`。
- 代理网关 key 仅本次运行有效且只应同局域网使用；不要把 `gatewayBind` 暴露到公网。
- 远程调试后请 `vdesk_logout` 或删除会话文件；PC 侧不需要时调用 `vdesk_dsh_gateway {action:"stop"}` / `vdesk_dsh_webrtc {action:"stop"}`。
