# Mimir

Android 整机 MCP 网关：在手机上常驻一个局域网 HTTP MCP 服务器，把 shell、日志、截图、输入等整机能力暴露给局域网内的 MCP 客户端（例如 iPhone 上的 Claude Code / MCP 客户端），用于「远程开发 Android App」的闭环。

> **本项目由 AI 编写与维护。** 代码、设计文档、提交记录与发布产物均由 AI 代理生成，人类只负责提需求、评审和真机验收。提 issue / PR 前请知悉：回复与改动同样可能来自 AI。

> 本仓库当前是 **M2**：前台服务 + 手写 HTTP/1.1 MCP 服务 + 传输/安全三层中间件 + Root 后端 + **22 个可用工具**。完整设计见 [docs/design.md](docs/design.md)。

## M1 已实现

- `GatewayService` 前台服务（`specialUse`、`START_STICKY`、partial wakelock），启动/停止、开机 best-effort 恢复
- 手写 HTTP/1.1 传输（`android.system.Os` AF_INET socket，非 Ktor）：`GET /health` + `POST /mcp`，Streamable HTTP 语义，实现 `initialize` / `notifications/initialized` / `tools/list` / `tools/call` / `resources/list` / `resources/read` / `ping`
- `Mcp-Session-Id` 会话（30 分钟过期、最多 32 个、重置令牌清空全部会话）
- 安全三层：网段白名单（TCP peer address，不读 `X-Forwarded-For`，未命中 403 无 body）→ 限速 60 req/min/IP → Bearer 令牌（Keystore AES-GCM 加密存储、常量时间比较）；连续 5 次 401 冷却 10 分钟（期间 403）
- 特权后端：Root（libsu，uid 0）自动探测；Shizuku 为 M5 占位；无特权降级受限档
- 工具：`diagnose` 自检 + 21 个能力工具全部可用（见下方工具表）
- 资源：`mimir://self` —— Mimir 对自身状态的实时陈述（监听、accept 线程、计数、后端、白名单、最近错误）
- Compose 三页：状态 / 令牌与连接信息 / 日志；日志脱敏（`key`/`password`/`token` → `***`，参数截断 200 字符）

## 目录结构

```
mimir/
├── app/src/main/java/io/github/jiang990/mimir/
│   ├── MainActivity.kt
│   ├── MimirApp.kt                 # Application：DataStore / TokenStore / libsu 初始化
│   ├── ui/                        # Compose 三页
│   ├── service/                   # GatewayService、BootReceiver
│   ├── mcp/                       # JsonRpc、McpServer、SessionStore、HttpGatewayServer
│   ├── security/                  # TokenStore、IpWhitelist、RateLimiter、Redactor
│   ├── privilege/                 # PrivBackend、Root/Shizuku/Restricted、BackendManager
│   ├── shell/                     # ShellRunner（懒加载、超时、串行化、异常归一）
│   ├── tools/                     # ToolRegistry + 每个工具一个文件
│   ├── settings/                  # DataStore 设置
│   ├── log/                       # 内存日志
│   ├── net/                       # 局域网 IP 探测（仅用于展示）
│   └── state/                     # 服务 → UI 的共享 StateFlow
├── docs/design.md
└── .github/workflows/build.yml
```

## 构建

本机（手机上的 proot Ubuntu）**没有 Android SDK，不编译**；构建统一走 GitHub Actions。

- CI：push 到 `main` 或手动触发 `build` workflow，产物为 `mimir-debug-apk` artifact（可在 Actions 页下载）。
- 本地构建（有 Android SDK 的机器）：

```bash
export ANDROID_HOME=$HOME/Android/Sdk
gradle assembleDebug        # 仓库不提交 wrapper jar，用 Gradle 8.9+ 命令行
```

要求：JDK 17、Android SDK Platform 35、Build-Tools 35.x。AGP 8.7.3 / Kotlin 2.0.21 / Compose BOM 2024.10.00。

## 安装

```bash
adb install -r app-debug.apk
```

或把 APK 传到手机后直接点开安装（需允许「安装未知应用」）。

## 使用

1. 打开 App，授予通知权限；
2. Root 设备会弹一次 su 授权（KernelSU / Magisk），授权后状态页显示「当前后端 Root」；
3. 点「状态」页开关启动网关。默认**仅本机**监听 `127.0.0.1:8848`；
4. 在「令牌」页：
   - 复制令牌 / 复制 MCP 客户端配置；
   - 需要 iPhone 连接时，把「监听范围」切到局域网（`0.0.0.0:8848`），并在「网段白名单」里加当前 WiFi 网段（如 `192.168.31.0/24`），保存后立即生效（监听档位变化会自动重启 HTTP）。
5. 白名单为空时，局域网请求一律 403；回环地址默认免检（可在页面关闭）。

### MCP 客户端配置示例

把 `<手机IP>`、`<token>` 换成实际值（App「令牌」页可一键复制）：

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

### curl 手动验证

```bash
# 1. initialize：响应头里会返回 Mcp-Session-Id
curl -i -s http://127.0.0.1:8848/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <token>' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"0"}}}'

# 2. tools/list（把 <sid> 换成上一步响应头里的 Mcp-Session-Id）
curl -s http://127.0.0.1:8848/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <token>' \
  -H 'Mcp-Session-Id: <sid>' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'

# 3. tools/call
curl -s http://127.0.0.1:8848/mcp \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <token>' \
  -H 'Mcp-Session-Id: <sid>' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"shell","arguments":{"cmd":"id","timeout_ms":5000}}}'
```

通知 `notifications/initialized` 返回 HTTP 202 空 body；无效/过期会话返回 404（客户端应重新 `initialize`）。

## 工具状态（M2）

| 工具 | 能力包 | 风险 | 说明 |
|---|---|---|---|
| `diagnose` | core | safe | 自检，不需要特权，后端失联时也能答 |
| `shell` | core | dangerous | 以特权后端身份执行命令（Root=uid 0 / Shizuku=uid 2000）|
| `logcat` | core | safe | 读日志，支持按行数/过滤/pid |
| `pkg` | core | sensitive | list/install（支持 url）/uninstall/stop/disable/enable/clear |
| `screen` | core | sensitive | 截图，返回路径与尺寸，不回 base64 |
| `input` | core | sensitive | tap/swipe/text/key；非 ASCII 文本请改走 `clipboard_set` |
| `file` | dev | dangerous | read/write/list/stat/delete，单次读取上限 64 KiB |
| `settings` | dev | sensitive | system/secure/global 的 get/put |
| `su_shell` | dev | dangerous | 仅 Root 后端，可指定 cwd |
| `download` | dev | sensitive | 从 URL 下载，支持 sha256 校验 |
| `ui` | dev | sensitive | `uiautomator dump` 出节点树 |
| `env` | dev | safe | SDK/ABI/屏幕密度/locale/机型等环境事实 |
| `job` | dev | sensitive | 异步长命令，返回 job_id 轮询 |
| `clipboard_get` | dev | sensitive | 读剪贴板（只读，Android 10+ 仅前台可读） |
| `clipboard_set` | dev | sensitive | 写剪贴板（需批准）；中文输入只能靠它 |
| `undo` | dev | sensitive | 列出/执行撤销点；file 写删、settings put、pkg disable 可回滚，uninstall 明确标 reversible:false |
| `app_info` | dev | safe | 版本/签名/ABI/权限 |
| `forward` | dev | sensitive | 仅 `list`（本机监听表）；`add/remove` 需电脑侧 adb，如实返回不支持 |
| `crash` | debug | sensitive | dropbox / anr / tombstone 崩溃摘要，服务端裁剪 |
| `perf` | debug | sensitive | mem / gfx / cpu / threads 采样摘要 |
| `activity` | debug | sensitive | 当前 Activity / 窗口 / 焦点 |
| `monkey` | debug | dangerous | 限制单包、拒绝系统应用、事件数上限 1000 |
| `net` | apps | sensitive | 只读：links / routes / dns / conns；每条都带 `source` 与 `degraded`，拿不到真实数据时显式标记而不是返回空值 |
| `wait` | apps | safe | 等端口/包/日志正则，命中即返回 |
| `mcp_apps` | apps | safe | 已发现的 App MCP 端点（代理路由后续版本提供）|

所有工具都做了服务端裁剪：`dumpsys`、`logcat`、崩溃栈只回关键行，不会把整段原文塞给模型。

默认只启用 `core` 能力包；能力包开关的 UI 在后续版本（`SettingsStore.setEnabledPackages` 已就绪）。

## 安全说明

- **白名单只认 TCP peer address**：`X-Forwarded-For` / `X-Real-IP` 完全不参与判定；未命中返回 403 且无响应体。
- **令牌**：256-bit 随机、Base64URL 无填充；Android Keystore AES-256-GCM 加密后落 DataStore；比较用 `MessageDigest.isEqual`（常量时间）；重置即清空全部会话。
- **限速**：每 IP 60 req/min 滑动窗口；连续 5 次 401 冷却 10 分钟，冷却期间 403 并记红日志。
- **明文 HTTP**：v1 明确不做 TLS（见 `network_security_config.xml` 注释），安全性由上述三层兜底；仅在可信局域网使用，不要暴露到公网。
- **日志脱敏**：工具参数中敏感字段替换 `***`，其余截断 200 字符；不记录令牌明文。

## 已知限制 / 后续里程碑

- 无法在手机端编译，构建只走 CI；
- Shizuku 后端已实现能力子集（shell/pkg/file/settings/screen/input/logcat 等），未开放的能力不会出现在 `tools/list`；
- ADB 后端（M6）、受限档无障碍/录屏（M7）、SSE 与 artifact 句柄（M8）、BLE（M9）均未开始；
- `ShellRunner` 超时依赖 libsu 的阻塞调用，超时后旧命令可能仍在设备上运行（M2 改进）。
