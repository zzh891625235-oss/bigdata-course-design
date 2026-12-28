package com.zhitu.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OULAD 大数据分析纯计算逻辑单测（不依赖数据库）。
 */
class OuladAnalyticsServiceTest {

    @Test
    void studentTiersShouldPlaceBoundaryValuesIntoCorrectBuckets() {
        Map<Long, Long> clicks = new HashMap<>();
        long[] values = {0, 499, 500, 1999, 2000, 4999, 5000, 9999, 10000, 19999, 20000, 28615};
        long sum = 0;
        for (int i = 0; i < values.length; i++) {
            clicks.put((long) (i + 1), values[i]);
            sum += values[i];
        }

        List<Map<String, Object>> tiers = OuladAnalyticsService.buildStudentTiers(clicks, sum);

        assertThat(tiers).hasSize(6);
        assertThat(tiers.get(0).get("studentCount")).isEqualTo(2L); // 0, 499
        assertThat(tiers.get(1).get("studentCount")).isEqualTo(2L); // 500, 1999
        assertThat(tiers.get(2).get("studentCount")).isEqualTo(2L); // 2000, 4999
        assertThat(tiers.get(3).get("studentCount")).isEqualTo(2L); // 5000, 9999
        assertThat(tiers.get(4).get("studentCount")).isEqualTo(2L); // 10000, 19999
        assertThat(tiers.get(5).get("studentCount")).isEqualTo(2L); // 20000, 28615

        long totalBucketedClicks = 0;
        for (Map<String, Object> t : tiers) {
            totalBucketedClicks += ((Number) t.get("totalClicks")).longValue();
        }
        assertThat(totalBucketedClicks).isEqualTo(sum);
    }

    @Test
    void paretoShouldComputeExactTopShare() {
        Map<Long, Long> clicks = new HashMap<>();
        for (long i = 1; i <= 10; i++) {
            clicks.put(i, i * 100); // 100..1000，总和 5500
        }
        Map<String, Object> pareto = OuladAnalyticsService.buildPareto(clicks);
        List<Map<String, Object>> items = (List<Map<String, Object>>) pareto.get("items");

        // Top 10% -> 前 1 名 (1000 / 5500 = 18.18%)
        assertThat(items.get(2).get("studentCount")).isEqualTo(1);
        assertThat(((Number) items.get(2).get("clickSharePct")).doubleValue()).isEqualTo(18.18);
        // Top 20% -> 前 2 名 (1000+900 = 1900 / 5500 = 34.55%)
        assertThat(((Number) items.get(3).get("clickSharePct")).doubleValue()).isEqualTo(34.55);
    }

    @Test
    void outcomesShouldIncludeZeroClickStudentsInAverageClicks() {
        List<Map<String, Object>> info = new ArrayList<>();
        info.add(infoRow("FFF", "2014J", 101L, "Withdrawn"));
        info.add(infoRow("FFF", "2014J", 102L, "Withdrawn")); // 无点击记录学生
        info.add(infoRow("AAA", "2013J", 201L, "Distinction"));

        Map<String, long[]> agg = new HashMap<>();
        agg.put(OuladAnalyticsService.pairKey("FFF", "2014J", 101L), new long[]{1000L, 20L});
        agg.put(OuladAnalyticsService.pairKey("AAA", "2013J", 201L), new long[]{5000L, 50L});

        List<Map<String, Object>> outcomes = OuladAnalyticsService.buildOutcomes(info, agg);

        assertThat(outcomes).hasSize(2);
        Map<String, Object> wd = outcomes.get(1);
        assertThat(wd.get("result")).isEqualTo("Withdrawn");
        assertThat(wd.get("enrolledCount")).isEqualTo(2L);
        assertThat(wd.get("activeCount")).isEqualTo(1L);
        assertThat(wd.get("zeroClickCount")).isEqualTo(1L);
        // 均值分母包含零点击学生：1000 / 2 = 500
        assertThat(((Number) wd.get("avgClicks")).doubleValue()).isEqualTo(500.0);
        assertThat(((Number) wd.get("avgActiveDays")).doubleValue()).isEqualTo(10.0);

        Map<String, Object> dist = outcomes.get(0);
        assertThat(dist.get("avgClicks")).isEqualTo(5000.0);
    }

    @Test
    void labelsShouldMapChineseNamesCorrectly() {
        assertThat(OuladAnalyticsService.activityLabel("oucontent")).isEqualTo("课件阅读");
        assertThat(OuladAnalyticsService.activityLabel("forumng")).isEqualTo("课程论坛");
        assertThat(OuladAnalyticsService.activityLabel("ouelluminate")).isEqualTo("在线直播课");
        assertThat(OuladAnalyticsService.outcomeLabel("Withdrawn")).contains("退课");
        assertThat(OuladAnalyticsService.outcomeLabel("Distinction")).contains("优异");
    }

    private Map<String, Object> infoRow(String m, String p, long sid, String result) {
        Map<String, Object> m1 = new HashMap<>();
        m1.put("code_module", m);
        m1.put("code_presentation", p);
        m1.put("id_student", sid);
        m1.put("final_result", result);
        return m1;
    }
}
