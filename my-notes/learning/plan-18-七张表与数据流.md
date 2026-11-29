# AdBid 的 7 张表与一次请求的完整数据流（plan-18）

> 建立：2026-11-28｜对象：AdBid｜用途：把「数据库设计」和「一次竞价」串起来；面试问"数据怎么存/怎么保证不丢/怎么对账"就靠这页。
> 来源：`数据库设计说明.md`（原项目）、`sql/all-schema.sql`、代码。

---

## 0. 先记住一句话

> **7 张表 = 3 张主链路（读/写）+ 3 张 Kafka 旁路结果表 + 1 张幂等表。**
> 核心不是"表多"，是**数据分级**：哪些能丢（bid_log）、哪些绝不能丢（billing_event）。

---

## 1. 7 张表一览

| 表 | 存什么 | 设计量级 | 能不能丢 | 谁写 | 谁读 |
|---|---|---|---|---|---|
| `ad` | 广告：出价 bid、日预算 daily_budget、状态 status(1在投/2暂停/3耗尽) | 50 万 | 不能 | 管理端（AdAdminService） | 检索 |
| `ad_target` | 定向条件：dim_type（1地域/2年龄/3性别/4兴趣/5系统/6设备）+ dim_value | 482 万 | 不能 | 管理端 | 检索（JOIN） |
| `bid_log` | 每次竞价的完整明细（候选数/胜出/成交价/耗时） | 设计 1000 万 | **可以丢、可采样** | 本地队列 `BidDetailBuffer` 批量写 | 分析/大盘 |
| `billing_event` | 每次真实扣费的事实（event_id/ad_id/广告主/实扣/时间戳） | 视业务量 | **绝对不能丢** | Kafka `billing-recon` 消费组 | 对账 |
| `bid_stat_hourly` | 每小时按广告聚合：曝光数、消耗 | 运行时增长 | 可重算 | Kafka `hourly-preagg` 消费组 | 报表 |
| `processed_event` | 消费幂等去重：`(event_id, grp)` | 视事件量 | 中间态 | 三个消费组共用 | 三个消费组 |
| `ad_freq` | 按广告累计曝光频次（反作弊） | 视广告数 | 中间态 | Kafka `freq-antifraud` 消费组 | 反作弊 |

---

## 2. 关键设计（面试会问"为什么"）

### 2.1 金额为什么用 DECIMAL，不用 float/double

- `bid DECIMAL(10,2)`、`daily_budget DECIMAL(12,2)`、`pay_price DECIMAL(12,4)`；
- 浮点数有二进制精度误差（`0.1+0.2 != 0.3`），计费场景一分钱差就是资损；
- 代码里 Redis 预算用**分**（整数）存，也是为了避开浮点。

### 2.2 `bid` 和 `daily_budget` 的区别（别混）

| 字段 | 层级 | 含义 | 谁用 |
|---|---|---|---|
| `bid` | **单次** | 每次竞价成功收多少 | 计费（M1 扣 bid，M4 起扣次高价） |
| `daily_budget` | **总量上限** | 一天最多花多少 | 预算校验，超了剔除候选 |

### 2.3 `bid_log` 可丢 vs `billing_event` 不可丢（最核心的取舍）

- `bid_log`：竞价明细，用于大盘分析，丢几条不影响结论 → 本地有界队列 + 批量刷盘，队列满**允许丢弃**；
- `billing_event`：计费事实，涉及钱 → Kafka（acks=all + 幂等生产者）、消费端幂等落库，**不能丢、不能采样**；
- 两者是**两份独立数据**，不要混：混了就会出现"明细可丢"和"对账 0 差异"自相矛盾。

### 2.4 幂等怎么做（重复消费/重复投递）

- `billing_event`：`event_id` 是主键，写入用 `INSERT ... ON DUPLICATE KEY UPDATE` → 重复事件撞主键，最终只生效一次；
- `bid_stat_hourly`：复合主键 `(stat_hour, ad_id)` + `ON DUPLICATE KEY UPDATE impressions=impressions+1` → 累加幂等；
- `ad_freq`：主键 `ad_id` + `ON DUPLICATE KEY UPDATE cnt=cnt+1`；
- `processed_event`：主键 `(event_id, grp)` + `INSERT IGNORE` → 每个消费组各记一次，已处理就跳过。

### 2.5 聚合表 vs 事实表

- `billing_event` 是**事实**：一次扣费一条，不能重算；
- `bid_stat_hourly` 是**结果**：可重算（数据源 Kafka 事件可重放）；
- 所以对账以 `billing_event` 为准，报表以 `bid_stat_hourly` 为准。

---

## 3. 一次请求的完整数据流（背这条）

```
① 用户曝光 → POST /bid
② 读 ad + ad_target（SQL JOIN）→ 候选广告
③ 读 Redis 预算（Lua 原子扣减）→ 胜出 + 成交价
④ 同步返回结果
⑤ 同步旁路：
   - bid_log：BidDetailBuffer 入队（1万容量，500条或200ms批量写）
   - bid_event：Kafka 发一条事件（fire-and-forget）
⑥ Kafka 三个消费组异步：
   - billing-recon  → billing_event（计费事实，不可丢）
   - hourly-preagg  → bid_stat_hourly（小时聚合，可重算）
   - freq-antifraud → ad_freq（频次反作弊）
   三者都先写 processed_event 做幂等
⑦ 预算耗尽：ExhaustedBuffer 后台批量 UPDATE ad.status=3
```

**一句话**：**主链路同步只碰 `ad/ad_target/Redis`，写库全部旁路化；钱走 Kafka 不能丢，明细走本地队列可以丢。**

---

## 4. 面试可能怎么问（照着答）

| 问题 | 答法 |
|---|---|
| 为什么 7 张表？ | 3 张主链路（ad/ad_target/bid_log）+ 3 张 Kafka 旁路结果表 + 1 张幂等表 |
| bid_log 和 billing_event 有什么区别？ | 明细可丢/可采样，计费事实不可丢；一个走本地队列，一个走 Kafka |
| 重复消费怎么办？ | event_id 主键 + ON DUPLICATE/INSERT IGNORE + processed_event(event_id,grp) |
| 对账差异怎么保证 0？ | 计费事件带 event_id，消费幂等落库；定时核对 DSP 消耗 vs 媒体账单 |
| 为什么聚合表可重算？ | 数据源是 Kafka 事件，可重放；它是结果不是事实 |
| 为什么用 Kafka 不用定时任务？ | 实时、解耦、多消费组、可回放；定时扫明细表有延迟且压力大 |
| 金额为什么不用 float？ | 精度误差，计费场景一分钱差就是资损；用 DECIMAL / Redis 存分 |

---

## 5. 自测 3 问（下一轮你答，我挑错）

1. `bid_log` 和 `billing_event` 哪个能丢？为什么？
2. 三个消费组如何保证同一条事件不重复生效？
3. 为什么 `bid_stat_hourly` 损坏了可以重建，而 `billing_event` 不行？
