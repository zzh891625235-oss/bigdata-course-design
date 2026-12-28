package com.zhitu.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 功能一行为分析：多维筛选条件拼装、日期规范化、DAU 汇总与热点 Key 倾斜指标计算单测。
 */
class LearningAnalyticsServiceTest {

    private static Map<String, Object> row(long key, long cnt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user_id", key);
        m.put("event_cnt", cnt);
        m.put("cnt", cnt);
        return m;
    }

    @Test
    void buildWhereSupportsFavoriteAliasAndDateRange() {
        LearningAnalyticsService.Where w = LearningAnalyticsService.buildWhere(
                3L, "2025-01-01", "2025-06-30", "COURSE_FAVORITE", "");
        assertThat(w.sql()).contains("user_id = ?")
                .contains("event_time >= ?").contains("event_time <= ?")
                .contains("event_type IN ('FAVORITE', 'COURSE_FAVORITE')");
        assertThat(w.args()).containsExactly(3L, "2025-01-01 00:00:00", "2025-06-30 23:59:59");
    }

    @Test
    void buildWhereRejectsInvalidDateAndType() {
        assertThatThrownBy(() -> LearningAnalyticsService.buildWhere(null, "2025/01/01", null, null, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LearningAnalyticsService.buildWhere(null, null, null, "BAD';DROP", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void summarizeDauComputesAveragePeakAndActiveDays() {
        List<Map<String, Object>> days = new ArrayList<>(Arrays.asList(row(1, 100), row(2, 300), row(3, 200)));
        days.get(0).put("day", "2025-01-01");
        days.get(1).put("day", "2025-01-02");
        days.get(2).put("day", "2025-01-03");
        days.get(0).put("dau", 100L);
        days.get(1).put("dau", 300L);
        days.get(2).put("dau", 200L);

        Map<String, Object> s = LearningAnalyticsService.summarizeDau(days);
        assertThat(s.get("avgDau")).isEqualTo(200.0);
        assertThat(s.get("peakDau")).isEqualTo(300L);
        assertThat(s.get("peakDauDate")).isEqualTo("2025-01-02");
        assertThat(s.get("activeDays")).isEqualTo(3L);
    }

    @Test
    void computeHotspotMetricsQuantifiesSkewAmplification() {
        List<Map<String, Object>> rank = Arrays.asList(row(3L, 60000), row(4L, 60000), row(5L, 60000), row(6L, 60000), row(7L, 60000));
        List<Map<String, Object>> courses = Arrays.asList(row(1L, 80000), row(2L, 80000), row(3L, 80000), row(4L, 80000), row(5L, 80000));

        Map<String, Object> h = LearningAnalyticsService.computeHotspotMetrics(1000000L, 100000L, rank, courses);
        assertThat(h.get("top5EventCount")).isEqualTo(300000L);
        assertThat(h.get("top5SharePct")).isEqualTo(30.0);
        assertThat(h.get("avgEventsPerUser")).isEqualTo(10.0);
        assertThat(h.get("top5AvgEvents")).isEqualTo(60000.0);
        assertThat(h.get("hotToAvgRatio")).isEqualTo(6000.0);
        assertThat(h.get("top5CourseSharePct")).isEqualTo(40.0);
        assertThat(h.get("conclusion").toString()).contains("热点 Key");
    }
}
