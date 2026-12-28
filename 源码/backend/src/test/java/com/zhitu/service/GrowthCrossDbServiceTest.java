package com.zhitu.service;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 功能四成长档案能力雷达评分单测：分数全部落在 0~100，GPA 解析与不同统计指标映射准确。
 */
class GrowthCrossDbServiceTest {

    @Test
    void parseGpaSupportsNumericFourScaleAndChineseLevels() {
        assertThat(GrowthCrossDbService.parseGpaScore("4.0")).isEqualTo(100.0);
        assertThat(GrowthCrossDbService.parseGpaScore("3.4")).isEqualTo(85.0);
        assertThat(GrowthCrossDbService.parseGpaScore("85")).isEqualTo(85.0);
        assertThat(GrowthCrossDbService.parseGpaScore("良好")).isEqualTo(82.0);
        assertThat(GrowthCrossDbService.parseGpaScore(null)).isEqualTo(-1.0);
    }

    @Test
    void computeAbilityScoresCombinesGpaProgressAndCapsAt100() {
        Map<String, Double> s = GrowthCrossDbService.computeAbilityScores(
            85.0, 60.0, 600.0, 50.0, 10L, 10L, 10L, 30L, "熟练");
        // 学业基础 = 85*0.7 + 60*0.3 = 77.5
        assertThat(s.get("学业基础")).isEqualTo(77.5);
        assertThat(s.get("学习投入")).isEqualTo(30.0); // 25 + 600/120
        assertThat(s.get("计划执行")).isEqualTo(50.0);
        assertThat(s.get("竞赛实践")).isEqualTo(100.0); // 10*25+10*15=400 -> 截断100
        assertThat(s.get("成长活跃")).isEqualTo(100.0); // 30/30 -> 100
        for (Double v : s.values()) assertThat(v).isBetween(0.0, 100.0);
    }

    @Test
    void zeroDataYieldsZeroExecutionAndPracticeScores() {
        Map<String, Double> s = GrowthCrossDbService.computeAbilityScores(
            -1, 0, 0, 0, 0L, 0L, 0L, 0L, null);
        assertThat(s.get("学业基础")).isEqualTo(0.0);
        assertThat(s.get("计划执行")).isEqualTo(0.0);
        assertThat(s.get("竞赛实践")).isEqualTo(0.0);
        assertThat(s.get("学习投入")).isEqualTo(25.0);
    }
}
