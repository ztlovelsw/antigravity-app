# Antigravity Remote — 手机远程操控系统 (Tailscale + Material Design 3)

基于 **Tailscale 加密内网** 的 Antigravity 手机远程操控方案，由 **PC 端 Bridge 服务** 与 **原生 Android Jetpack Compose App (Google Material 3 / Material You 风格)** 两部分组成。

## 核心功能

- **实时流式对话 (Chat)**：通过 WebSocket 实时流式输出 Antigravity 回答、可折叠思考过程、工具执行状态、Markdown 与代码高亮卡片复制，支持随时中止生成。
- **全量模型与策略控制**：在线读取电脑端 `agy models`（Gemini 4 Neon / Carbon / Argon / Hydrogen、Orchestrator、Claude、GPT 等）、切换执行模式（`accept-edits` / `auto` / `plan`）、调节推理强度（`low` ~ `max`）、一键开启 Sandbox 沙箱、修改工具审批策略。
- **Slash `/` 命令与 `@` 文件引用**：内置全部 Antigravity Slash 命令与本机 Skills 快捷面板，支持直接 `@` 引用工作区文件。
- **电脑会话同步 (Sessions)**：直读电脑端 Antigravity 历史对话库（支持关键词搜索、按工作区过滤），点击任意 PC 对话即可在手机上续聊，并查看对话生成的 Artifacts。
- **工作区浏览器、Git Diff 与快捷终端 (Workspace)**：切换受信任工作区、浏览/预览源码并一键 `@` 引用到对话、查看 Git 分支与红绿高亮 Unified Diff、在工作区远程运行快捷终端命令。
- **MCP / Plugins / Skills 控制台 (Control)**：实时启停/新增/删除 MCP 服务器，启停 Plugins 插件，查阅全部用户与内置 Skills 文档，监控 Tailscale 节点在线状态与延迟。
- **Tailscale 零公网暴露 + 扫码配对**：PC Bridge 仅监听 Tailscale 虚拟网卡 (`100.x.x.x`) 与本机回环，内置 Bearer Token 鉴权、6 位动态配对码和离线二维码扫码连接。

---

## 目录结构

```text
D:\Desktop\antigravity-app\
├── start-bridge.bat     # Windows 双击一键启动脚本
├── start-bridge.ps1     # PowerShell 启动脚本
├── pc-bridge\           # Node.js + TypeScript Tailscale Bridge 服务
└── android-app\         # 原生 Android (Kotlin + Jetpack Compose Material 3) 工程
```

---

## 快速开始

### 1. 在电脑端启动 Tailscale Bridge

确保电脑和手机都已登录同一个 Tailscale 账号，直接双击运行 `start-bridge.bat`（或在终端运行 `.\start-bridge.bat` / `.\start-bridge.ps1`）：

```bat
start-bridge.bat
```

启动后终端会打印本机 Tailscale IP（如 `100.64.0.2:18765`）、6 位配对码以及终端二维码；也可以在电脑浏览器打开：

```text
http://127.0.0.1:18765/pair
```

查看 Material 3 风格的大号配对二维码页面。

### 2. 安装并连接 Android App

编译生成的 APK 位于：

```text
android-app\app\build\outputs\apk\debug\app-debug.apk
```

安装到手机后打开 **Antigravity**：
1. 点击 **扫描电脑配对二维码** 直接扫码连接；
2. 或在 **6 位配对码** 标签输入电脑 Tailscale IP（如 `100.64.0.2`）和终端显示的 6 位数字即可完成安全配对。
