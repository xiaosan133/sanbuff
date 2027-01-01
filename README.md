# SanBuff — Android 应用虚拟化沙盒与 AI Agent SDK

[English](README.en.md) | 简体中文

[![GitHub stars](https://img.shields.io/github/stars/xiaosan133/sanbuff?style=flat-square&logo=github)](https://github.com/xiaosan133/sanbuff/stargazers)
[![Android 10–16](https://img.shields.io/badge/Android-10--16-3ddc84?style=flat-square&logo=android)](https://www.sanbuff.com)
[![License](https://img.shields.io/badge/License-SanBuff-blue?style=flat-square)](LICENSE)
[![Website](https://img.shields.io/badge/Website-sanbuff.com-blue?style=flat-square)](https://www.sanbuff.com)

## 文档导航

- [插件开发文档](docs/PLUGIN-DEV.md)：插件形态、`plugin.json` 清单、Lua / 原生 C / Java DEX 插件写法、UI 桥接、打包分发与调试
- [DSH 插件使用文档](docs/DSH-USAGE.md)：DeepSeek Harness（web profile）远程调试插件 `dsh-sanbuff` 的安装、配置、工具与手机控制 DSH 用法
- [仓库结构](#仓库结构) / [快速构建](#快速构建) / [SDK 接入](#sdk-接入) / [常见问题（FAQ）](#常见问题faq)

SanBuff 是基于新一代 Android 应用容器虚拟化引擎打造的安卓端 AI agent 应用与免 root 多开沙盒 SDK，项目具有天然的高隐蔽特性，在不额外增加反检测补丁的情况下，即可有效通过主流检测 App/SDK 针对系统服务 hook 的环境检测热点。
在智能体设计方面，SanBuff 充分利用进程沙盒的底层能力，拓展开发了包括 app 抓包在内的一系列独特功能，大大提升了 agent 的任务执行效率和能力边界，实现了普通手机端 agent 从原理上就无法达成的智能效果。
另外，SanBuff 还通过对 app 进程和 WebView 进程的设备指纹进行双重伪造，形成了一套高度自洽的设备指纹伪造系统。

核心能力涵盖：**Android 应用虚拟化 / 沙盒 / 免 root 多开（应用分身）**、App 数据隔离、虚拟设备与**设备指纹 / WebView 指纹**一致性、**环境检测对抗（anti-detection）**、配套抓包插件（绕过 SSL Pinning）、**AI Agent / MCP / RPA 自动化技能**、Frida / Hook 调试、虚拟定位与设备级 IP 代理，并支持 PC 工作台与远程 CLI 集群控制。

**版本适配：已适配 Android 10–16。**

<p align="center"><img src="docs/home.png" alt="SanBuff Android 虚拟化沙盒虚拟桌面 / Android virtualization sandbox virtual desktop" width="280"></p>

## 沙盒优势

### 1. 轻量

SanBuff 追求极致简洁的架构，沙盒实现了 native 层高度自洽；在不使用 agent、设备指纹功能的情况下，集成 SDK 后调用一次 `Sdk.initSandbox()` 就能启动沙盒（宿主 Manifest 组件与权限模板见本仓库示例）。
Release 去符号后 SDK AAR 约 2 MB（其中 `libnative.so` 约 2.8 MB）；本项目示例为实现远程控制引入了 WebRTC 运行库，最终打包 APK 约 8 MB。


### 2. 隐蔽

SanBuff 采用了一种应该是业内首创的高隐蔽方案，哪怕是对art模块进行指令级检测，都不会找到任何hook痕迹。

此外，SanBuff尽可能地模拟原生的内部交互方式，完全规避了对framework方法的主动调用，无论是在应用主进程还是 service 子进程，都无法从调用栈发现任何异常。

配合高隐蔽性的seccomp bpf方案，SanBuff天然就能避开很多关键检测。

而在实际的应用测试中，SanBuff又逐步加入了soinfo 内存字段伪造、log buf过滤拦截、隔离进程uid伪造等数十项反检测手段。

现在，不仅能正常使用tiktok、whatsapp等大型应用，也顺利通过了momo、hunter、ruru等主流检测软件的环境检测。

<p align="center">
  <img src="docs/detect-hunter.png" alt="Hunter 检测结果" width="240">
  &nbsp;&nbsp;
  <img src="docs/detect-momo.png" alt="Momo 检测结果" width="240">
  &nbsp;&nbsp;
  <img src="docs/detect-ruru.png" alt="Ruru 检测结果" width="240">
</p>

### 3. 自洽
本项目根据手机os版本自动匹配相同os版本、相近机型（优先同品牌）的设备指纹来作为指纹注入的依据，并将本来应该存在于系统隔离进程的 webview 渲染进程也引导进沙盒体系，进一步完善了指纹编辑。两种方式结合，即能完美对齐app与webview的设备指纹。

目前，webview指纹支持js注入和native hook两种模式，考虑到native hook与webview版本密切相关，并且webview高频更新，涉及的适配工作量过大，native hook只会在内置chromium模块的定制版本中提供（主要是模块会让SanBuff体积膨胀10倍以上）。
<p align="center"><img src="docs/device-profiles.png" alt="虚拟设备" width="300"></p>

### 4. 高性能

沙盒引擎通过拦截接管系统服务实现环境虚拟化，无需创建子系统；自身对内存和 CPU 的占用很小。
引擎支持三种应用 apk 加载路径配置，当设置成从原生安装路径加载时，应用启动速度与原生基本一致；从虚拟真实路径加载时，当系统完成 oat 编译后，速度也能追上原生启动。
从虚拟假路径加载，会影响oat、vdex文件的加载，但能实现对apk路径在进程中的全程伪造，大大提升反检测能力。

## 架构

三层结构：应用层 → 进程沙盒（能力层 / 技术层）→ 真机底层系统。

```mermaid
flowchart TB
  subgraph APP["① 应用层"]
    direction LR
    A1["AI Agent<br/>指令 · 技能 · 记忆 · MCP"]
    A2["多设备指纹<br/>Build / GPU / CPU · 定位 · 代理"]
    A3["App 调试<br/>hook · 指令模拟 · 自动化"]
    A4["应用审计<br/>权限 · 地理围栏"]
  end

  subgraph SANDBOX["② 进程沙盒"]
    direction TB
    subgraph CAP["能力层"]
      direction LR
      C1["数据隔离"]
      C2["设备修改"]
      C3["网络抓包"]
      C4["脚本执行"]
      C5["WebView 接管"]
      C6["GMS 服务"]
      C7["动态 hook"]
      C8["远程控制"]
    end
    subgraph TECH["技术层"]
      direction LR
      T1["系统服务拦截<br/>PMS · AMS · WMS · Location"]
      T2["路径重定向<br/>syscall · PLT"]
      T3["内存改写<br/>property · soinfo"]
      T4["组件托管<br/>service · provider · receiver"]
      T5["脚本解释器<br/>Lua · JS"]
      T6["生命周期与进程池<br/>slot · heartbeat"]
      T7["环境增强<br/>maps · SELinux · uid"]
      T8["通信扩展<br/>WebSocket · 共享内存"]
      T9["调试内置<br/>Frida · Unicorn"]
    end
  end

  subgraph OS["③ 底层系统（真机 Android）"]
    direction LR
    O1["system_server<br/>PMS · AMS · ATMS"]
    O2["Binder<br/>servicemanager"]
    O3["ART · linker · libc"]
    O4["Linux kernel<br/>seccomp · procfs · SELinux · uid"]
  end

  APP --> SANDBOX --> OS
```

## 仓库结构

- `sdk/sdk.aar`：预编译引擎 SDK（Release 去符号；含 `classes.jar`、SDK res、agent 前端 assets，以及 arm64 原生库 `libnative.so`、`libnative_aux.so`、`libvhost.so`、`libc++_shared.so`）
- `sdk/arm64-v8a/libjingle_peerconnection_so.so`：WebRTC 运行库（不随 AAR 打包）
- `src/com/sanbuff/vdesk/`：宿主示例 App 源码（`ui/plugin/rtc/media/rental/agent/app/cloud/diagnostic` 分包）
- `plugins/`：插件 SDK（`plugins/sdk/`，含 `vdesk_plugin.h` 与示例）及示例插件：`capstone`、`device_proxy`、`dex`、`ecj`、`frida`、`location_target`、`unicorn`
- `dsh-sanbuff/`：DeepSeek Harness（web profile）远程调试插件（账号登录、设备列表、手机端执行命令、DSH Web 代理网关、WebRTC 反向隧道）
- `third_party/`：第三方依赖（WebRTC 接口 jar、Paho MQTT、ECJ、smali 等）
- `assets/`、`res/`、`AndroidManifest.xml`、`Makefile`、`tools/`：宿主示例资源与构建脚本

> `capture`（抓包）、`dsh`（DSH 远端控制）、`editor`（AI 剪辑）暂不在本仓库分发，需要时联系作者获取。

## 对比：SanBuff 与传统方案

| 能力 | SanBuff | 传统 VirtualApp 系沙盒 | Xposed / LSPosed 方案 |
| --- | --- | --- | --- |
| 免 root / 免 Xposed | ✅ 原生内嵌引擎 | ✅（部分 fork 需定制） | ❌ 通常需要 root 或框架 |
| 三种 APK 加载路径（原生 / 虚拟真实 / 虚拟假路径可切换） | ✅ 按需选择，兼顾启动速度与路径伪造 | 通常固定路径，需改源码 | ❌ 无路径虚拟化 |
| 目标 APK 免改包、免重签名 | ✅ 直接导入运行 | ✅ 一般支持 | 需模块注入/部分场景需改包 |
| 设备指纹 / WebView 指纹对齐 | ✅ 内置双端伪造 | 需自行实现 | 依赖模块 |
| 多虚拟设备隔离（数据 / 指纹 / 定位 / 代理） | ✅ 多虚拟设备各自独立 | 数据隔离为主，指纹/代理需自研 | ❌ 系统级，无按设备隔离 |
| WebView 渲染进程纳入沙盒 | ✅ 内置 | 一般不处理 WebView 进程 | 依赖模块 |
| 环境检测对抗 | ✅ 内置数十项，通过 Momo / Hunter / Ruru | 需自行补丁 | 易被检测 |
| 插件体系（native / Java / Lua，可带设置 UI、随应用启停） | ✅ 原生支持 | 需自行扩展 | 模块生态，非沙盒内插件模型 |
| 配套抓包 / SSL Pinning 绕过 | ✅ 配套插件支持 | ❌（需自行集成） | 需另装模块 |
| 内置 AI Agent / 自动化 skill | ✅ | ❌ | ❌ |
| 远程控制 / PC 工作台 / 设备群控 | ✅ 配套生态 | ❌ 需自建 | ❌ 需自建 |
| 大型应用兼容性（TikTok / WhatsApp / Facebook / Instagram 等） | ✅ 已适配验证 | 视 fork 维护与补丁而定 | 视模块适配而定 |
| Android 10–16 适配 | ✅ | 视 fork 维护情况而定 | 视框架版本而定 |

> 对比仅作方案选型参考，其他项目能力以其官方说明为准。

## AI agent优势

### 1. 底层能力强
SanBuff的agent进驻到应用进程内，支持内存读写、动态hook，天然就拥有更底层的信息收集能力。
项目配套开发的app抓包插件，可以绕开大多数应用的ssl pinning（证书绑定），完美支持http 1、http 2协议的数据收集。

### 2. 功能可扩展
本项目内置了采用pc浏览器指纹的webview，避免网站降级显示，从而能较为完整地执行浏览器任务；项目还内置了录屏插件，可在虚拟桌面通过图标一键启用。
此外，SanBuff支持native、java、lua三种插件，采用插拔式设计，可灵活安装、卸载、启停，甚至可以通过agent聊天页编写和编译安装插件（暂不支持native编译）。
插件支持自定义界面菜单和 html 个性化设置 ui，支持在 app 运行时进行 hook 和内存读写、支持系统服务接口覆写，可以根据需要，开发各种各样的功能。
另外，SanBuff还支持自定义快捷菜单，可在正常使用app时一键唤起，无需token消耗就能完成自动化任务，比如，可以浏览短视频时，一键下载当前短视频。

<p align="center"><img src="docs/skills-browser.png" alt="skills 与内置浏览器" width="300"></p>


### 3. 过程可感知
SanBuff sdk内置了一套支持逾十种数据格式显示的聊天界面模版，包括md、代码、文件、图片、tools status等，通过流式输出实时展示agent执行动态。此外，sdk还针对目标app界面定义了全屏、半屏两种模式，以适应不同交互场景下的展示需求。
基于这两个特性，本项目的AI助手页提供了常规、工作台、浮窗三种界面模式，其中，常规模式为全屏聊天页，目标应用进入前台时会以一半尺寸显示在聊天页上层；工作台模式下，上半屏为内置浏览器和目标应用显示区、下半屏为聊天显示区；浮窗模式下，聊天界面将覆盖目标应用，但会由agent按需自动在聊天界面中展示应用截屏，从而保持对应用状态的感知。


<p align="center"><img src="docs/ai-workbench.png" alt="AI 助手常规 / 浮窗 / 工作台三种显示模式" width="840"></p>

### 4. 与PC互通
本项目基于sdk的种种特性，配套开发了pc工作台，通过浏览器就能远程控制手机，浏览器聊天UI与手机保持一致，尽可能地保证了交互体验的一致性和实时性。
pc工作台支持远程手机实时投屏展示，可同时支持多路画面，并与数十、甚至数百台手机保持连接，既支持对选定的单台设备进行操作，也支持群发模式，将同一任务下发给几百台远程手机。
此外，本项目还支持 pc 端大模型客户端直接远程控制手机，配套开发的 dsh 插件（单独分发）支持在登录态下自动连接，并支持在手机端通过聊天模式远程控制 dsh。
项目还内置了http服务，局域网下，可很方便地进行文件管理、抓包数据查看等操作。

<p align="center"><img src="docs/pc-workbench.png" alt="PC 工作台" width="720"></p>
<p align="center"><img src="docs/pc-capture.png" alt="PC 工作台 · 手机抓包查看" width="720"></p>







## 应用场景

1. **数据隔离**：预设 10 个虚拟设备，不同设备 App 数据隔离，登录态独立备份与切换。
2. **App 测试**：修改设备指纹模拟不同机型，便捷完成多环境测试。
3. **RPA**：摆脱对 adb 指令的依赖，用内嵌指令简化脚本编辑，必要时定制插件。
4. **远程控制**：通过中继服务器转发指令或脚本，远程操作沙盒内的 App。
5. **逆向分析**：无 root 手机接入 frida-gadget，进行 hook 分析与脚本注入。
6. **辅助工具**：内置录屏插件、文件传输服务等功能，帮助用户提升玩机体验。
7. **内容生产**：AI 剪辑插件一站式完成素材下载、建档、分析、剪辑。
8. **遥控 PC**：通过中继服务器反向控制 PC 端 dsh，继而实现用对话模式远控 PC。
9. **设备租赁**：将指定虚拟设备出租给远程用户，提升闲置设备利用。
10. **任务委托**：通过 SanBuff 平台发布任务，委托远程 Agent 执行。



## 快速构建

依赖 Android SDK（默认路径 `~/android-sdk`，可在 `Makefile` 中修改 `SDK`）、`build-tools/34.0.0` 与 `platforms/android-34`：

```sh
make                         # 解包 sdk/sdk.aar 并构建宿主示例，生成 unsigned.apk / vdesk-signed.apk（约 8MB，包名 com.sanbuff.vdesk）
adb install -r vdesk-signed.apk
```

- `make` 会自动生成调试签名 `debug.keystore`；也可用 `make install` / `make run`。
- 预编译引擎 SDK 为 `sdk/sdk.aar`（由主仓库 `make RELEASE=1 sdk-aar` 生成）；本仓库不含 native 与服务端源码，需要重新构建或二次开发请联系作者。
- 各示例插件使用独立的 `Makefile` / `package.sh` 打包；`dex`、`ecj` 的构建依赖已随仓库提供（`third_party/smali`、`third_party/ecj`）。

## SDK 接入

1. 引入 `sdk/sdk.aar`；需要 RTC 时再引入 `third_party/webrtc/classes.jar` 与 `sdk/arm64-v8a/libjingle_peerconnection_so.so`，需要 MQTT 时引入 `third_party/paho`。
2. 宿主 `Application` 继承 `com.sanbuff.sdk.virtual.VApp`，在 `onHostMainProcess(ctx)` 中按需调用：
   - `Sdk.initSandbox(ctx, cfg)`：仅沙盒宿主也必须调用；`SandboxConfig.sdkKey` 必填有效的 VDSK1 授权 key（未就绪时不要调用，拿到 key 后重试；示例见 `VDeskApp.ensureSandbox`）
   - `Sdk.initAgent(ctx, agentCfg)`：需要 AI Agent 时调用，注入 `promptProvider`、`modelClient`、`host`、`appDirectory`、`commandRouter`、`gatewayHandler` 等端口（参考 `src/com/sanbuff/vdesk/` 中的 `Vdesk*` 实现）
   - `Sdk.initRtc(ctx, rtcCfg)`：需要 WebRTC / DataChannel 隧道时调用
3. 宿主 Manifest 需保留 SDK 的 stub 组件（`StubActivity`、`StubService`、`WebViewRendererStub0..3`、`StubActivityAct1..10`、`StubServiceSvc1..10`、`StubReceiverSvc1..10`、`StubReceiverRcv1..10` 及其 `:stub1/:wvrN/:actstubN/:svcstubN/:rcvstubN` 进程声明）、`VDeskLaunchTheme` 主题与虚拟化权限面，可直接参考本仓库的 `AndroidManifest.xml`。
4. 授权：VDSK1 key 与宿主包名及签名证书绑定；基础多开功能永久免费，商业授权与云端签发请联系作者。

## 常见问题（FAQ）

**SanBuff 需要 root、Xposed 或 LSPosed 吗？**
不需要。SanBuff 以进程沙盒引擎接入普通未 root 手机，支持 Android 10–16。

**和 VirtualApp、VirtualXposed 有什么区别？**
SanBuff 是面向 Android 10–16 的现代虚拟化沙盒，内置设备 / WebView 指纹一致性、环境检测对抗与 AI agent，抓包等能力由配套插件提供；传统 VirtualApp fork 多基于较老系统版本，指纹、反检测和 agent 需要自行集成。

**能应对 Momo、Hunter、Ruru 等环境检测吗？**
可以。项目已内置数十项反检测手段，并通过 Momo、Hunter、Ruru 等主流检测工具的环境检测（见上方截图）。

**支持免 root 多开 / 应用分身 / 虚拟定位 / IP 代理吗？**
支持。内置 10 个虚拟设备并可扩展，每个虚拟设备数据隔离，可独立配置设备指纹、定位与设备级代理 IP。

**WebView 的指纹和 App 一致吗？**
一致。SanBuff 将 WebView 渲染进程纳入沙盒体系，支持 JS 注入与（定制版）native hook 两种 WebView 指纹模式。

**可以抓包绕过 SSL Pinning 吗？**
配套抓包插件支持绕过大多数应用的 SSL Pinning，支持 HTTP/1 与 HTTP/2（插件单独分发）。

**怎么构建 / 接入 SDK？**
宿主示例直接 `make` 即可构建；SDK 以 `sdk/sdk.aar` 形式接入，需按上方「SDK 接入」完成 Application、Manifest 与端口适配，再调用 `Sdk.initSandbox()` 初始化（VDSK1 授权 key 必填）。基础多开功能永久免费。

## 关键词

Android 虚拟化 / 安卓沙盒 / 应用多开 / 应用分身 / 免 root 多开 / 数据隔离 / 虚拟设备 / 设备指纹 / WebView 指纹 / 环境检测 / 反检测 / 虚拟定位 / IP 代理 / 抓包 / SSL Pinning / 自动化 / RPA / AI Agent / MCP / Frida / Hook / 逆向分析 / Android 10–16

Android virtualization / app sandbox / app cloning / multi-account / rootless / device fingerprint spoofing / WebView fingerprint / anti-detection / environment detection / traffic capture / SSL pinning bypass / automation / RPA / AI agent / MCP / Frida / reverse engineering / Android 10–16

## 说明

- 基础多开功能永久免费，增值功能支持定制；
- 核心引擎支持二次开发，支持项目端云一体定制；
- 授权与许可见 [LICENSE](LICENSE)；
- 项目动态请关注微信公众号：三言说两语，商务合作请联系微信 `sanxiao922`；
- 官网：https://www.sanbuff.com
