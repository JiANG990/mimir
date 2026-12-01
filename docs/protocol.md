# MCP 协议版本与 `server/discover`

## 支持的协议版本

| 版本 | 状态 | 说明 |
| --- | --- | --- |
| `2025-06-18` | ✅ 端到端支持 | 会话式：`initialize` 建会话，后续请求带 `Mcp-Session-Id` |
| `2026-07-28` | ⏳ 只应答探测 | 已实现 `server/discover`，但**不广告**该版本；现代 era 的无会话语义未实现 |

唯一常量在 `app/src/main/java/io/github/jiang990/mimir/mcp/JsonRpc.kt`：

- `PROTOCOL_VERSION = "2025-06-18"`（端到端支持的最新版）
- `SUPPORTED_PROTOCOL_VERSIONS = ["2025-06-18"]`

将来实现 2026 现代 era（见下文 B）时，只需在这里加 `"2026-07-28"` 并把 `PROTOCOL_VERSION`
改过去，`initialize` 协商与 `server/discover` 的字段会自动跟随。

## `server/discover` 是什么

2026-07-28 修订新增的**握手探测**方法：客户端在连接的第一步发 `server/discover`，
**不带 `Mcp-Session-Id`**，用来在建立任何会话之前拿到服务端支持的协议版本与能力清单。

服务端支持它，是因为新版客户端（`@modelcontextprotocol/client` 2.x）连接时先探测：
方法不存在或需要会话时，探测会拿到 `-32600 Missing or invalid Mcp-Session-Id`，SDK 判为
协商失败并退避重试，表现为「连不上」。

### 响应字段

| 字段 | 必需性 | 说明 |
| --- | --- | --- |
| `supportedVersions` | ✅ | `@modelcontextprotocol/client` 2.2.0 的 `DiscoverResultSchema` 实际解析的字段；当前只有 `["2025-06-18"]` |
| `capabilities` | ✅ | 与 `initialize` 返回同一份（`tools.listChanged`、`resources.subscribe/listChanged`） |
| `instructions` | 可选 | 与 `initialize` 的 instructions 相同 |
| `protocolVersion` | 别名 | 当前为 `2025-06-18`，方便更宽松的客户端 |
| `supportedProtocolVersions` / `protocolVersions` | 别名 | 与 `supportedVersions` 相同内容 |
| `serverInfo` | 额外 | 顶层 `{name:"mimir", version:<版本>}` |
| `_meta["io.modelcontextprotocol/serverInfo"]` | 规范 SHOULD | SDK 从 `_meta` 取服务标识；缺了只是 `getServerVersion()` 返回 `undefined` |

客户端在 `params` 里带的 `protocolVersion`、`clientInfo` 等字段一律忽略，不因未知字段报错。
`server/discover` **不建会话**；建会话只发生在 `initialize`。

### 会话语义

| 方法 | 需要 `Mcp-Session-Id` | 建会话 |
| --- | --- | --- |
| `initialize` | 否 | 是 |
| `server/discover` | 否 | 否 |
| `ping` / `tools/list` / `tools/call` / `resources/*` | 是 | 否 |

其它方法缺会话仍返回 404，由 `HttpGatewayServer` 翻译成
`{"code":-32600,"message":"Missing or invalid Mcp-Session-Id; call initialize first"}`
（HTTP 200 + JSON-RPC error，避免无 body 的 404 让客户端状态机异常）。

## 为什么只广告 2025-06-18 而不广告 2026-07-28

`server/discover` 属于 2026-07-28 修订，但**能应答探测**不等于**能跑现代 era**：

- 新版 SDK 一旦在 `supportedVersions` 里看到双方交集的 2026-07-28，就走现代路径，
  **不再发 `initialize`**、也不建会话，后续每个请求只带 per-request `_meta` 信封；
- 本服务的工具、plan 审批、资源都按会话式实现，缺 `Mcp-Session-Id` 的请求会被 404；
- 结果是 `connect()` 成功、第一次 `tools/list` 失败——从「连不上」变成更隐蔽的「一用就断」。

所以 `supportedVersions` 只列 2025-06-18：新版客户端判定无现代交集后，按 SDK 自带 fallback
回退到 `initialize` 握手，拿到会话后全部能力可用。这是**兜底行为**，不是故障。

将来实现真正的现代 era（记为 B）需要：接受带现代 `_meta` 信封的无会话请求、处理
`MCP-Protocol-Version` 头、定义 `sessionCount` 与 `DELETE /mcp` 在现代路径下的语义；
落地后再把 `2026-07-28` 加进 `SUPPORTED_PROTOCOL_VERSIONS`。

## 版本协商

`initialize` 的 `params.protocolVersion` 在 `SUPPORTED_PROTOCOL_VERSIONS` 里时，响应回客户端
要的那个版本；否则回 `PROTOCOL_VERSION`（即 2025-06-18）。

「否则」这一支有个容易踩的点：新版 SDK 的 legacy 握手会先拿它的首选老版本发 `initialize`
（2.2.0 是 `2025-11-25`），然后要求服务端回复出现在它自己的支持列表里——回一个它不认识的
版本会直接抛 `Server's protocol version is not supported`。因此只能回我们真支持的 2025-06-18，
不能回「最新版 2026-07-28」。

## 易误判点：探测失败表现为「连不上」，不是报错

客户端探测失败时**看不到任何 `initialize` 错误**：SDK 把探测失败判为协商失败，按退避策略
重试（2.2.0 实测重试 10 次、再退避 30 秒）后直接放弃，用户侧只表现为「连不上服务器」。
同时 `curl` 手动发 `initialize` 完全正常。

排查顺序建议：

1. `curl` 直接发 `server/discover`（不带 `Mcp-Session-Id`）；若返回 `-32600 Missing or invalid
   Mcp-Session-Id`，说明探测没有被会话免检放行。
2. 看 `supportedVersions` 是否包含客户端能接受的老版本（当前应为 `["2025-06-18"]`）。
3. 最后才看 `initialize` —— 探测被拦时它可能全程没被调用过。

`docs/known-limitations.md` 的「客户端探测失败表现为『连不上』，不是报错」一节记录了同一入口。
