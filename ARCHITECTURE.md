<div align="center">

# 幻声AI（PhantomVoice）系统架构文档

**简体中文** · [English](./ARCHITECTURE_EN.md) · [返回 README](./README.md)

</div>

> 本文档严格对应 **v2.4.10** 最新代码实现，面向希望理解零 Hook 双独立 AudioPolicy 音频桥、双后端 IPC、双向实时翻译与录音变声翻译链路、Android 16+ 原生实况通知、三层悬浮球架构与本地 MCP 服务的开发者。

---

## 1. 模块分层与包结构

整个项目为单模块 Android 应用（Kotlin + Jetpack Compose + Kotlin Coroutines，`minSdk 34` / `compileSdk 37 (minorApiLevel 2)` / `targetSdk 37`，支持 Android 14–17，`arm64-v8a`），按职责清晰划分为 9 个包：

```text
com.phantomvoice.app
├── MainActivity.kt / PhantomVoiceApp.kt       # 宿主入口、进程单例 SettingsStore、Edge-to-Edge 与权限请求
├── bridge/                                    # 零 Hook AudioPolicy 双后端音频桥与 IPC
│   ├── AudioBridgeHost.kt                     # 宿主管控：拉起/守护/注销 Root 或 Shizuku 子进程
│   ├── AudioBridgeChildMain.kt                # 独立受控子进程入口（uid=1000 / uid=2000）
│   ├── AudioBridgeProtocol.kt                 # 二进制帧头协议（魔数、令牌、上下行音频与遥测）
│   ├── ShizukuBridgeHelper.kt                 # Shizuku 安装/运行/授权状态查询与引导
│   └── PcmResampler.kt                        # 16k/24k ↔ 48kHz 线性插值重采样与下抽取
├── engine/                                    # 音频处理核心流水线与声学安全保护
│   ├── VoiceChangerPipeline.kt                # 三场景状态机（实时对话 / 实时翻译 / 录音发送）
│   ├── RemoteTranslationPipeline.kt           # 白名单下行内录 → 外语实时翻译 → 悬浮双语字幕 / 耳机译文播报
│   ├── HostMicCapture.kt                      # Root 模式宿主物理麦克风 16kHz 采集
│   ├── LocalAudioPlayers.kt                   # SmoothPreviewPlayer（试听）与 LocalMonitorPlayer（耳返）
│   └── HeadsetAudioGuard.kt                   # 耳机连接感知与外放防回声硬保护
├── doubao/                                    # 火山引擎豆包语音底层流式协议
│   ├── DoubaoCodecs.kt                        # 二进制帧编解码（BigModel ASR / Seed TTS 3.0）
│   └── DoubaoStreamingClients.kt              # 流式 ASR、TTS 3.0 持久连接池与增量分句发射器
├── translation/                               # 双向翻译双引擎解耦层
│   ├── TranslationModels.kt                   # 语种规范化、双向语种对解析与统一接口模型
│   ├── VolcArkTranslationEngine.kt            # 引擎 A：火山方舟 doubao-seed-translation（并行预取保序）
│   └── VolcLiveInterpret2Engine.kt            # 引擎 B：豆包同声传译 2.0（纯 Protobuf WebSocket 原声复刻）
├── service/                                   # 前台编排服务、实况通知与状态总线
│   ├── VoiceChangerService.kt                 # 主前台服务：统筹音频桥、流水线、浮窗与来电退让
│   ├── LiveUpdateNotificationHelper.kt        # Android 16+ 标准 AOSP 实况通知（Promoted Ongoing / ProgressStyle）
│   ├── PhantomRuntimeHub.kt                   # 跨界面/服务单向响应状态快照（RuntimeSnapshot + withSettings 投影）
│   └── StartPreflightGuard.kt                 # 启动前白名单 / 密钥 / Shizuku / Root 预检（UI / Service / MCP 共享 SSOT）
├── overlay/                                   # 独立 WindowManager 悬浮交互层
│   ├── FloatingOverlayController.kt           # 三层解耦波浪悬浮球（微标窗 / 面板窗 / 固定圆球窗 + 可选展开音效）
│   ├── SubtitleOverlayController.kt           # 自适应紧凑点击穿透暖纸双语悬浮字幕条（支持解锁拖动定位）
│   └── OverlayTextInputActivity.kt            # 暖纸多行文字合成浮卡（实时同步翻译态 + 3.0 情感标签快插）
├── mcp/                                       # 本地回环 MCP 服务（AI Agent 语音联动）
│   ├── McpServerService.kt                    # 独立轻量待命服务与可选 1px 透明防冻结锚点
│   ├── LocalMcpHttpServer.kt                  # 纯标准库 127.0.0.1 HTTP 服务端 + 常量时间 Token 校验
│   ├── McpProtocolRouter.kt                   # JSON-RPC 2.0 / Streamable HTTP 协议路由
│   ├── PhantomMcpToolExecutor.kt              # 7 个业务工具执行与硬隔离校验
│   ├── McpRuntimeHub.kt                       # MCP 运行状态快照
│   └── McpEngineLaunchActivity.kt             # 后台 MCP 唤醒前台服务的受控透明跳板
├── data/                                      # 持久化配置、状态收敛、音色库与白名单数据
│   ├── PhantomSettings.kt                     # kotlinx.serialization 不可变配置模型
│   ├── SettingsStore.kt                       # DataStore 持久化与参数边界清洗（PhantomVoiceApp 进程共享）
│   ├── SettingsTransitions.kt                 # 纯 Kotlin 状态转换 SSOT（场景归位 / 听对方防空烧 / 降级恢复）
│   ├── JsonSafeExt.kt                         # Android org.json null 安全取值扩展（避免字面量 "null" 污染）
│   ├── DoubaoVoicePresets.kt                  # 69 款内置豆包 3.0 音色与自定义声音复刻管理
│   └── AppWhitelistProvider.kt                # 第三方白名单扫描、系统硬隔离过滤与图标缓存
└── ui/                                        # Warm Minimalism 暖纸编辑风 Compose 界面
    ├── MainScreen.kt                          # 三页保活主框架（声控 / 应用 / 设置）与报头底栏
    ├── TargetAppsTab.kt                       # 应用白名单搜索与三分组连续棉纸卡片
    ├── SettingsTab.kt                         # 01–07 分章设置、诊断与开源联系入口
    ├── ManualScreen.kt                        # 内置 4 章可滑动使用手册与原理图解
    ├── VoicePickerSheet.kt                    # 音色抽屉、自定义 3.0 音色编辑器与内嵌试听
    ├── RemoteListenSheet.kt                   # 听对方下行监听配置抽屉
    ├── LanguagePickerSheet.kt                 # 5 类语种独立选择抽屉（含录音变声翻译目标语种与开关）
    ├── EditorialBottomSheet.kt                # 统一物理跟手下滑关闭暖纸抽屉容器
    ├── PhantomDesignTokens.kt                 # 色板、触控反馈与暖纸组件规范
    └── PhantomViewModel.kt                    # UI 状态编排、预检、试听与连通性测试
```

---

## 2. 零 Hook 双后端音频桥（`bridge/`）

### 2.1 核心路由原理
幻声AI 不向目标进程注入任何代码，而是利用 Android 系统原生 `AudioPolicy` 注册两条严格受控的 `r_submix` 动态混音轨：

1. **独立上行虚拟麦克风 `AudioPolicy`（Mix 1：`MIX_ROLE_INJECTOR` + `ROUTE_FLAG_LOOP_BACK`）**：
   - 规则限定 `RULE_MATCH_UID` 仅匹配用户勾选的第三方应用 UID（硬排除 `< 10000` 系统进程、本应用与隔离应用）；
   - 整桥生命周期内只注册一次、不因切换场景或开关译文播报而注销，避免通话中切场景打断上行虚拟麦；
   - 当目标 App 打开麦克风录音时，系统 AudioFlinger 自动将其输入路由到本虚拟轨，子进程持续将合成的 48kHz 立体声 PCM16（空闲期输出 -78 dBFS 舒适底噪）注入其中。
2. **独立下行白名单播放内录 `AudioPolicy`（Mix 2：`MIX_ROLE_PLAYERS`，`LOOP_BACK_AND_RENDER` / `LOOP_BACK` 双态原地热切换）**：
   - 仅在「实时翻译」且开启「听对方」时激活采音线程；
   - 默认纯字幕模式以 `ROUTE_FLAG_LOOP_BACK_AND_RENDER` 只读捕获白名单目标应用所选下行音轨（默认通话 / 媒体 / 未分类 3 轨，主动排除 `USAGE_GAME` 游戏音效轨），100% 保留对方原声与游戏脚步声无损直出，同传 2.0 走 `s2t`、方舟纯文字转译（零下行 TTS 费用）；
   - 佩戴耳机开启「翻译对方声音」或变更 4 条下行拾音轨时，宿主经 `TYPE_RECONFIG_REMOTE_POLICY` 帧指令子进程原地热更新独立 Mix 2（零触碰 Mix 1 上行虚拟麦）：已选轨切为 `ROUTE_FLAG_LOOP_BACK` 硬件级彻底静音原声（未勾选的 `USAGE_GAME` 游戏音效依然无损直出），同传 2.0 自动切换 `s2s`（字幕实时逐字、音频按有界整句 + 2.4s 高水位平滑切流式并 160ms 切片播报，兼顾不卡顿与长句低延迟）、方舟复用当前 3.0 音色经独立下行连接池（开口预热 + 450ms 起播防抖）直出耳机，悬浮字幕可独立关闭，拔掉耳机 0ms 清缓冲并自动恢复原声与悬浮字幕防空烧。
3. **系统事件感知、真实就绪与自动退让**：
   - 子进程仅在注入轨与必要物理麦就绪后才上报 `state="running"`，宿主同步使用取消安全的资源交接（防启动途中取消泄漏孤儿进程）；
   - 通过 `AudioRecordingCallback` 实时感知白名单目标应用开录/停录及同时开麦数量（驱动「录音发送」自动灌注、提前松手即时中止与多目标同时开麦防串台）；
   - 通过 `TelephonyCallback` + `AudioManager.mode` 轮询与子进程 250ms 守护联合监测蜂窝通话（`MODE_IN_CALL` / `MODE_RINGTONE`），来电或外呼立即递增启动代次、注销 `AudioPolicy` 退让释放，挂断后按用户期望状态自动恢复。
4. **并发录音放行**：
   - 双后端统一使用 AOSP 标准 `AudioSystem.setA11yServicesUids` 临时放行并发录音（OPLUS Root 机型额外叠加 ColorOS 双保险），并在子进程退出时按系统无障碍列表还原。

### 2.2 Root vs Shizuku 双通道对比

```mermaid
flowchart LR
    subgraph Host["幻声AI 主进程 (App UID)"]
        SVC["VoiceChangerService"]
        HOST["AudioBridgeHost"]
        MIC["HostMicCapture\n(Root 模式)"]
    end

    subgraph ChildRoot["Root 子进程 (uid=1000 / KernelSU)"]
        CR["AudioBridgeChildMain\n抽象命名空间 LocalSocket\nSO_PEERCRED + 24B Token"]
    end

    subgraph ChildShizuku["Shizuku 子进程 (uid=2000 / shell)"]
        CS["AudioBridgeChildMain\n匿名 stdio 管道\n魔数同步 + 24B Token\n子进程侧直接采麦"]
    end

    SVC --> HOST
    MIC --> HOST
    HOST -- "Root 模式" --> CR
    HOST -- "Shizuku 模式" --> CS
    CR --> AP["Android AudioFlinger\nAudioPolicy + r_submix"]
    CS --> AP
```

- **Root（KernelSU）通道**：通过 `su --ksu-no-new-privs` 拉起 `uid=1000` 受控子进程，双方通过抽象命名空间 `LocalSocket` 建立双向帧通道（校验 `SO_PEERCRED` 与每次随机生成的 24 字节令牌）。
- **Shizuku（免 Root）通道**：通过 `Shizuku.newProcess` 以 `com.android.shell`（`uid=2000`）拉起同一份 `AudioBridgeChildMain`，改用进程私有匿名 `stdin/stdout` 管道传输二进制协议帧（自动魔数同步 + 24 字节令牌），并在子进程侧直接采集物理麦克风回传宿主，完全规避非 Root `u:r:shell:s0` SELinux Socket 限制；同时针对 Android 16/17 提供显式 `Context` 建轨回退。

---

## 3. 语音变声与双向实时翻译数据流（`engine/` + `doubao/` + `translation/`）

### 3.1 上行链路：我说给对方

```mermaid
flowchart TD
    M["物理麦克风 16kHz MONO PCM16"] --> VAD["VoiceChangerPipeline\n双门限迟滞 VAD + 400ms 开口预卷 + 外放回声门控"]
    VAD -->|"原声透传"| INJ["AudioBridgeHost\n24k/16k → 48kHz 注入"]
    VAD -->|"闭麦静音"| SIL["静音 / 舒适底噪"]
    VAD -->|"实时对话 / 录音发送（含可选变声翻译）"| ASR["豆包流式 ASR\nBigModel Async"]
    ASR --> SPLIT["增量分句发射器 / 预录可选方舟翻译\nIncrementalClauseEmitter / VolcArk"]
    SPLIT --> TTS["豆包 TTS 3.0 持久连接池\n69 款内置 + 自定义复刻"]

    VAD -->|"实时翻译 · 引擎 A（方舟）"| ASR2["豆包 ASR（中英流式 / 多语句级路由）"]
    ASR2 --> ARK["VolcArkTranslationEngine\n并行预取保序翻译"]
    ARK --> TTS

    VAD -->|"实时翻译 · 引擎 B（同传 2.0）"| AST["VolcLiveInterpret2Engine\n纯 Protobuf 端到端语音同传\n支持 auto→zh/en 与 Float32→PCM16"]

    TTS --> PACE["450ms 防断粮起播 / 同传 2.4s 高水位整句直出 + 硬件时钟直驱（≤2.5s 护栏）"]
    AST --> PACE
    PACE --> INJ
    PACE -. "可选（耳机硬保护）" .-> MON["LocalMonitorPlayer\n低延迟耳返"]
```

### 3.2 下行链路：听对方说给我

```mermaid
flowchart LR
    APP["白名单目标 App 下行播放音频"] --> CAP["AudioPolicy MIX_ROLE_PLAYERS（4 轨可配）\n字幕模式: LOOP_BACK_AND_RENDER（留原声）\n译文语音: LOOP_BACK（彻底静音已选轨）"]
    CAP -->|"48k → 16kHz 回传"| REM["RemoteTranslationPipeline"]
    REM -->|"引擎 A：方舟"| R1["豆包 ASR（中英流式 / 非中英多语路由）\n→ 方舟翻译（纯字幕 / 独立 3.0 TTS 异步译文播报）"]
    REM -->|"引擎 B：同传 2.0"| R2["同声传译 2.0\n纯字幕 s2t / 译文语音 s2s"]
    R1 --> SUB["SubtitleOverlayController\n点击穿透双语字幕条（可独立关闭）"]
    R2 --> SUB
    R1 -. "翻译对方声音（耳机硬保护）" .-> EAR["LocalMonitorPlayer\n流式译文语音直出耳机"]
    R2 -. "翻译对方声音（耳机硬保护）" .-> EAR
```

### 3.3 声学安全保护与并发事务保障
- **实际音轨路由硬保护（`HeadsetAudioGuard` + `LocalMonitorPlayer`）**：实时对话与实时翻译场景仅在检测到耳机输出时允许开启耳返；`LocalMonitorPlayer` 使用块级代次队列（`TaggedAudioChunk`）与非阻塞静音保活，彻底杜绝 `flush()` 并发死锁、残留旧块写出或新首块被吞；挂载 `AudioRouting.OnRoutingChangedListener` 实时校验 `AudioTrack.routedDevice`，一旦实际路由回落到内置扬声器/听筒立即熔断清缓存并回写状态；耳机拔出经 800ms 防抖确认后自动强制关闭耳返并同步持久化。
- **录音发送事务一致性与变声翻译**：新录制或文字合成请求在本地校验前先同步撤销旧稿 `READY` 自动待发资格；识别链路通过 `AsrEndReason` 严格校验收到服务端 `isFinal` 终包后才允许自动转正待发；开启「变声翻译」时，预录识别文本与文字合成均经 `VolcArkTranslationEngine` 自动识别源语译为独立目标语种（`recordTargetLang`）后交由当前 3.0 声线合成，同时保留原译双语状态；所有提交、清空、再备与目标应用录音回调均在 `stagedLock` 与 `activeStagedOwnerSeq` 事务边界内原子校验，严禁已自然灌完片段在并发停录时复活回 `READY`。
- **双向翻译同代保序与多语种协议**：12 个非中英语种在 `bigmodel_nostream` 首包显式携带官方 `audio.language`；上下行管线均具备同配置代次 `turnSeq` 有界保序门控（默认 `1800ms` 上限），防止网络抖动导致倒序播报或原译字幕错配；切换方舟语种时立即取消在途 OkHttp 请求，避免旧请求阻塞新句；悬浮字幕按真实字幕事件序号驱动 10s 自动淡出，新错误优先显示不被旧译文遮挡。
- **录音发送外放耳返**：灌注音频直接走 `r_submix` 虚拟轨且严格隔离真实麦克风透传，外放与耳机全状态允许安全耳返监听。

---

## 4. 三层解耦悬浮球架构（`overlay/FloatingOverlayController.kt`）

悬浮球摒弃单窗口动态缩放方案，在 `WindowManager` 中严格按 Z-order 挂载 **3 个独立解耦窗口**：

| 层级 | 窗口句柄 | 尺寸与属性 | 职责 |
| :--- | :--- | :--- | :--- |
| **Z=3（最顶层）** | `orbWindow` | **终身固定 `64dp × 64dp`** | 承载 5 瓣呼吸自转波浪球（`WavyOrbView`）与长按隐藏侧边微标（`EdgeDockPeekView`）；展开、收起、抽屉开关全程 **0 次 `relayoutWindow`**，支持跟手满屏拖拽、2D 临界阻尼弹簧贴边、可选「贴边液态吸附」与「点击展开音效」（`SoundPool` 仅在显示且正常响铃模式下按需加载播放） |
| **Z=2（中层）** | `panelWindow` | 展开前一次性预分配 `316dp × (76dp + 自适应抽屉高)` | 承载单一暖棉纸波浪云控制条与音色/语种滚动抽屉（`WavyPanelLayout`，实时翻译与录音发送复用语种抽屉）；横竖屏按真实上下可用空间自动决策方向与抽屉高度，开关抽屉全程纯 GPU 120Hz 形变，0 次窗口尺寸重排 |
| **Z=1（最底层）** | `badgeWindow` | `68dp × 28dp`，`FLAG_NOT_TOUCHABLE` | 独立承载球体正下方 0.00px 居中的纯文字暖纸状态微胶囊，展开淡出、收起淡入，完全穿透点击 |

**单波浪云视觉融合**：展开进度 `morphX` 与抽屉高度 `morphY` 采用二阶速度保持物理弹簧在同一 VSync 回调中驱动 `panelWindow` 与 `orbWindow`；`orbWindow` 在 `0 → 0.30` 进度内平滑收敛外波浪、外阴影与边缘引力为纯净圆形内嵌头像，将唯一波浪外轮廓无缝交接给底层 `panelWindow`，开合中途任意反向均保持速度连续零跳变。

**Android 16+ 原生实况通知（`service/LiveUpdateNotificationHelper.kt`）**：在 Android 16 (API 36) 及以上通过纯 AOSP 标准 API（`POST_PROMOTED_NOTIFICATIONS`、`Notification.EXTRA_REQUEST_PROMOTED_ONGOING`、`setShortCriticalText`、`Notification.ProgressStyle`）构建静默实况胶囊，实时展示声道状态、翻译语种、录音变声翻译与灌入进度，并附带快捷操作；低版本或关闭开关时自动降级为常规静默前台通知。

---

## 5. 本地回环 MCP 架构（`mcp/`）

- **网络边界**：`LocalMcpHttpServer` 强制绑定 `127.0.0.1`（默认端口 `18765`），限制并发与排队连接上限；`McpProtocolRouter` 遵循 MCP 2025-11-25 规范校验 `Origin` 头（非本机源返回 `403` 防 DNS 重绑定），所有 `/mcp` 业务请求均强制常量时间校验 128-bit（32 位十六进制）随机 `Bearer Token`（Fail-Closed，`OPTIONS` 与 `/health` 为无敏感信息轻量探活）。
- **协议兼容**：`McpProtocolRouter` 同时兼容标准 Streamable HTTP MCP（JSON-RPC 2.0 `initialize` / `tools/list` / `tools/call`）与本地 AI Agent 直连发现。
- **权限、隔离与隐私**：
  - 开放 7 个受控业务工具：`get_status`、`list_voices`、`list_target_apps`、`start_voice_changer`、`stop_voice_changer`、`update_voice_settings`、`prepare_voice_message`；
  - 隐私边界：`get_status` 默认不返回敏感对话字幕与待发正文（需显式传 `include_transcript=true`）；`start_voice_changer` 先预检权限与配置再原子提交增量补丁；
  - 密钥隔离：所有工具返回均脱敏，绝不读取或暴露火山引擎 API Key；
  - UID 隔离：与配置层、音频桥子进程共同组成三层硬隔离，拒绝将系统进程、本应用与隔离应用加入白名单。

---

## 6. 状态流与 UI 架构（`ui/` + `service/` + `data/`）

- **单向数据流**：
  - 持久配置由 `SettingsStore`（DataStore + `kotlinx.serialization`）统一读写与参数边界清洗，暴露 `StateFlow<PhantomSettings>`；
  - 运行态遥测、耳机状态、字幕与引擎状态由 `PhantomRuntimeHub` 聚合为不可变 `RuntimeSnapshot`，同步驱动 Compose 主界面、悬浮球与双语字幕条。
- **三页保活与焦点管理**：
  - `MainScreen` 采用三页保活 + `graphicsLayer` 满帧切换，配合 `MainActivity` 的 `adjustResize|stateAlwaysHidden`、`ON_STOP` / 切页 / 滑动 / 关抽屉统一失焦收键盘与 `imePadding()`，确保输入体验连贯利落。
- **状态同步与字幕自适应**：`SubtitleOverlayController` 按横竖屏与折叠屏宽度自适应 `WRAP_CONTENT`（上限 76% 屏宽 / 320dp），锁定态自动隐藏顶栏眉标，仅在新句切换时柔和淡入（流式逐字扩展零频闪）；`OverlayTextInputActivity` 实时订阅 `PhantomRuntimeHub.snapshot`，输入期间通过悬浮球切换翻译或音色时自动同步。
- **测试覆盖**：`app/src/test` 包含 **100+** 项确定性离线单元测试与集成回归用例（另含 1 项按环境变量触发的实网云端延迟冒烟测试），覆盖二进制协议负向边界、Shizuku 跨进程安全退出与存活判定、流式起播防断粮与后句晚到 2.5s 轮询止损、语音条事务所有权与目标应用 UID 绑定（含自然灌完与并发停录防复活保护、录音变声翻译双语状态与孤立目标语种）、录音发送真麦隔离、上下行跨语种与同代保序及同会话多句清旧译文、4 轨下行拾音多选与静音原声策略、统一语种归一化规则、方舟可取消请求与 TTL 回退、12 语种 ASR `audio.language` 载荷校验、同传 2.0 `auto→zh/en` 及 `CancelSession` 编码、播放器块级代次 `flush` 边界、耳机耳返与下行播报路由守卫、Android 16+ 实况通知文案与去重键、悬浮球反向动画连续性、诊断状态细分与字幕错误优先展示及 MCP `Origin`/鉴权/歧义移除/回执/溢出/变声翻译校验防护。
