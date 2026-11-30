# 计划授权（plan）与 App 自注册端点（mcp_apps）设计草案

状态：草案，未实现。两份设计的共同前提是**不削弱现有审批边界**。

---

## 一、`plan`：把 N 次审批换成 1 次「整份清单审批」

### 问题

现在的审批粒度是「一次调用一张卡」。批量操作（装包 → 重启 → 抓日志 → 还原）会产生 N 张卡，每张都只描述一个动作。调用方为了不被打断，倾向于把多条命令塞进一次 `shell`，反而让**审阅者看到的信息变少**。

### 设计

新增工具 `plan`，三个 op：

| op | 语义 | 是否执行 |
|---|---|---|
| `submit` | 提交步骤清单，返回 `approval_required` 与一个 plan 令牌 | 否 |
| `apply` | 带 plan 令牌重调，开始按顺序执行 | 是 |
| `status` | 查询执行进度、每步结果、失败原因 | 否 |

步骤清单元素：

```json
{"tool": "pkg_manage", "arguments": {"op": "install", "apk_path": "/data/local/tmp/app.apk"}}
{"tool": "logcat", "arguments": {"since": "now", "lines": 200}}
```

约束（均为硬约束）：

1. **逐条仍走完整前置检查**：未知参数白名单、`SchemaGuard`、`tool.validate()`、`PathGuard`、`UndoStore.preflight` 全部照跑，任一步在提交时就失败 → 整份 plan 被拒，不签发令牌。
2. **plan 内部不得再出现需要审批的工具**——因为 plan 本身就是那次审批的对象。但每一条的 `action` 摘要都会写进 plan 卡片，审阅者看到的是完整动作序列。
3. **失败即中止**：第 k 步失败，后续步骤不执行，`status` 返回 `stopped_at: k`、`stop_reason`、已完成步骤的结果。不做「继续执行剩余步骤」的隐式行为。
4. **令牌绑定整份清单**：`sha256(plan_id | 排序后步骤清单 | 每步参数摘要)`，5 分钟过期，一次性消费；清单任何一项变化都会导致令牌不匹配（`plan_changed`）。
5. **每步独立审计**：`LogBus` 记录 `plan_id + step_index`，事后可按 plan 回放。
6. **金额上限**：步骤数上限 20，任一步 `timeout_ms` 上限沿用工具自身限制，整个 plan 有总时长上限（默认 120 秒），超时中止并如实报告停在哪一步。

### 明确不做

- 不做「记住这个 plan，以后自动执行」——那等于持久化授权，超出当前模型。
- 不做跨会话复用令牌。
- 不因为 plan 降低单步的检查；plan 只是把「审阅粒度」从一次调用放大到一组调用。

### 与现有模型的关系

`approval_token` 保持原样（单次调用），`plan` 是**并行存在**的第二个审批对象。二者互不替代：单步操作用 `confirm`，批处理用 `plan`。

---

## 二、`mcp_apps`：被调试 App 自注册调试端点

### 现状

`mcp_apps` 返回 `endpoints: []`，是空实现。工具存在的意义应该是：**让被调试的 App 主动暴露自己的结构化状态**，Mimir 作为代理转发，AI 不必靠 logcat 打点猜。

### 设计

#### 1. App 侧注册方式

被调试 App 通过一条 `ContentProvider`（只导出给自己，`android:exported="false"`，Mimir 以 root 身份读取）或一个 `Intent`/`FileProvider` 约定文件声明：

```
/data/data/<pkg>/files/mimir_endpoint.json
{"name": "dumpState", "version": 1, "call": "dumpState", "note": "返回当前页面/登录态/请求队列/缓存命中率"}
```

Mimir 扫描 `endpoints` 时按 `pkg` 读取该文件，只接受**白名单字段**，任何异常都归类为 `invalid_endpoint`。

#### 2. 调用方式

`mcp_apps op=call package=<pkg> name=dumpState`：

- Mimir 通过特权通道执行 `am broadcast -a <pkg>.MIMIR_DUMP --es name dumpState`（或直接读取 App 写好的 `files/mimir_state.json`），把结果原样返回；
- 返回里标注 `source`（broadcast / file）、`collected_at`、`stale_ms`；
- App 未响应时返回 `endpoint_unavailable`，不伪造数据。

#### 3. 安全边界

- 只读语义：`mcp_apps` 永远不写被调试 App 的数据，只读。
- endpoint 文件必须由该 App 自己写入，Mimir 不做任何注入。
- 白名单字段 + 长度上限（单次响应 ≤ 256 KiB），超限落盘并给路径。
- 端口/broadcast action 由 App 声明，Mimir 不猜。

### 为什么值得做

这是产品真正的差异化：不是「又一个 adb」，而是**App 与 AI 之间的观测协议**。logcat 是给人看的，结构化端点才是给 AI 用的。

### 分阶段

1. 只做「读约定文件」：App 写 `files/mimir_state.json`，Mimir 直接读取并返回，零协议协商。足够覆盖大多数调试需求。
2. 再做广播调用（需要 App 配合改代码）。
3. 最后才考虑长连接/流式（成本最高，收益待验证）。

---

## 三、实施顺序建议

1. `plan` 依赖现有审批与校验链路，属于纯增量；建议在审批相关代码稳定后再动。
2. `mcp_apps` 阶段 1（读约定文件）改动最小、收益明确，可以先做。
3. 两者都需要先补 `docs/` 里的协议说明，避免实现跑在文档前面。
