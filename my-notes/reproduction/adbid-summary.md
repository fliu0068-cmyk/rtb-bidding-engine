# AdBid 复现摘要（我的理解版）

> 上游：Dzq-corder/rtb-bidding-engine（MIT）｜本文件是我复现后写的摘要，不是原作者文档。

## 1. 它是什么

DSP 侧的 RTB 竞价引擎：在 **1 秒内**完成「候选检索 → 预算扣减 → 二价计费 → 返回」，并把计费事件通过 Kafka 旁路投递给聚合 / 对账 / 反作弊三个消费组。

## 2. 分层

```
接入层：BidController（POST /bid，@Valid）
应用层：BidService（编排、1000ms 总超时、熔断、兜底）
领域层：AdMapper + AdMapper.xml（SQL 召回，MAX_EXECUTION_TIME(800)）
        BudgetService（Redis + Lua 原子扣减）
        二价计费（目前在 BidService 循环里）
异步层：BidDetailBuffer（本地队列批量落 bid_log）
        BidEventPublisher（Kafka bid_event）
        consumer/*（三消费组）
存储：MySQL 8（7 表）、Redis 7、Kafka 3
```

## 3. 一次请求（简化）

```
POST /bid
→ BidService 定 deadline=now+1000ms
→ AdMapper.findCandidates：ad JOIN ad_target×3 + ORDER BY bid DESC
→ 按出价降序循环：
   price = min(次高价+0.01, 自己出价)
   Redis Lua 原子扣预算（校验→DECRBY→INCRBY spent）
→ 第一个扣减成功者胜出；失败/超时/预算不足 → 兜底广告
→ 异步：bid_log 入本地队列；Kafka 发 bid_event
→ 三消费组：billing_event / bid_stat_hourly / ad_freq（processed_event 幂等）
```

## 4. 关键设计（我认为最值得讲的）

1. **预算用 Redis + Lua**：先查后扣在并发下有竞态；Lua 把「校验+扣减+记消耗」做成原子；1 元预算/并发 100 → 超扣 0。
2. **1000ms 拆 DB 800 / Redis 200**：每段独立超时 + 独立熔断；失败统一兜底广告，不返回空。
3. **数据分级**：计费事件走 Kafka（不可丢，acks=all + 幂等 + processed_event），竞价明细走本地有界队列（可丢、可采样）。
4. **二价**：成交价 = min(胜出价, 次高价 + 最小加价)；样例 2.40/2.30 → 2.31。
5. **M2 增量**：把三维定向求交从 DB JOIN 改为内存倒排 BitSet（独立包 `com.rtb.m2`，单测覆盖；默认仍走 SQL，可开关）。

## 5. 我做了什么（诚实）

- 读懂主链路并整理文档；本地跑通 4+6 组实验（预算、兜底、异步落库、二价等）；
- 补了 M2 最小实现 + 单测（`com.rtb.m2`，可独立 revert）；
- 没有原创上游系统；面试口径是「复现 + 改造 + 实验验证」。

## 6. 边界

- 实验是本地 10C/16G、演示数据，不代表生产容量；
- 没有实现 M8（bid_log 索引/分区）、增量索引、分片；
- 真实 RTB 的 `tmax` 约 100ms 级，项目为演示放宽到 1000ms。
