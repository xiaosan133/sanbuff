# SanBuff — Android App Virtualization Sandbox & AI Agent SDK

English | [简体中文](README.md)

[![GitHub stars](https://img.shields.io/github/stars/xiaosan133/sanbuff?style=flat-square&logo=github)](https://github.com/xiaosan133/sanbuff/stargazers)
[![Android 10–16](https://img.shields.io/badge/Android-10--16-3ddc84?style=flat-square&logo=android)](https://www.sanbuff.com)
[![License](https://img.shields.io/badge/License-SanBuff-blue?style=flat-square)](LICENSE)
[![Website](https://img.shields.io/badge/Website-sanbuff.com-blue?style=flat-square)](https://www.sanbuff.com)

## Documentation

- [Plugin Development Guide](docs/PLUGIN-DEV.en.md): plugin types, `plugin.json` manifest, Lua / native C / Java DEX plugins, UI bridge, packaging & debugging
- [DSH Plugin Usage](docs/DSH-USAGE.en.md): installing, configuring and using the DeepSeek Harness (web profile) remote-debug plugin `dsh-sanbuff`
- [Repository Layout](#repository-layout) / [Quick Start](#quick-start) / [SDK Integration](#sdk-integration) / [FAQ](#faq)

SanBuff is an on-device AI agent app and rootless multi-account sandbox SDK built on a next-generation Android app container virtualization engine. Its architecture is stealthy by nature: without any extra anti-detection patches, it passes the environment checks that mainstream detector apps and SDKs run against system-service hooking.
In agent design, SanBuff makes full use of the low-level capabilities of its process sandbox. Built-in features — including in-app traffic capture — greatly improve the agent's execution efficiency and broaden what it can do, achieving results that ordinary on-device agents cannot reach even in principle.
SanBuff also spoofs device fingerprints in both the app process and the WebView process, forming a highly self-consistent fingerprint spoofing system.

Highlights: **Android app virtualization / process sandbox / rootless multi-account (app cloning)**, per-app data isolation, virtual devices with consistent **device & WebView fingerprints**, **anti-detection / environment-check resistance**, companion traffic-capture plugin with SSL pinning bypass, **AI Agent / MCP / RPA skills**, Frida / hook debugging, location spoofing and per-device IP proxy, plus a PC workbench and remote CLI for device fleets.

**Android compatibility: Android 10–16 supported.**

<p align="center"><img src="docs/home.png" alt="SanBuff Android virtualization sandbox virtual desktop" width="280"></p>

## Sandbox advantages

### 1. Lightweight

SanBuff pursues a minimal architecture and is highly self-contained at the native layer. If you don't need the agent or device-fingerprint features, integrating the SDK and calling `Sdk.initSandbox()` once starts the sandbox (host Manifest component and permission templates are provided in this repository's sample).
After symbol stripping in Release, the SDK AAR is about 2 MB (`libnative.so` about 2.8 MB). This sample adds the WebRTC runtime for remote control, so the final APK is about 8 MB.

### 2. Stealth

SanBuff uses a stealth design that we believe is the first of its kind in the industry: even instruction-level inspection of the ART module finds no trace of a hook.

SanBuff also mimics native internal interactions as closely as possible and entirely avoids actively calling framework methods, so no anomaly shows up in the call stack — neither in the app's main process nor in service subprocesses.

Combined with a stealthy seccomp-BPF design, SanBuff naturally avoids many key checks.

In real-world testing we have progressively added dozens of anti-detection measures — soinfo in-memory field spoofing, log buffer filtering and interception, UID spoofing for isolated processes, and more.

Today it runs large apps such as TikTok and WhatsApp normally, and passes the environment checks of mainstream detector tools such as Momo, Hunter and Ruru.

<p align="center">
  <img src="docs/detect-hunter.png" alt="Hunter detection result" width="240">
  &nbsp;&nbsp;
  <img src="docs/detect-momo.png" alt="Momo detection result" width="240">
  &nbsp;&nbsp;
  <img src="docs/detect-ruru.png" alt="Ruru detection result" width="240">
</p>

### 3. Self-consistency

SanBuff automatically matches a device fingerprint based on the phone's OS version and a similar device model (same brand preferred), and uses it as the basis for fingerprint injection. It also brings the WebView renderer — which normally lives in an isolated system process — into the sandbox, further completing fingerprint editing. Combining the two keeps the app's and the WebView's device fingerprints perfectly aligned.

WebView fingerprinting currently supports two modes, JS injection and native hooking. Since native hooks are tightly coupled to the WebView version and WebView updates very frequently, the porting effort would be too large — native hooking is therefore only offered in custom builds with a bundled Chromium module (which also inflates SanBuff's size more than 10x).
<p align="center"><img src="docs/device-profiles.png" alt="Virtual devices" width="300"></p>

### 4. High performance

The sandbox engine virtualizes the environment by intercepting and taking over system services; no subsystem is created. Its own memory and CPU footprint stays small.
The engine supports three APK load-path configurations. With the native install path, launch speed is essentially identical to native; with a virtual "real" path, it catches up once the system has finished OAT compilation.
Loading from a virtual "fake" path gives up OAT/VDEX loading, but spoofs the APK path throughout the process's lifetime, greatly improving anti-detection.

## Architecture

Three layers: application → process sandbox (capability / technology) → real Android system.

```mermaid
flowchart TB
  subgraph APP["① Application"]
    direction LR
    A1["AI Agent<br/>Commands · Skills · Memory · MCP"]
    A2["Multi-device fingerprint<br/>Build / GPU / CPU · Location · Proxy"]
    A3["App debugging<br/>hook · input simulation · automation"]
    A4["App auditing<br/>permissions · geofencing"]
  end

  subgraph SANDBOX["② Process sandbox"]
    direction TB
    subgraph CAP["Capability layer"]
      direction LR
      C1["Data isolation"]
      C2["Device modification"]
      C3["Traffic capture"]
      C4["Script execution"]
      C5["WebView takeover"]
      C6["GMS services"]
      C7["Dynamic hook"]
      C8["Remote control"]
    end
    subgraph TECH["Technology layer"]
      direction LR
      T1["System service interception<br/>PMS · AMS · WMS · Location"]
      T2["Path redirection<br/>syscall · PLT"]
      T3["Memory rewriting<br/>property · soinfo"]
      T4["Component hosting<br/>service · provider · receiver"]
      T5["Script interpreters<br/>Lua · JS"]
      T6["Lifecycle & process pool<br/>slot · heartbeat"]
      T7["Environment hardening<br/>maps · SELinux · uid"]
      T8["Communication<br/>WebSocket · shared memory"]
      T9["Built-in debug tools<br/>Frida · Unicorn"]
    end
  end

  subgraph OS["③ Real Android system"]
    direction LR
    O1["system_server<br/>PMS · AMS · ATMS"]
    O2["Binder<br/>servicemanager"]
    O3["ART · linker · libc"]
    O4["Linux kernel<br/>seccomp · procfs · SELinux · uid"]
  end

  APP --> SANDBOX --> OS
```

## Repository layout

- `sdk/sdk.aar`: prebuilt engine SDK (Release, symbols stripped; contains `classes.jar`, SDK resources, agent frontend assets, and arm64 native libs `libnative.so`, `libnative_aux.so`, `libvhost.so`, `libc++_shared.so`)
- `sdk/arm64-v8a/libjingle_peerconnection_so.so`: WebRTC runtime library (not packed into the AAR)
- `src/com/sanbuff/vdesk/`: sample host app source (`ui/plugin/rtc/media/rental/agent/app/cloud/diagnostic` packages)
- `plugins/`: plugin SDK (`plugins/sdk/`, including `vdesk_plugin.h` and examples) and sample plugins: `capstone`, `device_proxy`, `dex`, `ecj`, `frida`, `location_target`, `unicorn`
- `dsh-sanbuff/`: DeepSeek Harness (web profile) remote-debug plugin (account login, device list, phone command execution, DSH web gateway, WebRTC reverse tunnel)
- `third_party/`: third-party dependencies (WebRTC interface jar, Paho MQTT, ECJ, smali, etc.)
- `assets/`, `res/`, `AndroidManifest.xml`, `Makefile`, `tools/`: sample host resources and build scripts

> `capture` (traffic capture), `dsh` (remote control), and `editor` (AI editing) plugins are currently distributed separately and are not included in this repository; contact the author if needed.

## SanBuff vs. traditional approaches

| Capability | SanBuff | Classic VirtualApp-based sandboxes | Xposed / LSPosed modules |
| --- | --- | --- | --- |
| No root / no Xposed required | ✅ Native embedded engine | ✅ (some forks need customization) | ❌ Usually requires root or framework |
| Three APK load paths (native / virtual real / virtual fake, switchable) | ✅ Choose per app for startup speed and path spoofing | Usually fixed; requires source changes | ❌ No path virtualization |
| Target APK needs no repacking or re-signing | ✅ Import and run directly | ✅ Generally supported | Module injection / repacking sometimes needed |
| Device & WebView fingerprint alignment | ✅ Built-in on both sides | Needs custom work | Depends on modules |
| Multi-virtual-device isolation (data / fingerprint / location / proxy) | ✅ Each virtual device isolated | Mostly data isolation; fingerprint/proxy DIY | ❌ System-wide, no per-device isolation |
| WebView renderer brought into the sandbox | ✅ Built-in | Usually not handled | Depends on modules |
| Anti-detection / environment checks | ✅ Dozens of built-in measures; passes Momo / Hunter / Ruru | Needs custom patches | Easily detected |
| Plugin system (native / Java / Lua, with settings UI, per-app enable) | ✅ Native support | Needs custom extension | Module ecosystem, not an in-sandbox plugin model |
| Traffic capture / SSL pinning bypass | ✅ Companion plugin support | ❌ (DIY integration) | Separate module required |
| Built-in AI Agent / automation skills | ✅ | ❌ | ❌ |
| Remote control / PC workbench / device fleet control | ✅ Companion ecosystem | ❌ Build your own | ❌ Build your own |
| Large-app compatibility (TikTok / WhatsApp / Facebook / Instagram, etc.) | ✅ Verified | Depends on fork maintenance and patches | Depends on module compatibility |
| Android 10–16 support | ✅ | Varies by fork maintenance | Varies by framework version |

> This table is for solution-selection reference only; capabilities of other projects are subject to their official docs.

## AI agent advantages

### 1. Deep low-level capability
Because SanBuff's agent runs inside the app process, it can read/write memory and hook dynamically, giving it inherently deeper information-collection capabilities.
The companion traffic-capture plugin bypasses SSL pinning in most apps and fully supports HTTP/1 and HTTP/2 data collection.

### 2. Extensibility
The project includes a WebView with desktop browser fingerprinting to avoid degraded mobile responses and complete browser tasks more faithfully; it also includes a screen-recording plugin that can be enabled from a virtual desktop icon.
SanBuff supports native, Java and Lua plugins in a pluggable design: install, uninstall, enable/disable, and even write/compile/install plugins from the agent chat page (native compilation not yet supported).
Plugins can provide custom menus and HTML settings UI, hook or read/write memory while an app runs, and override system service interfaces as needed.
SanBuff also supports custom quick menus that can be triggered during normal app use to run token-free automation, such as downloading the current short video in one tap.

<p align="center"><img src="docs/skills-browser.png" alt="skills and the built-in browser" width="300"></p>

### 3. Observable execution
The SanBuff SDK includes a chat UI template supporting over ten data formats (Markdown, code, files, images, tool status, etc.) with streaming output for live agent progress. It also defines full-screen and half-screen modes for target-app views to fit different interactions.
With these, the sample AI assistant page offers three display modes: Normal (full-screen chat, with the target app shown at half size on top when foregrounded), Workbench (browser/target app on top, chat below), and Floating (chat overlays the target app while the agent surfaces app screenshots on demand to stay aware of app state).

<p align="center"><img src="docs/ai-workbench.png" alt="AI assistant Normal / Floating / Workbench display modes" width="840"></p>

### 4. PC interop
Based on the SDK capabilities, the project ships a PC workbench that controls phones remotely through a browser, keeping the browser chat UI consistent with the phone for a uniform, real-time experience.
The PC workbench supports live screen streaming from multiple phones and keeps dozens or even hundreds of phones connected; it supports operating one selected device and broadcasting the same task to hundreds of remote phones.
It also lets desktop LLM clients control phones directly; the companion `dsh` plugin (distributed separately) connects automatically when logged in and lets you control DSH from the phone chat.
The host also embeds an HTTP service for LAN file management and capture data viewing.

<p align="center"><img src="docs/pc-workbench.png" alt="PC workbench" width="720"></p>
<p align="center"><img src="docs/pc-capture.png" alt="PC workbench · phone traffic capture viewer" width="720"></p>

## Use cases

1. **Data isolation**: 10 virtual devices are preset; app data is isolated per device with independent login-state backup and switching.
2. **App testing**: simulate different device models by editing device fingerprints to test across environments.
3. **RPA**: remove dependence on adb commands, simplify scripting with built-in commands, and add custom plugins when needed.
4. **Remote control**: relay commands or scripts through a server to operate apps inside the sandbox remotely.
5. **Reverse engineering**: on non-rooted phones, load frida-gadget for hook analysis and script injection.
6. **Utility tools**: built-in screen recording, file transfer service, and more to improve everyday usage.
7. **Content production**: AI editing plugin covers material download, archiving, analysis, and editing in one flow.
8. **Remote PC**: use the relay server to reverse-control PC-side DSH and operate the PC in chat mode.
9. **Device rental**: rent out chosen virtual devices to remote users to improve idle device utilization.
10. **Task delegation**: publish tasks on the SanBuff platform and delegate to remote Agents.

## Quick start

Requires Android SDK (default `~/android-sdk`; override `SDK` in `Makefile`), `build-tools/34.0.0` and `platforms/android-34`:

```sh
make                         # unpack sdk/sdk.aar and build the sample host: unsigned.apk / vdesk-signed.apk (~8 MB, package com.sanbuff.vdesk)
adb install -r vdesk-signed.apk
```

- `make` automatically generates a debug signing key `debug.keystore`; `make install` / `make run` are also available.
- The prebuilt engine SDK is `sdk/sdk.aar` (produced by `make RELEASE=1 sdk-aar` in the main repository). Native and server sources are not included in this repository — contact the author for rebuilding or secondary development.
- Each sample plugin uses its own `Makefile` / `package.sh`; build dependencies for `dex` and `ecj` are included (`third_party/smali`, `third_party/ecj`).

## SDK integration

1. Add `sdk/sdk.aar`; for RTC also add `third_party/webrtc/classes.jar` and `sdk/arm64-v8a/libjingle_peerconnection_so.so`; for MQTT add `third_party/paho`.
2. Make the host `Application` extend `com.sanbuff.sdk.virtual.VApp` and call these in `onHostMainProcess(ctx)` as needed:
   - `Sdk.initSandbox(ctx, cfg)`: required even for a sandbox-only host; `SandboxConfig.sdkKey` must be a valid VDSK1 license key (do not call before it is available; retry once obtained; see `VDeskApp.ensureSandbox` for an example)
   - `Sdk.initAgent(ctx, agentCfg)`: for AI Agent support; inject ports such as `promptProvider`, `modelClient`, `host`, `appDirectory`, `commandRouter`, `gatewayHandler` (see the `Vdesk*` implementations under `src/com/sanbuff/vdesk/`)
   - `Sdk.initRtc(ctx, rtcCfg)`: when WebRTC / DataChannel tunneling is needed
3. Keep the SDK stub components in the host Manifest (`StubActivity`, `StubService`, `WebViewRendererStub0..3`, `StubActivityAct1..10`, `StubServiceSvc1..10`, `StubReceiverSvc1..10`, `StubReceiverRcv1..10` with their `:stub1/:wvrN/:actstubN/:svcstubN/:rcvstubN` process declarations), the `VDeskLaunchTheme` theme, and the virtualization permission surface; refer directly to this repository's `AndroidManifest.xml`.
4. Licensing: VDSK1 keys are bound to the host package name and signing certificate; basic multi-instance features are free forever — contact the author for commercial licensing and cloud issuance.

## FAQ

**Does SanBuff require root, Xposed or LSPosed?**
No. SanBuff runs as a process sandbox engine on regular non-rooted phones and supports Android 10–16.

**How is it different from VirtualApp / VirtualXposed?**
SanBuff is a modern Android 10–16 virtualization sandbox with built-in device/WebView fingerprint consistency, anti-detection and an AI agent; capabilities such as traffic capture are provided by companion plugins. Classic VirtualApp forks target older Android baselines and require integrating fingerprinting, anti-detection and automation separately.

**Does it pass environment detection such as Momo, Hunter or Ruru?**
Yes. Built-in anti-detection measures pass mainstream detectors including Momo, Hunter and Ruru (see screenshots above).

**Does it support rootless multi-account / app cloning / location spoofing / IP proxy?**
Yes. 10 virtual devices are preset and extensible; each virtual device has isolated app data and can configure its own fingerprint, location and per-device proxy IP.

**Is WebView fingerprinting consistent with the app?**
Yes. SanBuff brings the WebView renderer into the sandbox and supports JS injection and (custom builds) native hooking modes.

**Can it capture traffic and bypass SSL pinning?**
The companion traffic-capture plugin supports bypassing SSL pinning for most apps over HTTP/1 and HTTP/2 (plugin distributed separately).

**How do I build or integrate the SDK?**
Run `make` to build the sample host; the SDK is integrated as `sdk/sdk.aar`. Follow the SDK Integration section above to adapt the Application, Manifest and ports, then call `Sdk.initSandbox()` (VDSK1 license key required). Basic multi-account features are free forever.

## Keywords

Android virtualization / app sandbox / app cloning / multi-account / rootless / data isolation / virtual device / device fingerprint spoofing / WebView fingerprint / anti-detection / environment detection / location spoofing / IP proxy / traffic capture / SSL pinning bypass / automation / RPA / AI agent / MCP / Frida / hook / reverse engineering / Android 10–16

Android 虚拟化 / 安卓沙盒 / 应用多开 / 应用分身 / 免 root 多开 / 数据隔离 / 虚拟设备 / 设备指纹 / WebView 指纹 / 环境检测 / 反检测 / 虚拟定位 / IP 代理 / 抓包 / SSL pinning / 自动化 / RPA / AI Agent / MCP / Frida / Hook / 逆向分析 / Android 10–16

## Notes

- Basic multi-instance (multi-open) features are permanently free; advanced features are customizable.
- The core engine supports secondary development and end-to-end device-and-cloud project customization.
- License: see [LICENSE](LICENSE).
- Follow our WeChat official account 「三言说两语」 for updates; for business cooperation, contact us on WeChat: `sanxiao922`.
- Official website: https://www.sanbuff.com
