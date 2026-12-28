package com.zhitu.service;

import java.util.List;
import java.util.Map;

public interface FourYearPlanService {
    /** 生成大学四年规划（写入新版本，保留历史版本） */
    Map<String, Object> generatePlan(Long userId);

    /** 按规划类型生成（FOUR_YEAR/WEEK/MONTH/WEAK/COMPETITION） */
    Map<String, Object> generatePlan(Long userId, String planType);

    /** 获取已有的最新四年规划 */
    Map<String, Object> getPlan(Long userId);

    /** 获取指定类型最新规划及版本元信息 */
    Map<String, Object> getLatestPlan(Long userId, String planType);

    /** 获取历史版本元信息列表（按创建时间倒序） */
    List<Map<String, Object>> getPlanVersions(Long userId);

    List<Map<String, Object>> getPlanVersions(Long userId, String planType);

    /** 按版本号获取指定历史规划正文（不存在返回 null） */
    Map<String, Object> getPlanVersion(Long userId, Integer version);

    Map<String, Object> getPlanVersion(Long userId, String planType, Integer version);

    /** 提交某版本执行反馈（更新 feedback/executionRate 并追加 modifyHistory） */
    Map<String, Object> submitFeedback(Long userId, String planType, Integer version, String feedback, Integer executionRate);

    /** 对比同类型下两个历史版本，返回双方正文与新增/移除要点 */
    Map<String, Object> compareVersions(Long userId, String planType, Integer fromVersion, Integer toVersion);

    /** 跨库学习行为事实与动态调整结论（TiDB 行为/进度/打卡/竞赛 + Mongo 上下文） */
    Map<String, Object> getBehaviorInsight(Long userId);
}
