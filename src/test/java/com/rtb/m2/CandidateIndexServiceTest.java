package com.rtb.m2;

import com.rtb.entity.Ad;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2 最小版单测：验证内存倒排 + BitSet 求交、过滤与排序。
 * 不依赖 MySQL / Redis / Kafka。
 */
class CandidateIndexServiceTest {

    private static Ad ad(long id, String category, double bid) {
        Ad a = new Ad();
        a.setId(id);
        a.setAdvertiserId((int) id);
        a.setTitle("ad-" + id);
        a.setCategoryCode(category);
        a.setBid(BigDecimal.valueOf(bid));
        a.setDailyBudget(BigDecimal.valueOf(100));
        a.setStatus(1);
        return a;
    }

    private static CandidateIndexService serviceWithFiveAds() {
        CandidateIndexService service = new CandidateIndexService(null);
        List<Ad> ads = List.of(
                ad(1, "travel", 2.40),
                ad(2, "travel", 2.30),
                ad(3, "mobile", 1.00),
                ad(4, "travel", 0.50),
                ad(5, "mobile", 0.20));
        List<TargetRow> targets = List.of(
                // 地域 110000：广告 1/2/3
                new TargetRow(1, 1, "110000"),
                new TargetRow(2, 1, "110000"),
                new TargetRow(3, 1, "110000"),
                // 年龄 25-30：广告 1/2/4
                new TargetRow(1, 2, "25-30"),
                new TargetRow(2, 2, "25-30"),
                new TargetRow(4, 2, "25-30"),
                // 性别 male：广告 1/3/4
                new TargetRow(1, 3, "male"),
                new TargetRow(3, 3, "male"),
                new TargetRow(4, 3, "male"));
        service.rebuild(ads, targets);
        return service;
    }

    @Test
    void threeDimensionsIntersectToOnlyAd1() {
        CandidateIndexService service = serviceWithFiveAds();
        List<Ad> result = service.findCandidates("110000", "25-30", "male", null);
        assertEquals(1, result.size());
        assertEquals(1L, result.get(0).getId());
    }

    @Test
    void twoDimensionsIntersectToAd1AndAd2() {
        CandidateIndexService service = serviceWithFiveAds();
        List<Ad> result = service.findCandidates("110000", "25-30", null, null);
        assertEquals(2, result.size());
        // 出价降序
        assertEquals(1L, result.get(0).getId());
        assertEquals(2L, result.get(1).getId());
    }

    @Test
    void noMatchingValueReturnsEmpty() {
        CandidateIndexService service = serviceWithFiveAds();
        assertTrue(service.findCandidates("999999", "25-30", "male", null).isEmpty());
    }

    @Test
    void categoryFilterApplies() {
        CandidateIndexService service = serviceWithFiveAds();
        List<Ad> result = service.findCandidates("110000", null, null, "travel");
        assertEquals(2, result.size());
        assertEquals(1L, result.get(0).getId());
        assertEquals(2L, result.get(1).getId());
    }
}
