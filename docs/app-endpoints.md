# App 自注册端点：`mimir_state.json`

本文描述 **阶段 1** 的约定：被调试的 App 自己把结构化状态写到一个固定文件，Mimir 以特权身份**只读**该文件并通过 `mcp_apps` 工具回传。

没有广播、没有 ContentProvider、没有长连接，也没有任何写命令——Mimir 只做 `stat` 与只读的 `head -c`。

---

## 1. 文件位置

```
/data/data/<pkg>/files/mimir_state.json
```

等价路径（Android 上 `/data/data` 是指向 `/data/user/0` 的符号链接）：

```
/data/user/0/<pkg>/files/mimir_state.json
```

- `<pkg>` 是 App 的包名，例如 `com.example.demo`。
- 文件由 **App 自己创建和更新**，Mimir 从不创建、修改或删除它。
- 路径由 Mimir 根据包名派生；调用方不能指定任意路径，也不能用 `../` 之类的相对路径。

---

## 2. 文件格式

```json
{
  "schema": 1,
  "collected_at_ms": 1767196800123,
  "name": "dumpState",
  "data": {
    "logged_in": true,
    "page": "MainActivity",
    "request_queue": 0,
    "cache_hit_rate": 0.87
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `schema` | 整数 | 是 | 协议版本，当前只接受 `1`。其它值返回 `unsupported_schema` |
| `collected_at_ms` | 整数 | 建议填 | 数据采集时刻（Unix 毫秒）。用于计算 `stale_ms`；缺失时该字段为 `null` |
| `name` | 字符串 | 建议填 | 端点名，例如 `dumpState`；缺失时为 `null` |
| `data` | JSON 对象 | 是 | 任意 JSON 对象，原样回传；数组、标量、缺失都判为 `invalid_endpoint` |

规则（硬约束）：

1. `schema` 必须为 `1`。
2. `data` 必须是 JSON 对象（`{}` 可以，`[...]` / `"..."` / `123` 不行）。
3. `collected_at_ms` 与 `name` 缺失不阻止读取，只在返回里为 `null`。
4. 整个文件是单个 JSON 对象，根节点不能是数组或标量。
5. 文件建议**先写临时文件再 rename**，避免 Mimir 读到写了一半的内容；读到半截会按 `invalid_endpoint` 返回。

---

## 3. 读取方式

### `mcp_apps op=list`（默认）

- **不传 `package`**：不读取任何文件，返回 `endpoints: []` 与 `note`：

  > 需要传 package 才会读取，全量扫描遍历所有 App 数据目录代价过高

  同时保留 `gateway` 字段（网关监听状态）。

- **传了 `package`**：只读取这一个 App 的约定文件，成功时 `endpoints` 里是一条摘要
  （`package`、`path`、`source`、`schema`、`name`、`collected_at_ms`、`stale_ms`、`bytes`），
  失败时 `endpoints: []` 并给出对应 `reason` 或 `code`。

### `mcp_apps op=read`（必须传 `package`）

读取该 App 的文件并返回完整内容。成功示例（`bytes` 为文件实际大小）：

```json
{
  "package": "com.example.demo",
  "path": "/data/data/com.example.demo/files/mimir_state.json",
  "present": true,
  "schema": 1,
  "name": "dumpState",
  "collected_at_ms": 1767196800123,
  "stale_ms": 8421,
  "data": {
    "logged_in": true,
    "page": "MainActivity",
    "request_queue": 0,
    "cache_hit_rate": 0.87
  },
  "source": "file",
  "bytes": 168
}
```

返回字段：

| 字段 | 类型 | 说明 |
|---|---|---|
| `package` | 字符串 | 被读取的包名 |
| `path` | 字符串 | 实际读取的绝对路径，便于人工核对 |
| `present` | 布尔 | 文件是否存在；`stat` 失败时为 `false` |
| `schema` | 整数 \| null | 文件里的 `schema`，读取失败时为 `null` |
| `name` | 字符串 \| null | 文件里的 `name`，缺失时为 `null` |
| `collected_at_ms` | 整数 \| null | 文件里的采样时刻 |
| `stale_ms` | 整数 \| null | `now - collected_at_ms`；采样时间在未来（时钟异常）时为 `null`，不会是负数 |
| `data` | 对象 | 仅成功时出现；解析失败、schema 不支持、超限时**不返回** |
| `source` | 字符串 | 固定 `"file"` |
| `bytes` | 整数 \| null | 文件字节数；无法 stat 时为 `null` |
| `code` / `reason` | 字符串 | 仅失败时出现，见下表 |
| `error` | 字符串 | 仅部分失败给出（解析异常摘要、stat/cat 错误摘要） |
| `note` | 字符串 | 失败时的解释与下一步建议 |

文件不存在示例：

```json
{
  "package": "com.example.demo",
  "path": "/data/data/com.example.demo/files/mimir_state.json",
  "present": false,
  "schema": null,
  "name": null,
  "collected_at_ms": null,
  "stale_ms": null,
  "source": "file",
  "bytes": null,
  "reason": "not_found",
  "note": "该 App 还没有写约定文件 com.example.demo/files/mimir_state.json；App 需要自己写这个文件（Mimir 只读）"
}
```

---

## 4. 错误码

| `code` / `reason` | `present` | 含义 | 处理建议 |
|---|---|---|---|
| `not_found` | false | 约定文件不存在 | 让 App 自己写入该文件 |
| `permission_denied` | false | 当前身份读不到 App 数据目录 | 需要可读 `/data/data` 的特权后端（Root） |
| `backend_not_privileged` | false | 特权后端处于受限档位，根本读不了其它 App 私有目录 | 切换后端 |
| `backend_busy` | false | 特权通道被上一条命令占用，本次没有执行 | 稍后重试 |
| `probe_timeout` | false | `stat` 超时，无法确认文件是否存在 | 稍后重试 |
| `probe_failed` | false | `stat` 失败且不是「不存在 / 没权限」 | 查看 `error` 与后端状态 |
| `read_timeout` | true | 文件存在，`cat` 超时 | 让 App 缩小 `data` |
| `read_failed` | true | 文件存在，读取内容失败 | 查看 `error` |
| `not_regular_file` | true | 约定路径不是普通文件（符号链接、目录、设备文件等） | 必须是 App 自己写的普通文件；符号链接一律拒绝 |
| `endpoint_too_large` | true | 文件超过 256 KiB，未读取内容 | 让 App 缩小 `data` |
| `invalid_endpoint` | true | JSON 解析失败、根节点不是对象、缺 `data`、`data` 不是对象、`schema` 缺失或不是整数 | 按第 2 节修正文件 |
| `unsupported_schema` | true | `schema` 不是 `1` | 升级/降级 App 与 Mimir 的协议版本 |

参数错误不走上面的端点错误码，而是工具的 `invalid_arguments`（例如包名非法、`op` 非法、`op=read` 缺 `package`）；包名只允许字母、数字、下划线和点，且必须以字母开头，校验不通过时不会拼进任何 shell 命令。

---

## 5. 安全与边界

- **只读**：Mimir 只执行 `stat` 与 `head -c`（按字节截断读取），不创建、不写入、不删除端点文件，也没有其它写命令。
- **大小上限 256 KiB**：先 `stat -c '%F|%s'` 判断类型与大小，超限直接返回 `endpoint_too_large` 与字节数，不把文件读进内存；读取时再用 `head -c` 硬性截断，防止 stat 之后文件被写大。
- **只接受普通文件**：符号链接、目录、设备文件一律拒绝，避免被调试 App 借符号链接让 Mimir 越权读取其它路径。
- **不做自动脱敏**：Mimir 不猜测哪些字段像密钥，`data` 会按原样回传。端点文件里是否包含敏感信息由 App 自己负责——**App 不应把 token、密码、cookie、密钥等写进这个文件**；确实需要传递时，先在 App 侧脱敏或改成不含秘密的摘要值。
- **不提供全量扫描**：Mimir 不会遍历所有 App 的数据目录；要读取就显式传 `package`。

---

## 6. 最小接入示例（App 侧）

```kotlin
val state = JSONObject().apply {
    put("schema", 1)
    put("collected_at_ms", System.currentTimeMillis())
    put("name", "dumpState")
    put("data", JSONObject().apply {
        put("logged_in", true)
        put("page", "MainActivity")
    })
}

val dir = File(filesDir, "")           // /data/data/<pkg>/files
val tmp = File(dir, "mimir_state.json.tmp")
val dst = File(dir, "mimir_state.json")
tmp.writeText(state.toString())
tmp.renameTo(dst)                      // 原子替换，避免读到半截
```

App 只需保证这个文件存在且格式正确；Mimir 侧不需要 App 注册任何组件、声明任何权限或监听任何广播。
