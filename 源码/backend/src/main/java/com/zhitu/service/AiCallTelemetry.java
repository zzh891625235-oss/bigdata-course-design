package com.zhitu.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.SocketTimeoutException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI 调用遥测与失败事件持久化（功能五）。
 *
 * 记录真实业务链路（DeepSeekProvider 重试/超时/离线兜底）以及降级实验探针的事件：
 *  - 进程内累计：调用尝试次数、失败次数、超时次数、规则降级次数、恢复确认次数；
 *  - TiDB 表 ai_call_event：每次失败/降级/恢复/健康检查写入一条结构化记录，支持历史查询。
 */
@Component
public class AiCallTelemetry {

    private static final Logger log = LoggerFactory.getLogger(AiCallTelemetry.class);

    private final JdbcTemplate jdbcTemplate;
    private final AtomicBoolean tableEnsured = new AtomicBoolean(false);
    private final AtomicLong attemptCount = new AtomicLong(0);
    private final AtomicLong failureCount = new AtomicLong(0);
    private final AtomicLong timeoutCount = new AtomicLong(0);
    private final AtomicLong fallbackCount = new AtomicLong(0);
    private final AtomicLong recoveryCount = new AtomicLong(0);
    private volatile long lastFailureTime = 0;
    private volatile String lastError = "";

    /** 标记当前线程调用来源（如业务真实调用 / AI_DEGRADATION_LAB 实验） */
    private static final ThreadLocal<String> SOURCE = new ThreadLocal<>();

    @Value("${ai.timeout:60000}")
    private int timeoutMs;

    @Value("${ai.max-retries:2}")
    private int maxRetries;

    public AiCallTelemetry(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void pushSource(String source) {
        SOURCE.set(source);
    }

    public void popSource() {
        SOURCE.remove();
    }

    public static boolean isTimeoutException(Throwable e) {
        Throwable cur = e;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException) return true;
            String m = cur.getMessage();
            if (m != null && (m.toLowerCase().contains("timed out") || m.toLowerCase().contains("read timeout")
                    || m.toLowerCase().contains("connect timeout"))) return true;
            cur = cur.getCause();
        }
        return false;
    }

    /** 记录一次真实 HTTP AI 尝试结果（只把非尝试汇总噪声写入必要记录：失败必写，成功可汇总或按来源写） */
    public void recordAttempt(String endpoint, String model, int attemptNo, int maxAttempts,
                              boolean success, long latencyMs, Throwable error) {
        attemptCount.incrementAndGet();
        String errMsg = error == null ? null : String.valueOf(error.getMessage());
        boolean timeoutHit = error != null && isTimeoutException(error);
        if (timeoutHit) timeoutCount.incrementAndGet();
        if (!success) {
            failureCount.incrementAndGet();
            lastFailureTime = System.currentTimeMillis();
            lastError = timeoutHit ? "超时(" + timeoutMs + "ms): " + errMsg : errMsg;
            insertEvent("ATTEMPT", endpoint, model, attemptNo, maxAttempts, false, timeoutHit, latencyMs, lastError,
                    timeoutHit ? "触发 Socket/连接超时" : "HTTP/连接异常");
        }
    }

    /** 记录一次规则模式降级（所有重试耗尽或未配置 Key 时的真实兜底） */
    public void recordFallback(String endpoint, String detail) {
        fallbackCount.incrementAndGet();
        insertEvent("FALLBACK", endpoint, null, 0, Math.max(1, maxRetries + 1), false, false, 0L, detail,
                "OFFLINE_RULE 离线规则兜底已接管，数据库查询与基础规划继续可用");
    }

    /** 记录恢复确认或健康检查摘要事件 */
    public void recordMarker(String eventType, String endpoint, String model, long latencyMs, String detail) {
        if ("RECOVERY".equals(eventType)) recoveryCount.incrementAndGet();
        insertEvent(eventType, endpoint, model, 0, 0, true, false, latencyMs, null, detail);
    }

    private void insertEvent(String type, String endpoint, String model, int attemptNo, int maxAttempts,
                             boolean success, boolean timeoutHit, long latencyMs, String errMsg, String detail) {
        try {
            ensureTable();
            jdbcTemplate.update("INSERT INTO ai_call_event (source, event_type, endpoint, model, attempt_no, max_attempts, " +
                            "success, timeout_hit, latency_ms, error_msg, detail, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    SOURCE.get() == null ? "DEEPSEEK_BUSINESS" : SOURCE.get(), type, cut(endpoint, 240), cut(model, 60),
                    attemptNo, maxAttempts, success ? 1 : 0, timeoutHit ? 1 : 0, latencyMs,
                    cut(errMsg, 480), cut(detail, 480), new Timestamp(System.currentTimeMillis()));
        } catch (Exception e) {
            log.debug("写入 ai_call_event 失败（不影响业务调用）：{}", e.getMessage());
        }
    }

    public void ensureTable() {
        if (tableEnsured.get()) return;
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS ai_call_event (" +
                "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY," +
                "source VARCHAR(48) NOT NULL DEFAULT 'DEEPSEEK_BUSINESS'," +
                "event_type VARCHAR(24) NOT NULL," +
                "endpoint VARCHAR(255) DEFAULT NULL," +
                "model VARCHAR(64) DEFAULT NULL," +
                "attempt_no INT DEFAULT 0," +
                "max_attempts INT DEFAULT 0," +
                "success TINYINT NOT NULL DEFAULT 0," +
                "timeout_hit TINYINT NOT NULL DEFAULT 0," +
                "latency_ms BIGINT DEFAULT 0," +
                "error_msg VARCHAR(500) DEFAULT NULL," +
                "detail VARCHAR(500) DEFAULT NULL," +
                "created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3)," +
                "KEY idx_ace_created (created_at)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI接口调用失败/超时/降级/恢复遥测记录'");
        tableEnsured.set(true);
    }

    public Map<String, Object> counters() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attemptCount", attemptCount.get());
        m.put("failureCount", failureCount.get());
        m.put("timeoutCount", timeoutCount.get());
        m.put("fallbackCount", fallbackCount.get());
        m.put("recoveryCount", recoveryCount.get());
        m.put("lastFailureTime", lastFailureTime == 0 ? null : new Timestamp(lastFailureTime).toString());
        m.put("lastError", lastError);
        m.put("configuredTimeoutMs", timeoutMs);
        m.put("configuredMaxRetries", maxRetries);
        return m;
    }

    public List<Map<String, Object>> recentEvents(int limit) {
        int lim = Math.max(1, Math.min(200, limit));
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            ensureTable();
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id, source, event_type, endpoint, model, attempt_no, max_attempts, success, timeout_hit, " +
                            "latency_ms, error_msg, detail, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s.%f') AS created_at_str " +
                            "FROM ai_call_event ORDER BY id DESC LIMIT " + lim);
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : r.entrySet()) {
                    m.put(e.getKey(), e.getValue() == null ? null : String.valueOf(e.getValue()));
                }
                out.add(m);
            }
        } catch (Exception e) {
            log.debug("查询 ai_call_event 失败：{}", e.getMessage());
        }
        return out;
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
