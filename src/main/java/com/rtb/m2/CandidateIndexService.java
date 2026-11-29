package com.rtb.m2;

import com.rtb.entity.Ad;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * M2（最小版）：内存倒排索引 + BitSet 多维求交的候选检索。
 *
 * <p>背景：M1 的候选检索是 {@code ad JOIN ad_target ×3}，由 MySQL 做多维 JOIN 求交。
 * 原项目把 M2 描述为"把求交搬到内存 BitSet"，但未实现；本类是该计划的**最小可运行实现**。
 *
 * <p>做法：
 * <ul>
 *   <li>把在投广告放进 {@code List<Ad>}，下标即 BitSet 的 bit 位；</li>
 *   <li>把 {@code ad_target} 建成 {@code dimType -> dimValue -> BitSet(广告下标)} 的倒排索引；</li>
 *   <li>请求来了，取地域/年龄/性别三个 BitSet 做 AND，得到候选下标；再按类目过滤、按出价降序。</li>
 * </ul>
 *
 * <p>边界：本实现面向演示数据（百~千级广告）。生产级 50 万广告 / 500 万定向需要分片、
 * 增量更新与堆外内存，不在本次最小版范围内。
 */
@Slf4j
@Service
public class CandidateIndexService {

    private final JdbcTemplate jdbc;

    /** sql = M1 基线（默认）；bitset = M2 内存索引 */
    @Value("${rtb.retrieval.mode:sql}")
    private String mode;

    private final Object loadLock = new Object();
    private volatile boolean loaded = false;

    /** 下标 = BitSet 的 bit 位 */
    private volatile List<Ad> ads = List.of();
    /** dimType -> dimValue -> 广告下标位图 */
    private volatile Map<Integer, Map<String, BitSet>> index = Map.of();

    public CandidateIndexService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 只有显式配置 bitset 才启用，默认不影响 M1 基线。 */
    public boolean isEnabled() {
        return "bitset".equalsIgnoreCase(mode);
    }

    /** 纯内存重建（单测可直接调用，不依赖 DB）。 */
    public void rebuild(List<Ad> adList, List<TargetRow> targets) {
        List<Ad> safeAds = adList == null ? List.of() : adList;
        Map<Long, Integer> idToPos = new HashMap<>(safeAds.size() * 2);
        for (int i = 0; i < safeAds.size(); i++) {
            idToPos.put(safeAds.get(i).getId(), i);
        }

        Map<Integer, Map<String, BitSet>> idx = new HashMap<>();
        if (targets != null) {
            for (TargetRow t : targets) {
                Integer pos = idToPos.get(t.adId());
                if (pos == null) {
                    continue;
                }
                idx.computeIfAbsent(t.dimType(), k -> new HashMap<>())
                        .computeIfAbsent(t.dimValue(), k -> new BitSet(safeAds.size()))
                        .set(pos);
            }
        }

        this.ads = safeAds;
        this.index = idx;
        this.loaded = true;
        log.info("M2 BitSet 索引就绪: ads={}, dimValues={}",
                safeAds.size(), idx.values().stream().mapToInt(Map::size).sum());
    }

    /**
     * 返回候选广告（按出价降序）。
     * 任一维度为 null/空 表示该维度不参与过滤；全部维度为空则返回全部在投广告。
     */
    public List<Ad> findCandidates(String region, String ageBucket, String gender, String categoryCode) {
        ensureLoaded();

        BitSet result = null;
        result = intersect(result, bits(1, region));
        result = intersect(result, bits(2, ageBucket));
        result = intersect(result, bits(3, gender));
        if (result == null) {
            result = new BitSet(ads.size());
            result.set(0, ads.size());
        }

        List<Ad> out = new ArrayList<>();
        for (int i = result.nextSetBit(0); i >= 0; i = result.nextSetBit(i + 1)) {
            Ad ad = ads.get(i);
            if (ad.getStatus() == null || ad.getStatus() != 1) {
                continue;
            }
            if (categoryCode != null && !categoryCode.isBlank()
                    && !categoryCode.equals(ad.getCategoryCode())) {
                continue;
            }
            out.add(ad);
        }
        out.sort(CandidateIndexService::compareByBidDesc);
        return out;
    }

    private static int compareByBidDesc(Ad a, Ad b) {
        BigDecimal x = a.getBid();
        BigDecimal y = b.getBid();
        if (x == null && y == null) {
            return 0;
        }
        if (x == null) {
            return 1;
        }
        if (y == null) {
            return -1;
        }
        return y.compareTo(x);
    }

    /** 多路求交：null 表示该维度不参与；空 BitSet 表示该维度无命中。 */
    private static BitSet intersect(BitSet acc, BitSet next) {
        if (next == null) {
            return acc;
        }
        if (acc == null) {
            return (BitSet) next.clone();
        }
        acc.and(next);
        return acc;
    }

    private BitSet bits(int dimType, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Map<String, BitSet> byValue = index.get(dimType);
        if (byValue == null) {
            return new BitSet();
        }
        BitSet b = byValue.get(value);
        return b == null ? new BitSet() : (BitSet) b.clone();
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (loadLock) {
            if (loaded) {
                return;
            }
            loadFromDb();
            loaded = true;
        }
    }

    /** 首次启用 bitset 时从库加载；只读取在投广告与地域/年龄/性别三类定向。 */
    private void loadFromDb() {
        if (jdbc == null) {
            log.warn("JdbcTemplate 为空（单测模式），跳过 DB 加载");
            return;
        }
        List<Ad> adList = jdbc.query(
                "SELECT id, advertiser_id, title, creative_url, category_code, bid, daily_budget, status "
                        + "FROM ad WHERE status = 1",
                (rs, rowNum) -> {
                    Ad a = new Ad();
                    a.setId(rs.getLong("id"));
                    a.setAdvertiserId(rs.getInt("advertiser_id"));
                    a.setTitle(rs.getString("title"));
                    a.setCreativeUrl(rs.getString("creative_url"));
                    a.setCategoryCode(rs.getString("category_code"));
                    a.setBid(rs.getBigDecimal("bid"));
                    a.setDailyBudget(rs.getBigDecimal("daily_budget"));
                    a.setStatus(rs.getInt("status"));
                    return a;
                });
        List<TargetRow> targets = jdbc.query(
                "SELECT ad_id, dim_type, dim_value FROM ad_target WHERE dim_type IN (1,2,3)",
                (rs, rowNum) -> new TargetRow(
                        rs.getLong("ad_id"), rs.getInt("dim_type"), rs.getString("dim_value")));
        rebuild(adList, targets);
    }
}
