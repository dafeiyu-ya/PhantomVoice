<div align="center">

# 幻声AI · PhantomVoice

**简体中文** · [English](./README_EN.md)

**零 Hook · 支持免 Root（Shizuku）与 Root（KernelSU）的 Android 实时 AI 变声与双向同传翻译应用**

[![Release](https://img.shields.io/github/v/release/dafeiyu-ya/PhantomVoice?color=C85A32&style=flat-square)](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/License-GPL--3.0-4A7856?style=flat-square)](./LICENSE)
[![Android](https://img.shields.io/badge/Android-14%2B-B37B2C?style=flat-square)](https://developer.android.com)
[![Backend](https://img.shields.io/badge/Backend-Shizuku%20%7C%20KernelSU-1F1C18?style=flat-square)](#快速上手)

[下载最新版](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest) · [界面预览](#界面预览) · [功能亮点](#功能亮点) · [快速上手](#快速上手) · [系统架构](./ARCHITECTURE.md) · [开源协议](#开源协议与联系)

</div>

---

## 简介

**幻声AI（PhantomVoice）** 是一款不注入、不修改任何目标应用的 Android 实时 AI 变声与双向同声传译工具。只需勾选白名单应用（微信、QQ、Telegram、Discord、国际服游戏等），即可在连麦、语音通话或发送语音条时实时变声或双向翻译，停止后自动清理还原、零残留。

---

## 界面预览

### App 主界面（暖纸极简编辑风）

<table align="center">
  <tr>
    <td align="center"><img src="./docs/screenshots/app-console.jpg" width="230" alt="声控工作台" /><br /><sub><b>声控工作台</b> · 三场景切换与 AI 声线</sub></td>
    <td align="center"><img src="./docs/screenshots/app-whitelist.jpg" width="230" alt="目标应用白名单" /><br /><sub><b>目标应用白名单</b> · 零 Hook 精准隔离</sub></td>
    <td align="center"><img src="./docs/screenshots/app-settings.jpg" width="230" alt="双后端与浮窗设置" /><br /><sub><b>双后端与浮窗设置</b> · Root / Shizuku 热切</sub></td>
  </tr>
</table>

### 波浪悬浮球（单波浪云展开）

<table align="center">
  <tr>
    <td align="center"><img src="./docs/screenshots/orb-realtime.jpg" width="245" alt="悬浮球实时对话与音色抽屉" /><br /><sub><b>实时对话</b> · 69 款豆包 3.0 音色抽屉</sub></td>
    <td align="center"><img src="./docs/screenshots/orb-translate.jpg" width="245" alt="悬浮球双向实时翻译与语种抽屉" /><br /><sub><b>双向同传</b> · 独立语种抽屉与快捷互换</sub></td>
    <td align="center"><img src="./docs/screenshots/orb-record.jpg" width="245" alt="悬浮球录音发送与文字合成" /><br /><sub><b>录音发送</b> · 预录 / 文字合成一键直达</sub></td>
  </tr>
</table>

---

## 功能亮点

### 1. 三大核心使用场景

| 场景模式 | 适用场景 | 体验亮点 |
| :--- | :--- | :--- |
| **实时对话**（默认） | 游戏开黑、语音通话 | 边说边变低延迟注入，支持「AI 变声 / 原声透传 / 闭麦静音」随时一键切换 |
| **实时翻译** | 国际服联机、跨语种语音交流 | 双引擎自由切换：**方舟翻译 + 69 款 3.0 声线**（中英流式自动识别，日/韩/俄等 12 语种支持定向识别），或 **同声传译 2.0**（原声复刻直接说外语）；开启「听对方」后默认无损保留原声与游戏脚步声并展示双语悬浮字幕，佩戴耳机还可一键开启「**翻译对方声音**」（硬件级静音已选下行轨原声并流式播报译文，默认不静音 `USAGE_GAME` 游戏音效，悬浮字幕可独立关闭，支持 4 轨自由多选） |
| **录音发送** | 微信 / QQ / TG 语音条 | 支持提前预录或**文字直转语音**（含 `[轻笑]` `[叹气]` `[耳语]` `[开心]` `[委屈]` `[惊讶]` 情感标签快插），并支持开启「**变声翻译**」（自动识别源语经方舟译为 14 国外语再以当前 3.0 声线合成，主屏与悬浮球均可一键切换）；目标应用点按录音时自动灌入，支持耳返监听与播完轻震提示松手 |

### 2. 零 Hook · 免 Root / Root 双模式
- **不改目标应用**：无需 Xposed / LSPosed / Zygisk / Frida，系统分区全程只读，仅作用于白名单内选中的应用。
- **灵活授权**：支持 **Shizuku 免 Root** 与 **KernelSU Root** 双模式切换，基于标准 Android 14–17 系统音频路由接口构建（已在 OnePlus / ColorOS、Google Pixel 实机验证，不同深度魔改 ROM 可能存在兼容性差异）。
- **声学防回声保护**：实时对话与翻译模式下自动检测耳机连接状态，外放时自动禁止开启实时耳返，避免回声啸叫。

### 3. 丰富声线与自定义复刻
- 内置 **69 款豆包 3.0 音色**（女声、男声、趣味方言、英语外语，默认「团子」），支持在线试听。
- 支持添加并永久保存**自定义 3.0 音色 / 声音复刻**，切换内置音色绝不丢失。

### 4. 暖纸美学、灵动波浪悬浮球与 Android 16+ 实况通知
- 暖棉纸肌理与陶土橙编辑风界面，手势下滑收起抽屉，内置 4 章使用手册；悬浮双语字幕条自适应横竖屏宽度，锁定态自动收起顶栏更省空间。
- 5 瓣呼吸自转波浪悬浮球采用二阶物理弹簧融合展开为一体波浪云面板，横竖屏自适应方向与高度，任意时刻一拖即走、松手惯性贴边；设置页支持开关「**贴边液态吸附**」「**点击展开音效**」与长按贴边微标隐藏。
- **Android 16+ 原生实况通知（Live Updates）**：遵循 AOSP 标准 Promoted Ongoing API（零厂商私有 SDK），在状态栏胶囊实时呈现声道、翻译语种及录音灌入进度，并支持一键静音、预录与停止。

### 5. 本地 MCP 语音联动（可选）
- 内置仅监听本机的 MCP 服务（默认关闭，开启需强 Token 鉴权），可接入本地 AI 助手实现语音启停变声、换音色、切翻译与合成试听。

---

## 快速上手

1. **下载安装**：前往 [Releases](https://github.com/dafeiyu-ya/PhantomVoice/releases/latest) 下载最新 `PhantomVoice-v*-release.apk` 安装（要求 **Android 14+**，`arm64-v8a`）。
2. **选择授权方式（二选一）**：
   - **免 Root（推荐）**：安装并通过无线调试启动 [Shizuku](https://shizuku.rikka.app/)，在幻声AI「设置 → 01」切换为 Shizuku 并授权；
   - **Root（KernelSU）**：在 KernelSU 管理器中授予本应用超级用户权限。
3. **填入语音密钥**：进入「设置 → 03 豆包语音服务」填入火山引擎 `X-Api-Key`（需开通豆包流式 ASR 与 Seed TTS 3.0）并点击试听确认连通；使用实时翻译时按需在「04 翻译引擎」配置方舟或同声传译 2.0 密钥。
4. **勾选应用并启动**：在「应用」页勾选需要生效的目标 App，回到「声控」首页点击启动，切至目标应用后会自动出现波浪悬浮球。

---

## 开发者与技术文档

- 想了解零 Hook 双后端音频桥、IPC 通道、双向实时翻译数据流、三层悬浮球架构与 MCP 安全边界，请阅读完整架构文档：**[ARCHITECTURE.md](./ARCHITECTURE.md)**。
- 从源码构建（需 **JDK 21**、**Gradle 9.x** 与 **Android SDK 37.2**，在项目根目录 `local.properties` 指定 `sdk.dir`；无签名 keystore 时可先构建 `:app:assembleDebug`）：
  ```bash
  gradle :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
  ```

---

## 隐私与免责声明

- **严格隔离**：系统核心进程、本应用自身及运营商蜂窝电话均被硬隔离，来电或外呼时自动退让释放。
- **隐私保护**：所有 API Key 仅保存于应用私有目录并禁用云端备份，语音流直连官方服务接口，无第三方中转。
- **免责声明**：本项目仅供个人技术研究、无障碍辅助、跨语种交流与合法娱乐场景使用，请严格遵守当地法律法规与各平台服务条款。

---

## 致谢

- **[Shizuku](https://github.com/RikkaApps/Shizuku)** — 为本项目免 Root 音频桥提供优雅稳定的系统 API 调用能力。
- **[KernelSU](https://github.com/tiann/KernelSU)** — 为 Root 模式提供安全可控的内核级权限边界。

---

## 开源协议与联系

- **开源协议**：[GNU General Public License v3.0 (GPL-3.0)](./LICENSE)
- **项目仓库**：[github.com/dafeiyu-ya/PhantomVoice](https://github.com/dafeiyu-ya/PhantomVoice)
- **联系邮箱**：[dafeiyu.ai@gmail.com](mailto:dafeiyu.ai@gmail.com)
