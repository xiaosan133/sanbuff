# dsh-sanbuff

DeepSeek Harness (web profile) 的 vdesk 远程调试插件。

## 提供工具
| 工具 | 作用 |
|---|---|
| `vdesk_login` | 输入账号密码（`account` / `password`）登录云端，保存远程调试登录态（token） |
| `vdesk_status` | 查看并校验本地保存的登录态 |
| `vdesk_logout` | 清除本地登录态 |
| `vdesk_devices` | 用登录态列出账号设备（`online` / `same_ip` 用于判断能否远程调试） |
| `vdesk_dsh_gateway` | 在 PC 上开/关 DSH web 代理网关，把 dsh web 页面转发给同局域网手机浏览器（自动带登录态） |

登录态文件：`$DSH_HOME/vdesk_session.json`（未设 `DSH_HOME` 时 `~/.dsh/vdesk_session.json`，权限 0600）。
云端地址默认 `https://api.sanbuff.com`，可用插件 config `baseUrl` 或环境变量 `VDESK_BASE_URL` 覆盖。

## 安装（DSH 0.2.2-rc.1 实测结构）
```sh
cd /path/to/vdesk
dsh plugin --profile web add ./dsh-sanbuff
dsh --profile web --dump-config     # 确认出现 dsh-sanbuff 节点
dsh web                             # 重启 web 后，聊天里让模型调用 vdesk_login
```
卸载：
```sh
dsh plugin --profile web remove dsh-sanbuff
```

## 使用示例（在 DSH web 对话中）
1. 用户发账号密码 → 模型调用 `vdesk_login {account, password}`
2. 模型调用 `vdesk_devices {sameIpOnly: true}` 查看可远程调试的手机
3. 下次启动 DSH 后登录态仍在（文件持久化），可直接 `vdesk_status` / `vdesk_devices`；失效（401）时再重新 `vdesk_login`

## 手机控制 DSH Web（代理网关）
在对话里让模型调用 `vdesk_dsh_gateway {action:"start"}`（或工具面板手动调用）：
- 默认监听 `0.0.0.0:3088`（`gatewayPort`/`gatewayBind` 可配），返回 `urls`，形如
  `http://<PC局域网IP>:3088/?k=<随机key>`
- 手机浏览器（同一局域网）打开该 URL：网关校验 `?k=` 后种下 `vdesk_gw` cookie，
  自动 302 到带 DSH launch token 的根路径完成登录；页面/SSE/WebSocket 全部反代到
  `http://127.0.0.1:3080`（`dshUpstream` 可配）
- 用完调用 `vdesk_dsh_gateway {action:"stop"}` 关闭；插件重载/卸载自动关端口
- 注意：key 随机生成、仅局域网可达；WSL2 里监听的是 WSL 网卡，手机访问需 Windows
  做端口转发（`netsh interface portproxy`），直接在 Windows 跑 dsh 则无此问题
