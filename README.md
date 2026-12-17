# SanBuff — Android 应用虚拟化沙盒与 AI Agent SDK

[English](README.en.md) | 简体中文

[![GitHub stars](https://img.shields.io/github/stars/xiaosan133/sanbuff?style=flat-square&logo=github)](https://github.com/xiaosan133/sanbuff/stargazers)
[![Android 10–16](https://img.shields.io/badge/Android-10--16-3ddc84?style=flat-square&logo=android)](https://www.sanbuff.cn)
[![License](https://img.shields.io/badge/License-SanBuff-blue?style=flat-square)](LICENSE)
[![Website](https://img.shields.io/badge/Website-sanbuff.cn-blue?style=flat-square)](https://www.sanbuff.cn)

SanBuff 是基于新一代 Android 应用容器虚拟化引擎打造的安卓端 AI agent 应用与免 root 多开沙盒 SDK，项目具有天然的高隐蔽特性，在不额外增加反检测补丁的情况下，即可有效通过主流检测 App/SDK 针对系统服务 hook 的环境检测热点。
在智能体设计方面，SanBuff 充分利用进程沙盒的底层能力，内置了包括 app 抓包在内的一系列独特功能，大大提升了 agent 的任务执行效率和能力边界，实现了普通手机端 agent 从原理上就无法达成的智能效果。
另外，SanBuff 还通过对 app 进程和 WebView 进程的设备指纹进行双重伪造，形成了一套高度自洽的设备指纹伪造系统。

核心能力涵盖：**Android 应用虚拟化 / 沙盒 / 免 root 多开（应用分身）**、App 数据隔离、虚拟设备与**设备指纹 / WebView 指纹**一致性、**环境检测对抗（anti-detection）**、内置抓包（绕过 SSL Pinning）、**AI Agent / MCP / RPA 自动化技能**、Frida / Hook 调试、虚拟定位与设备级 IP 代理，并支持 PC 工作台与远程 CLI 集群控制。

**版本适配：已适配 Android 10–16。**

<p align="center"><img src="docs/home.png" alt="SanBuff Android 虚拟化沙盒虚拟桌面 / Android virtualization sandbox virtual desktop" width="280"></p>

## 沙盒优势

### 1. 轻量

SanBuff 追求极致简洁的架构，实现了native层高度自洽，在不使用agent、设备指纹功能的情况下，在java层一个函数调用就能直接接入。
沙盒SDK去符号编译后仅3 MB，而在打包进apk后体积还可进一步缩小，本项目示例最终编译的 APK 仅 1.2 MB。


### 2. 隐蔽

SanBuff 采用了一种应该是业内首创的高隐蔽方案，哪怕是对art模块进行指令级检测，都不会找到任何hook痕迹。

此外，SanBuff尽可能地模拟原生的内部交互方式，完全规避了对framework方法的主动调用，无论是在应用主进程还是servcie子进程，都无法从调用栈发现任何异常。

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

### 3. 高性能

沙盒引擎通过拦截接管系统服务实现环境虚拟化，无需创建子系统；自身对内存和 CPU 的占用很小。
引挚支持三种应用apk加载路径配置，当设置成从原生安装路径加载时，应用启动速度与原生基本一致；从虚拟真实路径加载时，当系统完成oat编译后，速度也能追上原生启动。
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

## 对比：SanBuff 与传统方案

| 能力 | SanBuff | 传统 VirtualApp 系沙盒 | Xposed / LSPosed 方案 |
| --- | --- | --- | --- |
| 免 root / 免 Xposed | ✅ 原生内嵌引擎 | ✅（部分 fork 需定制） | ❌ 通常需要 root 或框架 |
| 设备指纹 / WebView 指纹对齐 | ✅ 内置双端伪造 | 需自行实现 | 依赖模块 |
| 环境检测对抗 | ✅ 内置数十项，通过 Momo / Hunter / Ruru | 需自行补丁 | 易被检测 |
| 内置 AI Agent / 自动化 skill | ✅ | ❌ | ❌ |
| 内置抓包 / SSL Pinning 绕过 | ✅ | ❌ | 需另装模块 |
| Android 10–16 适配 | ✅ | 视 fork 维护情况而定 | 视框架版本而定 |

> 对比仅作方案选型参考，其他项目能力以其官方说明为准。

## AI agent优势

### 1. 底层能力强
SanBuff的agent进驻到应用进程内，天然就拥有更底层的信息收集能力。
项目内置了一套app抓包功能，可以绕开大多数应用的ssl pinning（证书绑定），完美支持http 1、http 2协议的数据收集。
对于评论之类的数据，SanBuff可以直接从抓包取出，而无需繁复的UI读取操作。对于视频，则可以按需根据采集到的视频链接下载到固定位置。

### 2. 便利

SanBuff将所有底层能力封装成可以用脚本调用的skills，面对新的网站、新的app，SanBuff在并不掌握先验知识的情况下，就能利用丰富的skills围绕用户下达的指令对新网站、app进行深入探索，强力执行任务。
对于爬虫类任务，ai还会根据抓包数据分析api接口，继而用浏览器session高效爬取数据，避免一轮又一轮的模拟点击和反馈。

<p align="center"><img src="docs/skills-browser.png" alt="skills 与内置浏览器" width="300"></p>

### 3. 省钱
SanBuff 的agent具有自我成长能力，在接到一个任务后，agent会首先判断现有skills能否支撑任务的实施，如果不能，则基于已有skills编写脚本自由探索，完成任务后，又会根据实施过程沉淀一个或多个脚本skills。
下次接到同类任务，就会直接根据任务装配一组task，自动化实施任务。
每个task都有独立的结果校验，任务执行过程可以完全不需要AI介入判断，也就是说，对于重复任务，token的消耗微乎其微（创作型任务除外）。

### 4. 过程可感知
SanBuff有一个AI工作台，可以实时显示任务执行情况，包括当前调度的app界面、AI输出信息。
SanBuff支持同时启用多个应用（在手机性能允许范围内）、多个虚拟设备，实际场景中，肯定会存在应用切换的情况，而根据SanBuff的AI 工作台显示策略，app监视窗口会随着执行目标的变化自动切换到目标app界面。
除了app界面，工作台还内置了一个浏览器，专门用来展示网页类型的任务执行情况。
这个浏览器基于桌面浏览器指纹伪造，有效避免了很多网站在手机环境下的降级响应问题，实现了和电脑端完全一样的使用效果。

<p align="center"><img src="docs/ai-workbench.png" alt="AI 工作台" width="300"></p>

### 5. 交互性
在AI工作台之外，SanBuff还支持浮窗交互，让用户可以在正常、全屏使用app的情况下，通过浮窗向agent发起任务指令。

此外，SanBuff专门设计了一套任务订阅机制。

用户可以在平台发布指定格式的任务悬赏，而SanBuff则会轮询平台任务接口，按指定条件领取任务，完成后自动向验收接口发送证据。

当然，用户也可以用SanBuff配套提供的平台模板搭建自己的平台，利用订阅机制向自己的手机发布任务指令。

<p align="center"><img src="docs/task-subscription.png" alt="任务订阅" width="280"></p>

## 设备指纹

<p align="center"><img src="docs/device-profiles.png" alt="虚拟设备" width="300"></p>

### 1. 自洽

SanBuff 不仅通过对底层内存数据的覆写、相关系统务服的拦截等方式来注入指纹，还将本来应该存在于系统隔离进程的webview渲染进程也引导进沙盒体系，进一步完善了指纹编辑。
两种方式结合，即能完美对齐app与webview的设备指纹。

<p align="center">
  <img src="docs/app-settings.png" alt="应用设置" width="280">
  &nbsp;&nbsp;
  <img src="docs/webview-fingerprint.png" alt="WebView 指纹" width="280">
</p>
目前，webview指纹支持js注入和native hook两种模式，考虑到native hook与webview版本密切相关，并且webview高频更新，涉及的适配工作量过大，native hook只会在内置chromium模块的定制版本中提供（主要是模块会让SanBuff体积膨胀10倍以上）。

### 2. IP代理
除常规指纹外，SanBuff还支持定位修改和ip代理。
其中，ip代理精细到设备维度，你可以为每个虚拟设备指定一个代理ip和端口，而普通的vpn软件只能提供系统级的ip代理，每个手机只能有一个流量出入口。





## 应用场景

1. **数据隔离**：实例预设 10 个虚拟设备并支持自行添加；不同虚拟设备的 App 数据相互隔离，可实现登录态的独立备份与切换。
2. **App 测试**：通过修改设备指纹模拟不同型号设备，便捷地完成 App 在不同环境下的测试。
3. **RPA**：摆脱移动端 RPA 对 adb 指令的依赖，并基于内嵌指令大幅简化 RPA 脚本编辑；必要时可提供 AI Agent 定制开发。
4. **远程控制**：通过中转服务器转发控制指令或自动化脚本，远程操作沙盒内的 App。
5. **逆向分析**：对无 root 权限的手机，可通过引擎接入 frida-gadget.so，对应用进行 hook 分析或脚本注入。

## 配套支持

项目成体系配套开发了PC工作台，支持PC与手机远程互联，可以实时远程观测手机界面，下发任务，并支持数百台，甚至上千台设备群发，另外，还提供任务发布、虚拟设备租赁功能，有效对接闲置设备资源与任务需求。

针对远程调试开发需求，项目提供功能完备的远程cli工具，开发者可通过熟悉的大模型客户端直接与远程设备执行器对接，高效、智能地实现logcat查看、crash原因排查、apk装卸载、so热更新等。

<p align="center"><img src="docs/pc-workbench.png" alt="SanBuff PC 工作台" width="720"></p>

## 快速构建

依赖 Android SDK（默认路径 `~/android-sdk`，可在 `Makefile` 中修改 `SDK`）、`build-tools/34.0.0` 与 `platforms/android-34`：

```sh
make                         # 生成 unsigned.apk / vdesk-signed.apk
adb install -r vdesk-signed.apk
```

预编译引擎 SDK 位于 `sdk/arm64-v8a/`（`libnative.so`、`libvhost.so` 等）；本仓库不含 native 与服务端源码，需要重新构建或二次开发请联系作者。

## 常见问题（FAQ）

**SanBuff 需要 root、Xposed 或 LSPosed 吗？**
不需要。SanBuff 以进程沙盒引擎接入普通未 root 手机，支持 Android 10–16。

**和 VirtualApp、VirtualXposed 有什么区别？**
SanBuff 是面向 Android 10–16 的现代虚拟化沙盒，原生内置设备 / WebView 指纹一致性、环境检测对抗、内置抓包与 AI agent；传统 VirtualApp fork 多基于较老系统版本，指纹、反检测和 agent 需要自行集成。

**能应对 Momo、Hunter、Ruru 等环境检测吗？**
可以。项目已内置数十项反检测手段，并通过 Momo、Hunter、Ruru 等主流检测工具的环境检测（见上方截图）。

**支持免 root 多开 / 应用分身 / 虚拟定位 / IP 代理吗？**
支持。内置 10 个虚拟设备并可扩展，每个虚拟设备数据隔离，可独立配置设备指纹、定位与设备级代理 IP。

**WebView 的指纹和 App 一致吗？**
一致。SanBuff 将 WebView 渲染进程纳入沙盒体系，支持 JS 注入与（定制版）native hook 两种 WebView 指纹模式。

**可以抓包绕过 SSL Pinning 吗？**
内置 HTTPS 抓包支持绕过大多数应用的 SSL Pinning，支持 HTTP/1 与 HTTP/2。

**怎么构建 / 接入 SDK？**
见上方「快速构建」；Java 层接入只需一个函数调用，基础多开功能永久免费。

## 关键词

Android 虚拟化 / 安卓沙盒 / 应用多开 / 应用分身 / 免 root 多开 / 数据隔离 / 虚拟设备 / 设备指纹 / WebView 指纹 / 环境检测 / 反检测 / 虚拟定位 / IP 代理 / 抓包 / SSL Pinning / 自动化 / RPA / AI Agent / MCP / Frida / Hook / 逆向分析 / Android 10–16

Android virtualization / app sandbox / app cloning / multi-account / rootless / device fingerprint spoofing / WebView fingerprint / anti-detection / environment detection / traffic capture / SSL pinning bypass / automation / RPA / AI agent / MCP / Frida / reverse engineering / Android 10–16

## 说明

- 基础多开功能永久免费，增值功能支持定制；
- 核心引擎支持二次开发，支持项目端云一体定制；
- 授权与许可见 [LICENSE](LICENSE)；
- 项目动态请关注微信公众号：三言说两语，商务合作请联系微信 `sanxiao922`；
- 官网：https://www.sanbuff.cn
