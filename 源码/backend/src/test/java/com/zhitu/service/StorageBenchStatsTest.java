package com.zhitu.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 功能二压测统计指标计算单测：请求总数/成功/失败、错误率、QPS 与 P50/P95/P99 分位计算。
 */
class StorageBenchStatsTest {

    private final StorageBenchService service = new StorageBenchService(null, null);

    @Test
    void buildStatsComputesTotalRequestsErrorRateAndPercentiles() {
        List<Double> lat = new ArrayList<>();
        for (int i = 1; i <= 100; i++) lat.add((double) i); // 1..100 ms
        Map<String, Object> s = service.buildStats(lat, 100L, 5L, 2.0, 50, "OPS_PER_SEC");

        assertThat(s.get("totalRequests")).isEqualTo(105L);
        assertThat(s.get("successCount")).isEqualTo(100L);
        assertThat(s.get("failCount")).isEqualTo(5L);
        assertThat(s.get("errorRatePct")).isEqualTo(4.76);
        assertThat(s.get("successRatePct")).isEqualTo(95.24);
        assertThat(s.get("qps")).isEqualTo(50.0);
        assertThat(s.get("p50Ms")).isEqualTo(50.0);
        assertThat(s.get("p95Ms")).isEqualTo(95.0);
        assertThat(s.get("p99Ms")).isEqualTo(99.0);
        assertThat(s.get("maxMs")).isEqualTo(100.0);
    }

    @Test
    void buildStatsHandlesAllSuccessWithoutDivisionByZero() {
        Map<String, Object> s = service.buildStats(new ArrayList<>(), 0L, 0L, 0.0, 10, "OPS_PER_SEC");
        assertThat(s.get("totalRequests")).isEqualTo(0L);
        assertThat(s.get("errorRatePct")).isEqualTo(0.0);
        assertThat(s.get("successRatePct")).isEqualTo(100.0);
    }
}
