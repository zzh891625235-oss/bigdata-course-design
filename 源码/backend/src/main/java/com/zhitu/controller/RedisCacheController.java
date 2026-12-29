package com.zhitu.controller;

import com.zhitu.dto.Result;
import org.springframework.security.core.Authentication;
import com.zhitu.service.RedisCacheCenterService;
import com.zhitu.service.RedisCacheService;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Redis 缓存与热点数据优化中心接口（功能三）。
 * 前缀：/api/cache （需登录 JWT）
 */
@RestController
@RequestMapping("/api/cache")
public class RedisCacheController {

    private final RedisCacheCenterService center;
    private final RedisCacheService cache;

    public RedisCacheController(RedisCacheCenterService center, RedisCacheService cache) {
        this.center = center;
        this.cache = cache;
    }

    /** 总览：连接状态、命中率、Key 空间、TTL、热门课程、排行榜、画像 Hash 预览 */
    @GetMapping("/overview")
    public Result<Map<String, Object>> overview(Authentication auth,@RequestParam(defaultValue = "false") boolean refresh) {
        return Result.success(center.overview(refresh,(Long)auth.getPrincipal()));
    }

    @GetMapping("/connection")
    public Result<Map<String, Object>> connection() {
        return Result.success(center.connectionInfo());
    }

    @GetMapping("/stats")
    public Result<Map<String, Object>> stats() {
        return Result.success(cache.stats());
    }

    @PostMapping("/stats/reset")
    public Result<Map<String, Object>> resetStats() {
        return Result.success(cache.resetStats());
    }

    // ---------- 热门课程缓存与热点访问计数 ----------

    @GetMapping("/hot-courses")
    public Result<Map<String, Object>> hotCourses(@RequestParam(defaultValue = "false") boolean refresh) {
        return Result.success(center.getHotCoursesCached(refresh));
    }

    @PostMapping("/hot-courses/{courseId}/touch")
    public Result<Map<String, Object>> touchHotCourse(@PathVariable long courseId,
                                                     @RequestParam(required = false) String courseName) {
        if (courseId <= 0) return Result.error(400, "courseId 必须为正整数");
        return Result.success(center.touchHotCourse(courseId, courseName));
    }

    // ---------- 学生学习数据 Hash 缓存 ----------

    @GetMapping("/profile/{userId}")
    public Result<Map<String, Object>> profile(Authentication auth,@PathVariable long userId) {
        if(!Long.valueOf(userId).equals(auth.getPrincipal())) return Result.error(403,"只能读取本人画像");
        if (userId <= 0) return Result.error(400, "userId 必须为正整数");
        return Result.success(center.getOrLoadProfileHash(userId));
    }

    @PostMapping("/profile/{userId}/warm")
    public Result<Map<String, Object>> warmProfile(Authentication auth,@PathVariable long userId) {
        if(!Long.valueOf(userId).equals(auth.getPrincipal())) return Result.error(403,"只能读取本人画像");
        if (userId <= 0) return Result.error(400, "userId 必须为正整数");
        return Result.success(center.warmProfileHash(userId));
    }

    // ---------- 学习时长排行榜 ZSet ----------

    @GetMapping("/duration-rank")
    public Result<Map<String, Object>> durationRank(@RequestParam(defaultValue = "false") boolean refresh) {
        return Result.success(center.getDurationRankCached(refresh));
    }

    @PostMapping("/duration-rank/refresh")
    public Result<Map<String, Object>> refreshDurationRank() {
        return Result.success(center.refreshDurationRank());
    }

    // ---------- 课程信息 Hash ----------

    @GetMapping("/course/{courseId}")
    public Result<Map<String, Object>> course(@PathVariable long courseId) {
        if (courseId <= 0) return Result.error(400, "courseId 必须为正整数");
        return Result.success(center.getCourseHash(courseId));
    }

    // ---------- 行为统计缓存对比与失效演示 ----------

    @GetMapping("/behavior-preview")
    public Result<Map<String, Object>> behaviorPreview(@RequestParam(required = false) Long userId) {
        return Result.success(center.behaviorCachePreview(userId));
    }

    @GetMapping("/compare")
    public Result<Map<String, Object>> compare(@RequestParam(required = false) Long userId,
                                              @RequestParam(defaultValue = "3") int rounds) {
        if (rounds < 1 || rounds > 10) return Result.error(400, "rounds 范围 1~10");
        return Result.success(center.comparePerformance(userId, rounds));
    }

    @PostMapping("/evict-behavior")
    public Result<Map<String, Object>> evictBehavior(@RequestParam(required = false) Long userId) {
        String prefix = com.zhitu.service.LearningAnalyticsService.overviewCacheKey(userId,null,null,null);
        long n=cache.deleteKeysByPattern(prefix+":*");
        if(Boolean.TRUE.equals(cache.keyInfo(prefix).get("exists"))){cache.evict(prefix);n++;}
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("prefix", prefix);
        out.put("deletedKeys", n);
        out.put("note", "已主动删除行为统计缓存（模拟数据更新时的缓存失效），下次查询会回源 TiDB 并重新写入");
        return Result.success(out);
    }

    // ---------- 清理与刷新 ----------

    @PostMapping("/clear")
    public Result<Map<String, Object>> clear() {
        return Result.success(center.clearAll());
    }

    @PostMapping("/refresh")
    public Result<Map<String, Object>> refresh(Authentication auth) {
        return Result.success(center.refreshAll((Long)auth.getPrincipal()));
    }
}
