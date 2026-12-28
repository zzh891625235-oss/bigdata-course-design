package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.LearningAnalyticsService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 海量学习行为分析接口（跨库功能①）。
 * 面向课设演示与实验，允许通过 userId 参数查看全平台或任意指定学生（不传 userId 为全平台）。
 */
@RestController
@RequestMapping("/api/analytics/behavior")
public class LearningAnalyticsController {

    private final LearningAnalyticsService service;

    public LearningAnalyticsController(LearningAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public Result<Map<String, Object>> overview(@RequestParam(required = false) Long userId) {
        return Result.success(service.overview(userId));
    }

    @GetMapping("/contexts")
    public Result<Map<String, Object>> contexts(@RequestParam(defaultValue = "12") int limit,
                                                @RequestParam(required = false) Long userId) {
        return Result.success(service.contexts(limit, userId));
    }
}
