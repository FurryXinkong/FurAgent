# FurAgent

**在自有设备上运行的本地化 Tool-Using Agent。**

FurAgent 是一个基于 Kotlin Multiplatform 构建的智能体客户端。它不止于对话：模型可以通过工具调用真实操作 Android 与 Windows 系统 —— 读写文件、执行命令、控制屏幕、跨设备互传文件、生成文档。

推理走你自己的 API Key，数据全部落在本地，不经过任何中转服务。

[![Platform](https://img.shields.io/badge/Platform-Android%2012%2B%20%7C%20Windows%2010%2B-blue.svg)](#环境要求)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.20-7F52FF.svg)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Compose%20Multiplatform-1.12.1-4285F4.svg)](https://www.jetbrains.com/compose-multiplatform/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

---

## 目录

- [项目状态](#项目状态)
- [核心能力](#核心能力)
- [平台能力矩阵](#平台能力矩阵)
- [架构概览](#架构概览)
- [环境要求](#环境要求)
- [快速开始](#快速开始)
- [可选增强组件](#可选增强组件)
- [权限说明](#权限说明android)
- [安全模型](#安全模型)
- [已知限制](#已知限制)
- [开发与贡献](#开发与贡献)
- [许可证](#许可证)

---

## 项目状态

FurAgent 由个人开发与维护，按作者自身的使用场景演进，**不是生产级产品**。接口、数据格式与界面可能在版本间变化，不承诺向后兼容。项目以源码形式开放，主要用于参考、自建与二次开发。

在依赖它执行不可逆操作（批量删除、对外发送消息、支付相关流程）之前，请先在低风险场景验证行为。

---

## 核心能力

### 模型与上下文

- **BYOK 直连**：兼容 OpenAI Chat Completions 规范的任意服务（DeepSeek、火山方舟、Ollama、自建网关等），支持多模型配置与按场景切换。
- **分层工具系统**：核心工具常驻上下文，其余工具经 `tool_search` / `tool_load` 按需加载，显著降低每轮 Token 开销。
- **上下文压缩**：按上一轮实际用量提前收紧预算，压缩摘要保留在上下文追踪面板中可回看。
- **长期记忆与用户画像**：跨会话提取记忆条目，并归纳为稳定画像注入系统提示词；画像滞后时以用户最新表述为准。素材按类别分桶（用户事实 / 会话摘要 / 项目笔记 / 工作日志 / 工作日记 / 导入资料），用户事实有独立配额，不会被项目流水挤占；归纳结果同时输出五段式文本与结构化 JSON，并在管理页可展开查看本次依据的原文条目。
- **统一记忆层**：记忆 / 日记 / 资料 / 执行路径走同一个检索入口，分数按来源归一后合并排序；提供治理体检（冷热分级、重复检测、体量），只报告不自动删除。检索带时间衰减与 MMR 多样性，避免同一份长文档的多段占满结果。
- **程序性记忆（经验库）**：每轮任务的工具执行序列与失败点自动落盘，下次遇到相似任务时按意图签名匹配最接近的一条作为参考注入，并明确要求情况不同时不要硬套；同签名用最新走法覆盖，越用越准。注入后若被用户明确否定，对应路径记负分（权重是普通失败的 2 倍），下次排序自动下沉；新走法一次跑通则负分清零。
- **路径 → 技能**：同一条路径连续 3 次一次跑通、且从未被否定，自动固化成工作流（`[经验]` 前缀）写进 `workflows.json`，从「参考」升级为「可直接运行的成品」。已存在的同 id 工作流不覆盖——用户手动补全的参数比自动生成的更值钱。
- **项目 / 任务画像（工作记忆层）**：与稳定画像分开的一层临时上下文，由 `[项目]` 记忆、近 3 天日记标题和当前任务清单拼成「当前在做什么 / 项目约定 / 进行到哪」，带 1 小时 TTL 自动过期。纯本地推导不调模型，避免按小时烧额度；注入时明确标注「这是近期上下文，不是长期事实」。
- **记忆地图**：把碎片记忆按主题聚成「一行一个主题」的概览（条数 + 最新日期）注入提示词，补上检索式注入看不到全貌的盲区。地图只索引不展开原文，需要细节时再用 `kb_search`。事件驱动重建（新增 ≥ 5 条或间隔 ≥ 3 天），素材没变时一字节不写；聚类完全本地，标签直接取自原文开头，不含模型生成的话。
- **可逆的记忆治理**：治理页提供重复合并、撤销与疑似矛盾报告。合并只给旧条目打 `supersededBy` 标记并禁用，**content 一个字不改**，随时可撤销；矛盾只报告不处置。原始记忆始终是不可改写的证据层，处置权在用户。
- **记忆注入模式**：每条记忆分「完全注入」（每轮常驻）与「仅查询」（只进检索索引、不占 prompt token）两档。保存时按内容自动归类：身份/偏好/禁忌常驻，`[项目]`/`[日志]`/会话摘要仅查询；老数据在读盘时即时归类，升级后立即享受 token 节省。可在记忆页切换，或用 `memory op=set_mode` 修改。另有单条 180 字、整块 3600 字的注入预算。
- **记忆行为指引（双端共用）**：system prompt 里明确告诉模型去哪查（优先 `kb_search`，`memory(op=recall)` 只管单条）、怎么存（两种模式该用哪个）、以及多层记忆冲突时的裁决顺序（本轮说法 > `[偏好]` > 稳定画像 > 项目上下文 > 记忆/日记 > 已知路径），避免归纳层顶撞用户。
- **知识库混合检索**：BM25 词面检索与向量语义检索融合重排，支持 OpenAI 兼容 `/embeddings` 与 Ollama 本地嵌入；未启用向量时自动退回纯词面检索。
- **子代理**：派生独立上下文的子会话并行执行任务（上限 4 路），结果回流主会话。
- **工作流与定时任务**：多工具串联的工作流；支持 cron、绝对时间、环境条件（电量 / 网络）触发。

### 设备操作

- **Android**
  - 无障碍服务读取 UI 元素树并执行点击、输入、手势；提供 `query` 精准取值、`wait` 条件等待、`batch` 批量执行以压缩操作轮次。
  - Shizuku 通道执行 shell 命令（`shell` 身份）。
  - Termux 通道在完整 Linux 用户态执行命令（详见[可选增强组件](#可选增强组件)）。
  - 媒体会话控制、通知捕获、悬浮助手与前台服务常驻任务。
- **Windows**
  - UI Automation 窗口与控件操作。
  - SMTC 媒体控制、TTS。
  - 纯本地文档生成（Word / Excel / PowerPoint）。

### 跨端协同

- 同一局域网内手机与桌面端双向通信、工具互调。
- HTTP 流式文件通道，支持断点续传与多线程分片。
- Wake-on-LAN 远程唤醒。

---

## 平台能力矩阵

| 能力 | Android | Windows |
|---|:---:|:---:|
| 模型直连（BYOK） | ✅ | ✅ |
| 局域网互联 / 文件传输 | ✅ | ✅ |
| Wake-on-LAN | ✅ | — |
| 屏幕 UI 操作 | 无障碍服务 | UI Automation |
| Shell 通道 | Shizuku | 原生进程 |
| Linux 用户态 | Termux（可选） | — |
| Python 运行时 | Chaquopy（内置） | 需本地环境 |
| 媒体控制 / TTS | 媒体会话、通知捕获 | SMTC、TTS |
| 文档生成 | — | Word / Excel / PPT |
| 悬浮助手 | ✅ | — |

---

## 架构概览

```
FurAgent/
├── shared/        Kotlin Multiplatform 共享层
│   ├── commonMain      平台无关模型、工具协议、上下文与压缩策略、Compose UI 组件
│   └── jvmCommonMain   两端共用实现：知识库与向量索引、配置同步、文件与网络工具
├── app/           Android 客户端（Compose，minSdk 31）
│   ├── core/            Agent 主循环、工具分发、会话与上下文追踪
│   ├── tools/           平台工具实现（屏幕、Termux、系统、媒体…）
│   ├── system/          无障碍服务、Shizuku / Termux 桥接、前台服务
│   └── ui/              Compose 页面与组件
└── desktopApp/    Windows 客户端（Compose Desktop，内嵌精简 JRE）
```

模型请求、工具协议与上下文管理位于 `shared`，两端各自实现平台工具与 UI。工具以 JSON Schema 描述并统一注册，通过 `tool_search` 分层发现。

---

## 环境要求

| | 要求 |
|---|---|
| Android | Android 12（API 31）及以上，`arm64-v8a` |
| Windows | Windows 10 1809 及以上（发行包已内嵌精简 JRE） |
| 构建 | JDK 21、Android SDK（compileSdk 37） |

> Android 端最低版本为 API 31，原因是 Compose 的 RenderEffect 背景模糊依赖该版本起的能力。

---

## 快速开始

### 1. 准备模型接口

FurAgent 不内置任何模型额度。你需要一个兼容 OpenAI 规范的接口：

- `Base URL`（例如 `https://api.deepseek.com/v1`）
- `Model Name`（例如 `deepseek-chat`）
- `API Key`

接口需支持 **Tool Calling**，否则 Agent 无法调用工具。

### 2. 安装

**Android**：安装 APK 后按引导逐项授权（通知、无障碍、悬浮窗、本地网络等，应用内对每项用途有说明），随后在设置页填入模型配置。

**Windows**：运行发行包，在设置页填入模型配置。如需与手机互联，确保两端处于同一局域网，并在手机端填写电脑的局域网地址。

### 3. 从源码构建

```bash
git clone https://github.com/FurryXinkong/FurAgent.git
cd FurAgent

# Android Debug APK → app/build/outputs/apk/debug/
./gradlew :app:assembleDebug

# 运行桌面端
./gradlew :desktopApp:run

# 打包桌面端安装包 → desktopApp/build/compose/binaries/
./gradlew :desktopApp:packageExe
```

共享层单测：

```bash
./gradlew :shared:jvmTest
```

---

## 可选增强组件

FurAgent 的完整能力依赖两个独立的开源项目。二者均为**可选**：不安装时基础功能不受影响，仅对应通道不可用。

### 组件与作用

| 组件 | 作用 | 不安装的影响 | 许可证 |
|---|---|---|---|
| [Shizuku](https://github.com/RikkaApps/Shizuku) | 以 `shell` 身份执行命令、读取系统状态 | `execute_shell` 与部分系统级操作不可用 | Apache-2.0 |
| [Termux](https://github.com/termux/termux-app) | 提供完整 Linux 用户态（python / ffmpeg / git / node / gcc…） | 只能使用内置 Python 运行时，无法安装系统级命令行工具 | GPL-3.0（以官方仓库 LICENSE 为准） |

### 分发声明

**FurAgent 不打包、不镜像、不转分发 Shizuku 与 Termux。**

应用内的「设置 → 增强组件」页面只做三件事：

1. 列出官方发布渠道（含最新发行页）并提供跳转；
2. 检测本机安装与配置状态，指出还缺哪一步；
3. 引导用户完成必要的配置。

安装与更新一律由用户通过官方渠道完成。这样做的原因：

- Termux 官方要求分发走 F-Droid / GitHub Release，自行重打包会破坏签名链，导致无法升级、插件不互通；
- 从官方渠道安装的版本才能持续获得安全更新，也避免分发方承担「分发过期版本」的责任。

**Termux 版本提示**：请勿安装 Google Play 上的 Termux —— 该版本已停止维护（停留在 0.101），签名与 F-Droid / GitHub 版不同，会导致无法安装插件、无法升级。

### Termux 接入方式

FurAgent 提供两条通道，**默认走本地 HTTP 服务端**，`com.termux.RUN_COMMAND` 仅作兜底。两条通道都不在 Termux 私有目录里查找二进制，也不需要用户填写任何路径 —— 命令始终在 Termux 自身的 `$PREFIX` / `$PATH` / `$HOME` 中执行。

#### 主通道：本地 HTTP 服务端

Android 12 起，后台应用不允许启动前台服务。Termux 的 `RunCommandService` 最后一步正是 `startForegroundService`，因此当 Termux 处于后台且没有活动前台服务时，这一步会被系统拒绝：命令不执行，结果也永远回不来，客户端只看到超时。该限制无法通过调整 Intent 参数绕过。

解决办法是让 Termux 中常驻一个普通进程，由它执行命令：

- 仅监听 `127.0.0.1:8765`，不对外网开放；
- 随机 token 鉴权，token 由应用生成并经启动命令传入；
- `POST /exec` 返回 `stdout`、`stderr` 与退出码，超时由服务端自行终止进程；
- 一次启动长期有效，不再触发任何服务启动限制。

首次需在 Termux 中执行一次启动命令（应用内「增强组件 → 复制启动命令」，会自动安装 python、写入服务端脚本并自检）：

```bash
# 由应用生成，形如：
command -v python >/dev/null 2>&1 || pkg install -y python; mkdir -p ~/.furagent; \
echo '<base64 编码的服务端脚本>' | base64 -d > ~/.furagent/server.py; \
FURAGENT_TOKEN='<本次安装的随机 token>' nohup python ~/.furagent/server.py >~/.furagent/server.log 2>&1 & \
curl -s -m 3 http://127.0.0.1:8765/ping
```

这一步必须由用户手动完成：FurAgent 与 Shizuku 均无法以 Termux 的 uid 启动进程（`run-as` 仅对 debuggable 应用有效）。安装 Termux:Boot 后可使用应用提供的开机钩子实现自启。

#### 兜底通道：`com.termux.RUN_COMMAND`

服务端未运行时退回官方接口，需要：

1. 在应用内授予 `RUN_COMMAND` 权限；
2. 在 Termux 中开启 `allow-external-apps`，并**将 Termux 从最近任务移除后重新打开**（该开关在进程启动时读入内存，`termux-reload-settings` 通常只重载样式）：

```bash
mkdir -p ~/.termux; sed -i '/^[[:space:]]*#\?[[:space:]]*allow-external-apps[[:space:]]*=/d' ~/.termux/termux.properties 2>/dev/null; echo 'allow-external-apps=true' >> ~/.termux/termux.properties; termux-reload-settings; cat ~/.termux/termux.properties
```

该通道依赖 `startForegroundService`，**仅在 Termux 处于前台时可靠**，因此只作为应急手段。

> **版本要求**：`RUN_COMMAND` 自 Termux 0.109 起提供。Google Play 上的版本停留在 0.101，不包含该接口。请使用 F-Droid 或 GitHub Release 版本。

### Termux 网络行为

在 Termux 中执行的命令与手动敲命令使用同一个 uid、同一份 `INTERNET` 权限，**不会因为经由 Intent 或本地 HTTP 触发而失去网络**。

需要区分两条链路：

| 链路 | 依赖网络 | 断网时表现 |
|---|---|---|
| 控制通道（本地 HTTP 走 loopback / Intent 下发） | 否 | 正常 |
| 命令内部（`pkg` / `pip` / `curl` 等下载） | 是 | 失败或超时 |

因此断网时本地命令照常可执行，只有需要下载的步骤会失败。遇到超时或安装失败时，`termux(op=net)` 会区分三种情况并给出修复步骤：DNS 解析异常、系统限制了 Termux 的后台联网、或设备本身离线。最常见的原因是系统对 Termux 的「后台数据」限制或电池优化，而非接口本身。

---

## 权限说明（Android）

| 权限 | 用途 | 风险 |
|---|---|---|
| 通知 | 前台服务、任务状态 | 低 |
| 无障碍服务 | 读取 UI 树、模拟点击与手势 | **高**：可读取屏幕内容 |
| 悬浮窗 | 悬浮助手与运行状态展示 | 中 |
| 本地网络 | 与桌面端互联、文件传输 | 中 |
| Shizuku | 以 shell 身份执行命令 | **高**：接近系统级操作 |
| 通知使用权 | 读取通知、控制媒体播放 | 中 |
| 电池优化白名单 | 保证定时任务与后台任务可靠执行 | 中 |

所有权限均按需授予，拒绝后仅对应功能不可用。

---

## 安全模型

- **数据本地化**：会话、记忆、知识库、配置与文件全部存储于本地，无云端账号体系。
- **网络行为**：除用户主动配置的模型 API 请求与局域网内设备互联外，不包含遥测或数据回传逻辑。
- **凭据存储**：API Key 等敏感字段在配置中以混淆形式落盘，**不构成加密**。共享设备上请谨慎使用。
- **高权限能力**：无障碍、Shell、命令执行、文件写入均属高权限操作。启用前请确认设备可信，并理解模型自动调用工具可能产生副作用。
- **自动化风险**：定时任务与子代理可能在用户不在场时执行工具。建议从低风险任务开始验证。
- **危险操作拦截**：Shell 通道与 Termux 通道共用同一套删除类命令拦截规则，不允许通过切换通道绕过。

---

## 已知限制

- 界面与交互未做系统性打磨，不同厂商 ROM 上可能存在适配问题。
- 错误处理粒度较粗，异常场景需要查看运行日志定位。
- 两端功能不完全对称，部分工具仅在单一平台可用。
- 文档可能滞后于代码实现。
- 未针对多用户、多设备并发场景做充分验证。

---

## 记忆质量评测

记忆系统有一套独立于单元测试的确定性评测集，用于判断检索参数调整后质量是升是降：
58 条 v1 案例（50 核心 + 8 反事实），覆盖精确回忆、跨会话、时间变化、关联事件、冲突识别、无关过滤、画像一致性、长期连续性。
运行 `./gradlew :shared:jvmTest --tests "net.xinkong.furagent.shared.MemoryEval"` 生成报告，
基线见 `memory-evaluation/reports/baseline.json`，指标口径与当前短板见 `memory-evaluation/README.md`。
调整 BM25 / MMR / 时间衰减 / 向量融合参数时，务必用 `latest.json` 与基线对比，不要只看单条指标。

---

## 开发与贡献

欢迎提交 Issue 与 Pull Request。

- 提交前请确保 `./gradlew :shared:jvmTest` 通过。
- 涉及平台工具的新增或修改，请同步更新对应工具的 JSON Schema 与系统提示词中的使用说明。
- 代码风格与既有实现保持一致；较大改动建议先开 Issue 讨论方向。
- 不接受以下内容：内置或转分发第三方 APK、绕过系统权限模型的实现、引入遥测或数据回传的改动。

---

## 许可证

本项目基于 **Apache License 2.0** 发布，许可证全文见 [LICENSE](LICENSE)。

### 第三方资源

本项目内置 **MiSans 字体**（`shared/src/commonMain/composeResources/font/misans_vf.ttf`），由小米科技有限责任公司开发，面向全球免费商用。该字体**不受本项目 Apache-2.0 约束**，权利归小米所有。依据小米官方要求，使用方应注明使用了 MiSans 字体，详见 [NOTICE](NOTICE)。

其余第三方组件与完整声明见 [NOTICE](NOTICE)。

本项目与 Shizuku、Termux 的开发者无隶属关系，仅通过其公开接口协作。

---

## 联系

- 作者：是新空啊
- QQ 群：529750578 —— [点击加入【FurAgent】](https://qm.qq.com/q/izzWIINmqA)
- Bilibili：[@Xinkong](https://space.bilibili.com/454325752)
- Issues：[github.com/FurryXinkong/FurAgent/issues](https://github.com/FurryXinkong/FurAgent/issues)
