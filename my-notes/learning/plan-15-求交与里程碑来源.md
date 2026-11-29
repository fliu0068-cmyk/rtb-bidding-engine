# 求交在哪、项目牛在哪、baseline 哪来、M1~M9 是不是原项目（plan-15）

> 建立：2026-11-28｜对象：AdBid 原项目（`/Users/Admin/Downloads/求职与项目/RTB-AdBid项目/code/AdBid`）
> 用途：回答四个追问：求交是不是最后一句？项目就搜个数据库牛在哪？baseline 哪来的？M1~M9 是原项目还是我编的？
> 关联：`plan-13-基础补课`、`plan-14-索引里程碑BitSet`。

---

## 1. "求交"到底写在哪？——不在最后一句

```sql
FROM ad a
JOIN ad_target t1 ON t1.ad_id=a.id AND t1.dim_type=1 AND t1.dim_value=#{region}
JOIN ad_target t2 ON t2.ad_id=a.id AND t2.dim_type=2 AND t2.dim_value=#{ageBucket}
JOIN ad_target t3 ON t3.ad_id=a.id AND t3.dim_type=3 AND t3.dim_value=#{gender}
WHERE a.status=1 AND a.category_code=#{categoryCode}
ORDER BY a.bid DESC          ← 最后一句是"排序"，不是"求交"
```

- **求交 = 三个 JOIN 的 `AND` 条件**：同一个 `ad_id` 必须同时在地域、年龄、性别三个定向集合里；
- JDBC/MySQL 里没有 "intersect" 关键字；SQL 的 `INTERSECT` 是另一个集合运算，但这里**没用**，用的是 JOIN 求交；
- 最后一句 `ORDER BY a.bid DESC` 是**排序**（按出价降序），和求交无关。

一句话：**JOIN ×3 = 求交；ORDER BY = 排序；WHERE = 过滤。**

---

## 2. 项目"就搜个数据库"，牛在哪？

搜索只是第 1 步；真正难的是后面 3 件事：

| 难点 | 为什么难 | 项目对应 |
|---|---|---|
| **1 秒内并发扣预算不能超** | 预算是共享资源，"先查后扣"在并发下超发；单机锁不行（多实例） | Redis + Lua 原子扣减（M3）；1 元/并发 100 → 超扣 0 |
| **任何依赖失败都要有安全结果** | DB/Redis 慢或挂，不能超投、也不能返回空 | 总超时 1000ms + DB/Redis 独立熔断 + 兜底广告（M5） |
| **计费与明细要分级** | 计费不能丢、明细可丢，混在一起要么慢要么丢钱 | 计费走 Kafka（M6），明细走本地队列（M7） |
| **拍卖定价** | 一价会压价，二价才激励说真话 | 二价计费（M4）：min(次高+0.01, 自己出价) |
| **可量化** | 面试要讲"优化了多少"，必须有 A/B | baseline 开关 + 压测（见 §3） |

> 所以面试讲这个项目，不要讲"我用 SQL 查广告"，要讲"**我怎么保证 1 秒内不超扣、失败不空返回、计费不丢**"。

---

## 3. baseline 是哪来的？有对比吗？

### 3.1 baseline = 原项目作者定义的 M1 朴素实现

原项目把"优化前"称为 **M1 baseline**（代码注释、`数据库设计说明.md`、`tools/bench_candidates.sql` 都这么写），特征：

- `ad` 表**没有检索路径索引** → 全表扫 + 多维 JOIN；
- 扣预算用 **GET → 判断 → 扣（两步）** → 并发超扣；
- 一价计费（出多少付多少）；
- 竞价明细**同步单条 INSERT**；
- 没有超时/熔断/兜底。

### 3.2 对比怎么做的？靠"开关"复现 baseline

原项目留了开关，不用回滚代码就能跑 A/B：

| 开关（application.yml） | true 时 | false 时（默认） |
|---|---|---|
| `rtb.detail.sync-insert` | 同步单条写（**模拟 M1**） | 本地队列批量写（M7） |
| `rtb.fallback.enabled` | 兜底生效（M5 后） | 返回空广告（**模拟旧实现**） |
| `rtb.fallback.force` | 所有请求强制兜底（演练依赖全挂） | 正常 |
| `rtb.circuit-breaker.impl` | `local` / `sentinel` 切换熔断实现 | — |

### 3.3 你本地实际做了哪些对比（诚实版）

看 `求职与项目/RTB-AdBid项目/test/RESULTS.md`：

- **实验 B（有对照）**：`sync-insert=true`（M1 同步写）vs `false`（M7 队列批量）→ 吞吐 1247→1691 req/s（+35.6%）、P95 71.2→55.1ms；
- **实验 C（有对照）**：`fallback.enabled=true/false` → 空广告率 0% vs 100%；
- **实验 A（没有对照）**：1 元预算并发 100 → 超扣 0，但 RESULTS 里明确写"**本仓未保留 M1 实现，故未做对照压测**"——所以"超扣 0"是 Lua 后的结果，不是"M1 超扣 X → M3 0"的实测对比。

> 面试口径：**B/C 可以说"做过 A/B"，A 只能说"改造后的结果是 0 超扣"**，别说成"我测了 M1 超扣多少"。

---

## 4. "每次竞价扫全表还能实时？"——分两层

### 4.1 demo 的现实

- 基线 SQL 确实可能从 `ad` 全表扫（`AdMapper.xml` 注释预期 `ad type: ALL`），因为 `ad` 检索路径没索引；
- 但 demo 种子只有 **200 条广告**，全扫也很快；真实 **50 万行**就会慢——这正是 M2 要优化的点；
- 所以：**当前项目是"演示级实时"，不是生产实时**。面试要主动说。

### 4.2 生产怎么做到实时（也是"用索引扫"的意思）

```
① 先用 ad_target 倒排索引定位候选 ad_id
   idx_dim_lookup(dim_type, dim_value, ad_id)
   三个维度各查一次索引 → 得到三个 ad_id 集合 → 求交
   （覆盖索引：ad_id 就在索引里，不用回表）
② 再按主键回 ad 表取详情
   ad.id = ?（主键 eq_ref，几十条，不是 50 万条全扫）
③ 排序/计费在应用层或 SQL 里做
```

- **"用索引扫"不是"扫全表"**：B+ 树按 key 定位，只读命中的那一小段；
- 三个维度各查一次 = 3 次索引查找，再取交集；这就是"求交"的索引版；
- 更快的生产做法：把倒排索引/位图预加载到内存（M2 的 BitSet 方向）、ES、缓存；
- 数据同步：广告新增/修改要同步到检索索引（近实时，分钟级）。

**为什么 demo 不直接这么做**：要留一个"慢 baseline"做对照实验（M1 慢 → M2 快），所以故意没建检索索引。这是**实验设计**，不是生产最佳实践。

---

## 5. M1~M9 是原项目排的，还是我总结的？

**是原项目作者自己的里程碑编号**，证据：

- `数据库设计说明.md`：M1 baseline、M2 内存位集、M4 二价、M6 旁路、M7 队列、M8 四轮调优；
- `src/main/java/com/rtb/mapper/AdMapper.java`：M1 全表扫、M2 BitSet；
- `service/BidService.java`：M5 超时/熔断/兜底、M6 事件、M7 明细、M9 去线程池；
- `service/BudgetService.java`：M3 Lua；
- `application.yml`：M5/M6/M7/M9 配置；
- `tools/bench_candidates.sql`：M1 baseline 的 A 值。

### 原项目 M1~M9 一览（直接讲原项目）

| M | 原项目定义 | 代码里有没有 |
|---|---|---|
| **M1** | 朴素 baseline：全表扫+JOIN、一价、同步写明细、GET→判断→扣 | ✅ 当前检索路径就是 M1 |
| **M2** | 内存 BitSet 求交，替代 DB JOIN | ❌ **仅注释/计划，未实现** |
| **M3** | Redis + Lua 原子扣减 | ✅ `BudgetService` |
| **M4** | 二价计费 | ✅ `BidService` 循环 |
| **M5** | 总超时 + 独立熔断 + 兜底 | ✅ `BidService` + `breaker/*` |
| **M6** | Kafka 旁路 + 三消费组 | ✅ `mq/*` + `consumer/*` |
| **M7** | 竞价明细本地队列 + 批量落库 | ✅ `BidDetailBuffer` |
| **M8** | `bid_log` 四轮调优（覆盖索引/分区等） | ❌ 计划（当前表无查询索引/分区） |
| **M9** | 去应用级线程池、超时下沉 SQL/Redis、预算耗尽回写 | ✅ `application.yml` + `ExhaustedBuffer` |

> 结论：**M1/M3/M4/M5/M6/M7/M9 有代码；M2/M8 是计划**。面试说"原项目按里程碑迭代，当前实现了 M1/M3/M4/M5/M6/M7/M9，M2/M8 是规划"——准确又显水平。

---

## 6. 面试 60 秒版（讲原项目）

> `这个项目是原作者的 RTB 竞价引擎，按里程碑迭代：M1 是朴素基线（全表扫+JOIN、一价、同步写明细、先查后扣）；M3 用 Redis+Lua 把预算扣减做成原子；M4 改二价；M5 加总超时、独立熔断和兜底；M6 把计费事件走 Kafka 三消费组；M7 把竞价明细改成本地队列批量落库；M9 去掉应用级线程池、把超时下沉到 SQL/Redis。M2（内存 BitSet 求交）和 M8（bid_log 索引/分区）是规划，当前代码没实现。我复现并验证的是 M1/M3/M5/M7 这几块，有实验数据。`

---

## 7. 你只需要记的 3 件事

1. **求交 = 三个 JOIN 的 AND 条件**，不是最后一句（最后一句是 ORDER BY 排序）；
2. **项目牛在"并发预算正确性 + 失败兜底 + 计费不丢 + 可量化"**，不是"搜数据库"；
3. **M1~M9 是原项目的编号**，但 M2/M8 没实现——别说成自己做了。
