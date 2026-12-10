# MixInfer 治理层设计

本文档描述 V0.4 引入的用量、成本与限流能力，以及 V0.4.1 的月度预算。
面向想理解治理边界与取舍的读者，与 [ADR-004](adr/004-usage-cost-rate-limit-quota.md) 互补。

## 1. 治理在请求生命周期中的位置

```
认证 → 准入（Rate Limit）→ 路由 → 调用 → 结算 → 持久化 → 查询
        ↑ 请求前                              ↑ 请求后
   基于已有状态判断                       记录本次结果
```

**核心区分**：**准入判断发生在请求前**，**实际用量在请求后确定**。
两类操作在故障语义上必须分开处理——见 [故障语义](#5-故障语义)。

## 2. 用量记录

### 2.1 统计单位

**一次客户端请求对应一条 UsageRecord**。即使请求经过多次 Failover 尝试，也**仍是一条**。

- 上游尝试次数记录在 `attemptCount` / `attempts`
- `attemptCount` 参与聚合统计（`SUM(attempt_count)`）
- `attempts` 是诊断明细（JSON），**不参与业务统计**

### 2.2 记录时机

| 场景 | 是否记录 | success | reason |
|---|---|---|---|
| 认证失败（未知 Key） | 否——主体未知 | — | — |
| Rate Limit 拒绝 | 是 | false | `rate_limited` |
| 路由失败 | 是 | false | `routing_failed` |
| 全部 Endpoint 失败 | 是 | false | `all_endpoints_failed` |
| 客户端断开（流式） | 是 | false | `client_disconnected` |
| 上游中途断流 | 是 | false | `upstream_stream_error` |
| 正常完成 | 是 | true | — |

## 3. 成本计算

### 3.1 定价维度

**按 (Endpoint, upstream model) 定价**，不是按逻辑 model。

原因：同一个逻辑 model 可能路由到不同计价的上游。

### 3.2 精度

- 内部表示：`long`，单位 **microcents**（1 cent = 1,000,000 microcents）
- 币种：固定 USD
- **禁止 `double` 中间值**：用 `long` 乘法 + 整数除法，四舍五入到 microcents
- 溢出保护：`Math.multiplyExact` / `Math.addExact`，溢出时返回 `null` 而非错误值

### 3.3 未知用量的语义

| 场景 | costMicrocents |
|---|---|
| 上游返回完整 usage 且有定价 | 计算值 |
| 上游返回部分 usage 且有定价 | 基于已知部分计算 |
| 上游未返回 usage | `null` |
| 该 (endpoint, upstreamModel) 无定价配置 | `null` |

**关键原则**：**未知成本绝不记 0**——否则聚合报表会低估成本。

**识别"成功但无成本"的请求**：`success = true && costMicrocents = null`。

### 3.4 语义边界

`costMicrocents` 是**按配置单价估算的成本**，**不是供应商实际账单金额**。
供应商可能有缓存折扣、阶梯价或其他调整。字段名或文档中需明确。

## 4. 限流

### 4.1 滑动窗口

时间窗口：`(now - windowSize, now]`，**左开右闭**。

同一 Key 的准入判断 + 记录时间戳在**同一个临界区**完成。

### 4.2 被拒请求不进入窗口

**被拒绝的请求不写入窗口时间戳。**

原因：如果被拒请求也计数，持续重试的客户端会不断刷新窗口，
永远处于被限流状态——即使最早的正常请求已经过期。

**防滥用是独立问题**：如需要限制"反复触发 429 的客户端"，
应作为独立机制设计，不混入正常业务限流。

### 4.3 Retry-After

从**最早的有效准入时间戳**计算剩余窗口时间，向上取整到秒，**至少为 1 秒**。

### 4.4 并发安全

所有 per-key 状态操作通过 `ConcurrentHashMap.compute` 完成——
准入、清理、bucket 生命周期在同一个 Key 上互斥。

## 5. 故障语义

### 5.1 两类失败

| 失败类型 | 处理 |
|---|---|
| **Usage 写入失败**（磁盘满、DB 锁定） | 记录 warn，**不影响客户端请求返回** |
| **准入查询失败**（Rate Limit 状态异常） | **拒绝新请求**，返回 503 |

**理由**：

- 写入失败是"事实丢失"——客户端已拿到结果，强行 500 反而更差
- 准入失败是"潜在滥用"——放行会让限流形同虚设

### 5.2 数据库故障

- **使用中**：数据库不可写 → Usage 记录丢失，但请求正常
- **准入**：数据库不可读（V0.4.1 Quota 场景）→ **拒绝新请求，返回 503**

### 5.3 与 V0.4.1 Quota 的关系

V0.4 的 Usage 写入是**尽力而为**。**不能**直接依赖这些记录
作为 Quota 的权威依据——见 ADR-004 决策 5。

## 6. Admin API

### 6.1 独立认证

- `/v1/**` 走客户端 Virtual Key
- `/admin/**` 走独立的 admin key
- **客户端 key 访问 `/admin/**` 返回 401**
- **admin key 访问 `/v1/**` 返回 401**（权限分离）

### 6.2 端点

| 端点 | 用途 |
|---|---|
| `GET /admin/usage/records` | 明细查询（按 requestId / 时间范围 / model / provider / endpointId / virtualKeyId / success / settlementStatus 过滤） |
| `GET /admin/usage/aggregate` | 聚合查询（按 model / provider / endpointId / virtualKeyId 分组，可选 hour / day / month 窗口） |

### 6.3 响应不含明文 Key

查询结果以 `virtualKeyId` 或 `name` 显示。**不返回** `sk-xxx` 形式的秘密。

## 7. 存储

### 7.1 SQLite 取舍

- **单写连接**（HikariCP `maximumPoolSize = 1`）——以简单性换并发能力
- WAL 模式——降低读事务阻塞写的概率；配合单连接池收益有限
- `busy_timeout = 5000`——锁等待 5 秒

### 7.2 版本化 Migration

使用 `V1__init.sql` / `V2__...` 形式的 migration，应用启动时执行。
**不用** `CREATE TABLE IF NOT EXISTS`——字段演进时会静默失败。

### 7.3 数据路径

配置：`mixinfer.storage.sqlite.path`，默认 `logs/mixinfer.db`。
**Docker 必须挂载 volume**——否则容器重建会丢失数据。

## 8. 月度预算（V0.4.1）

### 8.1 定位：软预算，不是硬配额

V0.4.1 为 Virtual Key 增加 UTC 月度支出阈值。**它是软预算**：

> 当月已知成本累计达到配置阈值后，拒绝该 Key 的新请求；不保证已放行请求完成后的总费用不超过预算。

这不是实现缺陷，是经过评审的明确取舍。ADR-005 决策 7 记录了为什么不做预扣：预留/提交/释放状态机会与流式中断、重启恢复纠缠，复杂度不成比例。真正的硬上限留给未来的严格 Quota 版本。

### 8.2 配置

```yaml
mixinfer:
  virtual-keys:
    - id: vk_team_a
      name: "Team A"
      key: sk-a
      budget:
        microcents-per-month: 1_000_000_000   # $10.00
  budget:
    degraded-mode: permissive                   # permissive | strict
    pending-queue-capacity: 1000
    persistence-failure-threshold: 3
```

**按 Key 的语义**：

| 配置 | 行为 |
|---|---|
| 未配置 `budget` | 不限制 |
| `microcents-per-month: 0` | 拒绝所有新请求 |
| `microcents-per-month > 0` | 月度预算上限 |
| `microcents-per-month < 0` | 启动失败 |

**全局的语义**：`degraded-mode` 决定"有 pending 但未达失败阈值"时是继续放行（`permissive`）还是拒绝（`strict`）。`permissive` 是默认值——优先可用性；进程崩溃时未持久化的 pending 会丢失，预算可能低估。更重视消费保护的部署应选择 `strict`。

### 8.3 已知的边界（公开承诺）

以下都不是 bug，是 ADR-005 明确接受的取舍：

- **并发超支**：多个请求可同时通过准入检查，最终累计可能超出预算。ADR-005 不承诺固定超支上限。
- **崩溃丢 pending**：`permissive` 下进程崩溃时，内存中的 pending 与 `unrecoverablePendingAmount` 丢失，预算累计可能低估。
- **无法约束未知成本**：无定价或用量无法确定的请求不扣减额度，只计入 `unpricedCount` / `unknownUsageCount` / `partialUsageCount`。
- **Failover 不覆盖全部供应商费用**：预算沿用请求级 `CostCalculator` 口径，失败的上游尝试即使已被供应商计费也不计入。
- **跨月边界**：按准入时刻 UTC 月份归属。月末准入、月初结算的请求会使上月台账在次月继续增长，这是规则结果。

生产环境若需要约束真实支出，必须为所有在用上游模型配置定价；否则预算只能覆盖"可计算成本"的那一部分。

### 8.4 台账状态与恢复

两层状态：

- `BudgetLedgerState`（全局）：`HEALTHY / DEGRADED / UNAVAILABLE`
- `BudgetKeyState`（单 Key）：`ACTIVE / QUARANTINED`

| 故障 | 隔离范围 | 自动恢复 |
|---|---|---|
| 启动加载失败 | 全局 `UNAVAILABLE` | 否（需重启并完整加载） |
| 连续持久化失败 | 全局 `UNAVAILABLE` | 是（pending 落库后） |
| pending 队列溢出 | 全局 `UNAVAILABLE` | **否**（溢出金额不在重试队列；`QUEUE_OVERFLOW` 是不可被普通失败覆盖的 sticky 状态） |
| 幂等冲突 | 该 Key `QUARANTINED` | 否（人工排查后重启进程） |
| 单 Key 金额溢出 | 该 Key `QUARANTINED` | 否（人工排查） |

**启动 fail-closed**：`BudgetLedger` 初始状态为 `UNAVAILABLE + STARTUP_NOT_LOADED`，只有 `loadFromDatabase()` 成功后才转 `HEALTHY`。加载完成前所有配置了预算的请求返回 503，不允许"空缓存放行"。

**`QUARANTINED` 与"重启恢复"的准确语义**：重启进程后 Key 恢复为 `ACTIVE`，但这不是数据修复——若根因未消除，冲突会再次触发隔离。重启只是恢复服务可用性，不是修复数据。

### 8.5 HTTP 语义

| 情况 | HTTP | code |
|---|---|---|
| 预算耗尽 | 429 | `budget_exceeded` |
| 限流拒绝 | 429 | `rate_limited` |
| 台账 `UNAVAILABLE` / `strict` 下 `DEGRADED` | 503 | `admission_unavailable` |

预算耗尽的 `Retry-After` 指向下一个 UTC 月初，向上取整到秒，最小 1 秒，**无上限**（自然月最长 31 天，人为封顶会让重试早于预算重置）。

### 8.6 Admin 查询

| 端点 | 用途 |
|---|---|
| `GET /admin/budget/status?virtualKeyId=&period=YYYY-MM` | 单 Key 当月预算、已用、剩余、状态、各类未知计数 |
| `GET /admin/budget/summary?period=YYYY-MM` | 所有预算 Key 的概览、台账健康、进程级幂等冲突计数 |

`period` 缺省为当前 UTC 月份；格式非法返回 400。响应不含明文 Key。

金额展示分层：`persistedAmount`（DB 已落库）、`pendingAmount`（内存中未落库）、`unrecoverablePendingAmount`（队列满未入队）、`effectiveSpent`（三层之和）。`remaining = max(0, budget - effectiveSpent)`，已超支不返回负数。

**历史月份查询限制**：V0.4.1 **只支持当前 UTC 月份**。`period` 缺省时使用当前月，显式传入当前月也接受；传入其他月份返回 400 `unsupported_period`，**不返回伪造的零快照**。原因：启动只加载当前月份，历史月份缓存为空，历史预算配置也没有完整持久化，返回零快照会产生严重误导。非法格式（如 `2026-1`）返回 400 `invalid_period`，与 `unsupported_period` 区分。

### 8.7 运维约束：重启前必须人工对账

`unrecoverablePendingAmount` 只在进程存活期内有效，重启后丢失；数据库里没有这笔金额。因此**主动重启**（不是意外崩溃）前必须：

1. 调用 `GET /admin/budget/summary`，记录所有 `unrecoverablePendingAmount > 0` 的 Key、Period、`unrecoverablePendingCount` 与 `unrecoverablePendingAmount`。
2. 从日志中捞出所有 `Pending queue full; unrecoverable settlement requestId=...` 与 `Retry re-enqueue failed; unrecoverable settlement requestId=...` 记录，与 `usage_records` 中的 `costMicrocents` 交叉核对。
3. 完成人工补账（例如手工调整该 Key 的下一期预算，或记录到运维日志以便月末核对）。
4. 再执行重启。

**重启只恢复服务，不恢复账本。** 意外崩溃仍可能造成低估，这是 V0.4.1 明确接受的软预算风险。

## 9. V0.4 不做的内容

- **Quota / Budget**——V0.4.1 已实现月度软预算，见第 8 章；严格 Quota（预留 + 释放）见第 10 章
- **多租户 / RBAC**——V0.5+
- **分布式限流**（Redis）——V0.4 是单实例
- **PostgreSQL / MQ**——继续 SQLite
- **控制平面 / Web UI**——V0.5+
- **严格配额**（预留 + 释放机制）——超出 V0.4 复杂度预算

## 10. V0.4.1 不做的内容

以下明确**不在月度预算范围内**，见 ADR-005 决策 13：

- 金额预扣 / reservation / commit / release
- 分布式额度（Redis / 多实例共享）
- 多维配额（组织 / 团队 / 项目层级）
- 动态预算调整 API（修改需重启）
- `BudgetCacheCleanupTask`（缓存按 Key × 月份，量级有限）
- 严格的"月结后上月数据不再变动"
- 历史月份预算查询（见 8.6）
- 本地 Journal（列入 Future Work）
- 402 Payment Required

### 10.1 移交 V0.5 的技术债

以下问题在 V0.4.1 RC 阶段被识别，但不属于 V0.4.1 范围，也不值得单开 V0.4.2 版本，归入 V0.5 的 Backlog：

- Admin API 三种错误响应格式统一（见 ADR-005 Errata E3）
- pending 重试的指数退避（见 ADR-005 Errata E2）
- `BudgetConfigChangeTest` 与 `BudgetPeriod.current()` 的时钟耦合（见 `troubleshooting.md`）
- `doSettleNew` 中 `repository.save` 抛非 `ArithmeticException` 的 `RuntimeException` 时，ticket 会卡在 `SETTLING`。需要决定"是否已写入"的判定策略后修复。

V0.4.2 仅在 V0.4.1 发布后出现 P0 bug 需要 hotfix 时启用。