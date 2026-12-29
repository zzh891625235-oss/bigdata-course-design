package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.StorageBenchService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 存储性能测试接口（课设 M3：前端页面 + 后端接口）。
 * 统一挂载在 /api/storage/bench/**，沿用平台 JWT 鉴权。
 */
@RestController
@RequestMapping("/api/storage/bench")
public class StorageBenchController {

    private final StorageBenchService benchService;

    public StorageBenchController(StorageBenchService benchService) {
        this.benchService = benchService;
    }

    @PostMapping("/batch-write")
    public Result<Map<String, Object>> batchWrite(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        int conc = num(b.get("concurrency"), 10);
        int rows = num(b.get("totalRows"), 20000);
        String tableType = str(b.get("tableType"), "AUTO_INC");
        return Result.success(benchService.batchWrite(conc, rows, tableType));
    }

    @PostMapping("/read-test")
    public Result<Map<String, Object>> readTest(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        return Result.success(benchService.runLoad(str(b.get("workload"), "POINT_READ"),
                num(b.get("concurrency"), 10), num(b.get("durationSec"), 4), false));
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/concurrency-suite")
    public Result<Map<String, Object>> concurrencySuite(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        List<Integer> levels = null;
        Object raw = b.get("levels");
        if (raw instanceof List) {
            levels = new java.util.ArrayList<>();
            for (Object o : (List<?>) raw) {
                if (o instanceof Number) levels.add(((Number) o).intValue());
            }
        }
        return Result.success(benchService.concurrencySuite(str(b.get("workload"), "POINT_READ"), levels, num(b.get("durationSec"), 3)));
    }

    @PostMapping("/hotspot-suite")
    public Result<Map<String, Object>> hotspotSuite(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        return Result.success(benchService.hotspotSuite(num(b.get("concurrency"), 20), num(b.get("durationSec"), 3)));
    }

    @PostMapping("/bigdoc")
    public Result<Map<String, Object>> bigdoc(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        return Result.success(benchService.mongoBigDoc(
                num(b.get("docSizeKb"), 120), num(b.get("writeDocs"), 300),
                num(b.get("readOps"), 600), num(b.get("concurrency"), 20)));
    }

    /** Redis 性能测试（功能二扩展：三数据库压测的一部分） */
    @PostMapping("/redis")
    public Result<Map<String, Object>> redisBench(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? java.util.Collections.emptyMap() : body;
        try {
            return Result.success(benchService.redisBench(
                    str(b.get("mode"), "BATCH_WRITE"),
                    num(b.get("concurrency"), 10),
                    num(b.get("totalOps"), 5000),
                    num(b.get("durationSec"), 3),
                    num(b.get("valueSizeKb"), 10)));
        } catch (IllegalStateException | IllegalArgumentException ex) {
            return Result.error(400, ex.getMessage());
        }
    }

    @GetMapping("/space")
    public Result<Map<String, Object>> space() {
        return Result.success(benchService.spaceStats());
    }

    @GetMapping("/history")
    public Result<List<Map<String, Object>>> history() {
        return Result.success(benchService.getHistory());
    }

    @GetMapping("/history/{id}")
    public Result<Map<String, Object>> historyDetail(@PathVariable long id) {
        return Result.success(benchService.getHistoryDetail(id));
    }

    @GetMapping("/history/export")
    public org.springframework.http.ResponseEntity<byte[]> exportHistory(@RequestParam(defaultValue = "csv") String format) {
        if ("json".equalsIgnoreCase(format)) return benchService.exportHistoryJson();
        return benchService.exportHistoryCsv();
    }

    @PostMapping("/cleanup")
    public Result<Map<String, Object>> cleanup() {
        return Result.success(benchService.cleanup());
    }

    private int num(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o != null) {
            try { return Integer.parseInt(String.valueOf(o)); } catch (Exception ignored) {}
        }
        return def;
    }

    private String str(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }
}
