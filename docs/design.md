# Mimir — Android 整机 MCP 网关 设计文档

> **现状勘误（优先于下文）**：本文件大量章节写于早期（v1.3，22 工具），与当前实现不一致的地方以本清单为准，细节看代码与 [README](../README.md)。
>
> - 项目中文名 **Mimir**，不再使用 Heimdall / Bifrost 的命名叙述。
> - 工具 **28 个**，分 `core` / `dev` / `debug` / `apps` 四个能力包；默认开启 core、dev、apps，`debug` 默认关闭。
> - 后端只有 **Root（libsu）** 与 **Shizuku**，启动时自动选优，都没有时进入受限档；**ADB 后端已废弃**（设备侧没有 adb server）。下文所有 ADB 相关章节、优先级 `Root > Shizuku > ADB > 受限`、M6「ADB 后端」里程碑均不再成立。
> - 传输是**手写 HTTP/1.1**（`android.system.Os` AF_INET socket），不是 Ktor；`GET /health` + `POST /mcp` + `DELETE /mcp`。
> - `forward` 不再依赖 `adb forward`，改为**设备侧 socat TCP 代理**：默认只 bind `127.0.0.1`，`allow_lan:true` 才对局域网开放；设备上没有 socat 时返回 `socat_not_available`，不伪造成功。
> - 参数校验分三层：网关层 `SchemaGuard`（按 `inputSchema` 校验 required/type/enum/minimum/maximum/minLength/maxLength，支持 `x-error-hint`）→ 各工具 `validate()`（业务语义）→ 执行，全部发生在签发批准令牌之前。
> - 路径参数统一走 `PathPolicy`（整树保护 / 仅自身保护 / 可写例外 `/data/local/tmp` / 畸形路径识别），`file` 与 `download` 共用。
> - 命令串长度统一 `CmdArgs.MAX_CMD_CHARS = 65536`，`shell` / `su_shell` / `job` 共用。
> - 撤销链路：`UndoStore` 快照 24 小时 TTL，`reversible` 由快照是否真的落盘算出，`undo apply` 在签发令牌前做 `preflight` 状态比对（不符返回 `undo_stale`，不消耗撤销点）。
> - 新增只读工具 `shell_ro`、`pkg_list`、`selfcheck`；`selfcheck` 把 schema 声明变成可执行断言跑一遍全工具。
> - 应用内可检查 GitHub Releases 并直接升级（OTA）。
> - 下文提到的 M6 ADB、M7 无障碍/录屏、M8 SSE 与 artifact 句柄、M9 BLE 均未开始。
>
> 包名：`io.github.jiang990.mimir`。当前实现版本 0.11.0（`versionCode 103`）。

---

## 0. v0 范围（当前阶段，先做这个）

只做「iPhone 上通过 MCP 远程开发 Android App」的闭环，其余能力全部押后。

- **工具 5 个**：`pkg`（支持 `url` 直接安装）、`shell`、`logcat`、`screen`、`input`
- **传输**：局域网 HTTP + 网段白名单 + Bearer 令牌 + 限速
- **后端 2 个**：Root（libsu）、Shizuku（Shizuku API，Binder → uid 2000）。ADB 与 Restricted 押后
- **UI 3 页**：启动开关（含监听地址/后端状态）、令牌与连接信息、日志
- **编译不放在手机上**：代码走 GitHub Actions，手机只负责装包、跑、看日志、点屏幕

验收：iPhone 上的 MCP 客户端连上后，能依次完成「列出已装包 → 从 URL 装一个 APK → 看 logcat → 截图 → 点一下屏幕」。

### 0.1 开发闭环补充工具（一并实现）

| 工具 | 为什么必须有 |
|---|---|
| `file` | 读写工程/配置、导出 logcat 文件；`pkg` 装完要读配置就得有它 |
| `download` | 从 URL 抓 CI 产物到本地（比 `pkg install url` 通用，能下任意文件） |
| `ui` | `uiautomator dump` 出 XML 节点树；AI 按 resource-id 定位比看截图准得多，也省 token |
| `env` | 返回 SDK/ABI/屏幕密度/locale/型号；AI 写适配代码（dp、字体、布局）的唯一依据 |
| `job` | 异步执行长命令（构建、抓包、批量安装），返回 `job_id` 轮询；否则 30s 超时必炸 |
| `clipboard_get` / `clipboard_set` | **`input text` 不支持中文字符**，中文输入只能 set 剪贴板 + `KEYCODE_PASTE` |
| `app_info` | versionName/versionCode/签名/ABI/权限，判断装的是不是新版 |
| `forward` | `adb forward` 端口转发，调试 WebView / 本地服务 |
| `pkg` 扩展 | `pm clear`（重置测试状态）、`--user 0`、降级安装、split APK |

**两条硬经验**：① 一切可能超时的操作都要走 `job`，同步接口只留毫秒级工具；② 涉及中文、特殊字符、表情的输入一律走剪贴板，`input text` 只能 ASCII。

工具总数：核心 5 + 补充 9 = 14，全部归入 `dev` 能力包，默认只开核心 5。

### 0.2 职责边界

代码编辑在 iPhone 侧完成，构建在 GitHub Actions 完成，**MCP 不承担这两件事**，因此不提供 `git` 工具。本网关只负责四类动作：

```
装（download / pkg install） → 跑（shell / am / pkg） → 看（logcat / screen / ui / env / app_info） → 点（input / clipboard_set）
```

任何要求「在手机上改源码并提交」的场景都不在本版范围内。

### 0.3 调试分析工具（`debug` 包，默认关闭）

「装、跑、看、点」只能看到现象；真正能分析 bug 需要下面四个。

| 工具 | 输入 | 输出 | 权限 |
|---|---|---|---|
| `crash` | `{source:"dropbox\|anr\|tombstone\|all", package?, limit:20}` | 崩溃摘要：时间、异常类、堆栈前 40 行 | dropbox/anr 需 shell；`tombstone` 仅 root |
| `perf` | `{target:"mem\|gfx\|cpu\|threads", package, duration_ms?}` | meminfo 摘要 / 掉帧率 / CPU 占用 / Java 线程栈 | shell |
| `activity` | `{what:"top\|windows\|focus"}` | 当前 Activity、焦点窗口、输入法状态 | shell |
| `monkey` | `{package, events:500, throttle_ms:200, seed?}` | 是否崩溃 + 崩溃摘要 + 可复现 seed | shell |

**为什么 logcat 不够**：logcat 缓冲区会被冲掉，进程一挂就更别指望。`dumpsys dropbox` 存的是持久化的崩溃记录，`/data/anr/traces` 是 ANR 现场，`/data/tombstones` 是 native 崩溃栈——这三个才是「事后能查」的。

**输出必须服务端裁剪**：`dumpsys` 动辄几万行，全塞给模型等于烧钱。规则是「摘要内联 + 原文走 artifact 句柄」，只回状态、关键数字和堆栈前 40 行。

**`monkey` 是 dangerous 级**：它会随机乱点，可能触发拨号、短信、付费、删除。因此必须限定 `package`、默认排除系统应用、默认只跑 300 事件，且开关默认关闭。

### 0.4 三层架构补充工具（`core` / `apps` 包）

三层分工（Bifrost MCP 管网络配置、整机 MCP 管系统事实、目标 App MCP 管自身日志）要求整机 MCP 额外提供三个能力：

| 工具 | 输入 | 输出 | 为什么必须有 |
|---|---|---|---|
| `net` | `{target:"links\|routes\|dns\|conns"}` | 网卡列表（含 tun0 是否存在）、路由表、DNS、连接表 | 网络是否真的通只能由系统事实裁定；`dumpsys activity services` 会误报（服务注册过就算 up） |
| `wait` | `{until:"port:18100\|package:xxx\|log:PATTERN", timeout_ms:60000}` | 命中即返回，超时返回 `isError` | 装包→拉起→等 App MCP 端口就绪是固定时序，靠 sleep 盲等既慢又易超时 |
| `mcp_apps` | `{op:"list"}` + 路由 `POST /proxy/{name}/mcp` | 已发现的 App MCP 端点列表与代理转发 | 设备上会有多套 MCP（Bifrost 18080 + 各目标 App），代理后客户端只连一个地址 |

**`mcp_apps` 的代理规则**：只转发、不改写令牌；转发目标限定为回环地址与已登记端口，防止被当作开放代理。

工具总数：核心 5 + 开发 9 + 调试 5 + 架构补充 3 = **22**。

---

## 1. 目标与非目标

### 目标
在一个独立 Android App 里运行 MCP 服务器，把整机能力（shell、文件、应用、系统设置、屏幕、输入、日志）暴露为标准 MCP 工具，供局域网内的任意 MCP 客户端调用。

**面向他人使用**：不假设设备已 root。按可用特权自动降级——Root / Shizuku / ADB / 纯 App 权限，能力多的多给，能力少的少给，功能不崩。

### 非目标（v1 明确不做）
- 公网可达（Tailscale / Cloudflare Tunnel / frp）
- HTTPS / 自签证书
- iOS 客户端、Web 控制台
- 可靠自启（只做 best-effort）
- 自定义网卡绑定、多用户、多租户

---

## 2. 架构

```
┌─────────────────────────────────────────────┐
│ Android App (Kotlin)                        │
│                                             │
│  ┌───────────┐   binds    ┌──────────────┐  │
│  │ Ktor HTTP │◄───────────│ Foreground   │  │
│  │ Server    │            │ Service      │  │
│  └─────┬─────┘            └──────────────┘  │
│        │                                    │
│  ┌─────▼──────────────────────────────┐     │
│  │ Middleware                         │     │
│  │  1. peer IP ∈ subnet whitelist     │     │
│  │  2. Authorization: Bearer <token>  │     │
│  │  3. rate limit / failure cooldown  │     │
│  └─────┬──────────────────────────────┘     │
│        │                                    │
│  ┌─────▼─────┐    ┌────────────┐            │
│  │ MCP layer │───►│ Tool impls │──┐         │
│  │ JSON-RPC  │    └────────────┘  │         │
│  └───────────┘         ▲          │         │
│                        │          │         │
│              ┌─────────┴───────┐  │         │
│              │ PrivBackend     │  │         │
│              │ Root│Shizuku    │  │         │
│              │ Adb │Restricted │  │         │
│              └─────────────────┘  │         │
└───────────────────────────────────┼─────────┘
                                    │
   ┌────────────┬──────────────┬─────┴──────────┐
   │ libsu      │ Shizuku      │ adbd (dadb)    │  App 自身权限
   │ uid 0      │ Binder→2000  │ TCP→2000       │
   └────────────┴──────────────┴────────────────┘
```

单进程、单 Activity、单前台服务。UI 与服务同进程，通过 `StateFlow` 共享状态。

---

## 3. 传输与协议

- MCP 版本：`2026-07-28`（现代、无状态）与 `2025-06-18`（legacy、会话式）双 era
- 传输：Streamable HTTP，端点 `POST /mcp`；`GET /mcp` 返回 405
- 响应：`Content-Type: application/json`（不实现 SSE；工具均为短任务，上限 30s）
- 现代 era：`params._meta` 带 `protocolVersion` / `clientCapabilities`；HTTP 头 `MCP-Protocol-Version`、`Mcp-Method`、`Mcp-Name` 必带且与 body 一致；不建会话
- legacy era：`initialize` 响应头返回 `Mcp-Session-Id`（UUID），后续请求回填；服务端内存维护
- 实现方法：`server/discover`、`tools/list`、`tools/call`、`resources/list`、`resources/read`（现代）；`initialize`、`notifications/initialized`、`ping`（legacy）
- 未知/已移除方法：现代路径 HTTP 404 + `-32601`；legacy 路径 HTTP 200 + `-32601`

### 错误码约定
| 场景 | HTTP | JSON-RPC code |
|---|---|---|
| 白名单未命中 | 403 | —（不回 body） |
| 令牌缺失/错误 | 401 | —（最小信息） |
| 限速触发 | 429 | — |
| 工具不存在 | 200 | `-32602` |
| 工具执行超时 | 200 | 工具返回 `isError: true` |
| 内部异常 | 200 | `-32603` |
| 现代请求版本不支持 | 400 | `-32022` |
| 现代请求头与 body 不符 | 400 | `-32020` |
| 现代 `_meta` 缺必填项 | 400 | `-32602` |
| 现代未知方法 | 404 | `-32601` |

---

## 4. 安全模型

**三层，缺一不可。**

### 4.1 网段白名单（来源）
- 数据模型：`allowedSubnets: List<String>`，仅 CIDR
- 默认空；首次开启局域网时探测当前 WiFi 网段预填（如 `192.168.31.0/24`）
- 匹配取 TCP peer address，**绝不读 `X-Forwarded-For`**
- 拒绝 `/0`；裸 IP 补 `/32`/`/128`；归一化网络地址；去重；上限 16 条
- 未命中 → `403`，无 body
- 回环（`127.0.0.1`、`::1`）默认免检，设置项可关

### 4.2 令牌（身份）
- 256-bit 随机，Base64URL 无填充
- 存储：Keystore AES-GCM 加密后落 DataStore
- 常量时间比较；首次启动生成并展示；重置即踢掉所有会话

### 4.3 限速与失败冷却
- 每 IP 60 req/min（滑动窗口，内存）
- 连续 5 次 401 → 该 IP 冷却 10 分钟，期间 403 并记红日志

### 4.4 其他
- manifest 配 `network_security_config` 放行私网段明文（Android 9+ 必需）
- 日志脱敏：参数截断 200 字符；`key`/`password`/`token` 替换 `***`
- 工具风险分级：`safe` / `sensitive` / `dangerous`，`dangerous` 默认关闭

---

## 5. 特权后端抽象

产品要给没 root 的人用，所以「怎么执行」必须与「执行什么」解耦。

```kotlin
interface PrivBackend {
    val level: Level            // ROOT > SHIZUKU > ADB > RESTRICTED
    fun capabilities(): Set<Cap>
    suspend fun shell(cmd: String, timeoutMs: Int): ShellResult
    fun canRun(tool: String): Boolean
}
```

| 后端 | 获得方式 | 实际身份 | 能力 |
|---|---|---|---|
| **Root** | libsu + KernelSU/Magisk 授权 | uid 0 | 全能力：任意路径读写、`su`、改系统属性、装系统应用 |
| **Shizuku** | 装 Shizuku App 并激活，本 App 走 Binder | uid 2000（shell） | `pm`/`settings`/`input`/`screencap`/`am`/`dumpsys`/`cmd`；读 `/system` 与大部分 `/data`；**不能** `su`、不能改受保护分区 |
| **ADB** | 开启「无线调试」并配对，App 内置 dadb 作为 ADB 客户端连本机 adbd | uid 2000（shell） | 同 Shizuku，**额外**支持 `install -r`、`forward`、`uninstall`；连 `/data/local/tmp` 更顺 |
| **Restricted** | 无 | App 自身 uid | 无障碍（点击/滑动/读屏）、MediaProjection（截图）、通知与剪贴板、共享存储 |

**选择策略**：自动探测 `Root > Shizuku > ADB > Restricted`。Shizuku 排在 ADB 前面，因为它是常驻 Binder，不受端口漂移影响；ADB 的无线调试端口每次重启或重新开关都会变。

**关键规则**：当前后端不支持的工具**从 `tools/list` 里剔除**，不返回注定失败的工具。

### 5.1 工具 · 后端矩阵

| 工具 | Root | Shizuku | ADB | Restricted |
|---|---|---|---|---|
| `su_shell` | ✅ | ❌ | ❌ | ❌ |
| `shell` | ✅ | ✅ | ✅ | ❌ |
| `file` | ✅ 全盘 | ⚠️ 非 root 路径 | ⚠️ 非 root 路径 | ⚠️ 仅共享存储 |
| `pkg` | ✅ | ✅ 装/卸/停 | ✅ 装/卸/停 | ⚠️ 仅列出 |
| `settings` | ✅ | ✅ 读写 | ✅ 读写 | ⚠️ 仅读 |
| `screen` | ✅ | ✅ | ✅ | ✅ 媒体投影 |
| `input` | ✅ | ✅ | ✅ | ✅ 无障碍 |
| `logcat` | ✅ | ✅ | ✅ | ⚠️ 仅本 App |

**`shell` 与 `su_shell` 是两个工具**：前者用当前后端身份（0 / 2000），后者才提权。无 root 用户至少能用 `shell`。

### 5.2 ADB 后端的现实约束

- Android 11+ 的「无线调试」必须**配对**（随机端口 + 6 位码），配对后端口仍会随开关变化，App 要能从配对记录里重新协商
- 老系统可用 `adb tcpip 5555`，但前提是已经有一条 adb 连接或 root 权限——对普通用户等于不可达，所以主路径是配对
- 本机 App 连本机 adbd 属于常规操作，但仍要求无线调试保持开启；关掉就掉线，UI 要明确提示
- ADB 后端不持久：进程重启后需要重连，重连失败自动降级到下一档

---

## 6. 工具清单

统一返回 `content:[{type:"text", text:"<JSON 或纯文本>"}]`，失败 `isError:true`。

### 6.1 `su_shell`（dangerous，仅 Root）
```json
{ "cmd":"string", "timeout_ms":15000, "cwd":"/" }
```
返回 `{stdout, stderr, exit_code, elapsed_ms}`。无 root 时不注册。

### 6.2 `shell`（dangerous，Root/Shizuku/ADB）
```json
{ "cmd":"string", "timeout_ms":15000 }
```
同一身份下的普通 shell。

### 6.3 `file`（dangerous）
```json
{ "op":"read|write|list|stat|delete", "path":"/abs/path",
  "data_b64":"string?", "offset":0, "limit":65536 }
```
`read` 单次上限 64 KiB；`list` 返回 `[{name,type,size,mtime}]`。v1 不做路径沙箱，但每次调用记日志。

### 6.4 `pkg`（sensitive）
```json
{ "op":"list|install|uninstall|stop|disable|enable", "package":"string?", "apk_path":"string?" }
```
ADB 后端下 `install` 改走 adb 流，能装普通身份装不了的包。

### 6.5 `settings`（sensitive）
```json
{ "op":"get|put", "ns":"system|secure|global", "key":"string", "value":"string?" }
```

### 6.6 `screen`（sensitive）
```json
{ "op":"capture", "scale":0.5 }
```
特权后端：`screencap -p` → `/data/local/tmp/mcpd-<ts>.png`。
Restricted：MediaProjection 抓帧。
统一返回 `{path,width,height,bytes}`，不回 base64。

### 6.7 `input`（sensitive）
```json
{ "op":"tap|swipe|text|key", "x":0, "y":0, "x2":0, "y2":0,
  "duration_ms":300, "text":"string?", "keyevent":0 }
```
特权走 `input` 命令；Restricted 走无障碍 `dispatchGesture`。

### 6.8 `logcat`（safe）
```json
{ "lines":200, "filter":"string?", "pid":0 }
```

---

## 7. Android 组件

| 组件 | 说明 |
|---|---|
| `GatewayService` | 前台服务，`specialUse`，`START_STICKY`，持有 Ktor 与 partial wakelock |
| `BootReceiver` | 上次状态为运行中才尝试恢复 |
| `MainActivity` | 单 Activity，Compose，四 Tab |
| `ToolRegistry` | 按后端能力 + 用户开关双重过滤 |
| `BackendManager` | 探测/切换四后端，变化时通知 UI 与 ToolRegistry |
| `AccessibilityInputService` | 仅 Restricted 档 |
| `ScreenCaptureService` | MediaProjection 前台服务 |
| `AdbConnector` | dadb 客户端：配对、连接、重连、降级 |

### 权限
`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`FOREGROUND_SERVICE_MEDIA_PROJECTION`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`

### 网络配置
`network_security_config` 中 `base-config cleartextTrafficPermitted="true"`，安全由白名单中间件兜底。

---

## 8. UI（Compose + Material 3，四个 Tab）

### ① 状态
- 大开关：运行 / 停止
- 四行指标：监听地址、**当前后端**（Root/Shizuku/ADB/受限）、已连接客户端、本次调用数
- 连接信息卡：地址 + 掩码令牌 + 「复制 JSON 配置」
- 黄条：后端未激活 / ADB 已掉线 / 未加电池白名单 / 未开通知

### ② 能力
- 分组：特权 / 文件 / 应用 / 系统设置 / 屏幕与输入 / 日志
- 每行：名称、说明、风险标签、开关；**当前后端不支持的行置灰并注明原因**（如「需要 Root」「需要 ADB 无线调试」）
- 顶部「已启用 N / 8」

### ③ 日志
- 最近 200 条：时间、来源 IP、工具名、后端、耗时、结果摘要
- 危险工具标红；可导出 txt

### ④ 设置
- 绑定档位：仅本机 / 局域网
- 网段列表：增删、备注、最后命中时间
- 后端：自动 / 强制某档（调试）
- ADB：配对入口、连接状态、重新配对
- 令牌重置、开机自启、电池白名单引导、语言

### 首次引导（按后端分支）
1. 特权探测：Root 可用 → 直接授权；否则提示 Shizuku（装+激活）或 ADB（无线调试+配对）；都跳过则降级受限
2. 必要权限：通知、（受限档）无障碍与录屏
3. 电池白名单
4. 启动网关

---

## 9. 里程碑

| 阶段 | 交付 | 验收 |
|---|---|---|
| M1 | 骨架 + 前台服务 + `initialize`/`tools/list` | 本机 curl 返回 200 与工具列表 |
| M2 | `PrivBackend` 抽象 + Root 后端 + `su_shell`/`shell` | 电脑连上 `su -c id` 得 `uid=0` |
| M3 | 网段白名单 + 令牌 + 限速 | 非白名单 403；错令牌 5 次冷却 |
| M4 | 其余 6 工具 + 日志页 + 引导 | 8 个工具可列出并调用 |
| M5 | Shizuku 后端 + 矩阵过滤 | 无 root 设备 `su_shell` 不出现、`shell` 可用 |
| M6 | ADB 后端（dadb 配对/连接/降级） | 断开 Root 与 Shizuku 后，ADB 档仍能执行 `pm list packages` |
| M7 | 受限档（无障碍 + 录屏）+ release 签名 + README | 纯 App 权限下 `screen`/`input` 可用 |
| M8 | `McpTransport` 抽象落地 + artifact 句柄机制 | HTTP 下大响应自动转句柄，`GET /artifacts/{id}` 可取 |
| M9 | BLE transport（GATT 分帧、配对绑定） | 手机旁无 WiFi 时，BLE 通道可执行 `settings get` 并取回结果 |

---

## 10. 风险

| 风险 | 影响 | 缓解 |
|---|---|---|
| 国产 ROM 杀前台服务 | 网关掉线 | 电池白名单引导 + `onTaskRemoved` 重启 + 通知入口 |
| `su` 冷启动不可用 | 首次调用失败 | ShellRunner 懒加载 + 重试 + 明确文案 |
| Shizuku 激活门槛高 | 无 root 用户劝退 | 逐步骤引导；未激活就置灰不报错 |
| ADB 端口漂移 | 后端随机掉线 | 连接失败自动降级；UI 显示连接状态与重配入口 |
| 明文 HTTP 被拦 | 完全连不上 | M1 就配 `network_security_config` |
| 令牌泄露 | root 被接管 | 掩码、可重置、失败冷却、日志不落明文 |
| 白名单配错 | 自己连不上 | 日志显示来源 IP + 一键「允许该网段」 |

---

## 11. 目录结构

```
mcp-gateway/
├── app/src/main/java/io/github/<user>/mcpd/
│   ├── MainActivity.kt
│   ├── ui/            # Compose 四个 Tab
│   ├── service/       # GatewayService, BootReceiver, ScreenCaptureService
│   ├── privilege/     # PrivBackend, Root/Shizuku/Adb/Restricted
│   ├── adb/           # AdbConnector (dadb), 配对与重连
│   ├── mcp/           # JsonRpc, McpServer, SessionStore
│   ├── tools/         # 每个工具一个文件 + ToolRegistry
│   ├── security/      # IpWhitelist, TokenStore, RateLimiter
│   └── shell/         # ShellRunner
├── docs/design.md
└── .github/workflows/build.yml
```

---

## 12. 扩展设计：双通道（HTTP + BLE）与命令 broker

> v1 只实现 `HttpTransport`，本节定义接口与约定，保证后期加 BLE 时不返工。

### 12.1 原则
HTTP（局域网）与 BLE 不是两套服务，是**同一个 `McpServer` 的两个入口**，共享会话、命令、产物与状态。两条通道同时在线：手机在旁走 BLE 省电快，不在旁走网络。

### 12.2 传输抽象
```kotlin
interface McpTransport {
    val kind: Kind            // HTTP | BLE
    fun caps(): TransportCaps // maxRequest, maxResponse, supportsArtifact
    fun start(); fun stop()
}

data class TransportCaps(
    val maxRequestBytes: Int,
    val maxResponseBytes: Int,   // 超出则强制走 artifact
    val supportsServerPush: Boolean
)
```
`McpServer` 只认 `McpTransport`，不感知具体链路。

### 12.3 命令 broker（幂等 + 可续取）
```
tools/call ──► CommandBroker ──► 执行一次 ──► 结果缓存(cmdId, TTL 10min)
                   ▲      ▲
             HTTP 入口   BLE 入口
```
- 每个调用分配 `cmdId`（UUID）
- 客户端可带 `idempotency_key`；相同 key 在 TTL 内命中缓存，**不重复执行**（防 `pkg install` 跑两遍）
- BLE 掉线后客户端换 HTTP，用同一 `cmdId` 取结果：`tools/result {cmdId}`（自定义方法，非 MCP 标准，客户端可忽略）
- 缓存淘汰：LRU 200 条或 10 分钟

### 12.4 大产物用句柄，不内联
大结果（截图、文件、长日志）不塞进响应体：
```json
{ "artifact_id": "a7f3", "bytes": 3021338, "hint": "GET /artifacts/a7f3" }
```
- 存储：应用私有目录 `cache/artifacts/<id>`，TTL 30 分钟，启动时清理过期
- 拉取：`GET /artifacts/{id}`，同一套白名单 + 令牌
- BLE 通道下**强制**走句柄（`maxResponseBytes` 小）
- 工具返回前判断：`size > transport.caps.maxResponseBytes` → 自动替换为句柄

### 12.5 存在状态机
| 状态 | 判定 | 选路 |
|---|---|---|
| `NEAR` | BLE 已连接且 RSSI 有效 | 控制类优先 BLE；大产物走 HTTP |
| `FAR` | BLE 断开、HTTP 可达 | 全走 HTTP |
| `OFFLINE` | 均不可达 | — |

- `GET /info` 返回 `{transports:[{kind, caps}], presence:"NEAR", artifactBase:"/artifacts"}`
- 客户端据此选路，服务端不猜
- RSSI 用于低功耗近场判定（后期可加「靠近自动解锁」）

### 12.6 BLE 分帧（后期实现）
```
GATT Service (自定义 UUID)
 ├─ RX (write)     客户端 → 服务端
 ├─ TX (notify)    服务端 → 客户端
 └─ CTRL (write)   ACK / 窗口 / 重传
```
- 帧头：`magic(1) frameSeq(2) total(2) offset(2) flags(1) payload`
- 单帧 payload ≤ `MTU-7`（首次协商 MTU，Android 517 / iOS 185）
- 滑动窗口 ACK（窗口 4），超时 300ms 重传，3 次失败断连
- 首包承载 `Authorization` 令牌，后续沿用会话

### 12.7 安全
- HTTP：网段白名单 + 令牌（第 4 节）
- BLE：**配对绑定（LE Secure Connections）+ 令牌**双因子；未绑定设备连 GATT 即断开
- 两条通道共享同一令牌与重置语义；重置令牌 = 同时踢掉两条链路

### 12.8 双通道能力表
| 工具 | HTTP | BLE |
|---|---|---|
| `shell`/`su_shell`/`settings`/`pkg` | ✅ | ✅（短输出） |
| `logcat` | ✅ | ⚠️ 限 200 行 |
| `screen` | ✅ | ⚠️ 只回句柄，图走 HTTP |
| `file` | ✅ | ⚠️ 大文件只回句柄 |

---

## 13. 待用户确认

1. 包名与 App 名称（暂定 `mcpd` / 「MCP 网关」）
2. v1 不做 SSE 是否接受
3. 危险工具默认关闭是否符合预期
4. 后端优先级 `Root > Shizuku > ADB > 受限` 是否同意（ADB 排在 Shizuku 后因为端口会漂）
