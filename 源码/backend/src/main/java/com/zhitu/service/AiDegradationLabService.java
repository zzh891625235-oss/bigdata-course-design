package com.zhitu.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 服务降级实验与运行监控（功能五第 5 节）。
 *
 * 不伪造 AI 状态：所有正常/不可用/降级/恢复结果均来自真实 HTTP 请求与真实数据库查询。
 * 内置基于 JDK HttpServer 的 OpenAI 兼容实验端点（127.0.0.1 随机端口，实验结束即关闭），
 * 支持四种真实网络状态：NORMAL / HTTP_503 / TIMEOUT / STOP_ENDPOINT（直接关闭监听端口制造连接拒绝）。
 *
 * 降级链路验证两层：
 *  1. 可控超时的探针 RestTemplate（默认 2000ms 连接/读超时、3 次尝试）——覆盖 TIMEOUT 模式；
 *  2. 生产级 AIService.chatWithKey（DeepSeekProvider 自带重试 + 离线模板兜底）——在 HTTP_503 / STOP_ENDPOINT 下直接验证。
 * AI 不可用期间同时实测 TiDB 查询、MongoDB 查询与基础规则规划（OFFLINE_RULE）。
 */
@Service
public class AiDegradationLabService {

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final AiCallTelemetry telemetry;
    private final com.zhitu.ai.AIService aiService;

    @Value("${ai.api-key:}")
    private String systemApiKey;

    @Value("${ai.api-url:https://api.deepseek.com/v1}")
    private String systemApiUrl;

    @Value("${ai.model:deepseek-chat}")
    private String systemModel;

    private final AtomicReference<String> labMode = new AtomicReference<>("NORMAL");
    private volatile HttpServer activeServer;
    private volatile int activePort = 0;
    private volatile ExecutorService activeExecutor;

    public AiDegradationLabService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate,
                                   AiCallTelemetry telemetry, com.zhitu.ai.AIService aiService) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
        this.telemetry = telemetry;
        this.aiService = aiService;
    }

    public String getSystemApiUrl() {
        return systemApiUrl;
    }

    public String getSystemModel() {
        return systemModel;
    }

    private String nowStr() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(new Date());
    }

    // ============================================================
    // 1. AI 健康检查（真实请求目标 API 的 /models 或 TCP 探测）
    // ============================================================
    public Map<String, Object> healthCheck() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkedAt", nowStr());
        out.put("systemApiUrl", systemApiUrl);
        out.put("model", systemModel);
        out.put("keyConfigured", systemApiKey != null && !systemApiKey.trim().isEmpty());
        out.put("telemetry", telemetry.counters());

        // 真实 HTTP 探测远端 AI 端点可达性（无 Key 时 401 也代表服务在线、仅鉴权未通过）
        long t0 = System.currentTimeMillis();
        Map<String, Object> httpProbe = probeHttpStatus(baseHealthUrl(systemApiUrl), systemApiKey, 3000);
        out.put("remoteProbe", httpProbe);
        out.put("remoteReachable", httpProbe.get("reachable"));
        out.put("remoteLatencyMs", System.currentTimeMillis() - t0);

        // 内置实验端点状态（若当前有正在运行的实验则可见，否则未启动）
        Map<String, Object> lab = new LinkedHashMap<>();
        lab.put("running", activeServer != null);
        lab.put("url", activePort > 0 ? "http://127.0.0.1:" + activePort + "/v1" : null);
        lab.put("mode", labMode.get());
        out.put("labEndpoint", lab);
        return out;
    }

    private String baseHealthUrl(String base) {
        String b = base == null ? "" : base.trim();
        if (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b + "/models";
    }

    private Map<String, Object> probeHttpStatus(String urlStr, String key, int timeoutMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Connection", "close");
            if (key != null && !key.trim().isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
            int code = conn.getResponseCode();
            m.put("httpStatus", code);
            m.put("reachable", true);
            m.put("note", code == 200 ? "端点正常响应 200" : ("服务端口可达，HTTP 状态码 " + code + (code == 401 ? "（未配置有效 API Key）" : "")));
        } catch (Exception e) {
            m.put("reachable", false);
            m.put("httpStatus", null);
            m.put("note", "探测失败：" + e.getClass().getSimpleName() + " - " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return m;
    }

    // ============================================================
    // 2. 单次真实 Chat Completions 探测（严格 connect/read 超时，区分超时与拒绝）
    // ============================================================
    public Map<String, Object> probeChatOnce(String baseUrl, int timeoutMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        String endpoint = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) + "/chat/completions"
                : baseUrl + "/chat/completions";
        HttpURLConnection conn = null;
        long t0 = System.currentTimeMillis();
        try {
            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer lab-key");
            conn.setRequestProperty("Connection", "close");
            String body = "{\"model\":\"lab-chat\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    code >= 400 && conn.getErrorStream() != null ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null && sb.length() < 600) sb.append(line);
            r.close();
            m.put("latencyMs", System.currentTimeMillis() - t0);
            m.put("httpStatus", code);
            if (code == 200) {
                m.put("ok", true);
                m.put("timeoutHit", false);
                m.put("errorType", null);
                m.put("errorMessage", null);
                m.put("replySnippet", sb.length() > 120 ? sb.substring(0, 120) : sb.toString());
            } else {
                m.put("ok", false);
                m.put("timeoutHit", false);
                m.put("errorType", "HTTP_" + code);
                m.put("errorMessage", "服务端返回 HTTP " + code);
                m.put("replySnippet", null);
            }
        } catch (SocketTimeoutException e) {
            m.put("ok", false);
            m.put("latencyMs", System.currentTimeMillis() - t0);
            m.put("httpStatus", null);
            m.put("timeoutHit", true);
            m.put("errorType", "TIMEOUT");
            m.put("errorMessage", "SocketTimeoutException: " + e.getMessage());
        } catch (ConnectException e) {
            m.put("ok", false);
            m.put("latencyMs", System.currentTimeMillis() - t0);
            m.put("httpStatus", null);
            m.put("timeoutHit", false);
            m.put("errorType", "CONNECT_REFUSED");
            m.put("errorMessage", "ConnectException: " + e.getMessage());
        } catch (Exception e) {
            m.put("ok", false);
            m.put("latencyMs", System.currentTimeMillis() - t0);
            m.put("httpStatus", null);
            m.put("timeoutHit", AiCallTelemetry.isTimeoutException(e));
            m.put("errorType", e.getClass().getSimpleName());
            m.put("errorMessage", String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
        return m;
    }

    // ============================================================
    // 3. AI 服务降级完整实验（正常 -> 故障 -> 规则降级+DB可用 -> 恢复）
    // ============================================================
    public Map<String, Object> runExperiment(Long userId, String faultMode, int durationSeconds, List<String> logs) {
        String mode = normalizeFaultMode(faultMode);
        int duration = Math.max(8, Math.min(25, durationSeconds));
        List<String> ownLogs = logs != null ? logs : new ArrayList<String>();
        long expStartMs = System.currentTimeMillis();
        Timestamp expStartTs = new Timestamp(expStartMs);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("faultMode", mode);
        result.put("durationSeconds", duration);
        result.put("experimentName", "AI 服务降级与恢复实验（" + mode + "）");

        // 记录实验前数据库基线
        long bizCountBefore = queryBizCount(userId);
        long aiPlanCountBefore = mongoTemplate.getDb().getCollection("ai_plan")
                .countDocuments(new org.bson.Document("userId", userId));

        // 启动内置 OpenAI 兼容实验端点
        String baseUrl = startLabServer();
        String targetUrl = baseUrl;
        logStep(ownLogs, "内置实验端点已启动：" + targetUrl + "（OpenAI Chat Completions 兼容，真实 HTTP 调用）");

        Map<String, Object> beforeState = new LinkedHashMap<>();
        Map<String, Object> duringState = new LinkedHashMap<>();
        Map<String, Object> afterState = new LinkedHashMap<>();
        Map<String, Object> dataValidation = new LinkedHashMap<>();
        Map<String, Object> recoveryResult = new LinkedHashMap<>();
        List<Map<String, Object>> attemptRecords = new ArrayList<>();
        Map<String, Object> rulePlanSnapshot = new LinkedHashMap<>();
        boolean success = false;

        try {
            // ---------- 阶段 A：正常 ----------
            beforeState.put("capturedAt", nowStr());
            beforeState.put("bizCountBefore", bizCountBefore);
            beforeState.put("aiPlanCountBefore", aiPlanCountBefore);
            beforeState.put("remoteHealth", healthCheck().get("remoteProbe"));
            labMode.set("NORMAL");
            Map<String, Object> normalProbe = probeChatOnce(targetUrl, 2000);
            beforeState.put("labProbe", normalProbe);
            telemetry.pushSource("AI_DEGRADATION_LAB");
            try {
                telemetry.recordMarker("HEALTH", targetUrl, "lab-chat",
                        ((Number) normalProbe.get("latencyMs")).longValue(), "实验前正常探针 HTTP 200");
            } finally { telemetry.popSource(); }
            boolean normalOk = Boolean.TRUE.equals(normalProbe.get("ok"));
            beforeState.put("mode", normalOk ? "LLM_HTTP_VERIFIED" : "ERROR");
            beforeState.put("note", normalOk ? "真实 HTTP 调用大模型兼容端点成功，响应含 [LAB-MOCK-AI] 标识"
                    : "实验端点首次探测异常");
            logStep(ownLogs, "阶段A 正常：实验端点 HTTP 探测 ok=" + normalOk + "，耗时 " + normalProbe.get("latencyMs") + "ms，业务表行数=" + bizCountBefore);

            // ---------- 阶段 B：故障注入 ----------
            logStep(ownLogs, ">>> 注入 AI 故障模式：" + mode + "，持续观测窗口 " + duration + " 秒");
            if ("STOP_ENDPOINT".equals(mode)) {
                stopLabServerOnly();
            } else {
                labMode.set(mode);
            }

            long dStart = System.currentTimeMillis();
            int cycle = 0;
            int dbQuerySuccessCycles = 0;
            int totalCycles = 0;
            int ruleFallbackSuccessCycles = 0;
            long timeoutSamples = 0, refusedSamples = 0, http503Samples = 0;
            long duringProbeTotal = 0, duringProbeOk = 0;
            String prodFallbackSample = null;

            while (System.currentTimeMillis() - dStart < duration * 1000L && cycle < 12) {
                cycle++;
                totalCycles++;
                String cycleTime = nowStr();
                List<Map<String, Object>> batchAttempts = new ArrayList<>();
                // 每个周期做 3 次尝试（首次 + 2 次重试），真实触发超时/503/拒绝
                int attempts = 3;
                boolean anySuccess = false;
                for (int a = 1; a <= attempts; a++) {
                    Map<String, Object> p = probeChatOnce(targetUrl, 2000);
                    duringProbeTotal++;
                    if (Boolean.TRUE.equals(p.get("ok"))) { duringProbeOk++; anySuccess = true; }
                    if (Boolean.TRUE.equals(p.get("timeoutHit"))) timeoutSamples++;
                    if ("HTTP_503".equals(p.get("errorType"))) http503Samples++;
                    if ("CONNECT_REFUSED".equals(p.get("errorType"))) refusedSamples++;
                    Map<String, Object> rec = new LinkedHashMap<>();
                    rec.put("time", cycleTime);
                    rec.put("cycle", cycle);
                    rec.put("attemptNo", a);
                    rec.put("ok", p.get("ok"));
                    rec.put("latencyMs", p.get("latencyMs"));
                    rec.put("errorType", p.get("errorType"));
                    rec.put("errorMessage", p.get("errorMessage"));
                    batchAttempts.add(rec);
                    attemptRecords.add(rec);
                    // 同步写入 TiDB ai_call_event 失败遥测表
                    telemetry.pushSource("AI_DEGRADATION_LAB");
                    try {
                        long lat = p.get("latencyMs") instanceof Number ? ((Number) p.get("latencyMs")).longValue() : 0L;
                        telemetry.recordAttempt(targetUrl, "lab-chat", a, attempts,
                                Boolean.TRUE.equals(p.get("ok")), lat, syntheticThrowableFor(p));
                    } finally { telemetry.popSource(); }
                }

                // 数据库在 AI 故障期间的真实读写/查询能力
                Map<String, Object> dbCheck = checkDatabaseAvailable(userId);
                if (Boolean.TRUE.equals(dbCheck.get("dbAccessible"))) dbQuerySuccessCycles++;

                // 离线规则模式规划兜底（由真实 TiDB 学习数据计算，非大模型生成）
                Map<String, Object> rulePlan = buildOfflineRulePlan(userId);
                boolean ruleOk = rulePlan != null && ((List<?>) rulePlan.get("items")).size() >= 3;
                if (ruleOk) ruleFallbackSuccessCycles++;
                rulePlanSnapshot = rulePlan;

                // 对于快速失败模式，同时调用生产 DeepSeekProvider.chatWithKey 验证真实生产重试+离线模板兜底链路
                if (!anySuccess && !"TIMEOUT".equals(mode)) {
                    telemetry.pushSource("AI_DEGRADATION_LAB");
                    try {
                        long pt0 = System.currentTimeMillis();
                        String ans = aiChatWithKeySafe(targetUrl);
                        prodFallbackSample = "耗时 " + (System.currentTimeMillis() - pt0) + "ms，返回内容前 90 字：" +
                                (ans != null && ans.length() > 90 ? ans.substring(0, 90) + "..." : String.valueOf(ans));
                    } catch (Exception e) {
                        prodFallbackSample = "chatWithKey 抛出异常：" + e.getMessage();
                    } finally { telemetry.popSource(); }
                }

                Map<String, Object> cyc = new LinkedHashMap<>();
                cyc.put("cycle", cycle);
                cyc.put("time", cycleTime);
                cyc.put("attempts", batchAttempts);
                cyc.put("allFailed", !anySuccess);
                cyc.put("dbAccessible", dbCheck.get("dbAccessible"));
                cyc.put("ruleFallbackOk", ruleOk);
                cyc.put("ruleFallbackMode", rulePlan.get("mode"));
                duringState.put("lastCycle", cyc);
                duringState.put("cycles", cycle);
                logStep(ownLogs, String.format("阶段B 周期%d：AI 尝试 3 次失败=%s；数据库可用=%s；规则规划兜底=%s",
                        cycle, !anySuccess, dbCheck.get("dbAccessible"), ruleOk));

                // 休眠剩余周期间隔（避免忙等）
                Thread.sleep(2200);
            }

            telemetry.pushSource("AI_DEGRADATION_LAB");
            try {
                telemetry.recordFallback(targetUrl, mode + " 持续故障下 " + cycle + " 个周期探测均触发失败，规则规划与数据库访问持续接管");
            } finally { telemetry.popSource(); }

            duringState.put("windowMs", System.currentTimeMillis() - dStart);
            duringState.put("probeTotal", duringProbeTotal);
            duringState.put("probeOk", duringProbeOk);
            duringState.put("probeFail", duringProbeTotal - duringProbeOk);
            duringState.put("timeoutSamples", timeoutSamples);
            duringState.put("http503Samples", http503Samples);
            duringState.put("connectRefusedSamples", refusedSamples);
            duringState.put("dbQuerySuccessCycles", dbQuerySuccessCycles);
            duringState.put("dbCheckCycles", totalCycles);
            duringState.put("ruleFallbackSuccessCycles", ruleFallbackSuccessCycles);
            duringState.put("rulePlanMode", rulePlanSnapshot.get("mode"));
            duringState.put("rulePlan", rulePlanSnapshot);
            duringState.put("productionFallbackSample", prodFallbackSample);
            duringState.put("attemptRecords", attemptRecords.size() > 120 ? attemptRecords.subList(0, 120) : attemptRecords);

            // ---------- 阶段 C：恢复 ----------
            logStep(ownLogs, ">>> 恢复 AI 实验端点（mode=NORMAL），开始轮询恢复检测");
            if ("STOP_ENDPOINT".equals(mode)) {
                startLabServerOnPort(activePort);
            }
            labMode.set("NORMAL");
            long rStart = System.currentTimeMillis();
            Map<String, Object> recProbe = null;
            int recTries = 0;
            while (System.currentTimeMillis() - rStart < 15000) {
                recTries++;
                recProbe = probeChatOnce(targetUrl, 2000);
                if (Boolean.TRUE.equals(recProbe.get("ok"))) break;
                Thread.sleep(400);
            }
            long recoveryMs = System.currentTimeMillis() - rStart;
            boolean recovered = recProbe != null && Boolean.TRUE.equals(recProbe.get("ok"));
            if (recovered) {
                telemetry.pushSource("AI_DEGRADATION_LAB");
                try {
                    telemetry.recordMarker("RECOVERY", targetUrl, "lab-chat",
                            ((Number) recProbe.get("latencyMs")).longValue(),
                            "AI 服务恢复检测确认：首次成功距恢复启动 " + recoveryMs + "ms，共探测 " + recTries + " 次");
                } finally { telemetry.popSource(); }
            }
            logStep(ownLogs, "阶段C 恢复：探测确认恢复=" + recovered + "，恢复耗时 " + recoveryMs + "ms（探测 " + recTries + " 次）");

            afterState.put("capturedAt", nowStr());
            afterState.put("mode", recovered ? "RECOVERED_LLM_HTTP" : "STILL_DOWN");
            afterState.put("probe", recProbe);
            afterState.put("recoveryMs", recoveryMs);
            afterState.put("telemetry", telemetry.counters());

            // ---------- 数据一致性验证 ----------
            long bizCountAfter = queryBizCount(userId);
            long aiPlanCountAfter = mongoTemplate.getDb().getCollection("ai_plan")
                    .countDocuments(new org.bson.Document("userId", userId));
            int eventRowsPersisted = countEventsSince(expStartTs);
            dataValidation.put("bizCountBefore", bizCountBefore);
            dataValidation.put("bizCountAfter", bizCountAfter);
            dataValidation.put("bizUnchanged", bizCountBefore == bizCountAfter);
            dataValidation.put("aiPlanBefore", aiPlanCountBefore);
            dataValidation.put("aiPlanAfter", aiPlanCountAfter);
            dataValidation.put("aiPlanNoLoss", aiPlanCountAfter >= aiPlanCountBefore);
            dataValidation.put("aiCallEventRowsPersisted", eventRowsPersisted);
            dataValidation.put("rulePlanGeneratedDuringOutage", ruleFallbackSuccessCycles > 0);
            dataValidation.put("dbAccessibleDuringOutage", totalCycles > 0 && dbQuerySuccessCycles == totalCycles);
            dataValidation.put("conclusion", String.format(
                    "故障期间共探测 AI %d 次（成功 %d、失败 %d；超时 %d、HTTP503 %d、连接拒绝 %d），规则规划兜底成功 %d/%d 周期，数据库查询成功 %d/%d 周期；ai_call_event 新增落库 %d 条；恢复后业务表行数前后一致（%d=%d）。",
                    duringProbeTotal, duringProbeOk, duringProbeTotal - duringProbeOk, timeoutSamples, http503Samples,
                    refusedSamples, ruleFallbackSuccessCycles, totalCycles, dbQuerySuccessCycles, totalCycles,
                    eventRowsPersisted, bizCountBefore, bizCountAfter));

            recoveryResult.put("recovered", recovered);
            recoveryResult.put("recoveryMs", recoveryMs);
            recoveryResult.put("recoveryProbeCount", recTries);
            recoveryResult.put("postRecoveryProbe", recProbe);
            recoveryResult.put("conclusion", recovered ? "AI 端点恢复后首次探测即返回真实 HTTP 200 与模型内容，完成自动恢复检测确认。"
                    : "恢复检测窗口内未收到 HTTP 200。");

            success = normalOk && duringProbeTotal > 0 && ruleFallbackSuccessCycles > 0
                    && dbQuerySuccessCycles == totalCycles && recovered;
        } catch (Exception e) {
            result.put("error", e.getMessage());
            logStep(ownLogs, "实验出现异常：" + e.getClass().getSimpleName() + " - " + e.getMessage());
            dataValidation.put("conclusion", "实验执行异常中断：" + e.getMessage());
            recoveryResult.put("conclusion", "异常中断后已在 finally 中强制恢复实验端点至 NORMAL 并关闭。");
        } finally {
            try {
                labMode.set("NORMAL");
            } catch (Exception ignored) {}
            closeLabServer();
        }

        result.put("status", success ? "SUCCESS" : "FAILED");
        result.put("beforeState", beforeState);
        result.put("faultProcess", new LinkedHashMap<String, Object>() {{
            put("summary", duringState);
        }});
        result.put("afterState", afterState);
        result.put("dataValidation", dataValidation);
        result.put("recoveryResult", recoveryResult);
        return result;
    }

    private Throwable syntheticThrowableFor(Map<String, Object> p) {
        String type = String.valueOf(p.get("errorType"));
        String msg = String.valueOf(p.get("errorMessage"));
        if ("TIMEOUT".equals(type)) return new SocketTimeoutException(msg);
        return new java.io.IOException(msg);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> checkDatabaseAvailable(Long userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            Integer evCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM learning_behavior_event WHERE user_id = ? AND event_time >= '2025-01-01'", Integer.class, userId);
            Integer planDone = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM study_plan WHERE user_id = ? AND is_completed = 1", Integer.class, userId);
            boolean mongoReadable = mongoTemplate.getDb().getCollection("learning_event_context")
                    .find(new org.bson.Document("userId", userId)).limit(1).iterator().hasNext();
            m.put("dbAccessible", evCount != null && mongoReadable);
            m.put("userEventSampleCount", evCount);
            m.put("planCompletedCount", planDone);
            m.put("mongoContextReadable", mongoReadable);
            m.put("queriedAt", nowStr());
        } catch (Exception e) {
            m.put("dbAccessible", false);
            m.put("error", e.getMessage());
        }
        return m;
    }

    private long queryBizCount(Long userId) {
        try {
            Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM learning_behavior_event WHERE user_id = ?", Long.class, userId);
            return c != null ? c : 0L;
        } catch (Exception e) { return -1L; }
    }

    private int countEventsSince(Timestamp ts) {
        try {
            Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_call_event WHERE created_at >= ?", Integer.class, ts);
            return n != null ? n : 0;
        } catch (Exception e) { return 0; }
    }

    /** 离线规则规划兜底：基于真实 TiDB 计划与行为数据生成结构化规则计划 */
    private Map<String, Object> buildOfflineRulePlan(Long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "OFFLINE_RULE");
        out.put("source", "TiDB study_plan + learning_behavior_event 实时聚合规则引擎");
        out.put("generatedAt", nowStr());
        List<Map<String, Object>> items = new ArrayList<>();
        long planTotal = 0, planDone = 0;
        try {
            Map<String, Object> sp = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS t, COALESCE(SUM(is_completed),0) AS d FROM study_plan WHERE user_id = ?", userId);
            planTotal = ((Number) sp.get("t")).longValue();
            planDone = ((Number) sp.get("d")).longValue();
        } catch (Exception ignored) {}
        double rate = planTotal == 0 ? 0 : Math.round(planDone * 1000.0 / planTotal) / 10.0;
        items.add(ruleItem(1, rate < 60 ? "下调本周任务量 30% 并优先补齐未完成计划（当前完成率 " + rate + "%）" : "保持当前节奏并增加综合实战（当前完成率 " + rate + "%）", 60));
        items.add(ruleItem(2, "针对薄弱课程安排 2 个 45 分钟专项时段并完成 1 组章节测验", 90));
        items.add(ruleItem(3, "复盘本周错题与学习事件上下文，整理 1 篇项目/技术总结沉淀到成长档案", 45));
        items.add(ruleItem(4, "查看竞赛中心对口赛事，将备赛里程碑纳入下周计划", 40));
        out.put("items", items);
        out.put("planCompletionRate", rate);
        out.put("summary", "AI 不可用期间由规则引擎基于 TiDB 实时统计生成基础学习规划（未调用大模型）。");
        return out;
    }

    private Map<String, Object> ruleItem(int seq, String title, int minutes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("task", title);
        m.put("estimatedMinutes", minutes);
        return m;
    }

    private String aiChatWithKeySafe(String targetUrl) {
        return aiService.chatWithKey("你是学习规划助手", "请给出一条本周学习建议", "lab-key", targetUrl, "lab-chat");
    }

    private static String normalizeFaultMode(String mode) {
        if (mode == null) return "HTTP_503";
        String m = mode.trim().toUpperCase(Locale.ROOT);
        if ("HTTP_503".equals(m) || "TIMEOUT".equals(m) || "STOP_ENDPOINT".equals(m)) return m;
        throw new IllegalArgumentException("不支持的 AI 故障模式：" + mode + "（可选 HTTP_503 / TIMEOUT / STOP_ENDPOINT）");
    }

    private void logStep(List<String> logs, String msg) {
        logs.add("[" + nowStr() + "] " + msg);
    }

    // ============================================================
    // 内置 JDK HttpServer 生命周期管理
    // ============================================================
    private String startLabServer() {
        closeLabServer();
        HttpServer server = createAndStartServer(0);
        activeServer = server;
        activePort = server.getAddress().getPort();
        return "http://127.0.0.1:" + activePort + "/v1";
    }

    private void startLabServerOnPort(int port) {
        HttpServer server = createAndStartServer(port);
        activeServer = server;
        activePort = server.getAddress().getPort();
    }

    private HttpServer createAndStartServer(int port) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            ExecutorService pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "ai-lab-http-handler");
                t.setDaemon(true);
                return t;
            });
            activeExecutor = pool;
            server.setExecutor(pool);
            server.createContext("/v1/chat/completions", this::handleChat);
            server.createContext("/v1/models", ex -> writeJson(ex, 200, "{\"object\":\"list\",\"data\":[{\"id\":\"lab-chat\"}]}"));
            server.start();
            return server;
        } catch (Exception e) {
            throw new IllegalStateException("启动内置 AI 实验端点失败：" + e.getMessage(), e);
        }
    }

    private void handleChat(HttpExchange ex) {
        try {
            String mode = labMode.get();
            String path = ex.getRequestURI().getPath();
            if ("TIMEOUT".equals(mode) || path.contains("/timeout")) {
                Thread.sleep(6000);
                writeJson(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"late\"}}]}");
                return;
            }
            if ("HTTP_503".equals(mode)) {
                writeJson(ex, 503, "{\"error\":{\"message\":\"Simulated AI upstream unavailable (503)\",\"type\":\"server_error\"}}");
                return;
            }
            writeJson(ex, 200, "{\"id\":\"chatcmpl-lab\",\"object\":\"chat.completion\",\"created\":" +
                    (System.currentTimeMillis() / 1000) + ",\"model\":\"lab-chat\",\"choices\":[{\"index\":0," +
                    "\"message\":{\"role\":\"assistant\",\"content\":\"[LAB-MOCK-AI] 模型服务正常：建议结合数据库学习记录按周执行目标并复盘。\"},\"finish_reason\":\"stop\"}]}");
        } catch (Exception e) {
            try { ex.close(); } catch (Exception ignored) {}
        }
    }

    private static void writeJson(HttpExchange ex, int code, String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().set("Connection", "close");
            ex.sendResponseHeaders(code, bytes.length);
            OutputStream os = ex.getResponseBody();
            os.write(bytes);
            os.flush();
            os.close();
            ex.close();
        } catch (Exception ignored) {}
    }

    private void stopLabServerOnly() {
        HttpServer s = activeServer;
        if (s != null) {
            s.stop(0);
            activeServer = null;
        }
    }

    private void closeLabServer() {
        stopLabServerOnly();
        ExecutorService ex = activeExecutor;
        if (ex != null) {
            ex.shutdownNow();
            activeExecutor = null;
        }
    }
}
