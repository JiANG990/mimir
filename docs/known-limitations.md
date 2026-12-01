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

## 新版客户端的探测回退路径

2026-07-28 新协议的客户端（如 `@modelcontextprotocol/client` 2.2.0）连接时第一步发的是
不带会话的 `server/discover` 探测，而不是 `initialize`。本服务应答探测，但 `supportedVersions`
**故意只列 2025-06-18**（现代 era 的会话语义尚未实现，见 `docs/protocol.md`）。客户端因此判定
无现代交集、回退到 `initialize` 握手——这是预期行为，不是降级故障；每次连接会多一次探测往返。

需要留意的误判形态：若某个版本把探测拦成了「必须带会话」，探测会拿到
`-32600 Missing or invalid Mcp-Session-Id`，SDK 把它判为协商失败，退避重试（实测 10 次 +
30 秒）后直接放弃。此时症状是「客户端连不上」，而 `curl` 手发 `initialize` 一切正常，
容易误判成网络或客户端配置问题。排查时先直接 `curl` 发 `server/discover`（不带
`Mcp-Session-Id`），确认它没有被会话检查拦下。

## `initialize` 首次握手耗时

冷启动后第一次 `initialize` 可能明显慢于后续请求（实测数秒级，后续 `tools/call` 约 1 秒）。原因是首次请求要触发的类初始化与特权后端探测都在同一路径上，尚未异步化。

客户端若为首次握手设置了很短的超时（如 3~5 秒），可能在冷启动时失败一次，重试即成功。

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
