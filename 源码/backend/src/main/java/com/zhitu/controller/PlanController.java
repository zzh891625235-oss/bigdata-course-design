package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.FourYearPlanService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 跨数据库 AI 动态学习规划控制器。
 * 支持 FOUR_YEAR（四年）、WEEK（本周）、MONTH（本月）、WEAK（薄弱知识点）、COMPETITION（竞赛准备）五种类型。
 */
@RestController
@RequestMapping("/api")
public class PlanController {

    private final FourYearPlanService planService;

    public PlanController(FourYearPlanService planService) {
        this.planService = planService;
    }

    /** 生成规划：不传 body 或 planType 默认生成四年规划，保持原有调用方式兼容 */
    @PostMapping("/ai/generate-plan")
    public Result<Map<String, Object>> generatePlan(@RequestBody(required = false) Map<String, Object> body,
                                                    Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        String planType = body != null && body.get("planType") != null ? String.valueOf(body.get("planType")) : "FOUR_YEAR";
        Map<String, Object> plan = planService.generatePlan(userId, planType);
        return Result.success("学习规划生成成功（已追加新版本，历史版本全部保留）", plan);
    }

    /** 获取最新规划（含版本号、mode、contextSummary、执行反馈等元信息） */
    @GetMapping("/plan/latest")
    public Result<Map<String, Object>> getLatest(@RequestParam(defaultValue = "FOUR_YEAR") String planType,
                                                 Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success("查询成功", planService.getLatestPlan(userId, planType));
    }

    /** 跨库学习行为事实与动态调整预策略 */
    @GetMapping("/plan/behavior-insight")
    public Result<Map<String, Object>> behaviorInsight(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(planService.getBehaviorInsight(userId));
    }

    /** 提交执行反馈（写入 Mongo 对应版本并追加 modifyHistory） */
    @PostMapping("/plan/feedback")
    public Result<Map<String, Object>> submitFeedback(@RequestBody Map<String, Object> body, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        String planType = body.get("planType") != null ? String.valueOf(body.get("planType")) : "FOUR_YEAR";
        Integer version = body.get("version") instanceof Number ? ((Number) body.get("version")).intValue() : null;
        Integer rate = body.get("executionRate") instanceof Number ? ((Number) body.get("executionRate")).intValue() : 0;
        String feedback = body.get("feedback") == null ? "" : String.valueOf(body.get("feedback"));
        return Result.success("执行反馈已保存到 MongoDB", planService.submitFeedback(userId, planType, version, feedback, rate));
    }

    /** 两个历史版本对比 */
    @GetMapping("/plan/compare")
    public Result<Map<String, Object>> compare(@RequestParam(defaultValue = "FOUR_YEAR") String planType,
                                               @RequestParam Integer from,
                                               @RequestParam Integer to,
                                               Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(planService.compareVersions(userId, planType, from, to));
    }

    /** 通用版本列表 */
    @GetMapping("/plan/versions")
    public Result<java.util.List<Map<String, Object>>> getVersions(@RequestParam(defaultValue = "FOUR_YEAR") String planType,
                                                                   Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(planService.getPlanVersions(userId, planType));
    }

    /** 通用指定版本详情（返回 content） */
    @GetMapping("/plan/versions/{version}")
    public Result<Map<String, Object>> getVersionDetail(@PathVariable Integer version,
                                                        @RequestParam(defaultValue = "FOUR_YEAR") String planType,
                                                        Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> content = planService.getPlanVersion(userId, planType, version);
        return content == null ? Result.success("该版本不存在", null) : Result.success(content);
    }

    /** 获取四年规划（原始路径保留，返回 content） */
    @GetMapping("/plan/four-year")
    public Result<Map<String, Object>> getPlan(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> plan = planService.getPlan(userId);
        if (plan == null) {
            return Result.success("尚未生成四年规划", null);
        }
        return Result.success(plan);
    }

    /** 历史规划版本列表（保留在 MongoDB，按时间倒序） */
    @GetMapping("/plan/four-year/versions")
    public Result<java.util.List<java.util.Map<String, Object>>> getPlanVersions(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(planService.getPlanVersions(userId));
    }

    /** 查看指定历史版本内容 */
    @GetMapping("/plan/four-year/versions/{version}")
    public Result<Map<String, Object>> getPlanVersion(@PathVariable Integer version, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> plan = planService.getPlanVersion(userId, version);
        return plan == null ? Result.success("该版本不存在", null) : Result.success(plan);
    }
}
