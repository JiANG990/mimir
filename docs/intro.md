# Mimir

> 给 Android 手机加一个 MCP 服务器：手机自己跑网关，电脑或其他设备上的 MCP 客户端连上它，就能让 AI 接管这台设备。
> Mimir 取自北欧神话：奥丁的智识之源，象征「知道机器上真实发生了什么」。

---

## 这是什么

Mimir 是一个独立 Android App。启动后在本机监听一个局域网 HTTP 端口，用 MCP（Model Context Protocol，现代 `2026-07-28` 与 legacy `2025-06-18` 双 era，Streamable HTTP）把整机能力暴露给任意 MCP 客户端：

- 执行 shell（Root 或 shell 身份），以及只读的 `shell_ro`
- 列出 / 安装 / 卸载 / 停用 / 启用应用
- 读 logcat、崩溃记录、ANR、tombstone，采样 CPU / 内存 / 掉帧
- 截图、点击、滑动、输入文字、读写剪贴板
- 读写文件、改系统设置、建设备侧端口转发
- 等端口就绪、等包装上、等日志命中、等网关恢复 accept

换句话说：**把手机变成 AI 的一只手**，让「装 → 跑 → 看 → 修」不需要人来搬。

---

## 为什么需要它

开发一个 Android App 时，AI 能写代码、能跑 CI，但**验证不了**：装不上去、看不见界面、点不了按钮、不知道崩没崩。人只能拿着手机手动做这些事。

Mimir 补的就是这一段：让 AI 自己完成验证闭环。

---

## 三层分工

一台设备上通常同时存在多个 MCP，各管一段，互不越界：

| 层 | 负责 | 典型问题 |
|---|---|---|
| 网络层（如代理类 App 自带的 MCP） | 连接配置、出站模式、DNS | 「现在是什么模式？」 |
| **整机层（本项目）** | 装包、进程生死、日志、系统事实 | 「装上了吗？崩了吗？隧道真起来了吗？」 |
| 应用层（被开发 App 自带的 MCP） | 业务状态、内部日志 | 「这个功能为什么没生效？」 |

分工原则：**系统事实以整机层为准**。应用自述「运行中」不能当作证据，服务注册过就报 up 是常见误报；真正的判据是系统里有没有那条链路、那个进程。

---

## 能力清单

| 包 | 工具 | 默认 |
|---|---|---|
| 核心 core | `diagnose` `selfcheck` `shell` `shell_ro` `logcat` `pkg_list` `pkg_manage` `screen` `input` `clock` | 开 |
| 开发 dev | `file` `settings` `su_shell` `download` `ui` `env` `job` `clipboard_get` `clipboard_set` `undo` `app_info` `forward` `update` `plan` | 开（`plan` 为实验功能，默认关闭） |
| 调试 debug | `crash` `perf` `activity` `monkey` | 关 |
| 架构补充 apps | `net` `wait` `mcp_apps` | 开 |

设计取舍：**工具数量与上下文成本成反比**。每个工具的描述都会进入模型上下文，20 多个工具足以让模型选错。因此按包分组、`debug` 默认关闭，「能开」比「默认全开」重要。

---

## 特权降级

不是所有设备都能 root，所以 Mimir 把「怎么执行」和「执行什么」解耦：

| 后端 | 身份 | 能力 |
|---|---|---|
| Root | uid 0 | 全能力：任意路径、`su`、改系统属性 |
| Shizuku | uid 2000 | 大部分系统命令、装包、截屏、输入；不能 `su` |
| 受限 | 应用自身 | 只保留不需要特权的工具（如 `diagnose`、`env`、`selfcheck`） |

当前后端不支持的工具**不会出现在工具列表里**——看到多少，就是真能做多少。返回注定失败的工具比不返回更糟。ADB 后端没有实现：设备侧没有 adb server，`forward` 改为在设备上起 socat 做 TCP 代理。

---

## 安全模型

这类工具本质上是把系统控制权挂到一个 HTTP 端口上，安全边界必须做扎实：

- **网段白名单**：只放行指定 CIDR，取 TCP 对端地址判定，**不信任任何代理头**（`X-Forwarded-For` 可伪造）
- **Bearer 令牌**：256 位随机，Keystore AES-256-GCM 加密存储，常量时间比较，可随时重置
- **限速与冷却**：每 IP 60 次/分钟，超出 429；连续 5 次认证失败冷却 10 分钟
- **默认只听回环**：开启局域网需要显式操作，并填写允许的网段
- **写操作审批**：校验 → 签发批准令牌 → 人工确认 → 执行；令牌 5 分钟有效，绑定参数摘要
- **路径保护**：`PathPolicy` 统一判定系统关键路径与可写例外，`file` 与 `download` 共用
- **日志脱敏**：敏感字段替换、参数截断

不建议把端口映射到公网。需要远程访问时，走加密隧道（如 WireGuard 类方案）比开放端口安全得多。

---

## 传输与协议

- MCP 版本 `2026-07-28`（无状态）与 `2025-06-18`（会话式）双 era，Streamable HTTP，端点 `POST /mcp`
- 现代 era：每个请求带 `params._meta` 信封与 `MCP-Protocol-Version` / `Mcp-Method` / `Mcp-Name` 头，无会话；legacy era：`initialize` 建会话，`DELETE /mcp` 结束会话
- 实现 `server/discover` / `tools/list` / `tools/call` / `resources/list` / `resources/read`（现代）；`initialize` / `notifications/initialized` / `ping`（legacy）
- legacy 会话 30 分钟过期，最多保留 32 个；现代请求不建会话
- 大结果不内联返回：截图、UI 树、文件都落盘后返回路径与尺寸，避免把几 MB 内容塞进模型上下文
- 只读资源：`mimir://self`（状态）、`mimir://policy`（批准策略）、`mimir://plan-audit`（plan 审计）、`mimir://tools`（工具完整说明）、`mimir://logs`（自身运行日志，支持 `level` / `since_ms` / `limit` 过滤）
- 长任务走异步 `job` + 轮询，不做长时间阻塞请求

---

## 技术栈

Kotlin + Jetpack Compose（界面）· 手写 HTTP/1.1 传输（`android.system.Os` AF_INET socket，非 Ktor）· libsu（root shell）· Shizuku API · kotlinx.serialization · GitHub Actions（构建）

构建不在手机上做：本地只写代码，CI 出 APK 并发布到 GitHub Releases，应用内可直接检查更新。

---

## 状态

活跃开发中，当前版本 0.11.5（`versionCode` 108）。已实现：MCP 传输与会话（`2026-07-28` 与 `2025-06-18` 双 era）、三层安全、Root 与 Shizuku 后端、31 个工具（`debug` 包默认关闭时可见 27 个）、审批与撤销、`SchemaGuard` / `PathPolicy` 统一校验、`selfcheck` 自检、工具描述分档与 `mimir://tools`、自身运行日志资源 `mimir://logs`、应用内更新。

---

## 文档

- [设计文档](design.md)：协议细节、安全模型、工具签名、里程碑
- [README](../README.md)：安装、客户端配置、工具一览、常见问题

---

## 免责声明

**本项目所有代码与文档均由 AI 参与编写与维护，可能存在未经人工逐行验证的缺陷。** 人类负责提出需求、判断方向、在真机上验收。使用前请自行评估风险。

本项目面向**自有设备**的调试与自动化。它提供的能力等价于把设备控制权交给网络对端，使用者需自行承担风险：请只在可信网络上开启局域网访问，妥善保管令牌，不要把端口暴露到公网。

文中不包含任何真实设备标识、网络地址或访问凭据。
