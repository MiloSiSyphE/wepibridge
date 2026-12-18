# WePiBridge

> **We**Chat × **Pi**xel **Bridge** — 纯原生 Android（Kotlin）单机微信群聊 AI 桥接与自动化助手

专为闲置 Android / Google Pixel 手机打造：**监听官方微信群聊通知 -> 按群隔离三层记忆 & 渐进式知识披露 -> HTTPS 直连 OpenAI 兼容大模型 API 与实时联网搜索/单机工具 -> 拟人化延迟后自动回消息**，零 Root、零 Xposed、零微信 Hook、零外部中转服务器。

---

## 核心特性

### 1. 纯官方公开 Android API 与双通道回复
- **通知监听**：基于 `NotificationListenerService`，仅处理 `com.tencent.mm`，自动过滤 `FLAG_GROUP_SUMMARY` 群组汇总通知、常驻/前台通知与自己发出的消息。
- **双通道自动发送**：
  1. **优先通道（`RemoteInput`）**：支持标准 `Notification.Action`、`WearableExtender` 与 `CarExtender`。
  2. **无障碍兜底通道（`AccessibilityService`）**：针对微信 8.0+ 在普通手机模式下不提供 `RemoteInput` 且隐藏聊天节点树的现状，自动通过最新通知 `contentIntent` 打开目标群聊，**先在本地视觉判别底栏语音/文字模式**（处于「按住 说话」先点左侧键盘键切换，文字模式禁止误触声波键且不长按「可按住 转文字」输入框，杜绝误触发微信语音），再通过「Gboard 剪贴板粘贴 + 局部截图识别微信 `#07C160` 绿色发送键闭环发送 + 校验退回桌面」完成回复，兼容亮色/暗黑模式与多行长文本，粘贴前自动清理残留草稿。

### 2. 本地 SQLite 三层持久化记忆 & 群级 Append-Only Session（KV Cache 友好）
- **零额外依赖 SQLite（WAL 模式，重启/杀进程不丢）**：
  - **L1 旁听背景（`ambient_messages`）**：仅对已启用的群被动记录非 `@` 普通消息（零 API 消耗），45 分钟有效，通过 Session 水位仅把**增量旁听（Delta）**附在当前最新用户消息尾部，不污染 `system` 前缀。
  - **L2 群级 Session 纪元（`group_sessions` + `session_messages`）**：
    - 每群独立维护严格 **Append-Only** 会话与冻结 `frozen_system_prompt`，最大化 OpenAI / DeepSeek / Gemini / Anthropic 服务端前缀 **KV Cache** 命中率，并在日志实时打印 `KV命中=xxx t (zz%)`。
    - **5 分钟短会话冷却 + 冷却归档与追问复活（v1.4.0）**：常规活跃会话温热窗口为 **5 分钟**（保持高 KV 缓存命中）；超过 5 分钟空闲即自动归档冷却（每群保留最近 **8 个**归档会话、24 小时内可复活），新来的普通 `@` 直接开干净轻量新会话避免跨话题串戏与旧上下文浪费；一旦检测到**引用机器人历史回复（追问）**，自动反查并复活对应的冷却 Session 继续对话。
    - **Token 预算驱动压缩**：默认单 Session 上限 **24K tokens**（每群可配 **4K～50K**），优先使用 API 返回的真实 `usage` 记账；达到上限或大上下文冷却时，后台调用提炼模型做双产出压缩——增量更新 **L3 长期记忆**并生成 ≤400 字**交接摘要（Handoff Summary）**注入新会话，做到不“断片”、不花全价冷重算过期大上下文。
  - **L3 长期群记忆（`group_profiles.long_term_memory`）**：每群上限 1000 字，支持自动提炼、App 内手动编辑/一键提炼与群内指令写入。

### 3. 群记忆隔离与群 Profile 独立管理
- **稳定群标识**：以微信稳定通知 ID（`notif:<sbn.id>`）作为主 Key，**群改名后自动更新显示名并保留曾用名，记忆不丢失**；同名不同群严格隔离；未启用的群绝不记录 L1 旁听消息。
- **独立 Profile 覆盖**：每个群可独立配置开关、触发词、独立模型（支持 `/v1/models` 拉取选择）、独立人设 `System Prompt`、单条回复字数建议上限、L1/L2/L3 策略与单 Session Token 上限。
- 支持「自动发现新群（可切换白名单模式）」与手动「+ 添加群」，旧版白名单群升级时自动迁移。

### 4. 本地 LLM Wiki 自我认知、渐进式披露、SSE 流式传输、模型侧原生联网与纯文本清洗
- **默认定位**：内置「专业问答与调研助手」默认对话底色（先结论后依据、客观严谨、适合微信群阅读）。
- **SSE 流式传输（`stream: true`）**：`LlmApiClient` 全量切换 Server-Sent Events 流式接收并请求 `stream_options.include_usage`，避免深度思考/慢检索模型因长时无首字节被网关或代理断开；支持 HTTP/1.1 无保活回退与 `HTTP 400/422` 自动兼容降级。
- **模型侧原生实时联网搜索（`web_search_options`，默认开启）**：
  - 放弃不稳定的端侧免费 RSS 抓取，改由支持原生联网的 OpenAI 兼容模型服务端通过 `web_search_options: {}` 一跳完成联网检索与综合回答（对不支持该字段的模型/接口自动降级兼容）；
  - 聊天与定时任务均直享原生联网与流式防超时，大幅提升时效调研准确率与首字节稳定性。
- **微信纯文本输出规范**：默认提示词与发送前管线内置 `PlainTextFormatter`，自动清除模型偶发残留的 `###`、`**加粗**`、`` `代码` ``、`[文字](链接)`、竖线表格以及 OpenAI 内联引用 `([domain](url?utm_source=openai))` → `（来源：domain）`，输出干净的微信纯文本。
- **模块化本地 LLM Wiki（`assets/wiki/*.md`）**：涵盖自我身份与运行时生效模型名、架构规格、三层记忆与 Session 机制、群内指令、单机工具说明与隐私边界。
- **全链路渐进式披露（混合模式）**：
  - L0 冻结前缀仅保留极简目录索引与 L3 一行关键词摘要；
  - 命中明确意图时零延迟在尾注展开对应文档/L3，复杂场景模型可主动发出 `[FETCH_WIKI:id]` 严格 Append-Only 二跳补查，且同一 Session 内去重不重复注入。

### 5. 引用图片多模态原图识别 & 引用追问二合一闭环（v1.4.0）
- **纯官方 API 高清原图闭环**：支持「长按引用图片 + `@触发词`」（覆盖裸 `@`、自然识别问法如「识别一下这是什么酒 / 这张图 / 截图 / 看看」与近期群图片上下文），在全局互斥锁保护下自动完成：**进群截屏定位引用缩略图 → 点开全屏看图器 → 点击保存落盘 → 通过 `READ_MEDIA_IMAGES` + `MediaStore` 事务读取 `Pictures/WeiXin/mmexport*.jpg` 原图（`_id > beforeMaxId` 严格 1:1 绑定不串群）→ 清场退回桌面 → 直通 OpenAI 标准 `image_url` 多模态模型识图并联动原生联网**。
- **抗工具栏自动隐藏 & 分辨率级缓存快路径**：针对微信全屏看图器 3～5 秒自动隐藏底部工具栏的特性，首次视觉校准保存键后会按屏幕分辨率持久化缓存坐标，后续打开看图器 ~1 秒内即走缓存快路径直接点保存；若冷启动或重校准期间工具栏已自动隐藏，本地像素比对会自动拦截盲点并优雅重开看图器后 0ms 延迟点击保存，彻底根治保存竞态。
- **引用机器人消息即追问**：保留微信通知原始提醒角标并结合无障碍聊天引用文字二合一识别，命中机器人历史回复时自动判定为追问并精准复活对应已冷却的 Session；同时内置上游流式双句重复去重防护（`ModelOrchestrator` + `PlainTextFormatter`）。

### 6. 轻重双模型编排层与 5 秒智能竞速安抚（v1.3.0）
- **双层模型协同（`ModelOrchestrator`）**：在「配置 → 模型接口」选填快速模型（可选，留空保持单模型）即可开启轻重编排：
  - **轻量/闲聊通道（Fast Gate）**：打招呼、日常闲聊与简短互动由快速模型（关闭联网）在 2～3 秒内直接秒回；若快速模型判断需联网核实、深度分析或调用本地工具，自动输出 `[ESCALATE_DEEP:自然过渡语]` 无缝升级主模型（若快模误吐工具标签也会自动兜底升级）。
  - **深度直通通道（Direct Deep）**：命中调研、财报、天气、代码架构、定时任务、网页抓取、长消息等特征时跳过分流跳数，直奔主模型。
- **智能 5 秒竞速安抚语**：主模型处理深度问题时，快速模型后台并发准备一句贴合语境的简短安抚语；**主模型 5 秒内完成则直接取消安抚语只发最终结论**，**超过 5 秒才先发安抚语**，通过原子门控（`AtomicBoolean` + `join()`）严格保证「先安抚、后正文」顺序且不将临时安抚写入会话历史。
- **KV Cache 零损保活与双发通道兜底**：群会话纪元始终锚定在主模型上，快模直回轮次仅以 append-only 追加且不破坏主模型前缀缓存；若首条安抚语发送后微信通知 `PendingIntent` 失效，发送正文时自动切换微信搜索进群模式兜底。

### 7. 纯单机内置工具引擎与机主审批门控（v1.2.0）
- **定时任务与主动推群（SQLite v6 + `AlarmManager` + 前台服务与 WakeLock 托管）**：
  - 支持 **每日（DAILY）/ 每周（WEEKLY）/ 单次（ONCE）** 调度，支持 **AI 调研生成（自带联网搜索）/ 纯文本提醒 / 群待办播报** 三种动作，并支持同步抄送邮箱。
  - **断连自愈与延迟补跑**：定时任务强制清理陈旧连接并在 `connection closed` 等网络异常时自动切换 HTTP/1.1 重连；若依然失败，自动按 **+5 分钟 → +15 分钟 → +30 分钟** 延迟补跑（最多 3 次），不再直接顺延至次日。
  - **群内查状态与防重**：支持 `[SCHEDULE_LIST]` 查询本群全部已生效/待确认定时任务及上次执行或失败记录，重复建同时间任务时自动提示。
  - 与被动回复共用 `GlobalReplyCoordinator` 全局单消费者队列，定时主动推群与实时 `@` 绝不冲突。
  - **机主引用确认门控（Owner Gate）**：群内通过 `@` 触发创建定时任务时，先以「待机主确认」草稿落库（不提前触发），需机主（在「配置 → 触发与联网」配置微信昵称）引用确认卡片回复「确认」后正式挂起生效，回复「取消」驳回，拦截非机主越权确认；亦可在 App「工具 → 定时任务」一键批准挂起。
- **原生发邮件工具**：基于系统原生 `SSLSocketFactory` 实现完整 UTF-8 Base64 MIME 发信（适配 QQ 邮箱 / 163 / Gmail / 企业邮箱 SMTP SSL 465 & STARTTLS 587），同时支持 Resend HTTPS API，内置一键发测试邮件。
- **网页正文抓取总结（`[FETCH_URL]`）**：群友分享明文链接要求总结/解读时，端侧安全抓取并清洗 HTML 正文（内置私网/回环地址拦截防 SSRF）。
- **群待办清单 + 白名单命名 Webhook**：按群持久化待办（增/查/完成/定时播报）；仅允许调用机主预先白名单配置的 `https://` 命名 Webhook。

### 8. 渐进式 5-Tab 界面与 OLED 防烧屏待机台（v1.2.0 / v1.4.0）
- **5 个底部 Tab + 二级子 Tab**：彻底告别单页瀑布流，按 **总览 / 群聊 / 工具（定时任务｜发邮件｜Webhook）/ 配置（模型接口｜触发与联网｜默认人设｜防烧屏待机）/ 日志** 渐进式展开，核心权限就绪后首页引导自动折叠，适配折叠屏展开/折叠与键盘避让。
- **OLED 防烧屏待机台（Standby Desk Mode）**：
  - **真纯黑全屏护屏**：`#000000` 全屏隐藏状态栏与导航栏，低帧率（27 fps）微光粒子漂移 + 9 区域空间位移（Pixel Shift）+ 每 10 轮穿插 4 秒纯黑像素休息。
  - **三种模式随时切换**：默认 **粒子背景 + 24 小时实时新闻轮播**（内置免 Key 多源聚合 AI·科技与财经·市场，每 **30 分钟** 强制清陈旧连接池按发布时间倒序收集最新 24h 头条并展示 `更新 HH:mm`，网络波动自动 3 分钟重试），可单击切换 **粒子时钟** 或 **极暗护屏**；针对 HDR OLED 屏做感知伽马亮度校准（默认约 15 nits，深夜 `00:00–07:00` 自动切约 5 nits 极暗护屏）。
  - **自动进入与微信闭环联动**：支持无操作满 N 分钟（默认 5 分钟，可自定义，填 0 关闭）自动进入待机；微信来消息时自动切去回复，发送退出微信后自动切回待机台；单击呼出 4.5 秒自动隐藏控制条，双击随时退出。

### 9. 「被引用再 @」与群内指令
- 优先解析 `EXTRA_BIG_TEXT`，支持微信常见引用块（`「原作者：原内容」` + `------` / `- - - -` / 换行 / `[引用消息]`），**只在回复正文检测触发词**，引用含 `@触发词` 的旧消息但未再次 `@` 不会误触发。
- 支持引用消息后只打 `@触发词`（结合引用原文或 L1/L2 上下文直接回应）以及引用后发 `@触发词 记住`。
- 群内快捷指令（携带当前群触发词）：
  - `@触发词 搜一下 关键词` / `联网查 关键词`：显式触发实时联网调研
  - `@触发词 记住：内容`（或引用消息后 `@触发词 记住`）：写入本群 L3 长期记忆
  - `@触发词 查看记忆`：查看当前 Session 纪元、Token 占用与 L1/L3 概况
  - `@触发词 新开会话`：结束当前会话并后台整理交接摘要，开启新 KV 缓存纪元
  - `@触发词 清除记忆`：清空本群近期对话与旁听并重置会话（保留 L3）
  - `@触发词 遗忘全部`：彻底清空本群全部三层记忆

### 10. 三阶段多群并发防冲突调度与 24/7 保活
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
        │   ├── assets/wiki/ (identity.md, architecture.md, memory_system.md, commands.md, tools.md, privacy_limits.md)
        │   ├── java/com/wechatbot/local/
        │   │   ├── WeChatBotApp.kt
        │   │   ├── config/ (BotConfig.kt, ConfigRepository.kt)
        │   │   ├── llm/ (LlmApiClient.kt, ModelOrchestrator.kt)
        │   │   ├── log/ (LogEntry.kt, LogRepository.kt)
        │   │   ├── memory/ (ChatMessage.kt, ConversationMemoryStore.kt, MemoryModels.kt, MemoryProfileRepository.kt, MemorySummarizer.kt, PromptAssembler.kt, SessionCompactor.kt)
        │   │   ├── profile/ (GroupProfile.kt)
        │   │   ├── search/ (WebSearchClient.kt)
        │   │   ├── service/ (KeepAliveForegroundService.kt, BootReceiver.kt)
        │   │   ├── standby/ (OledParticleView.kt, StandbyActivity.kt, StandbyNewsRepository.kt, StandbyPolicy.kt, StandbySessionController.kt)
        │   │   ├── storage/ (BotDatabaseHelper.kt)
        │   │   ├── tools/ (EmailSender.kt, OwnerApprovalParser.kt, PlainTextFormatter.kt, ScheduledJobReceiver.kt, ScheduledJobRunner.kt, ScheduledJobScheduler.kt, TodoAndToolsRepository.kt, ToolModels.kt, ToolProtocolParser.kt, UrlFetcher.kt, WebhookClient.kt)
        │   │   ├── ui/ (MainActivity.kt, LogAdapter.kt, GroupProfilesActivity.kt, GroupProfilesAdapter.kt, GroupProfileDetailActivity.kt, ToolsHubActivity.kt)
        │   │   ├── wechat/ (GlobalReplyCoordinator.kt, WeChatMessageParser.kt, MessageDeduplicator.kt, RemoteInputSender.kt, GroupTaskCoordinator.kt, ReplyDispatchQueue.kt, WeChatNotificationService.kt, WeChatAccessibilityHelper.kt, WeChatAccessibilityService.kt, QuotedImageHelper.kt, WeChatMediaStoreReader.kt)
        │   │   └── wiki/ (WikiModels.kt, WikiRepository.kt, WikiDisclosureRouter.kt)
        │   └── res/ (layout, menu, values, values-night, xml, drawable, mipmap-anydpi-v26)
        └── test/java/com/wechatbot/local/
            ├── ConversationMemoryStoreTest.kt
            ├── LlmApiClientTest.kt
            ├── MessageDeduplicatorTest.kt
            ├── ModelOrchestratorTest.kt
            ├── MultiGroupConcurrencyTest.kt
            ├── OwnerApprovalAndToolsFixTest.kt
            ├── PromptAssemblerTest.kt
            ├── QuotedImageVisionTest.kt
            ├── SessionLifecycleTest.kt
            ├── StandaloneToolsTest.kt
            ├── StandbyDeskTest.kt
            ├── WeChatAccessibilityHelperTest.kt
            ├── WeChatMessageParserTest.kt
            ├── WebSearchAndPersonaTest.kt
            └── WikiProgressiveDisclosureTest.kt
```

---

## 快速安装与构建

### 方式一：直接下载预编译 APK

前往本仓库的 **Releases** 页面下载最新 `wepibridge-v*.apk`，通过 USB `adb` 安装（推荐使用 `adb install`，可避免 Android 13+ 侧载“受限设置”拦截）：

```bash
adb install -r wepibridge-v1.4.0-debug.apk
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

# 运行全部单元测试（85 个用例）并编译 Debug APK
./gradlew --no-daemon testDebugUnitTest assembleDebug

# 安装到已连接的 Android 设备
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

也可以直接用 **Android Studio** 打开本项目根目录并点击 **Run**。

---

## 闲置 Pixel 挂机权限与设置清单

1. **受限设置（仅非 `adb` 手动点 APK 安装时需要）**：
   系统设置 -> 应用 -> **WePiBridge** -> 右上角 `⋮` -> **允许受限设置**。
2. **开启通知使用权**：
   在 App 总览点击 **开启通知使用权** -> 启用 **WePiBridge 通知监听**。
3. **开启无障碍回复兜底（微信 8.0+ 必开）**：
   在 App 总览点击 **开启无障碍服务** -> 启用 **WePiBridge 自动回复辅助**。
4. **通知显示权限 & 电池不受限制**：
   - 在 App 总览点击 **授予通知权限**（确保前台保活通知常驻）。
   - 将 **WePiBridge** 与 **微信（`com.tencent.mm`）** 的电池用量均设为 **不受限制**（也可通过 `adb shell dumpsys deviceidle whitelist +com.wechatbot.local` 与 `+com.tencent.mm` 加入 Doze 白名单）。
   - 若 Android 14–17 长时间后台冻结微信，可在 **开发者选项 -> 暂停执行已缓存的应用** 中选择 **已停用**。
5. **保持未锁屏（无障碍发送要求）**：
   - 方案 A：将系统 **屏幕锁定** 设为 **无（None）**（息屏时 App 可通过 `WAKE_LOCK` 自动亮屏回复）；
   - 方案 B：保留 PIN 密码，在 **开发者选项** 中开启 **保持唤醒状态（充电时屏幕不会休眠）**（或执行 `adb shell svc power stayon true`），插电低亮度挂机。
6. **微信端通知设置（关键）**：
   - 微信 -> 我 -> 设置 -> 新消息通知 -> 开启 **接收新消息通知** 与 **通知显示消息详情**。
   - 目标群聊关闭 **消息免打扰**，挂机时请退出目标群聊界面（停在微信首页或桌面）。
7. **配置模型、机主昵称、工具与待机台**：
   - 在 **配置 → 模型接口** 填入自己的 **API Base URL**、**API Key**、默认主模型（可一键 **拉取模型**），按需配置 **快速模型**（开启轻重分流与超 5 秒安抚语）与可选 **长期记忆提炼模型**；
   - 在 **配置 → 触发与联网** 填写全局触发词、实时联网搜索开关、**引用图片识别开关与相册读取权限（`READ_MEDIA_IMAGES`）**、以及用于群内审批定时任务的 **机主微信昵称（Owner）**；
   - 在 **配置 → 防烧屏待机** 按需调整无操作自动进入待机时长（默认 5 分钟）、显示模式、新闻频道与独立亮度；
   - 在 **群聊** Tab 按需启停目标群或进入单群详情配置独立模型、人设与 Session Token 预算；在 **工具** Tab 管理定时任务、发邮件与白名单 Webhook。
   - **OLED 护屏小贴士**：开启无障碍服务后，建议在系统「无障碍 → WePiBridge 自动回复辅助」里关闭「快捷方式」悬浮球（保持服务主开关开启），避免系统悬浮球成为静止高亮像素。

---

## 调试日志

除了 App 首页内置的实时滚动日志面板，连接电脑后也可直接实时查看完整日志（不会打断无障碍服务）：

```bash
adb logcat -s WeChatBot
```

## 免责声明

本项目仅供个人技术学习与闲置设备自动化实验使用，完全基于 Android 公开 API 实现。请自行遵守微信软件使用规范与相关法律法规。
