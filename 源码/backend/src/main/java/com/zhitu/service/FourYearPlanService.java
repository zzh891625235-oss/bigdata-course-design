package com.zhitu.service;

import java.util.Map;

public interface FourYearPlanService {
    /** 生成大学四年规划（写入新版本，保留历史版本） */
    Map<String, Object> generatePlan(Long userId);

    /** 获取已有的最新四年规划 */
    Map<String, Object> getPlan(Long userId);

    /** 获取历史版本元信息列表（按创建时间倒序） */
    java.util.List<Map<String, Object>> getPlanVersions(Long userId);

    /** 按版本号获取指定历史规划正文（不存在返回 null） */
    Map<String, Object> getPlanVersion(Long userId, Integer version);
}
