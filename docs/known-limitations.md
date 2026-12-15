# 已知限制

记录「不是崩溃、也不是设计疏忽，而是当前实现下必然出现的量级问题」，供调用方预期管理。

## `wait` 的超时精度

`wait until=...` 按固定间隔轮询判定条件是否满足，因此命中或超时的总耗时比请求的 `timeout_ms` 多出一次轮询粒度（实测约 350 ms，请求 2000 ms 时 `elapsed_ms` 落在 2348~2370）。

调用方若依赖精确超时，请把该开销算进去；返回值里的 `elapsed_ms` 是真实耗时，可据此校准。

## `logcat` 的读取窗口

`logcat` 是 ring buffer 快照读取，不是流式跟随：

- 两次调用之间产生的、且已被 buffer 覆盖的行不可恢复；
- `lines` 只截取本次读取窗口的尾部，超过上限时 `truncated=true` 并给出 `full_output_path`；
- `scanned_lines`（旧名 `total_lines`）是本次读取窗口内数到的行数，**不是**设备日志总量。

需要「从此刻起的新日志」时用时间锚点参数（`since_ms` / `since="now"`）；需要等待某个模式出现时用 `wait until=log:`，它锚定调用时刻，不命中历史日志。

## 不支持服务端推送与订阅

现代协议把「服务端主动通知」统一到 `subscriptions/listen`（长活 POST SSE），legacy 时代是
`resources/subscribe` 与 `logging/setLevel`。Mimir 没有事件流，capabilities 里
`tools.listChanged=false`、`resources.subscribe=false`，因此这些方法都未实现：现代路径返回
HTTP 404 + `-32601`，客户端不应调用它们（能力位已声明不支持）。

## 严格请求头校验

现代请求必须带 `MCP-Protocol-Version`、`Mcp-Method`（`tools/call` / `resources/read` 还要
`Mcp-Name`），且必须与 body 一致；缺失或不符返回 HTTP 400 + `-32020`。手写 curl 时容易漏头，
`docs/protocol.md` 有完整示例。`Content-Type` 不是 `application/json` 时返回 415。

## `initialize` 首次握手耗时

冷启动后第一次 `initialize` 可能明显慢于后续请求（实测数秒级，后续 `tools/call` 约 1 秒）。原因是首次请求要触发的类初始化与特权后端探测都在同一路径上，尚未异步化。

客户端若为首次握手设置了很短的超时（如 3~5 秒），可能在冷启动时失败一次，重试即成功。

## 工具清单默认只给短描述

`tools/list` 默认的 `description` 是 ≤40 字短描述，只说明「这个工具干什么」，不包含参数细节；这是为了降低每轮请求携带 tools 数组的 token 成本。需要完整说明或参数 schema 时：

- 调 `tools/list` 时传 `verbose=true` 拿完整 `description`（仍带 `inputSchema`）；
- 或读只读资源 `mimir://tools`，获取完整描述与参数文字版（可用 `params.only` 按工具名/分组别名过滤）。

`only` 里未知的工具名或分组别名不会报错，只是匹配不到任何工具（传了全未知名字会得到空列表）；`list_mode.only` 原样回显传入值，不提示哪些名字无效。

## `mimir://logs` 的覆盖范围

`mimir://logs` 读取的是进程内 `LogBus` 环形缓冲（最近 200 条），含启动/停止、冻结与错误记录、工具调用审计摘要（已脱敏）：

- 进程重启即清空；`level` / `since_ms` / `limit` 只在这份内存快照上过滤，`truncated=true` 表示匹配数超过 `limit`；
- 返回按时间正序（旧 → 新），是最近 `limit` 条匹配项，不是全量；工具调用日志的摘要已按 200 字符截断并脱敏；
- 更早的日志只存在落盘文件 `filesDir/mimir.log`（App 启动时超过 512 KiB 会清空重来），不在本资源范围内；设备有特权时可用 `file` / `shell_ro` 读取。

## `plan` 批量授权的边界

`plan` 是实验功能，默认关闭（App 状态页「实验功能」里的「计划授权（plan）」开关）。

- 整份清单只批一次，**逐步审批被跳过**；执行时每步仍重跑完整前置检查，并校验整份清单的参数指纹，清单不一致直接 `plan_changed`、一步都不执行。
- `plan_id`、各步进度只存在进程内，网关重启即失效（令牌最长 5 分钟）。
- 清单里的每一步都绑定「被操作对象」：`update` 绑缓存 APK 的摘要，`file` write/delete 绑路径+存在性+大小。执行该步前会重算比对，审批之后被替换的目标返回 `target_changed` / `update_artifact_changed` 并中止。
- 整份计划 115 s 总时长上限处被切断的那一步，结果里标记为 `state=unknown`（`code=plan_step_interrupted`）：它可能已经产生了副作用，重试前请先核对设备状态。

## `plan` 审计是事后追溯，不是人类在环

`plan` 的 `submit` / `apply`（以及被 `plan_changed` / `plan_token_invalid` / `plan_not_pending` 挡下的 `apply_blocked`）会写一条落盘审计：

- 位置：应用私有目录 `filesDir/plan_audit.jsonl`，每行一条 JSON（JSONL 追加写）；参数摘要使用与审批卡片相同的脱敏/截断规则，**不记录 confirm 令牌原文**。
- 上限：文件超过 256 KiB 时自动裁剪为最后约 200 行——审计用于近期追溯，不是长期取证归档，更早的记录会被丢弃。
- 查询：只读资源 `mimir://plan-audit`（`resources/read`）返回最近 100 条，附 `count` / `truncated`；`truncated=true` 只表示本次响应截到 100 条，更早记录仍在文件里。
- 语义边界：审计是**事后追溯**，不是「人类在环」。落盘只证明某个来源 IP 在某个时刻发起了什么计划、执行结果如何；它不阻止自批准，也不能作为「有人看过并批准」的证据。
