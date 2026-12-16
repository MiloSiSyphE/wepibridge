# 微信群聊助手 (WeChatBot)

纯原生 Android（Kotlin）单机微信群聊 AI 自动回复与调研助手，专为闲置 Android / Google Pixel 手机打造：**监听官方微信群聊通知 -> 按群隔离三层记忆 & 渐进式知识披露 -> HTTPS 直连 OpenAI 兼容大模型 API 与实时联网搜索 -> 拟人化延迟后自动回消息**，零 Root、零 Xposed、零微信 Hook、零外部中转服务器。

---

## 核心特性

### 1. 纯官方公开 Android API 与双通道回复
- **通知监听**：基于 `NotificationListenerService`，仅处理 `com.tencent.mm`，自动过滤 `FLAG_GROUP_SUMMARY` 群组汇总通知、常驻/前台通知与自己发出的消息。
- **双通道自动发送**：
  1. **优先通道（`RemoteInput`）**：支持标准 `Notification.Action`、`WearableExtender` 与 `CarExtender`。
  2. **无障碍兜底通道（`AccessibilityService`）**：针对微信 8.0+ 在普通手机模式下不提供 `RemoteInput` 且隐藏聊天节点树的现状，自动通过最新通知 `contentIntent` 打开目标群聊，使用「手势弹起输入法 + 剪贴板粘贴 + 局部截图识别微信 `#07C160` 绿色发送键闭环发送 + 校验退回桌面」，兼容亮色/暗黑模式与多行长文本，粘贴前自动清理残留草稿。

### 2. 本地 SQLite 三层持久化记忆 & 群级 Append-Only Session（KV Cache 友好）
- **零额外依赖 SQLite（WAL 模式，重启/杀进程不丢）**：
  - **L1 旁听背景（`ambient_messages`）**：仅对已启用的群被动记录非 `@` 普通消息（零 API 消耗），45 分钟有效，通过 Session 水位仅把**增量旁听（Delta）**附在当前最新用户消息尾部，不污染 `system` 前缀。
  - **L2 群级 Session 纪元（`group_sessions` + `session_messages`）**：
    - 每群独立维护严格 **Append-Only** 会话与冻结 `frozen_system_prompt`，最大化 OpenAI / DeepSeek / Gemini / Anthropic 服务端前缀 **KV Cache** 命中率，并在日志实时打印 `KV命中=xxx t (zz%)`。
    - **Token 预算驱动压缩 + 冷却压缩**：默认单 Session 上限 **24K tokens**（每群可配 **4K～50K**），优先使用 API 返回的真实 `usage` 记账；达到上限或空闲超 60 分钟且 ≥ 8K tokens 时，后台调用提炼模型做双产出压缩——增量更新 **L3 长期记忆**并生成 ≤400 字**交接摘要（Handoff Summary）**注入新会话，做到不“断片”、不花全价冷重算过期大上下文。
  - **L3 长期群记忆（`group_profiles.long_term_memory`）**：每群上限 1000 字，支持自动提炼、App 内手动编辑/一键提炼与群内指令写入。

### 3. 群记忆隔离与群 Profile 独立管理
- **稳定群标识**：以微信稳定通知 ID（`notif:<sbn.id>`）作为主 Key，**群改名后自动更新显示名并保留曾用名，记忆不丢失**；同名不同群严格隔离；未启用的群绝不记录 L1 旁听消息。
- **独立 Profile 覆盖**：每个群可独立配置开关、触发词、独立模型（支持 `/v1/models` 拉取选择）、独立人设 `System Prompt`、单条回复字数建议上限、L1/L2/L3 策略与单 Session Token 上限。
- 支持「自动发现新群（可切换白名单模式）」与手动「+ 添加群」，旧版白名单群升级时自动迁移。

### 4. 本地 LLM Wiki 自我认知、渐进式披露 & 端侧实时 Web Search
- **默认定位**：内置「专业问答与调研助手」默认对话底色（先结论后依据、客观严谨、适合微信群阅读）。
- **模块化本地 LLM Wiki（`assets/wiki/*.md`）**：涵盖自我身份与运行时生效模型名、架构规格、三层记忆与 Session 机制、群内指令、隐私边界。
- **全链路渐进式披露（混合模式）**：
  - L0 冻结前缀仅保留极简目录索引与 L3 一行关键词摘要；
  - 命中明确意图时零延迟在尾注展开对应文档/L3，复杂场景模型可主动发出 `[FETCH_WIKI:id]` 严格 Append-Only 二跳补查，且同一 Session 内去重不重复注入。
- **端侧实时联网搜索（Web Search，默认开启且免 Key 可用）**：
  - 内置免 Key 并行多源引擎（Bing Web RSS + Google News RSS + Wikipedia API），亦可在设置中选填 Tavily API Key 增强深度检索；
  - 支持模型按需自主触发 `[WEB_SEARCH:关键词]` 二跳调研，以及群友显式发送 `@触发词 搜一下 xxx` / `联网查 xxx` 零额外轮次预搜索。

### 5. 「被引用再 @」与群内指令
- 优先解析 `EXTRA_BIG_TEXT`，支持微信常见引用块（`「原作者：原内容」` + `------` / `- - - -` / 换行 / `[引用消息]`），**只在回复正文检测触发词**，引用含 `@触发词` 的旧消息但未再次 `@` 不会误触发。
- 支持引用消息后只打 `@触发词`（结合引用原文或 L1/L2 上下文直接回应）以及引用后发 `@触发词 记住`。
- 群内快捷指令（携带当前群触发词）：
  - `@触发词 搜一下 关键词` / `联网查 关键词`：显式触发实时联网调研
  - `@触发词 记住：内容`（或引用消息后 `@触发词 记住`）：写入本群 L3 长期记忆
  - `@触发词 查看记忆`：查看当前 Session 纪元、Token 占用与 L1/L3 概况
  - `@触发词 新开会话`：结束当前会话并后台整理交接摘要，开启新 KV 缓存纪元
  - `@触发词 清除记忆`：清空本群近期对话与旁听并重置会话（保留 L3）
  - `@触发词 遗忘全部`：彻底清空本群全部三层记忆

### 6. 三阶段多群并发防冲突调度与 24/7 保活
- **Stage 0（非阻塞有序接收）**：`onNotificationPosted` 快速提取快照投递到 `Dispatchers.IO` 有序队列，绝不阻塞主线程/Binder。
- **Stage 1（分群 Actor 并行调模型）**：不同群并发调用大模型（全局 `Semaphore(4)` 限流防 API 429），同一群严格 FIFO 串行保护 Session 顺序，单群限队列防刷屏。
- **Stage 2（全局单消费者发送队列）**：所有群共用唯一 FIFO 发送队列，同一时刻仅操作一次微信界面/剪贴板；排队等待自动抵扣拟人化延迟（2.5～4.5 秒），无障碍发送后校验真正退回桌面并执行 1.8～2.6 秒多群切换冷却，单条 45 秒硬超时防队列死锁，且始终取排队期间最新 `PendingIntent`。
- **24/7 保活**：`KeepAliveForegroundService`（`specialUse` 前台常驻通知 + 5 分钟自愈看门狗 + 开机自启重绑），支持实时日志面板与 `adb logcat -s WeChatBot`。

---

## 项目结构

```text
.
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradlew / gradlew.bat
├── gradle/wrapper/
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/wiki/ (identity.md, architecture.md, memory_system.md, commands.md, privacy_limits.md)
        │   ├── java/com/wechatbot/local/
        │   │   ├── WeChatBotApp.kt
        │   │   ├── config/ (BotConfig.kt, ConfigRepository.kt)
        │   │   ├── llm/ (LlmApiClient.kt)
        │   │   ├── log/ (LogEntry.kt, LogRepository.kt)
        │   │   ├── memory/ (ChatMessage.kt, ConversationMemoryStore.kt, MemoryModels.kt, MemoryProfileRepository.kt, MemorySummarizer.kt, PromptAssembler.kt, SessionCompactor.kt)
        │   │   ├── profile/ (GroupProfile.kt)
        │   │   ├── search/ (WebSearchClient.kt)
        │   │   ├── service/ (KeepAliveForegroundService.kt, BootReceiver.kt)
        │   │   ├── storage/ (BotDatabaseHelper.kt)
        │   │   ├── ui/ (MainActivity.kt, LogAdapter.kt, GroupProfilesActivity.kt, GroupProfilesAdapter.kt, GroupProfileDetailActivity.kt)
        │   │   ├── wechat/ (WeChatMessageParser.kt, MessageDeduplicator.kt, RemoteInputSender.kt, GroupTaskCoordinator.kt, ReplyDispatchQueue.kt, WeChatNotificationService.kt, WeChatAccessibilityHelper.kt, WeChatAccessibilityService.kt)
        │   │   └── wiki/ (WikiModels.kt, WikiRepository.kt, WikiDisclosureRouter.kt)
        │   └── res/ (layout, values, values-night, xml, drawable, mipmap-anydpi-v26)
        └── test/java/com/wechatbot/local/
            ├── ConversationMemoryStoreTest.kt
            ├── LlmApiClientTest.kt
            ├── MessageDeduplicatorTest.kt
            ├── MultiGroupConcurrencyTest.kt
            ├── PromptAssemblerTest.kt
            ├── SessionLifecycleTest.kt
            ├── WeChatAccessibilityHelperTest.kt
            ├── WeChatMessageParserTest.kt
            ├── WebSearchAndPersonaTest.kt
            └── WikiProgressiveDisclosureTest.kt
```

---

## 快速安装与构建

### 方式一：直接下载预编译 APK

前往本仓库的 **Releases** 页面下载最新 `wechatbot-v*.apk`，通过 USB `adb` 安装（推荐使用 `adb install`，可避免 Android 13+ 侧载“受限设置”拦截）：

```bash
adb install -r wechatbot-v1.1.0-debug.apk
```

### 方式二：本地源码构建（macOS / Linux）

前置依赖：**JDK 17+** 与 **Android SDK 35**（`platforms;android-35`、`build-tools;35.0.0`）。

```bash
# macOS 可用 Homebrew 安装最小环境（已有 Android Studio 可跳过）
brew install openjdk@17
brew install --cask android-commandlinetools

export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

mkdir -p "$ANDROID_HOME"
yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses
sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-35" "build-tools;35.0.0"

# 运行全部单元测试（44 个用例）并编译 Debug APK
./gradlew --no-daemon testDebugUnitTest assembleDebug

# 安装到已连接的 Android 设备
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

也可以直接用 **Android Studio** 打开本项目根目录并点击 **Run**。

---

## 闲置 Pixel 挂机权限与设置清单

1. **受限设置（仅非 `adb` 手动点 APK 安装时需要）**：
   系统设置 -> 应用 -> **微信群聊助手** -> 右上角 `⋮` -> **允许受限设置**。
2. **开启通知使用权**：
   在 App 首页点击 **开启通知使用权** -> 启用 **微信群聊 AI 回复监听**。
3. **开启无障碍回复兜底（微信 8.0+ 必开）**：
   在 App 首页点击 **开启无障碍服务** -> 启用 **微信群聊自动回复辅助**。
4. **通知显示权限 & 电池不受限制**：
   - 在 App 首页点击 **授予通知权限**（确保前台保活通知常驻）。
   - 将 **微信群聊助手** 与 **微信（`com.tencent.mm`）** 的电池用量均设为 **不受限制**（也可通过 `adb shell dumpsys deviceidle whitelist +com.wechatbot.local` 与 `+com.tencent.mm` 加入 Doze 白名单）。
   - 若 Android 14–17 长时间后台冻结微信，可在 **开发者选项 -> 暂停执行已缓存的应用** 中选择 **已停用**。
5. **保持未锁屏（无障碍发送要求）**：
   - 方案 A：将系统 **屏幕锁定** 设为 **无（None）**（息屏时 App 可通过 `WAKE_LOCK` 自动亮屏回复）；
   - 方案 B：保留 PIN 密码，在 **开发者选项** 中开启 **保持唤醒状态（充电时屏幕不会休眠）**（或执行 `adb shell svc power stayon true`），插电低亮度挂机。
6. **微信端通知设置（关键）**：
   - 微信 -> 我 -> 设置 -> 新消息通知 -> 开启 **接收新消息通知** 与 **通知显示消息详情**。
   - 目标群聊关闭 **消息免打扰**，挂机时请退出目标群聊界面（停在微信首页或桌面）。
7. **配置模型与群 Profile**：
   - 在 App 首页填入自己的 **API Base URL**、**API Key**（可一键 **拉取模型**）、可选 **长期记忆提炼模型**、**实时联网搜索开关 / 可选 Tavily Key** 与 **全局触发关键词**，点击 **保存全局配置**。
   - 进入 **管理群 Profile 与记忆**，按需启停目标群或为单群配置独立模型、人设与 Session Token 预算。

---

## 调试日志

除了 App 首页内置的实时滚动日志面板，连接电脑后也可直接实时查看完整日志（不会打断无障碍服务）：

```bash
adb logcat -s WeChatBot
```

## 免责声明

本项目仅供个人技术学习与闲置设备自动化实验使用，完全基于 Android 公开 API 实现。请自行遵守微信软件使用规范与相关法律法规。
