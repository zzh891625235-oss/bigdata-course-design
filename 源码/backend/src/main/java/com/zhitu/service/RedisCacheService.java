package com.zhitu.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Redis 缓存基础服务（功能三：缓存性能优化中心）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>统计命中 / 未命中次数（进程内 LongAdder + Redis HASH {@code cache:metrics} 持久化，服务重启后仍保留）；</li>
 *   <li>提供 String / Hash / Sorted Set / Set / List 五种数据结构的真实读写操作；</li>
 *   <li>封装「先读缓存 → 未命中查库回写 → 统计命中率与耗时」的统一模式供业务接口复用；</li>
 *   <li>Redis 不可达时全部方法降级不抛异常（返回 available=false），业务自动回退数据库，不影响核心功能。</li>
 * </ul>
 */
@Service
public class RedisCacheService {

    public static final String METRICS_KEY = "zhitu:cache:metrics:v2";
    public static final String KEY_STATS_PREFIX = "zhitu:stats:";
    public static final String KEY_COURSES_HOT = "zhitu:courses:hot";
    public static final String KEY_COURSE_TAGS = "zhitu:courses:tagset";
    public static final String KEY_HOT_COUNT_PREFIX = "zhitu:hot:course:";
    public static final String KEY_PROFILE_HASH_PREFIX = "zhitu:profile:hash:v2:";
    public static final String KEY_RANK_DURATION = "zhitu:rank:study_duration:v2";
    public static final String KEY_RECENT_ACCESS = "zhitu:recent:course_access";
    public static final String KEY_BEHAVIOR_SUMMARY = "zhitu:stats:behavior_overview:global";
    public static final String KEY_BEHAVIOR_USER_SUMMARY = "zhitu:stats:behavior_overview:user:";
    public static final String KEY_HOT_COURSES_TOP10 = "zhitu:stats:hot_courses_top10:v2";
    public static final String KEY_USER_RANK_TOP20 = "zhitu:stats:user_rank_top20";
    public static final String KEY_ANALYTICS_TTL_SEC = "zhitu:cache:ttl:behavior_overview";
    public static final long DEFAULT_TTL_SEC = 300L;

    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final ObjectMapper objectMapper;
    private final LongAdder localHit = new LongAdder();
    private final LongAdder localMiss = new LongAdder();
    private final LongAdder localCacheReadNanos = new LongAdder();
    private final AtomicLong lastWarmAt = new AtomicLong(0L);

    public RedisCacheService(ObjectProvider<StringRedisTemplate> redisProvider, ObjectMapper objectMapper) {
        this.redisProvider = redisProvider;
        this.objectMapper = objectMapper;
    }

    public StringRedisTemplate redis() {
        try {
            StringRedisTemplate t = redisProvider.getIfAvailable();
            return t;
        } catch (Exception e) {
            return null;
        }
    }

    /** 真实连通性探测：PING */
    public boolean ping() {
        StringRedisTemplate t = redis();
        if (t == null) return false;
        try {
            String p = t.execute((RedisCallback<String>) conn -> conn.ping());
            return "PONG".equalsIgnoreCase(p);
        } catch (Exception e) {
            return false;
        }
    }

    // ============================ 命中统计 ============================

    /** 记录一次缓存查询结果；同时更新 Redis HASH 中的持久计数 */
    public void recordLookup(boolean hit, long costNanos) {
        if (hit) localHit.increment(); else localMiss.increment();
        localCacheReadNanos.add(costNanos);
        StringRedisTemplate t = redis();
        if (t == null) return;
        try {
            t.opsForHash().increment(METRICS_KEY, hit ? "hits" : "misses", 1L);
            t.opsForHash().increment(METRICS_KEY, "readNanos", costNanos);
        } catch (Exception ignored) { /* Redis 不可达不影响业务 */ }
    }

    /** 读取命中统计（本地 + Redis 持久计数合并，优先 Redis 完整值避免重启清零） */
    public Map<String, Object> stats() {
        long hits = localHit.sum();
        long misses = localMiss.sum();
        long readNanos = localCacheReadNanos.sum();
        long persistentHits = 0, persistentMisses = 0;
        boolean redisAvailable = false;
        StringRedisTemplate t = redis();
        if (t != null) {
            try {
                Map<Object, Object> m = t.opsForHash().entries(METRICS_KEY);
                redisAvailable = true;
                readNanos = parseLong(m.get("readNanos"));
                persistentHits = parseLong(m.get("hits"));
                persistentMisses = parseLong(m.get("misses"));
            } catch (Exception ignored) {}
        }
        long totalHits = redisAvailable ? persistentHits : hits;
        long totalMisses = redisAvailable ? persistentMisses : misses;
        long total = totalHits + totalMisses;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hits", totalHits);
        out.put("misses", totalMisses);
        out.put("totalLookups", total);
        out.put("hitRatePct", total > 0 ? round2(totalHits * 100.0 / total) : 0.0);
        out.put("avgCacheReadMs", total > 0 ? round4(readNanos / 1_000_000.0 / Math.max(1, total)) : 0.0);
        out.put("redisAvailable", redisAvailable);
        return out;
    }

    public Map<String, Object> resetStats() {
        localHit.reset();
        localMiss.reset();
        localCacheReadNanos.reset();
        StringRedisTemplate t = redis();
        if (t != null) {
            try { t.delete(METRICS_KEY); } catch (Exception ignored) {}
        }
        return stats();
    }

    // ============================ String 缓存 ============================

    /** 读取缓存并记录命中/耗时；返回 null 表示未命中或 Redis 不可达 */
    public String getString(String key) {
        StringRedisTemplate t = redis();
        if (t == null) return null;
        long t0 = System.nanoTime();
        try {
            String v = t.opsForValue().get(key);
            long cost = System.nanoTime() - t0;
            recordLookup(v != null, cost);
            return v;
        } catch (Exception e) {
            // Redis 故障不是业务未命中。
            return null;
        }
    }

    /** 写入缓存并设置 TTL（秒）；不会把未命中计数重复计入 */
    public boolean putStringQuiet(String key, String json, long ttlSeconds) {
        StringRedisTemplate t = redis();
        if (t == null) return false;
        try {
            t.opsForValue().set(key, json, ttlSeconds, java.util.concurrent.TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 统一封装：先查 Redis，未命中执行 loader 并回写缓存（带 TTL），返回 value + source + cost 元信息 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getOrLoadJson(String key, long ttlSeconds, Loader loader) {
        long t0 = System.nanoTime();
        StringRedisTemplate t = redis();
        Map<String,Object> out = new LinkedHashMap<>();
        boolean redisReachable=false;
        if(t!=null) {
            try {
                String payload=t.opsForValue().get(key);
                redisReachable=true;
                long elapsed=System.nanoTime()-t0;
                Object value=null;
                if(payload!=null) {
                    try { value=objectMapper.readValue(payload,Object.class); }
                    catch(Exception badJson) { evict(key); }
                }
                recordLookup(value!=null,elapsed);
                out.put("cacheLookupMs",round4(elapsed/1e6));
                if(value!=null){
                    out.put("value",value);out.put("source","REDIS_CACHE");out.put("cacheHit",true);
                    return out;
                }
            } catch(Exception unavailable) { out.put("redisUnavailable",true); }
        }
        long dbStart = System.nanoTime();
        Object loaded = loader.load();
        double dbMs = (System.nanoTime() - dbStart) / 1_000_000.0;
        out.put("value", loaded);
        out.put("source", "TIDB_DATABASE");
        out.put("cacheHit", false);
        out.put("dbQueryMs", round2(dbMs));
        if (redisReachable && loaded != null) {
            try {
                // 统一序列化为 JSON 对象存入，读取时判断首字符还原 Map / List
                t.opsForValue().set(key, objectMapper.writeValueAsString(loaded), ttlSeconds, java.util.concurrent.TimeUnit.SECONDS);
                out.put("cacheWritten", true);
            } catch (Exception ignored) {}
        }
        out.putIfAbsent("redisUnavailable", !redisReachable);
        return out;
    }

    @FunctionalInterface
    public interface Loader {
        Object load();
    }

    /** 缓存失效：数据更新时主动删除指定 key */
    public void evict(String key) {
        StringRedisTemplate t = redis();
        if (t == null) return;
        try { t.delete(key); } catch (Exception ignored) {}
    }

    public void evictPrefix(String prefix) { deleteKeysByPattern(prefix+"*"); }

    public void changed(Long userId) {
        evict(KEY_PROFILE_HASH_PREFIX+userId);
        evict("zhitu:stats:behavior_insight:v2:"+userId);
        evict(KEY_RANK_DURATION);
        evict(KEY_USER_RANK_TOP20);
        evict(KEY_HOT_COURSES_TOP10);
        evict(KEY_COURSES_HOT);
        evict(KEY_BEHAVIOR_SUMMARY);
        evict(KEY_BEHAVIOR_USER_SUMMARY + userId);
        evictPrefix("zhitu:stats:behavior_overview:v2:");
    }

    // ============================ Hash 缓存（学生画像 / 课程信息） ============================

    public boolean putHash(String key, Map<String, String> fields, long ttlSeconds) {
        StringRedisTemplate t = redis();
        if (t == null || fields == null || fields.isEmpty()) return false;
        try {
            t.opsForHash().putAll(key, fields);
            if (ttlSeconds > 0) t.expire(key, ttlSeconds, java.util.concurrent.TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public Map<Object, Object> getHash(String key) {
        StringRedisTemplate t = redis();
        if (t == null) return new LinkedHashMap<>();
        try {
            long begin = System.nanoTime();
            Map<Object, Object> m = t.opsForHash().entries(key);
            recordLookup(m != null && !m.isEmpty(), System.nanoTime()-begin);
            return m == null ? new LinkedHashMap<>() : m;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    // ============================ Sorted Set（学习时长排行榜） ============================

    public void zadd(String key, String member, double score) {
        StringRedisTemplate t = redis();
        if (t == null) return;
        try { t.opsForZSet().add(key, member, score); } catch (Exception ignored) {}
    }

    public List<Map<String, Object>> zTopDesc(String key, int topN) {
        StringRedisTemplate t = redis();
        if (t == null) return new ArrayList<>();
        try {
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                    t.opsForZSet().reverseRangeWithScores(key, 0, Math.max(0, topN - 1));
            List<Map<String, Object>> out = new ArrayList<>();
            if (tuples == null) return out;
            for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> tt : tuples) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("member", tt.getValue());
                m.put("score", tt.getScore() == null ? 0 : tt.getScore());
                out.add(m);
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public Long zcard(String key) {
        StringRedisTemplate t = redis();
        if (t == null) return 0L;
        try { return t.opsForZSet().zCard(key); } catch (Exception e) { return 0L; }
    }

    // ============================ Set / List 存储 ============================

    /** 集合运算（Set 实现热门课程集合或标签集合） */
    public void sadd(String key, String... members) {
        StringRedisTemplate t = redis();
        if (t == null) return;
        try { t.opsForSet().add(key, members); } catch (Exception ignored) {}
    }

    public List<String> smembers(String key) {
        StringRedisTemplate t = redis();
        if (t == null) return new ArrayList<>();
        try {
            Set<String> s = t.opsForSet().members(key);
            return s == null ? new ArrayList<>() : new ArrayList<>(s);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public void lpush(String key, String value) {
        StringRedisTemplate t = redis();
        if (t == null) return;
        try {
            t.opsForList().leftPush(key, value);
            t.opsForList().trim(key, 0, 49);
            t.expire(key,3600,java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    public List<String> lrange(String key, int count) {
        StringRedisTemplate t = redis();
        if (t == null) return new ArrayList<>();
        try {
            List<String> s = t.opsForList().range(key, 0, Math.max(0, count - 1));
            return s == null ? new ArrayList<>() : s;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // ============================ 热点访问计数 ============================

    /** 热点课程访问次数 +1（INCR）并记录最近访问 List */
    public Long incrHotCount(long courseId, String label) {
        StringRedisTemplate t = redis();
        if (t == null) return 0L;
        try {
            String key = KEY_HOT_COUNT_PREFIX + courseId;
            return t.execute(new DefaultRedisScript<Long>(
                "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],3600) end; " +
                "redis.call('LPUSH',KEYS[2],ARGV[1]);redis.call('LTRIM',KEYS[2],0,49);redis.call('EXPIRE',KEYS[2],3600);return n",Long.class),
                Arrays.asList(key,KEY_RECENT_ACCESS),label+"|"+System.currentTimeMillis());
        } catch(Exception e) { return null; }
    }

    public long getHotCount(long courseId) {
        StringRedisTemplate t = redis();
        if (t == null) return 0L;
        try {
            String v = t.opsForValue().get(KEY_HOT_COUNT_PREFIX + courseId);
            return parseLong(v);
        } catch (Exception e) {
            return 0L;
        }
    }

    // ============================ TTL / 清理 / 刷新 ============================

    public Map<String, Object> keyInfo(String key) {
        Map<String, Object> out = new LinkedHashMap<>();
        StringRedisTemplate t = redis();
        if (t == null) { out.put("exists", false); return out; }
        try {
            Boolean ex = t.hasKey(key);
            Long ttl = t.getExpire(key, java.util.concurrent.TimeUnit.SECONDS);
            out.put("key", key);
            out.put("exists", Boolean.TRUE.equals(ex));
            out.put("ttlSeconds", ttl == null ? -1 : ttl);
            out.put("type", ex ? String.valueOf(t.type(key)) : "none");
        } catch (Exception e) {
            out.put("error", e.getMessage());
        }
        return out;
    }

    static boolean businessKey(String key) {
        return key.matches("zhitu:(stats|courses|course|profile|rank|hot|recent):.+")
                || METRICS_KEY.equals(key);
    }
    public long deleteKeysByPattern(String pattern) {
        StringRedisTemplate t=redis();
        if(t==null) return 0;
        boolean bench="zhitu:bench:redis:*".equals(pattern);
        List<String> keys=scanKeys(pattern);
        keys.removeIf(k -> bench ? !k.startsWith("zhitu:bench:redis:") : !businessKey(k));
        long count=0;
        for(int i=0;i<keys.size();i+=256){
            Long n=t.unlink(keys.subList(i, Math.min(i+256,keys.size())));
            if(n!=null) count+=n;
        }
        return count;
    }
    public List<String> scanKeys(String pattern) {
        StringRedisTemplate t=redis();
        if(t==null || !pattern.startsWith("zhitu:")) return new ArrayList<>();
        try {
            return t.execute((RedisCallback<List<String>>) conn -> {
                Set<String> keys=new LinkedHashSet<>();
                try(org.springframework.data.redis.core.Cursor<byte[]> it=conn.scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions().match(pattern).count(256).build())) {
                    while(it.hasNext()) {
                        String k=new String(it.next(),StandardCharsets.UTF_8);
                        if(!pattern.equals("zhitu:*") || (!k.startsWith("zhitu:bench:") && !k.startsWith("zhitu:compare:"))) keys.add(k);
                    }
                }
                return new ArrayList<>(keys);
            });
        } catch(Exception offline){ return new ArrayList<>(); }
    }

    /** key 总数统计 */
    public long keyCount(String pattern) {
        return scanKeys(pattern).size();
    }

    public static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    public static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
    private static long parseLong(Object o) {
        if (o == null) return 0L;
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return 0L; }
    }
}
