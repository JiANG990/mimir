# MCP 协议版本与双 era

## 支持的协议版本

| 版本 | 状态 | 说明 |
| --- | --- | --- |
| `2026-07-28` | ✅ 端到端支持（默认） | 现代、无状态：每个请求带 `params._meta` 信封，无 `Mcp-Session-Id` |
| `2025-06-18` | ✅ 端到端支持（legacy） | 会话式：`initialize` 建会话，后续请求带 `Mcp-Session-Id` |

同一端点同时服务两种 era（dual-era）。唯一常量在
`app/src/main/java/io/github/jiang990/mimir/mcp/JsonRpc.kt`：

- `MODERN_PROTOCOL_VERSION = "2026-07-28"`
- `LEGACY_PROTOCOL_VERSION = "2025-06-18"`
- `PROTOCOL_VERSION = "2026-07-28"`（默认协商版本）
- `SUPPORTED_PROTOCOL_VERSIONS = ["2026-07-28", "2025-06-18"]`

## era 怎么判定

| 请求形态 | 处理方式 |
| --- | --- |
| `params._meta` 里有 `io.modelcontextprotocol/protocolVersion` | 现代无状态路径 |
| `method = "initialize"` 且没有现代 `_meta` | legacy 会话路径，建会话 |
| 其它 | legacy 会话路径，校验 `Mcp-Session-Id` |

现代路径完全不碰会话表：不建、不校验、不返回 `Mcp-Session-Id`；请求里带了也会被忽略。
legacy 客户端行为与旧版本完全一致。

## 现代请求（2026-07-28）

每个请求的 `params._meta`：

```json
{
  "_meta": {
    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
    "io.modelcontextprotocol/clientCapabilities": {},
    "io.modelcontextprotocol/clientInfo": { "name": "client", "version": "1.0.0" }
  }
}
```

`protocolVersion` 与 `clientCapabilities` 必须存在，否则 HTTP 400 + `-32602`。

### 必需请求头

| 头 | 值 | 作用域 |
| --- | --- | --- |
| `MCP-Protocol-Version` | 与 body `_meta` 里的版本一致 | 所有 POST |
| `Mcp-Method` | 与 body `method` 一致 | 所有 POST |
| `Mcp-Name` | `tools/call` 的 `params.name`、`resources/read` 的 `params.uri` | 这三个方法 |

头名大小写不敏感、值大小写敏感。缺失、不一致或 `Mcp-Name` 的 Base64 哨兵非法 →
HTTP 400 + `-32020`。`Mcp-Name` 的非 ASCII 值按规范编码为 `=?base64?<UTF-8 的 Base64>?=`，
服务端比较前会解码。

### 错误与状态码

| 场景 | HTTP | JSON-RPC code |
| --- | --- | --- |
| 版本不在 `SUPPORTED_PROTOCOL_VERSIONS` | 400 | `-32022`（`data` 带 `supported` / `requested`） |
| 缺 `protocolVersion` / `clientCapabilities`，或类型不对 | 400 | `-32602` |
| 头缺失 / 头与 body 不符 | 400 | `-32020` |
| 未实现 / 已移除的方法 | 404 | `-32601` |
| 工具不存在、参数错误等业务错误 | 200 | `-32602` |
| 内部异常 | 200 | `-32603` |

`GET /mcp` 在现代协议下返回 **405**（不再提供独立 SSE 流）；`DELETE /mcp` 只有在带
`Mcp-Session-Id` 时按 legacy 终止会话，否则返回 405。通知请求（无 `id`）返回 202 空 body。

### result 形状

每个 result 都有 `resultType: "complete"` 与
`_meta["io.modelcontextprotocol/serverInfo"] = {"name":"mimir","version":...}`。
`tools/list`、`resources/list`、`resources/read` 还带 `ttlMs` 与 `cacheScope`（当前恒为
`0` / `private`，表示不缓存）。

## `tools/list` 扩展参数与资源

`tools/list` 默认返回精简清单：`description` 字段名不变，值为每个工具 ≤40 字的中文短描述；完整说明与参数 schema 文字版由只读资源 `mimir://tools` 提供（Markdown，`resources/read` 可带 `params.only` 过滤）。返回里的 `list_mode` 始终存在，含 `verbose`、`description_mode`（`short` / `full`）、`compact`、`only` 与说明。这些参数是本服务的扩展，MCP 客户端不传仍能正常使用。

| 参数 | 类型 | 说明 |
|---|---|---|
| `verbose` | boolean | `true` 时 `description` 返回完整说明；默认短描述 |
| `compact` | boolean | `true` 时省略 `inputSchema` |
| `only` | string[] | 按工具名或分组别名过滤，可混用 |

分组别名：`readonly`（`readOnly == true`）、`device`（采集/查看设备状态的观测类工具：`diagnose`、`logcat`、`env`、`clock`、`pkg_list`、`app_info`、`screen`、`ui`、`crash`、`perf`、`activity`、`net`）、`dev` / `debug` / `core` / `apps`（对应 `ToolPackage`）、`all`（全部）。未知的工具名/别名保持原行为：不报错、匹配不到任何工具。最终成员与实现见 `ToolRegistry` 与 README「`tools/list` 参数与 `mimir://tools`」。

只读资源：`mimir://self`（自身状态，`application/json`）、`mimir://policy`（批准策略，`application/json`）、`mimir://plan-audit`（plan 审计，`application/json`）、`mimir://tools`（工具完整说明，`text/markdown`）、`mimir://logs`（自身运行日志，`application/json`，`params` 支持 `level` / `since_ms` / `limit`）。

## `server/discover`

现代客户端的连接探测（无会话、无副作用），也是 2026-07-28 的必备方法：

| 字段 | 说明 |
| --- | --- |
| `supportedVersions` | `["2026-07-28","2025-06-18"]`，新的在前 |
| `capabilities` | `tools.listChanged=false`；`resources.subscribe=false`、`listChanged=false` |
| `instructions` | 与 `initialize` 同一份 |
| `ttlMs` / `cacheScope` | `3600000` / `public`（能力清单变化很少） |
| `resultType` | `complete`，由结果信封统一补 |

DSH 等客户端探测到双方都有 2026-07-28 后直接进入无状态现代路径，**不再发 `initialize`**；
探测失败才回退 legacy 握手。

## legacy 会话（2025-06-18）

| 方法 | 需要 `Mcp-Session-Id` | 建会话 |
| --- | --- | --- |
| `initialize` | 否 | 是 |
| `notifications/initialized` | 否 | 否 |
| `server/discover` | 否 | 否（双 era 下也允许 legacy 客户端探测） |
| `ping` / `tools/list` / `tools/call` / `resources/*` | 是 | 否 |

缺/失效会话返回 **HTTP 404 + `-32001` Session not found**（body 带 JSON-RPC error 和请求 id）：
这是 Streamable HTTP 规范定义的「会话不存在」语义，SDK 客户端会清掉本地会话并自动重新
`initialize`。此前这里回的是 `200 + id:null + -32600`，客户端会把它当成协议错误而不重连，
App 重启后旧会话失效就会把客户端卡死（0.11.1 修复）。`DELETE /mcp` 直接从会话表删除，
`/health` 的 `sessions` 只统计 legacy 会话。

## 安全与传输

- 白名单只认 TCP peer address；`/health` 与 `/mcp` 都校验。
- 令牌走 `Authorization: Bearer <token>`，所有 `/mcp` 方法都校验。
- 每 IP 60 req/min；连续 5 次 401 冷却 10 分钟。
- `Origin` 存在且非 localhost、也不等于请求 `Host` 时返回 403（防 DNS rebinding）。
- `Content-Type` 存在但不是 `application/json` 时返回 415。

## 排查顺序

1. 先发一次 `server/discover`，确认 `supportedVersions` 两边有交集、HTTP 200。
2. 现代请求 400：看错误码——`-32022` 是版本，`-32020` 是头，`-32602` 是 `_meta`。
3. 现代请求 404 + `-32601`：方法不存在（含已移除的 `ping`）；legacy 下同样错误是 200。
4. legacy 请求 404 + `-32001`：会话不存在/已过期，重新 `initialize` 即可；客户端应自动重连。
5. 客户端「连不上」但 curl 手工 `initialize` 正常：先确认它探测到的 discover 没被中间层改坏。
