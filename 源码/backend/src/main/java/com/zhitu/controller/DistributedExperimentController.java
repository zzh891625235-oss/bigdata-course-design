package com.zhitu.controller;

import com.zhitu.ai.AIService;
import com.zhitu.dto.Result;
import com.zhitu.service.AiCallTelemetry;
import com.zhitu.service.AiDegradationLabService;
import com.zhitu.service.DistributedLabService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 分布式数据库容错与运行监控中心接口（功能五）。
 *
 * 路径前缀：/api/distributed（需登录 JWT）
 */
@RestController
@RequestMapping("/api/distributed")
public class DistributedExperimentController {

    private final DistributedLabService labService;
    private final AiDegradationLabService aiLabService;
    private final AiCallTelemetry aiCallTelemetry;
    private final AIService aiService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

    public DistributedExperimentController(DistributedLabService labService, AiDegradationLabService aiLabService,
                                           AiCallTelemetry aiCallTelemetry, AIService aiService) {
        this.labService = labService;
        this.aiLabService = aiLabService;
        this.aiCallTelemetry = aiCallTelemetry;
        this.aiService = aiService;
    }

    private Long uid(Authentication auth) {
        return auth != null && auth.getPrincipal() instanceof Long ? (Long) auth.getPrincipal() : 0L;
    }

    // ---------------- 运行监控 ----------------

    @GetMapping("/overview")
    public Result<Map<String, Object>> overview() {
        return Result.success(labService.overview());
    }

    @GetMapping("/summary")
    public Result<Map<String, Object>> summary() {
        return Result.success(labService.clusterSummary());
    }

    @GetMapping("/tidb-cluster")
    public Result<Map<String, Object>> tidbCluster() {
        return Result.success(labService.buildTidbCluster());
    }

    @GetMapping("/redis")
    public Result<Map<String, Object>> redis() {
        return Result.success(labService.redisStatusBrief());
    }

    @GetMapping("/mongo-rs")
    public Result<Map<String, Object>> mongoRs() {
        return Result.success(labService.buildMongoRsStatus());
    }

    @GetMapping("/containers")
    public Result<Map<String, Object>> containers() {
        return Result.success(labService.getContainerStates(true));
    }

    @GetMapping("/drill/progress")
    public Result<Map<String, Object>> drillProgress() {
        return Result.success(labService.drillProgress());
    }

    // ---------------- AI 健康、失败记录与降级 ----------------

    @GetMapping("/ai/status")
    public Result<Map<String, Object>> aiStatus(Authentication auth) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("businessStatus", aiService.status(uid(auth)));
        m.put("health", aiLabService.healthCheck());
        return Result.success(m);
    }

    @PostMapping("/ai/health-check")
    public Result<Map<String, Object>> aiHealthCheck() {
        Map<String, Object> h = aiLabService.healthCheck();
        aiCallTelemetry.recordMarker("HEALTH", String.valueOf(h.get("systemApiUrl")), aiLabService.getSystemModel(),
                h.get("remoteLatencyMs") instanceof Number ? ((Number) h.get("remoteLatencyMs")).longValue() : 0L,
                "手动触发 AI 端点健康检查：reachable=" + h.get("remoteReachable"));
        return Result.success(h);
    }

    @GetMapping("/ai/events")
    public Result<Map<String, Object>> aiEvents(@RequestParam(defaultValue = "60") int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("counters", aiCallTelemetry.counters());
        m.put("events", aiCallTelemetry.recentEvents(limit));
        return Result.success(m);
    }

    // ---------------- 故障演练（均带二次确认 + 互斥锁 + 安全前置校验） ----------------

    @PostMapping("/experiments/tikv-raft")
    public Result<?> runTikv(@RequestBody(required = false) Map<String, Object> body, Authentication auth) {
        Map<String, Object> b = body != null ? body : new LinkedHashMap<String, Object>();
        String container = b.get("container") != null ? String.valueOf(b.get("container")) : "";
        int stopSec = toInt(b.get("stopSeconds"), 18);
        int recSec = toInt(b.get("recoverSeconds"), 15);
        boolean confirm = Boolean.TRUE.equals(b.get("confirm"));
        try {
            return Result.success("TiKV Raft 故障演练执行完成", labService.runTikvRaftExperiment(container, stopSec, recSec, confirm, uid(auth)));
        } catch (IllegalStateException | IllegalArgumentException e) {
            return Result.error(409, e.getMessage());
        } catch (Exception e) {
            return Result.error(500, "TiKV 演练中断（已自动尝试恢复目标容器）：" + e.getMessage());
        }
    }

    @PostMapping("/experiments/mongo-rs")
    public Result<?> runMongo(@RequestBody(required = false) Map<String, Object> body, Authentication auth) {
        Map<String, Object> b = body != null ? body : new LinkedHashMap<String, Object>();
        int obsSec = toInt(b.get("observeSeconds"), 26);
        int recSec = toInt(b.get("recoverSeconds"), 15);
        boolean confirm = Boolean.TRUE.equals(b.get("confirm"));
        try {
            return Result.success("MongoDB 副本集选举演练执行完成", labService.runMongoRsExperiment(obsSec, recSec, confirm, uid(auth)));
        } catch (IllegalStateException | IllegalArgumentException e) {
            return Result.error(409, e.getMessage());
        } catch (Exception e) {
            return Result.error(500, "MongoDB 演练中断（已自动尝试恢复目标容器）：" + e.getMessage());
        }
    }

    @PostMapping("/experiments/ai-degradation")
    public Result<?> runAi(@RequestBody(required = false) Map<String, Object> body, Authentication auth) {
        Map<String, Object> b = body != null ? body : new LinkedHashMap<String, Object>();
        String mode = b.get("faultMode") != null ? String.valueOf(b.get("faultMode")) : "HTTP_503";
        int durSec = toInt(b.get("durationSeconds"), 12);
        boolean confirm = Boolean.TRUE.equals(b.get("confirm"));
        try {
            return Result.success("AI 服务降级实验执行完成", labService.runAiDegradationExperiment(mode, durSec, confirm, uid(auth)));
        } catch (IllegalStateException | IllegalArgumentException e) {
            return Result.error(409, e.getMessage());
        }
    }

    // ---------------- 实验记录 ----------------

    @GetMapping("/experiments")
    public Result<java.util.List<Map<String, Object>>> listExperiments(
            @RequestParam(required = false) String type, @RequestParam(defaultValue = "50") int limit) {
        return Result.success(labService.listExperiments(type, limit));
    }

    @GetMapping("/experiments/{id}")
    public Result<Map<String, Object>> getExperiment(@PathVariable long id) {
        return Result.success(labService.getExperimentDetail(id));
    }

    @GetMapping("/experiments/{id}/export")
    public ResponseEntity<byte[]> exportExperiment(@PathVariable long id) throws Exception {
        Map<String, Object> detail = labService.getExperimentDetail(id);
        byte[] bytes = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(detail).getBytes(StandardCharsets.UTF_8);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentDispositionFormData("attachment", "fault-experiment-" + id + ".json");
        return new ResponseEntity<>(bytes, headers, 200);
    }

    private int toInt(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o != null) { try { return Integer.parseInt(String.valueOf(o)); } catch (Exception ignored) {} }
        return def;
    }
}
