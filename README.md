# 微信群聊助手 (WeChatBot)

纯原生 Android（Kotlin）单机微信群聊 AI 自动回复应用，专为闲置 Android / Google Pixel 手机打造：**监听官方微信群聊通知 -> HTTPS 直连 OpenAI 兼容大模型 API -> 拟人化延迟后自动回消息**，零 Root、零 Xposed、零微信 Hook、零外部中转服务器。

---

## 核心特性

- **纯官方公开 Android API**：
  - 通知监听：`NotificationListenerService`（仅过滤 `com.tencent.mm`，忽略 `FLAG_GROUP_SUMMARY` 汇总摘要通知与常驻通知）。
  - 双通道回复策略：
    1. **优先通道（`RemoteInput`）**：支持标准 `Notification.Action`、`WearableExtender` 与 `CarExtender`。
    2. **兜底通道（`AccessibilityService`）**：针对微信 8.0+ 在普通手机模式下不提供 `RemoteInput` 且隐藏聊天节点树的现状，自动通过通知 `contentIntent` 跳入对应群聊，并在节点树不可用时自动切换为「手势弹起输入法 + 剪贴板粘贴 + 截图识别微信 `#07C160` 绿色发送键闭环发送 + 自动返回桌面」，兼容亮色/暗黑模式及多行长文本，粘贴前自动清理残留草稿。
- **纯单机 HTTPS 直连 OpenAI 兼容接口**：
  - 使用 `OkHttp` 直接请求 DeepSeek / OpenAI / 通义千问 / 任意 OpenAI 兼容中转站，支持自动补全裸域名或 `/v1` 为 `/v1/chat/completions`。
  - 内置 **拉取模型（`/v1/models`）** 一键弹窗选模型功能。
  - 内置网络波动、`408`/`429`/`5xx` 指数退避重试（最多 3 次）。
  - 所有配置（Base URL、API Key、Model Name、多触发关键词、群白名单、System Prompt、总开关）仅保存在本机 `SharedPreferences`，**不硬编码、不上传任何密钥**。
- **解析、防死循环与防重复**：
  - 自动剥离 `[N条]`、`[有人@我]` 角标及微信 `@` 后的 `\u2005` 特殊空格，拆解 `发送者: 正文`。
  - 过滤自己发出的消息（`"我"` / `"You"` / `MessagingStyle.user`）与自身历史回复回声（180 秒窗口，支持微信通知省略号截断前缀匹配）。
  - 内置处理中请求互斥锁（`in-flight`）与 30 秒内容去重窗口，防止大模型思考期间微信刷新通知导致重复回复。
- **群聊上下文记忆**：
  - 按群名在内存中缓存最近 **6 轮**（12 条 `user` / `assistant`）对话，支持在群内发送 `@机器人 清除记忆` 重置当前群上下文。
- **拟人化防风控延迟与 24/7 保活**：
  - 收到大模型回复后随机延迟 **2.5 ~ 4.5 秒** 再发送。
  - `KeepAliveForegroundService`（`specialUse` 前台常驻通知）内置 5 分钟自愈看门狗与实时状态显示，支持开机自动重绑监听，实时日志同时在 App 内展示并镜像输出到 `adb logcat -s WeChatBot`。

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
        │   ├── java/com/wechatbot/local/
        │   │   ├── WeChatBotApp.kt
        │   │   ├── config/ (BotConfig.kt, ConfigRepository.kt)
        │   │   ├── llm/ (LlmApiClient.kt)
        │   │   ├── log/ (LogEntry.kt, LogRepository.kt)
        │   │   ├── memory/ (ChatMessage.kt, ConversationMemoryStore.kt)
        │   │   ├── service/ (KeepAliveForegroundService.kt, BootReceiver.kt)
        │   │   ├── ui/ (MainActivity.kt, LogAdapter.kt)
        │   │   └── wechat/ (WeChatMessageParser.kt, MessageDeduplicator.kt, RemoteInputSender.kt, WeChatNotificationService.kt, WeChatAccessibilityHelper.kt, WeChatAccessibilityService.kt)
        │   └── res/ (layout, values, values-night, xml, drawable, mipmap-anydpi-v26)
        └── test/java/com/wechatbot/local/
            ├── ConversationMemoryStoreTest.kt
            ├── LlmApiClientTest.kt
            ├── MessageDeduplicatorTest.kt
            ├── WeChatAccessibilityHelperTest.kt
            └── WeChatMessageParserTest.kt
```

---

## 快速安装与构建

### 方式一：直接下载预编译 APK

前往本仓库的 **Releases** 页面下载最新 `wechatbot-v*.apk`，通过 USB `adb` 安装（推荐使用 `adb install`，可避免 Android 13+ 侧载“受限设置”拦截）：

```bash
adb install -r wechatbot-v1.0.0-debug.apk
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

# 运行单元测试并编译 Debug APK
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
7. **填写 API 配置**：
   在 App 首页填入自己的 **API Base URL**、**API Key**（可使用 **拉取模型** 一键选择模型）、**触发关键词** 与 **群白名单**，点击 **保存配置** 即可。

---

## 调试日志

除了 App 首页内置的实时滚动日志面板，连接电脑后也可直接实时查看完整日志（不会打断无障碍服务）：

```bash
adb logcat -s WeChatBot
```

## 免责声明

本项目仅供个人技术学习与闲置设备自动化实验使用，完全基于 Android 公开 API 实现。请自行遵守微信软件使用规范与相关法律法规。
