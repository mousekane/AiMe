<p align="right">
  <strong>中文</strong> | <a href="README.en.md">English</a>
</p>

<p align="center">
  <img src="android-app/res/mipmap-xxxhdpi/ic_launcher.png" width="96" alt="AiMe 应用图标">
</p>

<h1 align="center">AiMe</h1>

<p align="center"><strong>给你的 AI Agent 一台真手机——能解锁、能操控微信。</strong><br>一个 APK。不要电脑。不要 root。</p>

<p align="center">
  <a href="https://github.com/mousekane/AiMe/releases"><img src="https://img.shields.io/github/v/release/mousekane/AiMe?sort=semver" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License: MIT"></a>
  <img src="https://img.shields.io/badge/Android-arm64-3DDC84" alt="Android arm64">
  <img src="https://img.shields.io/badge/MCP-Streamable%20HTTP%20%2B%20OAuth%202.0-8A2BE2" alt="MCP Streamable HTTP + OAuth 2.0">
  <a href="https://github.com/HyunSeob/droidpod"><img src="https://img.shields.io/badge/based%20on-DroidPod%20v1.3.1-orange" alt="Based on DroidPod v1.3.1"></a>
</p>

> ## 来源与署名（请先读这一段）
>
> **AiMe 不是原创项目，也不是官方版。它改自开源项目 [DroidPod](https://github.com/HyunSeob/droidpod)，原作者 [HyunSeob](https://github.com/HyunSeob)。**
>
> - 上游仓库：https://github.com/HyunSeob/droidpod
> - 上游版本：v1.3.1（commit `d351fb6`，Android versionCode 39）
> - 许可证：MIT License，版权 `Copyright (c) 2026 HyunSeob`。原版权声明与许可全文保留在本仓库 [LICENSE](LICENSE) 文件中，未做任何删改。
> - 本仓库是个人修改版，与上游作者及 DroidPod 官方无关，不代表官方立场；上游功能、托管浏览器、MCP 服务端等主体代码均为原作者的工作，致谢原作者开源。
> - 要用原版请去上游仓库下载，不要把本仓库当官方发布渠道。

<p align="center">
  <img src="docs/assets/aime-hero.svg" width="880" alt="AI Agent 控制手机：解锁锁屏、操控微信发消息、ADB shell 完整控制">
</p>

把一台安卓手机变成 AI agent 可调用的远程 MCP 服务：无障碍操控手机、托管浏览器、通知等能力来自上游 DroidPod；AiMe 在此基础上补了一条 ADB 兜底通道，处理无障碍打不开的场景——锁屏解锁、微信等敏感应用。

<p align="center">
  <a href="https://github.com/mousekane/AiMe/releases/latest"><strong>下载安装包</strong></a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#文档">文档</a> ·
  <a href="https://github.com/HyunSeob/droidpod">上游 DroidPod</a>
</p>

## ⭐ AiMe 改了什么：三大核心能力

上游 DroidPod 靠无障碍操控，遇到敏感应用（界面节点为 0、输入被拒）和锁屏 PIN 就走不通。AiMe 在上游基础上补了一条 ADB 通道，以下三项均已在真机（安卓真机）实测通过：

| | 能力 | 说明 |
| --- | --- | --- |
| 🖥️ | **1. ADB 完整控制手机（shell 全权）** | 开通 ADB 调试后，Agent 经 ADB 通道完整控制手机：应用自连本机 `127.0.0.1:5555` 获得 shell 身份（uid=2000），`adb.shell` 可执行完整 ADB shell 命令，不只是解锁——查系统状态、启停应用、改设置、坐标点击/滑动/按键（`adb.tap` / `adb.swipe` / `adb.key`）、输入文字（`adb.type` / `adb.imeType`）都在同一条通道里。纯 Java 自写 ADB 协议、零新依赖，不需要电脑、不需要 root、不需要 Shizuku，一台手机自己就是完整的远程控制端。 |
| 📱 | **2. 可以操控微信** | 无障碍看不见微信界面时，改走 ADB 坐标点击 + AiMe 内置输入法塞字，能打开微信、搜索联系人、进入聊天窗、输入中文并发送消息。双开场景可按坐标选主号/分身。应用锁（指纹/人脸）仍过不了，需机主先解锁应用锁。 |
| 🔓 | **3. 可以解锁手机锁屏密码** | `adb.unlock()` 一条指令串完唤醒屏幕 → 上滑 → 输入锁屏 PIN → 核对解锁，不需要机主在手机旁手动解锁。PIN 由机主在设置页填入，用 Android Keystore 加密存在手机上；只输一次、冷却 ≥10 秒，失败抛错不自动重试，避免连错锁机。 |

这三项都依赖机主在手机上主动开启 ADB 通道并完成授权（见下文“ADB 开通引导”与“安全须知”）；不开 ADB 时，AiMe 就是上游的无障碍 + 托管浏览器操控。

**分工原则**：日常操控走无障碍（快）；只有无障碍打不开时才切 ADB，如解锁手机、微信聊天等敏感应用。

## 能做什么？

配对好 agent 后可以这样使唤它（具体效果取决于手机上的应用与账号）：

| 你对 Agent 说 | 手机上发生什么 |
| --- | --- |
| “把手机解锁。” | `adb.unlock()` 一条指令唤醒、上滑、输 PIN、核对，手机直接解锁。 |
| “打开微信，给好友发一句你好。” | ADB 坐标点进微信、搜索联系人、内置输入法塞入中文、点发送。 |
| “查一下手机现在什么状态。” | `adb.shell` 以 shell 身份查系统、进程、网络，完整命令随便跑。 |
| “我不在的时候有什么消息？” | 读取最近通知并汇总（上游能力）。 |
| “打开 163 看看新闻。” | 在托管浏览器里打开网页并读回内容（上游能力）。 |
| “刷几条抖音。” | 无障碍上滑刷视频（上游能力）。 |

## 为什么做 AiMe？

上游 DroidPod 已经把“手机自己跑 MCP 服务端”这件事做得很完整，唯独两块硬骨头过不去：**锁屏 PIN 不能输**、**微信等敏感应用无障碍节点为 0**。AiMe 不重写上游，只补一条 ADB 兜底通道把这两块补上，其余全部沿用上游。手机仍然自带服务端，不需要电脑常开、不需要 root；公网访问走 Tailscale Public Funnel，私有访问走 Tailnet Only。

## 快速开始

需要一台 **arm64 安卓手机**、一个 [Tailscale](https://tailscale.com) 账号，以及支持远程 MCP（Streamable HTTP + OAuth）的客户端。安装包约 200 MB，建议 Wi-Fi 下载、预留至少 500 MB 空间。

> 配对前先看[安全须知](#安全须知)。ADB 通道等于完整 shell 权限，只给自己信任的 agent 配对。

1. **安装 APK。** 到 [Releases](https://github.com/mousekane/AiMe/releases/latest) 下载 `AiMe-1.1.0.apk` 安装（内部 versionName 沿用上游 1.3.1 / versionCode 39，包名 `com.dabai.aime`）。
2. **完成应用内检查。** 允许通知、无障碍、通知使用权，并把 AiMe 加入电池优化白名单/启动管理放行。Android 13+ 可能要先在**应用信息 → ⋮ → 允许受限制的设置**里放行。
3. **登录 Tailscale。** 启用 MagicDNS 与 HTTPS 证书；云端客户端还要在 tailnet 策略里开启 **Public Funnel**，客户端在 tailnet 内的选 **Tailnet Only**。等状态变 **Live**。
4. **配对 Agent。** 把手机上的 **MCP URL** 加到客户端作远程连接器，核对授权范围后，只在与 MCP URL 同一 HTTPS 主机的 AiMe 授权页输入六位配对码。**配对码永远不要粘贴到聊天里。**
5. **（可选，但强烈推荐）开通 ADB 兜底。** 在手机上开启无线 ADB 调试（5555 端口由用户自己开，应用内有检测与分品牌引导；鸿蒙需 Dirty2Adb 类办法），再到 AiMe 设置页打开 ADB 开关、点连接/授权并在弹窗勾“始终允许”，填入锁屏 PIN，并按向导启用 AiMe 内置输入法。开完三大核心能力才全部可用；不开不影响无障碍与托管浏览器。
6. **验证连接。** 让 agent 调 `status` 和 `adb.status()`，再试一句：

> 解锁我的手机，然后打开微信。

更细的配对、Tailscale 策略与故障排查见上游文档：[docs/setup.md](docs/setup.md)、[docs/troubleshooting.md](docs/troubleshooting.md)（上游文档，界面名称以 AiMe 为准）。

## 全部改动清单

| 改动 | 说明 |
| --- | --- |
| **改名与换包名** | 应用名 AiMe，`applicationId` 改为 `com.dabai.aime`（Java namespace 仍为上游的 `me.hyunseob.droidpod`），换用 AiMe 图标，四语言文案同步改名，默认主机名 `aime`。 |
| **单图标** | 桌面只保留一个启动入口，点开直接进主界面（上游是主界面 + 浏览器两个入口）；浏览器从主界面内打开。 |
| **关闭自更新** | 关到检查层——删除安装权限与 UpdateReceiver，Updater 总闸关闭，设置页更新卡片隐藏，避免被上游官方包覆盖。 |
| **ADB 兜底通道（核心新增）** | 纯 Java 自写 ADB 协议、零新依赖，应用自连本机 `127.0.0.1:5555` 获得 shell 身份。脚本里新增 `adb.*` 方法：`adb.shell` / `adb.unlock` / `adb.input` / `adb.type` / `adb.key` / `adb.tap` / `adb.swipe` / `adb.status` / `adb.imeType`。`adb.unlock()` 一条串完唤醒 → 上滑 → 输 PIN → 核对，只输一次，冷却 ≥10 秒，失败抛错不自动重试。ADB 的 RSA 私钥与锁屏 PIN 用 Android Keystore AES-GCM 加密存在手机上，不进日志、不进仓库。授权只能由机主在手机设置页主动发起，MCP 侧永远不会触发“允许调试”弹窗；`adb.status` 只探端口。 |
| **内置输入法** | AiMe 自带输入法服务，`adb.imeType(text)` 临时切到 AiMe 输入法塞入中文（等非 ASCII）再切回原输入法并验证，不需要用户另装第三方 ADB 输入法。需在配置向导里手动启用一次，不启用不影响其他功能。 |
| **ADB 开通引导** | 应用只提供安装包，无线 ADB 调试（5555）由用户自己开启，应用内检测端口并分品牌引导（鸿蒙需 Dirty2Adb 类办法）。不开 5555 不影响无障碍与托管浏览器，只是解锁/敏感应用兜底用不了。 |
| **提示语与指南同步** | 给 agent 的连接提示语、help 指南新增 ADB 兜底说明（`guide:adb`），删掉上游“不能输 PIN、请主人本地解锁”的说法。 |
| **保活前台服务类型** | BridgeService 前台服务类型改为 `specialUse\|connectedDevice`，并在 API 30+ 显式登记（上游只在 API 34+ 传类型，低版本等于没登记）。实测有改善、未治根，见已知限制。 |
| **托管浏览器保留** | 完整保留上游托管浏览器（`browser.open` 等），与 ADB 通道互补、不能互相替代。 |

## 安全须知

- **ADB 通道等于完整 shell 权限。** 开启后，任何已配对的 MCP 客户端都能以 shell 身份执行命令、输 PIN 解锁、绕过敏感应用防护。只给自己信任的 agent 配对，令牌不要外泄；不用时在设置页关掉 ADB 开关。
- PIN 与 ADB 私钥只存在手机 Keystore 加密区；本仓库不含任何令牌、PIN、密钥或签名文件。构建用的 debug keystore 被 `.gitignore` 排除，覆盖升级必须沿用同一把签名钥匙，请自行保管。
- 上游的 Android Developer Verification 注册文件 `adi-registration.properties` 已从本仓库排除、不随源码分发。
- Public Funnel 会把端点暴露到公网（两种模式都要 OAuth）。建议用备用手机，配对前想清楚 agent 能看到什么；上游安全说明见 [docs/security.md](docs/security.md)。

## 构建

要求：JDK 25+、Android SDK `platforms;android-36` + `build-tools;36.0.0`、Go（版本见 `tsfunnel/go.mod`）。arm64 不需要 NDK。没有 debug 变体，只有 release 构建。细节见上游文档 [docs/development.md](docs/development.md)。

```bash
# 1. 交叉编译内嵌服务端（arm64-v8a）
cd tsfunnel
CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .

# 2. 构建并签名 APK → android-app/build/droidpod.apk
cd ../android-app
./build.sh

# 3. 安装（覆盖安装保留设置；注意 ADB 授权可能需要重新确认，见已知限制）
adb install -r build/droidpod.apk
```

校验 APK：`python3 scripts/check-apk.py android-app/build/droidpod.apk arm64-v8a`。
`armeabi-v7a` / `x86_64` 需要 NDK clang 交叉编译，命令见 docs/development.md。

## 已知限制

- **息屏可达性（最主要限制）**：手机息屏后走 Wi-Fi 时，连接时断时慢，敲门（重试连接）一般要多敲几次才能通——实测 3 秒一次重试，常见第 3–10 下敲通，最慢见过十几下，极端情况可能一直敲不醒；**走移动数据（流量）时基本一次敲通**（实测约 1.6 秒），挂代理时也明显更快。根源判断为 Wi-Fi 息屏休眠，不是应用被杀：进程存活、电池白名单与启动管理都放行后仍如此。建议 agent 侧用短超时连续重试（约 3 秒一试），不要单次傻等长超时；能敲通即可，不保证秒回。
  - 已试过且无效/已回滚、不要重复尝试：Wi-Fi 锁（`WIFI_MODE_FULL_LOW_LATENCY`，鸿蒙上实测无效）；息屏绑流量通道（鸿蒙息屏后静默丢弃后台应用的蜂窝网络申请，相关代码已全部删除回滚）。
- **覆盖安装后 ADB 授权可能丢失**：实测覆盖装新版后出现过 `adb_unauthorized`，需要在手机上重新点“允许调试”（勾始终允许）恢复；PIN 与输入法设置不受影响。
- **5555 需用户自开**：应用自己开不了无线调试端口；手机重启后需重新开启（如鸿蒙上重新运行 Dirty2Adb），否则 ADB 兜底不可用。
- **微信等敏感应用无障碍节点为 0**：只能靠 ADB 坐标点击 + 内置输入法塞字；发消息建议先搜索联系人再进聊天窗，一串连贯执行，不要靠聊天列表找人。应用锁（指纹/人脸）过不了。
- **托管浏览器同一时间只有一个任务**：开新网页前要先 `release` 旧任务（带 task_id），否则报 busy；用完顺手释放。
- `adb.type` 只支持 ASCII，非 ASCII 必须用 `adb.imeType`，且要先点输入框聚焦。
- 大文件传输（ADB sync 协议）未实现；小文件可 base64，装 APK 等走其他链路。
- 内部仍有上游残留：log TAG、相册目录名等仍带 DroidPod 字样，属已知未清理项。

## 文档

| 我想… | 指南 |
| --- | --- |
| 安装、配对或更新 | [docs/setup.md](docs/setup.md)（上游文档） |
| 修配对、连接或设备问题 | [docs/troubleshooting.md](docs/troubleshooting.md)（上游文档） |
| 接管手机或托管浏览器 | [docs/take-control.md](docs/take-control.md)（上游文档） |
| 控制 agent 能看什么、做什么 | [docs/security.md](docs/security.md)（上游文档） |
| 查工具、选择器与返回 | [docs/tools.md](docs/tools.md)（上游文档） |
| 一次调用串多步 | [docs/scripts.md](docs/scripts.md)（上游文档） |
| 构建、测试或写文档 | [docs/development.md](docs/development.md)（上游文档） |
| ADB 兜底用法 | 应用内 `guide:adb`（help 指南） |

## 许可证

MIT License。原版权 `Copyright (c) 2026 HyunSeob`，全文见 [LICENSE](LICENSE)。AiMe 的修改部分同样以 MIT 发布。

托管浏览器使用 Cefrium（LGPL-3.0-or-later），含 CEF 与 Chromium，见[第三方声明](android-app/assets/THIRD_PARTY_NOTICES.md)。内嵌 [Tailscale](https://github.com/tailscale/tailscale)（BSD-3-Clause）。本项目与 Tailscale Inc.、微信/腾讯等无关联，仓库中提及的产品名归各自所有者所有。
