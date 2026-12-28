package com.zhitu.service.impl;

import com.zhitu.ai.AIService;
import com.zhitu.entity.StudentProfile;
import com.zhitu.entity.User;
import com.zhitu.mapper.MajorMapper;
import com.zhitu.mapper.StudentProfileMapper;
import com.zhitu.mapper.UserMapper;
import com.zhitu.mongo.AiPlanDoc;
import com.zhitu.mongo.AiPlanRepository;
import com.zhitu.mongo.ChatMessage;
import com.zhitu.mongo.ChatMessageRepository;
import com.zhitu.mongo.ResumeDoc;
import com.zhitu.mongo.ResumeRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * 课设 M2 回归测试：AI 规划与简历/成长档案必须保留历史版本，
 * 规划生成需跨库读取 Mongo 历史规划与对话上下文。
 */
class CrossDbVersioningTest {

    private FourYearPlanServiceImpl planService(StudentProfileMapper pm, UserMapper um, AiPlanRepository pr,
                                                AIService ai, ChatMessageRepository cm) {
        return new FourYearPlanServiceImpl(pm, um, pr, Mockito.mock(MajorMapper.class), ai, cm);
    }

    private static Map<String, Object> overviewMap(String ov) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("overview", ov);
        return m;
    }

    private static Map<String, Object> lastRealMap(boolean v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lastCallReal", v);
        return m;
    }

    private StudentProfile profile() {
        StudentProfile p = new StudentProfile();
        p.setUserId(7L);
        p.setSchool("测试大学");
        p.setGrade("大二");
        p.setCareerGoal("就业");
        return p;
    }

    @Test
    void planGenerationAppendsVersionAndNeverDeletesOld() {
        StudentProfileMapper pm = Mockito.mock(StudentProfileMapper.class);
        UserMapper um = Mockito.mock(UserMapper.class);
        AiPlanRepository pr = Mockito.mock(AiPlanRepository.class);
        AIService ai = Mockito.mock(AIService.class);
        ChatMessageRepository cm = Mockito.mock(ChatMessageRepository.class);
        Mockito.when(pm.selectOne(any())).thenReturn(profile());
        User u = new User();
        u.setNickname("林同学");
        Mockito.when(um.selectById(7L)).thenReturn(u);

        AiPlanDoc old1 = new AiPlanDoc();
        old1.setVersion(1);
        old1.setContent(overviewMap("第一版主题"));
        old1.setCreatedAt(LocalDateTime.now().minusDays(2));
        AiPlanDoc old2 = new AiPlanDoc();
        old2.setVersion(2);
        old2.setContent(overviewMap("第二版主题"));
        old2.setCreatedAt(LocalDateTime.now().minusDays(1));
        Mockito.when(pr.findByUserIdAndPlanTypeOrderByCreatedAtDesc(7L, "FOUR_YEAR"))
                .thenReturn(new ArrayList<>(Arrays.asList(old2, old1)));

        // 模拟 AI API 不可达抛异常 → 走离线模板降级
        Mockito.when(ai.chatForUser(eq(7L), anyString(), anyString())).thenThrow(new RuntimeException("connect timeout"));

        ChatMessage chat = new ChatMessage();
        chat.setQuestion("我想准备蓝桥杯，算法怎么刷？");
        Mockito.when(cm.findTop5ByUserIdOrderByCreatedAtDesc(7L)).thenReturn(Arrays.asList(chat));

        Map<String, Object> out = planService(pm, um, pr, ai, cm).generatePlan(7L);
        assertThat(out).containsKeys("overview", "freshman");

        ArgumentCaptor<AiPlanDoc> captor = ArgumentCaptor.forClass(AiPlanDoc.class);
        Mockito.verify(pr).save(captor.capture());
        assertThat(captor.getValue().getVersion()).isEqualTo(3);
        assertThat(captor.getValue().getMode()).isEqualTo("OFFLINE_RULE");
        assertThat(captor.getValue().getContextSummary()).contains("历史规划");
        Mockito.verify(pr, never()).deleteByUserIdAndPlanType(anyLong(), anyString());

        ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
        Mockito.verify(ai).chatForUser(eq(7L), anyString(), msgCaptor.capture());
        assertThat(msgCaptor.getValue()).contains("第一版主题").contains("第二版主题").contains("蓝桥杯");
    }

    @Test
    void planRecordsLlmModeWhenModelSucceeds() {
        StudentProfileMapper pm = Mockito.mock(StudentProfileMapper.class);
        UserMapper um = Mockito.mock(UserMapper.class);
        AiPlanRepository pr = Mockito.mock(AiPlanRepository.class);
        AIService ai = Mockito.mock(AIService.class);
        ChatMessageRepository cm = Mockito.mock(ChatMessageRepository.class);
        Mockito.when(pm.selectOne(any())).thenReturn(profile());
        User u = new User();
        u.setNickname("林同学");
        Mockito.when(um.selectById(7L)).thenReturn(u);
        Mockito.when(pr.findByUserIdAndPlanTypeOrderByCreatedAtDesc(7L, "FOUR_YEAR")).thenReturn(java.util.Collections.emptyList());
        Mockito.when(cm.findTop5ByUserIdOrderByCreatedAtDesc(7L)).thenReturn(java.util.Collections.emptyList());
        Mockito.when(ai.chatForUser(eq(7L), anyString(), anyString())).thenReturn(
                "{\"overview\":\"大模型规划\",\"freshman\":{\"theme\":\"夯基\"},\"sophomore\":{\"theme\":\"进阶\"},\"junior\":{\"theme\":\"方向\"},\"senior\":{\"theme\":\"冲刺\"}}");
        Mockito.when(ai.status(7L)).thenReturn(lastRealMap(true));

        Map<String, Object> out = planService(pm, um, pr, ai, cm).generatePlan(7L);
        assertThat(out.get("overview")).isEqualTo("大模型规划");
        ArgumentCaptor<AiPlanDoc> captor = ArgumentCaptor.forClass(AiPlanDoc.class);
        Mockito.verify(pr).save(captor.capture());
        assertThat(captor.getValue().getMode()).isEqualTo("LLM");
        assertThat(captor.getValue().getVersion()).isEqualTo(1);
    }

    @Test
    void resumeSaveAppendsVersionAndNeverDeletesOld() {
        ResumeRepository rr = Mockito.mock(ResumeRepository.class);
        ResumeDoc v1 = new ResumeDoc();
        v1.setVersion(1);
        ResumeDoc v2 = new ResumeDoc();
        v2.setVersion(2);
        Mockito.when(rr.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(Arrays.asList(v2, v1));

        ResumeServiceImpl service = new ResumeServiceImpl(
                Mockito.mock(StudentProfileMapper.class), Mockito.mock(UserMapper.class),
                Mockito.mock(com.zhitu.mapper.LearningRecordMapper.class),
                Mockito.mock(com.zhitu.mapper.GrowthRecordMapper.class),
                rr, Mockito.mock(MajorMapper.class), Mockito.mock(AIService.class));

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("name", "张三");
        service.saveResume(7L, input);

        ArgumentCaptor<ResumeDoc> captor = ArgumentCaptor.forClass(ResumeDoc.class);
        Mockito.verify(rr).save(captor.capture());
        assertThat(captor.getValue().getVersion()).isEqualTo(3);
        assertThat(captor.getValue().getMode()).isEqualTo("MANUAL_EDIT");
        Mockito.verify(rr, never()).deleteByUserId(anyLong());
        Mockito.verify(rr, never()).deleteById(anyString());
    }
}
