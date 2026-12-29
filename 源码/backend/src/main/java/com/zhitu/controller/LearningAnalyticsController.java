package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.LearningAnalyticsService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 海量学习行为分析接口（跨库功能①）。
 * 面向课设演示与实验，支持全平台/指定学生、时间范围与行为类型多维筛选。
 */
@RestController
@RequestMapping("/api/analytics/behavior")
public class LearningAnalyticsController {

    private final LearningAnalyticsService service;

    public LearningAnalyticsController(LearningAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public Result<Map<String, Object>> overview(@RequestParam(required = false) Long userId,
                                                @RequestParam(required = false) String startDate,
                                                @RequestParam(required = false) String endDate,
                                                @RequestParam(required = false) String eventType, @RequestParam(required=false) Long courseId) {
        return Result.success(service.overview(userId, startDate, endDate, eventType, courseId));
    }

    @GetMapping("/contexts")
    public Result<Map<String, Object>> contexts(@RequestParam(defaultValue = "12") int limit,
                                                @RequestParam(required = false) Long userId,
                                                @RequestParam(defaultValue = "0") int skip,
                                                @RequestParam(required = false) String eventType, @RequestParam(required=false) Long courseId, @RequestParam(required=false) String startDate, @RequestParam(required=false) String endDate) {
        return Result.success(service.contexts(limit, userId, skip, eventType, courseId, startDate, endDate));
    }
}
