package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.OuladAnalyticsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 课设 OULAD 大数据分析中心接口。
 * 面向 1065 万行真实公开点击数据（learning_behavior_log）与三张官方维表的多维 OLAP 分析。
 */
@RestController
@RequestMapping("/api/analytics/oulad")
public class OuladAnalyticsController {

    private final OuladAnalyticsService service;

    public OuladAnalyticsController(OuladAnalyticsService service) {
        this.service = service;
    }

    @GetMapping("/dashboard")
    public Result<Map<String, Object>> dashboard(@RequestParam(required = false) String codeModule,
                                                 @RequestParam(required = false) String codePresentation,
                                                 @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.success(service.dashboard(codeModule, codePresentation, refresh));
    }

    @GetMapping("/student")
    public Result<Map<String, Object>> student(@RequestParam Long studentId) {
        return Result.success(service.studentDetail(studentId));
    }
}
