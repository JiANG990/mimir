# 远程升级契约

本文件声明 Mimir 自升级的职责划分。调用方（远程 MCP 客户端或人）不需要从行为里猜这些。

## 流程

1. `update op:"check"` —— 只查询最新 Release，不下载。
2. `update op:"download"` —— 下载到应用缓存，返回 `path`、`bytes`、`version_name`、
   `version_code`、`sha256`、`signer_sha256`、`signer_matches_installed`、`artifact_digest`。
   **不签发批准令牌**，下载本身不改变已安装版本。
3. 调用方用独立通道（如另一台机器下载同一文件、或 `shell_ro` 算哈希）核对上述值。
4. `update op:"install"` —— 需要审批。卡片里的 `bound_to.target_digest` 与第 2 步的
   `artifact_digest` 同源；确认执行前会重新计算，文件被替换则返回 `update_artifact_changed`。

## App 侧兜底

- `silent_install` 默认关闭。关闭时 `install` 拉起系统安装器，安装动作由用户在设备上确认。
- `auto_update` 只负责「检查 + 下载」，不会自动安装；自动安装必须另外打开 `silent_install`。
- 签名校验前置：`signer_matches_installed` 为 false 的包一律拒绝（`update_signature_mismatch`）。
- 缓存包版本不高于已安装版本时返回 `already_latest`，不签发令牌。
- 强制放行（`force:true`）的卡片带 `forced:true`，动作文案明确写出「常规策略已拒绝，本次为显式覆盖」。

## 不属于本契约

- 升级不会在未经批准的情况下执行；调用方始终拥有最后一步否决权。
- 缓存目录可被其他特权工具覆盖，哈希以审批时的即时计算为准，这正是 `artifact_digest` 存在的原因。
