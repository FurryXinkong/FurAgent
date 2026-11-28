# FurAgent

**本地优先、BYOK 的 Tool-Using Agent：让模型通过工具调用真实操作你的 Android 与 Windows 设备。**

FurAgent 基于 Kotlin Multiplatform 构建。模型通过 JSON Schema 描述的工具读写文件、执行命令、操作屏幕与浏览器、跨设备互传文件、生成 Office 文档。推理使用你自己的 API Key；会话、记忆与配置默认全部留在本地，没有账号体系，也没有遥测。

[![Platform](https://img.shields.io/badge/Platform-Android%2012%2B%20%7C%20Windows%2010%2B-blue.svg)](#环境要求)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.21-7F52FF.svg)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Compose%20Multiplatform-1.12.2-4285F4.svg)](https://www.jetbrains.com/compose-multiplatform/)
[![Gradle](https://img.shields.io/badge/Gradle-9.9.1-02303A.svg)](https://gradle.org)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

## 目录

- [为什么选择 FurAgent](#为什么选择-furagent)
- [功能概览](#功能概览)
- [平台能力矩阵](#平台能力矩阵)
- [架构](#架构)
- [环境要求](#环境要求)
- [快速开始](#快速开始)
- [配置参考](#配置参考)
- [数据目录与备份](#数据目录与备份)
- [可选增强组件](#可选增强组件)
- [权限与安全](#权限与安全)
- [故障排查](#故障排查)
- [已知限制](#已知限制)
- [测试](#测试)
- [参与贡献](#参与贡献)
- [许可证](#许可证)
- [联系](#联系)

## 为什么选择 FurAgent

1. **本地优先**：无云端账号、无遥测。会话、记忆、知识库与配置默认存于本机；只有你主动配置的模型 API 与可选媒体端点会产生对外请求。
2. **BYOK 直连**：兼容 OpenAI Chat Completions 规范的任意服务（DeepSeek、火山方舟、Ollama、自建网关等），无需中间代理。
3. **真正操作设备**：工具覆盖文件系统、Shell、UI 自动化、浏览器、Office 文档与跨端文件传输，而不是只停留在对话。
4. **双端协同**：手机与桌面在同一局域网内互调工具、分片传文件；桌面还可作为 MCP Server 对外提供能力。
5. **成本可控**：分层工具发现降低每轮 Token 占用；子会话并发不设上限但轮数封顶，成本由使用者自行控制。

## 功能概览

### 模型与上下文

- **BYOK 多模型**：多套模型配置按场景切换（主对话、图像、摘要、压缩、子代理）；API 发现、URL 归一化与非对话模型过滤由共享层统一处理。
- **分层工具系统**：核心工具常驻上下文，其余通过 `tool_search` / `tool_load` 按需加载，显著降低每轮 Token 开销。
- **上下文计量与压缩**：面板按系统提示词 / 工具定义 / 历史消息 / 连接器 / 技能五类展示本轮请求占用，按会话隔离、跨进程恢复；达到阈值自动压缩，也可手动立即压缩。用户可指定"压缩后原样保留的最近完整对话消息条数"（默认 10 条，不含工具调用）。
- **余额显示**：可配置余额查询端点，结果在双端顶栏显示；余额 `0` 是有效值并正常显示。
- **子会话**：派生独立上下文的子代理并行执行任务，结果回流主会话。并发数量不设上限，单个子代理最多 20 轮（见 `shared/.../data/RuntimeLimits.kt`）。

### 记忆与知识

- **长期记忆与用户画像**：跨会话提取记忆并归纳为稳定画像注入系统提示词；素材按用户事实 / 会话摘要 / 项目笔记 / 工作日志 / 导入资料分桶。工作日记不进入画像素材，只在 `scope=diary` 时检索。
- **统一检索层**：记忆 / 资料 / 执行路径走同一入口，BM25 词面检索与向量语义检索融合重排，带时间衰减与 MMR 多样性；未启用向量时自动退回纯词面。
- **程序性记忆**：工具执行序列与失败点自动落盘，相似任务按意图签名匹配参考走法；同一路径连续 3 次成功且未被否定可固化为工作流。
- **可逆治理**：冷热分级、重复检测与疑似矛盾报告只报告不自动删除；重复合并只给旧条目打 `supersededBy` 标记并禁用，随时可撤销。
- **注入预算**：每条记忆分"完全注入"与"仅查询"两档，单条 180 字、整块 3600 字的注入预算由双端共享常量约束。

### 设备与系统操作

| 平台 | 能力 |
|---|---|
| Android | 无障碍服务读 UI 树并点击/输入/手势；Shizuku 以 shell 身份执行；Termux 提供完整 Linux 用户态；媒体会话、通知捕获、悬浮助手；语音输入与云端 ASR/OCR/TTS |
| Windows | UI Automation 与控件操作；系统级全局热键；SMTC 媒体控制与按住说话；Playwright 驱动已安装的 Edge/Chrome，或经浏览器扩展桥接已登录标签页；Apache POI 生成/编辑 Word、Excel、PowerPoint |

### 自动化与扩展

- **工作流与定时任务**：多工具串联；支持 cron、绝对时间、环境条件（进程、电量、网络、应用安装状态）触发；开机自启。
- **主动唤醒**：AI 自主的"睡—醒"节奏，在安静时段、冷却期与预算内按环境决定是否开口。
- **双向 MCP**：既可连接外部 MCP 服务器扩展工具；桌面端也可作为 MCP Server（Streamable HTTP）对外暴露能力，默认关闭、需 Bearer token 鉴权。
- **跨端协同**：局域网内双向通信与工具互调；HTTP 分片文件传输；Wake-on-LAN 与直连设备管理。

## 平台能力矩阵

| 能力 | Android | Windows |
|---|:---:|:---:|
| 模型直连（BYOK） | ✅ | ✅ |
| 局域网互联 / 文件分片传输 | ✅ | ✅ |
| Wake-on-LAN / 直连设备 | ✅ | ✅ |
| 屏幕 UI 操作 | 无障碍服务 | UI Automation |
| Shell 通道 | Shizuku | 原生进程 |
| Linux 用户态 | Termux（可选） | — |
| Python 运行时 | Chaquopy（内置） | 随包内置 CPython |
| 浏览器自动化 / 扩展桥接 | — | ✅ |
| Office 文档生成 / 编辑 | — | ✅ |
| 云端 ASR / OCR / TTS | ✅ | ✅ |
| 系统级全局热键 | — | ✅ |
| 主动唤醒 | ✅ | ✅ |
| 悬浮助手 | ✅ | 悬浮状态窗 |
| MCP Server | — | ✅ |

## 架构

```
┌───────────────────────┐         ┌───────────────────────┐
│  Android (:app)       │         │  Windows (:desktopApp)│
│  Compose UI / 平台工具 │         │  Compose UI / 平台工具 │
└───────────┬───────────┘         └───────────┬───────────┘
            └─────────────┬───────────────────┘
                          ▼
              ┌───────────────────────────┐
              │ :shared                   │
              │  commonMain     协议/模型  │
              │  jvmCommonMain  双端实现   │
              │  androidMain/jvmMain 适配 │
              └─────────────┬─────────────┘
                            ▼
                 模型 API / MCP / 本地文件
```

一次请求的路径：用户输入 → 系统提示词 + 上下文 + 工具定义 → 模型返回 tool_calls → 工具注册表分发到平台 Host → 结果回流并计入上下文用量 → 必要时触发压缩。

目录职责：

```
FurAgent/
├── shared/        共享层：协议、数据模型、提示词、工具抽象、上下文与压缩、记忆/知识、双端通用实现
├── app/           Android 客户端：core/、tools/、system/、bridge/、ui/，入口 MainActivity.kt
├── desktopApp/    Windows 客户端：core/、tools/、mcp/、bridge/、system/、ui/，入口 Main.kt
└── tool/          开发期工具与 agent 文档（不参与构建）
    ├── apply_patch.py   事务性批量补丁工具
    └── memory/          给 AI 看的项目文档（索引 INDEX.md）
        ├── TOAI.md      项目宪法
        ├── design/      设计文档
        ├── changes/     变更记录
        └── audit/       审查报告
```

平台差异通过接口注入或 `expect/actual` 处理；双端同属 JVM 的公共逻辑放在 `jvmCommonMain`。

## 环境要求

| | 要求 |
|---|---|
| Android | Android 12（API 31）及以上，`arm64-v8a` |
| Windows | Windows 10 1809 及以上；发行包内嵌精简 JRE 与 Python 运行时 |
| 构建 JDK | JDK 21（Gradle 9.9.1 / Kotlin 2.4.21 / AGP 9.4.1 / Compose Multiplatform 1.12.2） |
| Android SDK | compileSdk 37、targetSdk 37、minSdk 31 |

> JVM 目标不完全一致：Android 为 JVM 11，`:shared` 的 JVM 目标为 17，桌面端 toolchain 为 21。Android 最低 API 31 的原因是 Compose 背景模糊依赖该版本起的能力。

## 快速开始

### 1. 准备模型接口

FurAgent 不内置任何模型额度。你需要一个兼容 OpenAI Chat Completions 规范的接口：

- `Base URL`（例如 `https://api.deepseek.com/v1`）
- `Model Name`（例如 `deepseek-chat`）
- `API Key`

接口必须支持 **Tool Calling**，否则 Agent 无法调用工具。

### 2. 安装与配置

**Android**：安装 APK 后按引导逐项授权（通知、无障碍、悬浮窗、本地网络、文件访问等，应用内对每项用途有说明），随后在设置页填入模型配置。

**Windows**：运行发行包，在设置页填入模型配置。如需与手机互联，确保两端处于同一局域网，并在手机端填写电脑的局域网地址。

### 3. 从源码构建

```bash
git clone https://github.com/FurryXinkong/FurAgent.git
cd FurAgent

# Android Debug APK → app/build/outputs/apk/debug/
./gradlew :app:assembleDebug

# 运行桌面端
./gradlew :desktopApp:run

# 打包桌面端 EXE → desktopApp/build/compose/binaries/
./gradlew :desktopApp:packageExe

# 单元测试
./gradlew :shared:jvmTest
./gradlew :app:testDebugUnitTest
```

Windows 上使用 `gradlew.bat`。versionCode 仅在打包（assembleRelease / packageExe）时自动递增并回写根目录 `version.properties`；versionName 两端统一为 `yy.mm.build` 格式。

## 配置参考

| 配置项 | 位置 | 说明 |
|---|---|---|
| 模型配置 / 余额端点 | 应用内设置页 | 支持多套 profile；余额端点需自行提供 |
| MCP 配置文件 | 见下方数据目录 `config/mcp.json` | 桌面端连接外部 MCP 服务器 |
| API Key（桌面端） | `config/apikey.txt` 或环境变量 `FurAgent_APIKEY` | 文件方式由应用管理 |
| 桥接端口 | 默认 `8425` | 手机与桌面通信 |
| 文件服务端口 | 默认 `8426` | 分片文件传输 |
| i18n 文案 | `shared/src/commonMain/composeResources/files/i18n/{en,zh}.json` | 单一真相源；构建时同步到 Android assets |
| 渲染后端 | 环境变量 `FURAGENT_RENDER`（默认 `OPENGL`） | 桌面端 Compose 渲染 |

## 数据目录与备份

### Windows

根目录 `~/.furagent`（依次尝试 `USERPROFILE`、`HOME`、`user.home`），结构：

```
~/.furagent/
├── config/    settings.json、mcp.json、direct_devices.json、apikey.txt、onboarding.json
├── data/      sessions/、diary/、kb/、drafts/
├── state/     摘要脏标记等运行状态
├── exports/   导出结果
├── assets/    imported_images/、generated/
├── history/   修改历史
├── scripts/   用户脚本
├── logs/      按天滚动的日志，保留 7 天、单文件上限 10 MB
└── temp/      downloads/、screenshots/ 及自动清理的临时文件
```

### Android

配置、状态与数据位于应用私有 `filesDir`；截图、日志、导出、下载、脚本等产物优先写入 `/sdcard/FurAgent/<子目录>`，无存储权限时回退到私有目录。

**备份**：复制上述目录即可。损坏的 JSON 数据文件会被重命名为 `.corrupt.<timestamp>` 保留现场，不会静默清空。清除目录会丢失全部会话与记忆，且不可恢复。

## 可选增强组件

完整能力依赖两个独立开源项目，二者均为**可选**；不安装时基础功能不受影响。

| 组件 | 作用 | 不安装的影响 | 许可证 |
|---|---|---|---|
| [Shizuku](https://github.com/RikkaApps/Shizuku) | 以 `shell` 身份执行命令、读取系统状态 | `execute_shell` 与部分系统级操作不可用 | Apache-2.0 |
| [Termux](https://github.com/termux/termux-app) | 完整 Linux 用户态（python / ffmpeg / git / node / gcc…） | 只能用内置 Python，无法安装系统级命令行工具 | GPL-3.0 |

**分发声明**：FurAgent **不打包、不镜像、不转分发** Shizuku 与 Termux。「设置 → 增强组件」只列出官方渠道、检测安装状态并提供跳转。Termux 请使用 F-Droid 或 GitHub Release 版本；Google Play 版本已停止维护且签名不同。

Termux 接入默认走本机 `127.0.0.1:8765` 的 HTTP 服务端（随机 token 鉴权）；`com.termux.RUN_COMMAND` 仅作前台兜底。命令始终在 Termux 自身的 `$PREFIX` / `$PATH` / `$HOME` 中执行。

## 权限与安全

Android 权限按需授予，拒绝后仅对应功能不可用；完整清单以 `app/src/main/AndroidManifest.xml` 为准。

| 权限 | 用途 | 风险 |
|---|---|---|
| `INTERNET` / `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` | 模型请求与局域网互联 | 低 |
| `ACCESS_LOCAL_NETWORK` | 设备发现与文件传输 | 中 |
| `POST_NOTIFICATIONS` / `FOREGROUND_SERVICE*` | 前台服务与任务通知 | 低 |
| `SYSTEM_ALERT_WINDOW` | 悬浮助手 | 中 |
| `MANAGE_EXTERNAL_STORAGE` | 全盘文件读写 | **高** |
| `QUERY_ALL_PACKAGES` | 应用列表查询 | 中 |
| `RECORD_AUDIO` | 语音输入 | 中 |
| `SCHEDULE_EXACT_ALARM` / `RECEIVE_BOOT_COMPLETED` | 定时任务与自启 | 中 |
| Shizuku / Termux `RUN_COMMAND` | shell / Linux 用户态命令 | **高** |

无障碍服务（读 UI 树、模拟点击与手势）同样是**高风险**能力，按需开启。

安全边界：

- **凭据**：API Key 等敏感字段以 AES-GCM 加密落盘；根密钥优先由 Windows DPAPI / Android Keystore 保护，不可用时回退到 HWID + PBKDF2。历史 XOR 配置在读取时自动迁移，写回即升级。换硬件或重装系统可能导致旧密文无法解开，请提前备份配置。
- **局域网桥接**：手机首次连接需桌面端人工确认，握手前不开放工具调用；配对码为 3 组数字（6 位），在电脑状态页显示，手机端输入核对一致即换取 token 并加入白名单；只有手动刷新 token 才会失效，平时静默连接。同步包按接收端公钥封装，凭据不会以明文在局域网传播。
- **危险命令拦截**：Shell 与 Termux 通道共用删除类命令拦截规则（`rm` / `shred` / `unlink` / `find -delete` / `git clean` / `git reset --hard` 等），不可通过切换通道绕过。
- **确认与免打扰**：写文件等操作可勾选"本次会话不再提醒"；删除、命令、脚本类操作不提供该选项，始终强制确认。
- **MCP Server**：默认关闭；开启后绑定 `0.0.0.0`（本机 + 局域网），由 Bearer token 鉴权，请在可信局域网使用并定期刷新 token。
- **条件执行**：定时任务中的应用名等条件值经白名单校验后才会进入脚本或路径，避免注入。
- **自动化风险**：定时任务与子代理可能在用户不在场时执行工具，请从低风险任务开始验证。

## 故障排查

| 现象 | 排查方向 |
|---|---|
| 模型无响应 / 报 401 | 核对 Base URL、Model Name、API Key；确认接口支持 Tool Calling |
| 频繁 429 / 5xx | 查看顶栏重试提示与日志；429 会区分限流与配额耗尽，后者重试无意义 |
| 工具调用失败 | 查看日志面板中 `TOOL` / `ERR` 条目；模型返回的参数常被截断，可先缩小请求 |
| 双端无法互联 | 确认同一局域网、防火墙放行 `8425` / `8426`，且手机端填写的是电脑的局域网地址 |
| 定时任务未触发 | 检查精确闹钟权限与电池优化白名单；查看条件是否依赖未安装的应用 |
| 余额不显示 | 未配置余额端点时隐藏；配置后若返回字段不合法，会按"坏值"处理 |
| 数据疑似丢失 | 查找同目录下的 `.corrupt.<timestamp>` 备份文件 |

日志位置见[数据目录与备份](#数据目录与备份)；Android 端日志在应用内日志页与 `/sdcard/FurAgent/logs/`。

## 已知限制

- 界面与交互未做系统性打磨，不同厂商 ROM 上可能存在适配问题。
- 错误处理粒度较粗，异常场景可能需要查看运行日志定位。
- 两端功能不完全对称，部分工具仅在单一平台可用（见[平台能力矩阵](#平台能力矩阵)）。
- 文档可能滞后于代码实现，以源码为准。
- 未针对多用户、多设备并发场景做充分验证。

## 测试

```bash
./gradlew :shared:jvmTest          # 共享层契约与回归（JUnit4）
./gradlew :app:testDebugUnitTest   # Android 单元测试
./gradlew :desktopApp:build        # 桌面端构建
```

## 参与贡献

欢迎提交 Issue 与 Pull Request。

- 提交前确保 `:shared:jvmTest`、`:app:testDebugUnitTest` 与 `:desktopApp:build` 通过。
- 新增或修改平台工具时，同步更新其 JSON Schema 与提示词中的使用说明。
- 双端同属 JVM 的公共逻辑放 `shared/src/jvmCommonMain`；平台差异用接口注入或 `expect/actual` 处理，避免在两端各写一份。
- 代码风格与既有实现保持一致；较大改动建议先开 Issue 讨论方向。
- 不接受：内置或转分发第三方 APK、绕过系统权限模型的实现、引入遥测或数据回传的改动。

## 许可证

本项目基于 **Apache License 2.0** 发布，全文见 [LICENSE](LICENSE)，主要第三方声明见 [NOTICE](NOTICE)。

桌面端另使用 Apache POI（poi-ooxml）与 Playwright，其许可证随各自依赖分发。内置 CPython 的协议文件由构建脚本下载至 `desktopApp/resources/windows-x64/python/LICENSES/`。

内置 **MiSans 字体**（`shared/src/commonMain/composeResources/font/misans_vf.ttf`）由小米科技有限责任公司开发，面向全球免费商用；该字体**不受本项目 Apache-2.0 约束**，权利归小米所有。

本项目与 Shizuku、Termux 的开发者无隶属关系，仅通过其公开接口协作。

## 联系

- 作者：是新空啊
- QQ 群：529750578 —— [点击加入【FurAgent】](https://qm.qq.com/q/izzWIINmqA)
- Bilibili：[@Xinkong](https://space.bilibili.com/454325752)
- Issues：[github.com/FurryXinkong/FurAgent/issues](https://github.com/FurryXinkong/FurAgent/issues)
