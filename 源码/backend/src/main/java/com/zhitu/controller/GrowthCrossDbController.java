package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.GrowthCrossDbService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 学生成长档案与跨库关联分析接口（功能四）。
 */
@RestController
@RequestMapping("/api/growth")
public class GrowthCrossDbController {

    private final GrowthCrossDbService service;

    public GrowthCrossDbController(GrowthCrossDbService service) {
        this.service = service;
    }

    /** 实时跨库汇总（TiDB 学习/竞赛/证书/项目 + Mongo 简历总结/反馈/对话），不写入快照 */
    @GetMapping("/cross-summary")
    public Result<Map<String, Object>> crossSummary(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(service.buildCrossSummary(userId));
    }

    /** 生成跨库成长档案快照并追加写入 MongoDB growth_archive 集合（新版本，保留旧版） */
    @PostMapping("/archive-snapshot")
    public Result<Map<String, Object>> generateSnapshot(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success("成长档案新版本已保存至 MongoDB", service.generateSnapshot(userId));
    }

    @GetMapping("/archive-versions")
    public Result<List<Map<String, Object>>> versions(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(service.getVersions(userId));
    }

    @GetMapping("/archive-versions/{version}")
    public Result<Map<String, Object>> version(@PathVariable Integer version, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> v = service.getVersion(userId, version);
        return v == null ? Result.success("该版本不存在", null) : Result.success(v);
    }

    @GetMapping("/archive-compare")
    public Result<Map<String, Object>> compare(@RequestParam Integer from,
                                               @RequestParam Integer to,
                                               Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(service.compareVersions(userId, from, to));
    }
}
