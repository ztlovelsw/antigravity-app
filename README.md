# Antigravity Remote — 手机远程操控系统 (Tailscale + Cloudflared + Material Design 3)

基于 **Tailscale 加密内网** 与 **Cloudflared 安全隧道** 双通讯通道的 Antigravity 手机远程操控方案，由 **PC 端 Bridge 服务** 与 **原生 Android Jetpack Compose App (Google Material 3 / Material You 风格)** 两部分组成。

## 核心功能

- **双通讯通道支持 (Tailscale + Cloudflared)**：
  - **Tailscale 加密内网（支持内嵌 / 独立 App 双模式）**：PC Bridge 绑定 Tailscale 虚拟网卡 (`100.x.x.x`) 与本机回环，内网 P2P 低延迟直连。Android 端支持用户自由切换 **独立 Tailscale App**（走系统路由）或 **App 内嵌 Tailscale**（基于用户态 `tsnet`，无需安装独立 Tailscale App、不占用系统 VPN 槽位，可与 Clash 等其他代理共存，支持浏览器 OAuth 登录、Auth Key 与自定义 Headscale Control URL）。
  - **Cloudflared 隧道通道**：内置 Quick Tunnel（免账号零配置生成 `https://*.trycloudflare.com`）、Named Tunnel（Cloudflare Zero Trust Token 固定域名）与外部隧道模式，自动保活 WebSocket (`wss://`)，并在 UDP/QUIC 受限网络下自动回退 HTTP/2。
  - **双通道自动优选与随时切换**：手机端支持 `自动`（内网优先 / 公网自动回退）、`Tailscale`、`Cloudflared` 通道一键切换。
- **实时流式对话 (Chat)**：通过 WebSocket 实时流式输出 Antigravity 回答、可折叠思考过程、工具执行状态、Markdown 与代码高亮卡片复制，支持随时中止生成。
- **全量模型与策略控制**：在线读取电脑端 `agy models`（Gemini 4 Neon / Carbon / Argon / Hydrogen、Orchestrator、Claude、GPT 等）、切换执行模式（`accept-edits` / `auto` / `plan`）、调节推理强度（`low` ~ `max`）、一键开启 Sandbox 沙箱、修改工具审批策略。
- **Slash `/` 命令与 `@` 文件引用**：内置全部 Antigravity Slash 命令与本机 Skills 快捷面板，支持直接 `@` 引用工作区文件。
- **电脑会话同步 (Sessions)**：直读电脑端 Antigravity 历史对话库（支持关键词搜索、按工作区过滤），点击任意 PC 对话即可在手机上续聊，并查看对话生成的 Artifacts。
- **工作区浏览器、Git Diff 与快捷终端 (Workspace)**：切换受信任工作区、浏览/预览源码并一键 `@` 引用到对话、查看 Git 分支与红绿高亮 Unified Diff、在工作区远程运行快捷终端命令。
- **MCP / Plugins / Skills 控制台 (Control)**：实时启停/新增/删除 MCP 服务器，启停 Plugins 插件，查阅全部用户与内置 Skills 文档，监控 Tailscale 节点与 Cloudflared 隧道运行状态。
- **安全鉴权与防暴露保护**：内置 Bearer Token 鉴权、防暴力破解限流的 6 位动态配对码、以及严格限制仅本机直连的 `/pair` 控制台（自动拒绝经由 Cloudflare 等代理转发的 `/pair` 访问）。

---

## 目录结构

```text
D:\Desktop\antigravity-app\
├── AntigravityBridge.exe   # Windows 桌面可视化控制台（推荐双击启动）
├── start-bridge.bat        # Windows 命令行双击启动脚本
├── start-bridge.ps1        # PowerShell 启动脚本
├── start-cloudflared.bat   # 一键启用 Cloudflared 隧道启动脚本
├── start-cloudflared.ps1   # PowerShell 启用 Cloudflared 隧道启动脚本
├── pc-bridge\              # Node.js + TypeScript Bridge 服务与 desktop\ 桌面端源码
├── tailscale-core\         # Go tsnet 内嵌 Tailscale 核心库（gomobile 编译为 Android .aar）
└── android-app\            # 原生 Android (Kotlin + Jetpack Compose Material 3) 工程
```

---

## 快速开始

### 1. 在电脑端启动 Bridge

- **方式 A（推荐 · 桌面可视化控制台 EXE）**：
  直接双击运行根目录的 `AntigravityBridge.exe`，内置无黑窗后台托管、系统托盘驻留、配对二维码与 6 位配对码、Cloudflared 隧道一键启停/安装、Tailscale 节点查看、安全策略开关、已配对设备管理、实时日志与深浅主题切换。
  如需重新构建 EXE：
  ```powershell
  cd pc-bridge
  npm run build:exe
  ```
- **方式 B（命令行仅 Tailscale / 本机启动，可在 `/pair` 页面随时开启 Cloudflared）**：
  ```bat
  start-bridge.bat
  ```
- **方式 C（命令行启动时直接开启 Cloudflared 隧道）**：
  ```bat
  start-cloudflared.bat
  ```
  或使用固定域名 Named Tunnel Token：
  ```powershell
  .\start-bridge.ps1 --cloudflared-token="<YOUR_TUNNEL_TOKEN>" --cloudflared-url="https://agy.yourdomain.com"
  ```

如电脑尚未安装 `cloudflared`，可运行：
```powershell
cd pc-bridge
npm run cloudflared:install
```
或在电脑浏览器打开本机控制台：
```text
http://127.0.0.1:18765/pair
```
在页面中一键下载安装 `cloudflared`、开启/停止隧道、切换 Quick / Token / 外部隧道模式、查看配对二维码与 6 位配对码。

### 2. 编译与安装 Android App

本地编译前先构建内嵌 Tailscale (`tsnet`) 原生库（需要 Go 与 Android NDK）：

```powershell
.\tailscale-core\build-aar.ps1
cd android-app
.\gradlew.bat :app:assembleDebug
```

编译生成的 APK 位于：

```text
android-app\app\build\outputs\apk\debug\app-debug.apk
```

安装到手机后打开 **Antigravity**：
1. 在连接页或设置页的 **Tailscale 运行方式** 中可自由选择 **独立 Tailscale App**（走系统路由）或 **内嵌 Tailscale**（无需安装官方 Tailscale App、不占用系统 VPN，支持浏览器授权登录、Auth Key 与 Headscale）；
2. 点击 **扫描电脑配对二维码** 直接扫码连接（支持 Tailscale、Cloudflared 或双通道二维码），或在 **手动配对** 输入地址与 6 位配对码（或 Auth Token）完成安全配对。
