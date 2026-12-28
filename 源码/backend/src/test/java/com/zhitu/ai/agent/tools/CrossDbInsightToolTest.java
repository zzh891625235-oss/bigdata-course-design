package com.zhitu.ai.agent.tools;

import com.zhitu.ai.agent.AgentTool;
import com.zhitu.ai.agent.OfflineComposer;
import com.zhitu.ai.agent.RulePlanner;
import com.zhitu.ai.agent.ToolOutcome;
import com.zhitu.mongo.AiPlanDoc;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证跨库工具确实联合查询 TiDB + MongoDB，且离线规则编排与合成器能够消费其输出。 */
class CrossDbInsightToolTest {

    static class StubJdbc extends JdbcTemplate {
        @Override
        public Map<String, Object> queryForMap(String sql, Object... args) {
            if (sql.contains("learning_behavior_event")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("totalEvents", 42L);
                m.put("totalDurationSec", 7200L);
                m.put("activeDays", 9L);
                m.put("windowStart", java.time.LocalDateTime.of(2026, 9, 1, 0, 0));
                m.put("windowEnd", java.time.LocalDateTime.of(2026, 10, 13, 10, 0));
                return m;
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("planTotal", 10L);
            p.put("planCompleted", 8L);
            return p;
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("eventType", "COURSE_STUDY");
            r.put("cnt", 20L);
            return Collections.singletonList(r);
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            return requiredType.cast(Long.valueOf(15L));
        }
    }

    private CrossDbInsightTool newTool() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        AiPlanDoc plan = new AiPlanDoc();
        plan.setPlanType("WEEK");
        plan.setVersion(3);
        plan.setExecutionRate(75);
        plan.setFeedback("本周测验正确率提升");
        when(mongo.find(any(Query.class), org.mockito.ArgumentMatchers.eq(AiPlanDoc.class)))
                .thenReturn(Collections.singletonList(plan));
        when(mongo.count(any(Query.class), anyString())).thenReturn(4L);
        return new CrossDbInsightTool(new StubJdbc(), mongo);
    }

    @Test
    void executeQueriesBothDatabasesAndCombinesResult() {
        CrossDbInsightTool tool = newTool();
        String json = tool.execute(3L, Collections.singletonMap("days", 30));
        assertThat(json).contains("\"available\":true")
                .contains("learning_behavior_event")
                .contains("ai_plan")
                .contains("\"totalEvents\":42")
                .contains("\"aiPlanCount\":4")
                .contains("\"bothDatabasesUsed\":true")
                .contains("queryCostMs");
    }

    @Test
    void rulePlannerAndOfflineComposerHandleCrossDbTool() {
        RulePlanner planner = new RulePlanner();
        List<String> toolNames = new ArrayList<>();
        for (RulePlanner.PlanStep s : planner.plan("请跨库综合分析一下我近期的学习数据怎么样")) {
            toolNames.add(s.tool);
        }
        assertThat(toolNames).contains("get_cross_db_insight");

        String result = newTool().execute(3L, Collections.singletonMap("days", 30));
        List<ToolOutcome> outcomes = new ArrayList<>();
        outcomes.add(new ToolOutcome(1, "get_cross_db_insight", "跨库联合分析",
                Collections.emptyMap(), result, true, "private:cross_db_tidb_mongo"));
        String answer = new OfflineComposer().compose("跨库分析学习情况", outcomes, Collections.emptyList());
        assertThat(answer).contains("跨库联合查询结果").contains("TiDB").contains("MongoDB").contains("42");
    }

    @Test
    void schemaAndDomainAreExposed() {
        CrossDbInsightTool tool = newTool();
        AgentTool agentTool = tool;
        assertThat(agentTool.name()).isEqualTo("get_cross_db_insight");
        assertThat(agentTool.dataDomain()).isEqualTo("private:cross_db_tidb_mongo");
        assertThat(agentTool.parametersSchema()).containsKey("properties");
    }
}
