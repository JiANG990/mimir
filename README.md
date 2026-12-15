# Mimir

[![Release](https://img.shields.io/github/v/release/JiANG990/mimir?color=blue)](https://github.com/JiANG990/mimir/releases)
[![Build](https://github.com/JiANG990/mimir/actions/workflows/build.yml/badge.svg)](https://github.com/JiANG990/mimir/actions/workflows/build.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)
[![Android 7+](https://img.shields.io/badge/Android-7%2B-3ddc84?logo=android&logoColor=white)](#快速开始)
[![MCP](https://img.shields.io/badge/MCP-2026--07--28%20%2B%202025--06--18-8a2be2)](docs/protocol.md)

**Android 整机 MCP 网关**：在手机上常驻一个局域网 HTTP MCP 服务器，把整机能力（shell、文件、应用、截图、输入、日志、崩溃现场）暴露给任意 MCP 客户端，让 AI 直接完成「装 → 跑 → 看 → 修」的闭环。

> **English** — Mimir is an Android app (Kotlin) that runs a local MCP (Model Context Protocol) server on your phone and exposes whole-device capabilities — shell (Root/Shizuku), packages, logcat, files, screen, input, UI tree, network, crash dumps — to any MCP client. 31 structured tools in 4 capability packs, approval tokens + undo for writes, schema & path guards, self-check, dual protocol era (`2026-07-28` stateless + `2025-06-18` legacy), MIT. Built so an AI agent can close the "install → run → inspect → fix" loop on a real device.

> 本项目由 AI 编写与维护。代码、文档、提交记录与发布产物均由 AI 参与产出，人类负责提需求、评审与真机验收。提 issue / PR 前请知悉：回复与改动同样可能来自 AI。

当前版本 **0.11.5**（`versionCode 108`）。同时支持 MCP `2026-07-28`（现代、无状态）与 `2025-06-18`（legacy、会话式），Streamable HTTP，端点 `POST /mcp`；现代客户端由 `server/discover` 自动协商，不再需要 `initialize` 会话。设计细节见 [docs/design.md](docs/design.md)，项目背景见 [docs/intro.md](docs/intro.md)，协议版本与请求头规则见 [docs/protocol.md](docs/protocol.md)。

## 特性

- **整机能力**：31 个工具，分 `core` / `dev` / `debug` / `apps` 四个能力包，按需开启，默认不把上下文塞满（`debug` 包默认关闭，默认可见 27 个）。
- **两种特权后端**：Root（libsu，uid 0）与 Shizuku（uid 2000），启动时自动选优；都没有时进入受限档，只保留不需要特权的工具。
- **写操作审批**：校验 → 签发批准令牌 → 人工确认 → 执行，令牌与 arguments 摘要绑定，有效期 5 分钟，参数改动即失效。
- **三层参数校验**：网关层 `SchemaGuard` 按 `inputSchema` 校验 `required` / `type` / `enum` / 值域 / 长度，再交给各工具 `validate()` 做业务语义校验，最后才执行；全部发生在签发令牌之前。
- **统一路径策略**：`PathPolicy` 集中管理受保护路径与可写例外，`file` 与 `download` 共用，畸形路径在审批前就被识别。
- **可撤销**：`UndoStore` 为写操作落快照，保留 24 小时；`undo apply` 在签发令牌前做状态比对，状态不符返回 `undo_stale`，不消耗撤销点。
- **服务端裁剪**：`dumpsys`、`logcat`、崩溃栈、截图与 UI 树都有明确上限，绝不把几 MB 原文塞进模型上下文。
- **自检工具**：`selfcheck` 把 schema 声明变成可执行断言跑一遍全工具，任何「声明与实现脱节」都能当场暴露。
- **应用内更新**：可检查 GitHub Releases 并直接下载安装新版本。
- **MIT 许可**，构建统一在 GitHub Actions 完成，产物发布到 Releases。

## 它解决什么问题

AI 能写代码、能跑 CI，但在真机上仍然**看不见、点不了、验证不了**：包装上了吗？崩了吗？界面卡在哪？Mimir 把手机的系统事实做成 MCP 工具，让 AI 自己完成验证闭环，不用人拿着手机来回搬。

| 与谁比 | 区别 |
|---|---|
| `adb` | 免数据线、免电脑常驻；局域网/隧道内 HTTP MCP，AI 客户端直接连 |
| Termux + 裸 shell MCP | 不是一条裸 shell：31 个结构化工具 + schema 校验 + 审批令牌 + 撤销 + 自检，失败可判定 |
| UI 自动化（Appium 等） | 面向 AI 设计的整机视角：进程、日志、崩溃、网络、应用、文件与 UI 都有 |

```mermaid
flowchart LR
    AI["AI 客户端<br/>(MCP over HTTP)"] -->|Bearer 令牌 + 网段白名单| G["Mimir 网关<br/>POST /mcp"]
    G --> M["McpServer<br/>双 era + 工具描述分档"]
    M --> R["ToolRegistry<br/>SchemaGuard + 审批令牌 + Undo + selfcheck"]
    R --> B["特权后端<br/>Root / Shizuku / 受限降级"]
    B --> D["Android 系统事实<br/>进程 · 日志 · 包 · 文件 · UI · 网络"]
    R --> L["LogBus · mimir://logs / diagnose / selfcheck"]
```

## 快速开始

### 1. 安装

从 [GitHub Releases](https://github.com/JiANG990/mimir/releases) 下载最新 APK 安装；也可以自行从 Actions 的 `mimir-debug-apk` artifact 取构建产物。安装时需允许「安装未知来源应用」。

```bash
adb install -r mimir-debug.apk
```

### 2. 启动网关

1. 打开 App，授予通知权限（前台服务需要）；
2. Root 设备会弹一次 su 授权（KernelSU / Magisk），授权后状态页显示「当前后端 Root」；
3. 在「状态」页启动网关。默认**仅本机**监听 `127.0.0.1:8848`；
4. 需要其他设备连接时，把「监听范围」切到局域网（`0.0.0.0:8848`），并在「网段白名单」加入当前 WiFi 网段（如 `192.168.31.0/24`），保存后立即生效。白名单为空时局域网请求一律 403；回环地址默认免检。

### 3. 取得令牌

「令牌」页可复制 Bearer 令牌与 MCP 客户端配置。令牌 256 bit 随机、Base64URL 无填充，经 Android Keystore AES-256-GCM 加密后落盘；重置令牌会同时清空全部会话。

### 4. 配置 MCP 客户端

把 `<手机IP>` 与 `<token>` 换成实际值：

```json
{
  "mcpServers": {
    "mimir": {
      "type": "http",
      "url": "http://<手机IP>:8848/mcp",
      "headers": {
        "Authorization": "Bearer <token>"
      }
    }
  }
}
```

### 5. curl 自检

现代协议（2026-07-28，无状态）：每个请求在 `params._meta` 里带 `protocolVersion`，并带齐
`MCP-Protocol-Version` / `Mcp-Method`（`tools/call`、`resources/read` 还要 `Mcp-Name`）三个头。

```bash
# server/discover：无会话，返回 supportedVersions 与 capabilities
curl -s http://127.0.0.1:8848/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <token>' \
  -H 'MCP-Protocol-Version: 2026-07-28' \
  -H 'Mcp-Method: server/discover' \
  -d '{"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}'

# tools/call
curl -s http://127.0.0.1:8848/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <token>' \
  -H 'MCP-Protocol-Version: 2026-07-28' \
  -H 'Mcp-Method: tools/call' \
  -H 'Mcp-Name: clock' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"clock","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}'
```

legacy 客户端仍可走 `initialize`：响应头返回 `Mcp-Session-Id`，后续请求回填该头，`DELETE /mcp` 结束会话。
`notifications/initialized` 返回 HTTP 202 空 body；`GET /mcp` 在现代规范下返回 405。

## 工具一览

工具只在「后端具备所需能力 + 所属能力包已开启」时出现在 `tools/list`；看不到就是当前真做不了。

### core（核心，默认开启）

| 工具 | 作用 | 风险 |
|---|---|---|
| `diagnose` | 自述运行状态：监听、accept 线程、计数、后端、白名单、最近错误 | safe |
| `selfcheck` | 把 schema 声明变成可执行断言跑全工具，只读无副作用 | safe |
| `shell` | 以特权后端身份执行命令（Root=uid 0 / Shizuku=uid 2000） | dangerous |
| `shell_ro` | 只读查询：白名单校验 + 拒绝管道/重定向/状态改写子命令，无需批准 | safe |
| `logcat` | 读最近日志，支持行数、关键字、pid 过滤 | safe |
| `pkg_list` | 列出已安装应用（系统/第三方、启用状态、版本、APK 路径） | safe |
| `pkg_manage` | 安装（本地路径或 URL）/卸载/停止/禁用/启用，`clear` 会擦数据 | dangerous |
| `screen` | 截图，返回文件路径与宽高，不回 base64；`scale` 须在 0.1–1.0 | sensitive |
| `input` | 注入点击/滑动/ASCII 文本/按键；非 ASCII 文本用 `clipboard_set` + 粘贴 | sensitive |
| `clock` | 读取设备时区、当前 epoch 毫秒、UTC 时间、时区偏移与开机时长 | safe |

### dev（开发，默认开启）

| 工具 | 作用 | 风险 |
|---|---|---|
| `file` | read/write/list/stat/delete，单次读写上限 1 MiB，受保护路径需 `force` | sensitive |
| `settings` | 读写 `system` / `secure` / `global` 命名空间 | sensitive |
| `su_shell` | 仅 Root 后端，以 uid 0 执行，可指定 cwd | dangerous |
| `download` | 从 http(s) URL 下载文件到设备（上限 200 MiB，支持 sha256 校验） | sensitive |
| `ui` | `uiautomator dump` 出节点树（压缩空白，上限 64 KiB） | sensitive |
| `env` | SDK/ABI/屏幕密度/locale/机型等环境事实，无参数 | safe |
| `job` | 异步长命令：start/status/list/kill，以应用身份运行 | sensitive |
| `clipboard_get` | 读剪贴板（Android 10+ 仅前台可读） | sensitive |
| `clipboard_set` | 写剪贴板，支持中文与表情，上限 65536 字符 | sensitive |
| `undo` | 列出/执行撤销点：file 写删、settings put、pkg disable 可回滚 | sensitive |
| `app_info` | 版本、签名、ABI、权限、系统应用标记 | safe |
| `forward` | 设备侧 TCP 代理（socat），默认只听 `127.0.0.1`，`allow_lan` 才开放局域网 | dangerous |
| `update` | 查询 / 下载 / 安装应用自更新；`install` 需审批并绑定 `artifact_digest` | sensitive |
| `plan` | 多条操作合成一份清单整份批准（实验功能，默认关闭） | sensitive |

### debug（调试，默认关闭）

| 工具 | 作用 | 风险 |
|---|---|---|
| `crash` | dropbox / anr / tombstone 崩溃摘要，每条裁剪到时间、原因、堆栈前 40 行，总计 ≤ 8 KiB | sensitive |
| `perf` | mem / gfx / cpu / threads 采样摘要，总输出 ≤ 8 KiB | sensitive |
| `activity` | 前台 Activity、可见窗口、焦点窗口 | sensitive |
| `monkey` | 限定单包随机事件，拒绝系统应用，事件上限 1000 | dangerous |

### apps（架构补充，默认开启）

| 工具 | 作用 | 风险 |
|---|---|---|
| `net` | 只读网络事实：links / routes / dns / conns，缺数据时显式 `degraded` | sensitive |
| `wait` | 轮询等待端口 / 包 / 日志正则 / 网关 accept 恢复，命中即返回 | safe |
| `mcp_apps` | 列出已登记的 App MCP 端点；代理路由尚未提供，现返回空列表与说明 | sensitive |

### `tools/list` 参数与 `mimir://tools`

客户端每轮都会把 tools 数组带进模型请求，所以 `tools/list` 默认只返回 ≤40 字的中文短描述（字段名仍是 `description`，客户端无需改动）；完整说明与参数细节按需读取只读资源 `mimir://tools`。返回里的 `list_mode` 始终存在，如实标注本次模式（`verbose`、`description_mode`、`compact`、`only`）。

| 参数 | 取值 | 作用 |
|---|---|---|
| 默认（不传） | — | `description` 为短描述，仍带完整 `inputSchema` |
| `verbose` | `true` | `description` 返回完整说明（不再截短） |
| `compact` | `true` | 省略 `inputSchema`（可与 `verbose` 同时使用） |
| `only` | 字符串数组 | 按工具名或分组别名过滤，可混用 |

`only` 分组别名（大小写不敏感，可与工具名混用）：

| 别名 | 含义 | 当前成员（示例，按实现动态判定） |
|---|---|---|
| `readonly` | `readOnly == true` 的工具 | `diagnose`、`selfcheck`、`logcat`、`shell_ro`、`pkg_list`、`env`、`clock`、`app_info`、`clipboard_get`、`net`、`wait`、`mcp_apps` |
| `device` | 采集/查看设备状态的观测类工具 | `diagnose`、`logcat`、`env`、`clock`、`pkg_list`、`app_info`、`screen`、`ui`、`crash`、`perf`、`activity`、`net` |
| `dev` | `ToolPackage.DEV` 包 | `file`、`settings`、`su_shell`、`download`、`ui`、`env`、`job`、`clipboard_get`、`clipboard_set`、`undo`、`app_info`、`forward`、`update`、`plan` |
| `debug` | `ToolPackage.DEBUG` 包 | `crash`、`perf`、`activity`、`monkey` |
| `core` | `ToolPackage.CORE` 包 | `diagnose`、`selfcheck`、`shell`、`shell_ro`、`logcat`、`pkg_list`、`pkg_manage`、`screen`、`input`、`clock` |
| `apps` | `ToolPackage.APPS` 包 | `net`、`wait`、`mcp_apps` |
| `all` | 全部可见工具（等价于不传） | — |

`only` 里未知的**工具名或分组名**不会报错，也不会匹配任何工具（沿用既有行为）：只传未知名字时返回空列表，混入已知名字时只返回命中的工具；`list_mode.only` 原样回显传入的名字。

`mimir://tools`（只读，`text/markdown`）：列出全部可见工具的完整 `description`、能力包、是否只读、风险等级，以及每个参数的名字/类型/必填/可选值/说明。`resources/read` 可带 `params.only`（与 `tools/list` 的 `only` 同语义，支持分组别名）只读取子集。

`mimir://logs`（只读，`application/json`）：网关自身运行日志（内存环形缓冲，最近 200 条），含启动/停止、冻结与错误记录、工具调用审计摘要（已脱敏）。`resources/read` 支持可选参数 `level`（`INFO` / `WARN` / `ERROR`，逗号分隔字符串或数组）、`since_ms`（epoch 毫秒）、`limit`（1–200，默认 50），按时间正序返回最近匹配的条目；进程重启即清空，完整落盘日志在 `filesDir/mimir.log`。

## 安全模型

- **网段白名单**：只认 TCP 对端地址，`X-Forwarded-For` / `X-Real-IP` 完全不参与判定；未命中返回 403 且无响应体。
- **Bearer 令牌**：256 bit 随机、Base64URL 无填充；Keystore AES-256-GCM 加密存储；常量时间比较；重置即清空全部会话。
- **限速**：每 IP 60 req/min 滑动窗口，超出返回 429（带 `Retry-After` 与结构化 body）；连续 5 次 401 冷却 10 分钟，期间返回 403。
- **审批**：会改变设备状态的工具在签发批准令牌前完成 schema 与语义校验；令牌绑定 tool + arguments 摘要，5 分钟有效，参数必须完全一致才能执行。
- **路径保护**：`PathPolicy` 对系统关键路径做整树/自身保护，可写例外只放行 `/data/local/tmp` 这类明确位置；`file` 与 `download` 共用同一判定，判定发生在审批之前。
- **撤销**：写操作快照保留 24 小时；`undo apply` 先在签发令牌前比对当前状态，不符返回 `undo_stale` 且不消耗撤销点。
- **明文 HTTP**：v1 不做 TLS，安全性由白名单 + 令牌 + 限速三层兜底。**仅限可信局域网使用，不要把端口暴露到公网**；需要远程访问请走加密隧道。

## 常见问题

**连不上 / 一直 403**
检查白名单里是否有当前 WiFi 网段，以及监听范围是否为局域网；`X-Forwarded-For` 不参与判定，反代场景需保证 TCP 对端在网段内。

**只有本机能用**
默认监听 `127.0.0.1`。到「状态」页把监听范围切到 `0.0.0.0`，并在白名单加入网段，保存后自动重启监听。

**返回 429**
触发每 IP 60 req/min 限速。按响应里的 `Retry-After` 退避；批量操作请合并请求。

**后端显示「受限」**
没有检测到 Root 或 Shizuku。Root 设备确认 su 授权弹窗；Shizuku 需安装并激活，且开放所需权限。受限档只保留不需要特权的工具，属于预期降级。

**工具比我预期的少**
工具只在后端能力满足且所属能力包开启时出现。`debug` 包默认关闭，可在能力页开启；Shizuku 后端只开放已实现的能力子集。

**装不上 APK / unknown source**
系统拦截了未知来源安装。到系统设置里允许当前 App 安装未知应用，或改用 `adb install`。

**升级后行为变了**
新版本可在应用内「检查更新」直接升级，也可从 Releases 下载。升级不会清空令牌与设置，但重置令牌会清空全部会话。

## 开发与构建

本仓库**不在手机上编译**：本地只改代码，构建统一走 GitHub Actions。

- push 到 `main` 或手动触发 `build` workflow，产出 `mimir-debug-apk` artifact；
- 打 tag 后同一 workflow 会把 APK 发布到 GitHub Releases，应用内更新读取的就是这里；
- 构建环境：JDK 17、Android SDK Platform 35、Build-Tools 35.x、Gradle 8.9（仓库不提交 wrapper jar，用命令行 Gradle）；AGP 8.7.3 / Kotlin 2.0.21 / Compose BOM 2024.10.00。
- `assembleDebug` 前置自动跑 `testDebugUnitTest`（JVM 单测，含 HTTP 韧性回归 `HttpGatewayResilienceTest`，失败则不出包）；真机/本机手动复测用 `python3 tools/verify_http_resilience.py --port <端口> --token <token>`。

有 Android SDK 的机器上本地构建：

```bash
export ANDROID_HOME=$HOME/Android/Sdk
gradle assembleDebug
```

发布流程：改 `versionCode` / `versionName` → push → CI 出包 → Release 生成，应用内检查更新即可看到新版本。

## 目录结构

```
mimir/
├── app/src/main/java/io/github/jiang990/mimir/
│   ├── ui/          # Compose 页面（状态 / 令牌 / 日志 / 能力）
│   ├── service/     # GatewayService、BootReceiver
│   ├── mcp/         # JSON-RPC、McpServer、SessionStore、HttpGatewayServer
│   ├── security/    # TokenStore、IpWhitelist、RateLimiter、Redactor
│   ├── privilege/   # Root / Shizuku / Restricted 后端与探测
│   ├── shell/       # ShellRunner（懒加载、超时、串行化、异常归一）
│   ├── tools/       # ToolRegistry + 工具、SchemaGuard、PathPolicy、UndoStore
│   ├── update/      # 检查更新与安装
│   ├── settings/    # DataStore 设置
│   ├── log/         # 内存日志（脱敏）
│   └── state/       # 服务 → UI 的共享 StateFlow
├── docs/design.md
├── docs/intro.md
└── .github/workflows/build.yml
```

## 文档

- [设计文档](docs/design.md)：协议、安全、工具签名与里程碑
- [协议版本与 server/discover](docs/protocol.md)：支持的版本、探测字段、版本协商与易误判点
- [项目简介](docs/intro.md)：为什么需要它、三层分工、能力清单

## 相关项目

- [**Bifrost（彩虹桥）**](https://github.com/JiANG990/bifrost-singbox) — 同一作者的 Android 网络层 MCP：基于 sing-box，按 Wi-Fi（SSID）自动切换出站模式与 DNS，内置 MCP 服务器供 AI 查状态与切换出站。整机层用 Mimir，网络层用 Bifrost。

## 许可

MIT。仅供自有设备的调试与自动化使用；本工具提供的能力等价于把设备控制权交给网络对端，请自行评估并承担风险。
