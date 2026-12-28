package com.zhitu.service.impl;

import com.zhitu.ai.AIService;
import com.zhitu.mapper.MajorMapper;
import com.zhitu.mapper.StudentProfileMapper;
import com.zhitu.mapper.UserMapper;
import com.zhitu.mongo.AiPlanDoc;
import com.zhitu.mongo.AiPlanRepository;
import com.zhitu.mongo.ChatMessageRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/**
 * 功能三跨库动态学习规划单测：规划类型校验、动态调整规则、执行反馈修改轨迹、版本差异比对。
 */
class PlanDynamicAdjustTest {

    private FourYearPlanServiceImpl newService(AiPlanRepository pr) {
        return new FourYearPlanServiceImpl(Mockito.mock(StudentProfileMapper.class), Mockito.mock(UserMapper.class),
            pr, Mockito.mock(MajorMapper.class), Mockito.mock(AIService.class), Mockito.mock(ChatMessageRepository.class));
    }

    @Test
    void normalizePlanTypeAcceptsFiveTypesAndRejectsUnknown() {
        assertThat(FourYearPlanServiceImpl.normalizePlanType(null)).isEqualTo("FOUR_YEAR");
        assertThat(FourYearPlanServiceImpl.normalizePlanType("week")).isEqualTo("WEEK");
        assertThat(FourYearPlanServiceImpl.normalizePlanType("MONTH")).isEqualTo("MONTH");
        assertThat(FourYearPlanServiceImpl.normalizePlanType("WEAK")).isEqualTo("WEAK");
        assertThat(FourYearPlanServiceImpl.normalizePlanType("COMPETITION")).isEqualTo("COMPETITION");
        assertThatThrownBy(() -> FourYearPlanServiceImpl.normalizePlanType("YEARLY")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lowCompletionAndWeakCoursesTriggerReductionAndWeakFocus() {
        Map<String, Object> facts = new HashMap<>();
        Map<String, Object> sp = new HashMap<>();
        sp.put("plans_7d", 10L);
        sp.put("completed_7d", 4L);
        facts.put("studyPlan", sp);
        Map<String, Object> lr = new HashMap<>();
        lr.put("total_study_minutes", 120L);
        facts.put("learningRecord", lr);
        facts.put("behavior30d", Collections.singletonMap("events_30d", 3L));
        Map<String, Object> wc = new HashMap<>();
        wc.put("course_name", "高等数学");
        wc.put("progress", 25L);
        facts.put("weakCourses", Collections.singletonList(wc));

        Map<String, Object> adj = FourYearPlanServiceImpl.computeDynamicAdjustment(facts);
        assertThat(adj.get("completionRate7d")).isEqualTo(40.0);
        assertThat(adj.get("weakCount")).isEqualTo(1);
        String actions = adj.get("actions").toString();
        assertThat(actions).contains("下调后续新任务量约 30%").contains("高等数学").contains("两个 45 分钟");
    }

    @Test
    void highCompletionSuggestsAdvancedPractice() {
        Map<String, Object> facts = new HashMap<>();
        facts.put("studyPlan", new HashMap<String, Object>() {{ put("plans_7d", 10L); put("completed_7d", 9L); }});
        Map<String, Object> adj = FourYearPlanServiceImpl.computeDynamicAdjustment(facts);
        assertThat(adj.get("actions").toString()).contains("拔高训练");
    }

    @Test
    void submitFeedbackAppendsModifyHistoryWithoutDeleting() {
        AiPlanRepository pr = Mockito.mock(AiPlanRepository.class);
        AiPlanDoc existing = new AiPlanDoc();
        existing.setUserId(7L);
        existing.setPlanType("WEEK");
        existing.setVersion(2);
        existing.setContent(Collections.singletonMap("overview", "第一周计划"));
        existing.setModifyHistory(new ArrayList<>(Collections.singletonList(Collections.singletonMap("action", "GENERATE"))));
        existing.setCreatedAt(LocalDateTime.now().minusHours(2));

        Mockito.when(pr.findByUserIdAndPlanTypeOrderByCreatedAtDesc(7L, "WEEK"))
            .thenReturn(new ArrayList<>(Arrays.asList(existing)));

        Map<String, Object> res = newService(pr).submitFeedback(7L, "WEEK", 2, "高数任务只完成了一半，英语单词已完成", 55);
        assertThat(res.get("version")).isEqualTo(2);
        assertThat(res.get("executionRate")).isEqualTo(55);
        assertThat(res.get("feedback")).isEqualTo("高数任务只完成了一半，英语单词已完成");
        assertThat(res.get("modifyCount")).isEqualTo(2);

        ArgumentCaptor<AiPlanDoc> captor = ArgumentCaptor.forClass(AiPlanDoc.class);
        Mockito.verify(pr).save(captor.capture());
        assertThat(captor.getValue().getModifyHistory()).hasSize(2);
        Mockito.verify(pr, Mockito.never()).deleteByUserIdAndPlanType(any(), any());
    }

    @Test
    void diffPlanItemsFindsAddedAndRemovedTasks() {
        Map<String, Object> a = new HashMap<>();
        a.put("sections", Collections.singletonList(Collections.singletonMap("tasks", Arrays.asList("刷题10道", "背单词"))));
        Map<String, Object> b = new HashMap<>();
        b.put("sections", Collections.singletonList(Collections.singletonMap("tasks", Arrays.asList("刷题20道", "背单词"))));

        Map<String, List<String>> diff = FourYearPlanServiceImpl.diffPlanItems(a, b);
        assertThat(diff.get("added")).containsExactly("刷题20道");
        assertThat(diff.get("removed")).containsExactly("刷题10道");
    }
}
