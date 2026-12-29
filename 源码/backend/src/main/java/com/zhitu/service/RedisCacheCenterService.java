package com.zhitu.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis 缓存与热点数据优化中心（功能三）。
 *
 * <p>真实业务缓存落地（全部数据源为 TiDB / MongoDB 真实查询）：</p>
 * <ol>
 *   <li>String 缓存：学习行为统计概览（zhitu:stats:behavior_overview:*）、热门课程 Top（zhitu:stats:hot_courses_top10）；</li>
 *   <li>Hash 缓存：学生能力画像（zhitu:profile:hash:{userId}）与课程信息缓存（zhitu:course:hash:{courseId}）；</li>
 *   <li>Sorted Set 排行榜：学习时长排行榜（zhitu:rank:study_duration），从 TiDB 聚合并写入 Redis，后续直接读 ZSET；</li>
 *   <li>Set 热门课程集合：热门课程 Top 的 courseId 集合（zhitu:courses:hot）与标签集合（zhitu:courses:tagset）；</li>
 *   <li>List 最近访问记录：课程热点访问时间线（zhitu:recent:course_access），INCR 热点计数（zhitu:hot:course:{id}）；</li>
 *   <li>缓存命中率、缓存前后查询耗时对比、TTL 管理、缓存清理与刷新、缓存失效联动。</li>
 * </ol>
 */
@Service
public class RedisCacheCenterService {

    public static final String KEY_PROFILE_PREFIX = "zhitu:profile:hash:v2:";
    public static final String KEY_COURSE_PREFIX = "zhitu:course:hash:";
    public static final long TTL_COURSES_HOT = 600L;
    public static final long TTL_PROFILE = 1800L;
    public static final long TTL_RANK = 120L;
    public static final long TTL_TOP10 = 300L;
    public static final long TTL_COURSE_HASH = 600L;

    private final JdbcTemplate jdbcTemplate;
    private final MongoTemplate mongoTemplate;
    private final RedisCacheService cache;
    private final ObjectMapper objectMapper;
    private final String redisHost;
    private final int redisPort;
    private final AtomicLong warmTime = new AtomicLong(0L);

    public RedisCacheCenterService(JdbcTemplate jdbcTemplate, MongoTemplate mongoTemplate,
                                   RedisCacheService cache, ObjectMapper objectMapper,
                                   @org.springframework.beans.factory.annotation.Value("${spring.redis.host:192.168.71.129}") String redisHost,
                                   @org.springframework.beans.factory.annotation.Value("${spring.redis.port:6379}") int redisPort) {
        this.jdbcTemplate = jdbcTemplate;
        this.mongoTemplate = mongoTemplate;
        this.cache = cache;
        this.objectMapper = objectMapper;
        this.redisHost = redisHost;
        this.redisPort = redisPort;
    }

    // ==================== ① 缓存总览（连接状态 / 命中率 / Key 空间 / TTL） ====================

    public Map<String, Object> overview(boolean refresh, Long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("redisAvailable", cache.ping());
        out.put("connection", connectionInfo());
        out.put("userId",userId);
        if (refresh) {
            refreshHotCourses();
            refreshDurationRank();
            warmProfileHash(userId);
        }
        out.put("ttlConfig", ttlConfig());

        Map<String, Object> hc = getHotCoursesCached(false);
        out.put("hotCourses", hc.get("value"));
        out.put("hotCoursesMeta", hc);
        Map<String, Object> dr = getDurationRankCached(false);
        out.put("durationRank", dr.get("value") != null ? dr.get("value") : dr.get("rank"));
        out.put("durationRankMeta", dr);
        out.put("recentAccess", cache.lrange(RedisCacheService.KEY_RECENT_ACCESS, 12));
        out.put("profileHashPreview", profileHashPreview(userId));
        out.put("courseHashPreview", courseHashPreview());
        out.put("stats",cache.stats());
        out.put("keySpace",keySpace());
        return out;
    }

    /** Redis 连接与运行信息（真实 INFO / CONFIG 读取；单节点无高可用如实标注） */
    public Map<String, Object> connectionInfo() {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean available = cache.ping();
        out.put("available", available);
        out.put("status", available ? "CONNECTED" : "UNREACHABLE");
        out.put("topology", "SINGLE_NODE");
        out.put("highAvailability", false);
        out.put("haNote", "课设使用单节点 Redis，无自动故障切换；统计和画像可回源，访问计数和最近列表为短期数据。");
        if (!available) {
            out.put("error", "无法连接 Redis：请检查 REDIS_HOST / REDIS_PORT / REDIS_PASSWORD 环境变量与 VM 网络端口");
            return out;
        }
        try {
            StringRedisTemplate t = cache.redis();
            out.put("host", redisHost);
            out.put("port", redisPort);
            Map<String, String> info = t.execute((RedisCallback<Map<String, String>>) conn -> {
                Properties p = conn.serverCommands().info();
                return propertiesToMap(p);
            });
            if (info != null) {
                out.put("redisVersion", info.get("redis_version"));
                out.put("redisMode", info.get("redis_mode"));
                out.put("os", info.get("os"));
                out.put("tcpPort", info.get("tcp_port"));
                out.put("uptimeInDays", info.get("uptime_in_days"));
                out.put("usedMemoryHuman", info.get("used_memory_human"));
                out.put("usedMemoryMB", round2(parseD(info.get("used_memory")) / 1048576.0));
                out.put("maxMemoryHuman", info.get("maxmemory_human"));
                out.put("maxMemoryPolicy", info.get("maxmemory_policy"));
                out.put("connectedClients", info.get("connected_clients"));
                out.put("totalCommandsProcessed", info.get("total_commands_processed"));
                out.put("instantaneousOpsPerSec", info.get("instantaneous_ops_per_sec"));
                out.put("keyspaceHits", info.get("keyspace_hits"));
                out.put("keyspaceMisses", info.get("keyspace_misses"));
                out.put("aofEnabled", info.get("aof_enabled"));
                out.put("rdbLastStatus", info.get("rdb_last_bgsave_status"));
            }
        } catch (Exception e) {
            out.put("error", "INFO 读取失败：" + e.getMessage());
        }
        return out;
    }

    public Map<String, Object> ttlConfig() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("行为统计概览（String）", RedisCacheService.DEFAULT_TTL_SEC);
        out.put("热门课程 Top10（String）", TTL_TOP10);
        out.put("热门课程集合（Set）", TTL_COURSES_HOT);
        out.put("学生学习画像（Hash）", TTL_PROFILE);
        out.put("课程信息（Hash）", TTL_COURSE_HASH);
        out.put("学习时长排行榜（ZSet）", TTL_RANK);
        out.put("热点访问计数 / 最近访问（String/List）", 3600);
        return out;
    }

    /** Key 空间统计：按 zhitu: 前缀扫描统计 key 数量与内存占用（SCAN 而非 KEYS，避免阻塞） */
    public Map<String, Object> keySpace() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("patterns", Arrays.asList("zhitu:stats:*", "zhitu:courses:*", "zhitu:hot:*", "zhitu:profile:*",
                "zhitu:course:*", "zhitu:rank:*", "zhitu:recent:*", "zhitu:cache:metrics"));
        StringRedisTemplate t = cache.redis();
        if (t == null || !cache.ping()) {
            out.put("available", false);
            out.put("totalKeys", 0);
            return out;
        }
        try {
            // RedisCacheService 提供基于 SCAN 的 key 扫描
            List<String> keys = cache.scanKeys("zhitu:*");
            List<Map<String, Object>> rows = new ArrayList<>();
            keys.sort(String::compareTo);
            for (String k : keys == null ? Collections.<String>emptyList() : keys) {
                if(rows.size()>=60) break;
                Map<String, Object> info = cache.keyInfo(k);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", k);
                row.put("type", info.get("type"));
                row.put("ttlSeconds", info.get("ttlSeconds"));
                rows.add(row);
            }
            rows.sort(Comparator.comparing(x -> String.valueOf(x.get("key"))));
            out.put("available", true);
            out.put("totalKeys", keys.size());
            out.put("keys", rows);
        } catch (Exception e) {
            out.put("available", false);
            out.put("error", e.getMessage());
        }
        return out;
    }

    // ==================== ② 热门课程缓存（TiDB → Redis String + Set） ====================

    public Map<String, Object> getHotCoursesCached(boolean forceRefresh) {
        String key = RedisCacheService.KEY_HOT_COURSES_TOP10;
        if (forceRefresh) cache.evict(key);
        Map<String, Object> wrapped = cache.getOrLoadJson(key, TTL_TOP10, () -> loadHotCoursesFromDb());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) wrapped.get("value");
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                Object cid = r.get("courseId");
                if(cid!=null) {
                    r.put("hotAccessCount",cache.getHotCount(((Number)cid).longValue()));
                    r.put("ttl",cache.keyInfo(RedisCacheService.KEY_HOT_COUNT_PREFIX+cid).get("ttlSeconds"));
                }
            }
            // 同步热门课程集合（Set 结构）与课程信息 Hash 缓存
            StringRedisTemplate t = cache.redis();
            if (t != null && Boolean.TRUE.equals(wrapped.get("cacheWritten"))) {
                try {
                    cache.evict(RedisCacheService.KEY_COURSES_HOT);
                    for (Map<String, Object> r : rows.subList(0, Math.min(10, rows.size()))) {
                        Object cid = r.get("courseId");
                        if (cid != null) cache.sadd(RedisCacheService.KEY_COURSES_HOT, String.valueOf(cid));
                    }
                    t.expire(RedisCacheService.KEY_COURSES_HOT, TTL_COURSES_HOT, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }
            if (Boolean.TRUE.equals(wrapped.get("cacheHit")) && forceRefresh == false) {
                // 命中缓存时无需回写
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(wrapped);
        out.put("key", key);
        out.put("ttlSeconds", TTL_TOP10);
        out.put("dataStructure", "String(JSON) + Set 热门课程集合");
        return out;
    }

    private List<Map<String, Object>> loadHotCoursesFromDb() {
        try {
            return jdbcTemplate.queryForList(
                    "SELECT e.course_id AS courseId, COALESCE(c.name, CONCAT('课程 #', e.course_id)) AS courseName, " +
                    "COUNT(*) AS eventCount, COALESCE(SUM(e.duration),0) AS totalDurationSec " +
                    "FROM learning_behavior_event e LEFT JOIN course c ON c.id = e.course_id " +
                    "WHERE e.course_id IS NOT NULL AND c.id IS NOT NULL GROUP BY e.course_id, c.name ORDER BY eventCount DESC,e.course_id LIMIT 10");
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 热点课程访问计数（页面点击一次 +1），并返回最新计数 */
    public Map<String, Object> touchHotCourse(long courseId, String courseName) {
        if (courseId <= 0) throw new IllegalArgumentException("courseId 必须为正整数");
        Map<String,Object> info=getCourseHash(courseId);
        Map<?,?> fields=(Map<?,?>)info.get("fields");
        if(fields==null || fields.isEmpty()) throw new IllegalArgumentException("无此课程");
        courseName=String.valueOf(fields.get("courseName"));
        Long count = cache.incrHotCount(courseId,courseName);
        if(count==null || count<1) throw new IllegalStateException("Redis 不可用，未计数");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("courseId", courseId);
        out.put("courseName", courseName);
        out.put("hotAccessCount", count);
        out.put("ttl",cache.keyInfo(RedisCacheService.KEY_HOT_COUNT_PREFIX+courseId).get("ttlSeconds"));
        out.put("recentAccess",cache.lrange(RedisCacheService.KEY_RECENT_ACCESS,12));
        out.put("key", RedisCacheService.KEY_HOT_COUNT_PREFIX + courseId);
        out.put("structure", "String(INCR 热点计数) + List(最近访问记录)");
        return out;
    }

    // ==================== ③ 学生数据 Hash 缓存 ====================

    public Map<String, Object> warmProfileHash(Long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> fields = loadProfileFields(userId);
        boolean cacheWritten = !fields.isEmpty() && cache.putHash(KEY_PROFILE_PREFIX + userId, fields, TTL_PROFILE);
        out.put("key", KEY_PROFILE_PREFIX + userId);
        out.put("fields", fields);
        out.put("cacheWritten", cacheWritten);
        out.put("source", cacheWritten ? "REDIS_CACHE" : "TIDB_DATABASE");
        out.put("ttlSeconds", TTL_PROFILE);
        out.put("dataStructure", "Hash");
        return out;
    }

    private Map<String, String> loadProfileFields(Long userId) {
        Map<String, String> fields = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT p.user_id, COALESCE(m.name,'') AS major_name, p.grade, p.gpa, p.career_goal, u.nickname " +
                    "FROM student_profile p LEFT JOIN major m ON m.id = p.major_id LEFT JOIN user u ON u.id = p.user_id WHERE p.user_id = ?", userId);
            if (rows.isEmpty()) return fields;
            Map<String, Object> r = rows.get(0);
            fields.put("userId", String.valueOf(userId));
            fields.put("nickname", String.valueOf(r.getOrDefault("nickname", "")));
            fields.put("majorName", String.valueOf(r.getOrDefault("major_name", "")));
            fields.put("grade", String.valueOf(r.getOrDefault("grade", "")));
            fields.put("gpa", String.valueOf(r.getOrDefault("gpa", "")));
            fields.put("careerGoal", String.valueOf(r.getOrDefault("career_goal", "")));
            // 学习行为统计（TiDB 聚合）
            Map<String, Object> ev = jdbcTemplate.queryForMap(
                    "SELECT COUNT(*) AS total_events, COALESCE(SUM(duration),0) AS total_duration_sec FROM learning_behavior_event WHERE user_id = ?", userId);
            fields.put("totalEvents", String.valueOf(ev.get("total_events")));
            fields.put("rawEventSeconds",String.valueOf(ev.get("total_duration_sec")));
            fields.put("effectiveStudySeconds",String.valueOf(jdbcTemplate.queryForObject(StudyTime.total(" WHERE user_id=?"),Long.class,userId)));
            // MongoDB 最新规划版本与对话数
            try {
                long chatCnt = mongoTemplate.count(org.springframework.data.mongodb.core.query.Query.query(
                        org.springframework.data.mongodb.core.query.Criteria.where("userId").is(userId)), "chat_message");
                fields.put("chatMessageCount", String.valueOf(chatCnt));
            } catch (Exception ignored) {}
            fields.put("cachedAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        } catch (Exception ignored) {}
        return fields;
    }

    public Map<String, Object> getProfileHash(Long userId) {
        String key = KEY_PROFILE_PREFIX + userId;
        Map<Object, Object> hash = cache.getHash(key);
        boolean hit = !hash.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("dataStructure", "Hash");
        out.put("cacheHit", hit);
        out.put("fields", new LinkedHashMap<>(hash));
        if (!hit) {
            out.put("note", "Redis 中无该学生画像缓存（或在「缓存清理」后已失效），请点击「写入学生画像 Hash」或直接访问 /api/cache/profile/{userId}");
        }
        return out;
    }

    /** 含回源逻辑的学生画像 Hash 读取：未命中则从 TiDB/Mongo 加载并回写 Hash */
    public Map<String, Object> getOrLoadProfileHash(Long userId) {
        String key = KEY_PROFILE_PREFIX + userId;
        long t0 = System.nanoTime();
        Map<Object, Object> hash = cache.getHash(key);
        boolean hit = !hash.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("dataStructure", "Hash");
        out.put("cacheHit", hit);
        out.put("cacheLookupMs", RedisCacheService.round4((System.nanoTime() - t0) / 1_000_000.0));
        if (hit) {
            out.put("fields", new LinkedHashMap<>(hash));
            out.put("source", "REDIS_CACHE");
            return out;
        }
        long d0 = System.currentTimeMillis();
        Map<String, String> fields = loadProfileFields(userId);
        out.put("fields", fields);
        out.put("source", "TIDB_DATABASE");
        out.put("dbQueryMs", System.currentTimeMillis() - d0);
        out.put("cacheWritten", !fields.isEmpty() && cache.putHash(key, fields, TTL_PROFILE));
        return out;
    }

    // ==================== ④ 学习时长排行榜（Sorted Set） ====================

    public Map<String,Object> refreshDurationRank(){ return getDurationRankCached(true); }

    public synchronized Map<String,Object> getDurationRankCached(boolean force) {
        String key=RedisCacheService.KEY_RANK_DURATION;
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("key",key); out.put("ttlSeconds",TTL_RANK);
        StringRedisTemplate t=cache.redis();
        List<Map<String,Object>> top=new ArrayList<>();
        if(t!=null && !force){
            long start=System.nanoTime();
            top=cache.zTopDesc(key,20);
            long elapsed=System.nanoTime()-start;
            if(!top.isEmpty() || cache.ping()) cache.recordLookup(!top.isEmpty(),elapsed);
            out.put("lookupMs",RedisCacheService.round4(elapsed/1e6));
        }
        boolean hit=!top.isEmpty();
        if(!hit){
            long start=System.nanoTime();
            List<Map<String,Object>> rows=jdbcTemplate.queryForList("SELECT user_id, SUM(seconds_used) AS sec FROM (" +
                StudyTime.contributions("") + ") active_sessions GROUP BY user_id ORDER BY sec DESC,CAST(user_id AS CHAR) DESC LIMIT 50");
            out.put("dbQueryMs",round2((System.nanoTime()-start)/1e6));
            Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> entries=new HashSet<>();
            for(Map<String,Object> r:rows){
                String id=String.valueOf(r.get("user_id")); double sec=((Number)r.get("sec")).doubleValue();
                entries.add(new org.springframework.data.redis.core.DefaultTypedTuple<>(id,sec));
                Map<String,Object> item=new LinkedHashMap<>();item.put("member",id);item.put("score",sec);
                if(top.size()<20)top.add(item);
            }
            if(t!=null && !entries.isEmpty()){
                String tmp="zhitu:rank:tmp:"+UUID.randomUUID();
                try {
                    t.opsForZSet().add(tmp,entries);
                    t.expire(tmp,TTL_RANK,TimeUnit.SECONDS);
                    t.rename(tmp,key);out.put("cacheWritten",true);
                } catch(Exception unavailable){out.put("cacheWritten",false);}
            } else if(entries.isEmpty()) cache.evict(key);
            out.put("entryCount",entries.size());
        } else out.put("entryCount",cache.zcard(key));
        out.put("cacheHit",hit);out.put("source",hit?"REDIS_CACHE":"TIDB_DATABASE");
        List<Map<String,Object>> result=decorateRank(top);
        out.put("value",result);out.put("rank",result);return out;
    }

    private List<Map<String, Object>> decorateRank(List<Map<String, Object>> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        int pos = 1;
        for (Map<String, Object> m : raw) {
            Map<String, Object> row = new LinkedHashMap<>(m);
            row.put("rank", pos++);
            row.put("member", "user#" + m.get("member"));
            if (row.get("score") instanceof Number) {
                double sec = ((Number) row.get("score")).doubleValue();
                row.put("totalDurationHours", RedisCacheService.round2(sec / 3600.0));
            }
            out.add(row);
        }
        return out;
    }

    // ==================== ⑤ 课程信息 Hash 缓存 ====================

    public Map<String, Object> courseHashPreview() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(
                    "SELECT c.id AS courseId, COALESCE(c.name,'') AS courseName, COALESCE(c.category,'') AS category, " +
                    "COALESCE(m.name,'') AS majorName, COALESCE(c.semester,'') AS semester " +
                    "FROM course c LEFT JOIN major m ON m.id = c.major_id ORDER BY c.id LIMIT 3");
        } catch (Exception e) {
            rows = new ArrayList<>();
        }
        List<Map<String, Object>> previews = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long cid = ((Number) r.get("courseId")).longValue();
            if (cid > 0) {
                Map<String, String> fields = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : r.entrySet()) fields.put(e.getKey(), String.valueOf(e.getValue() == null ? "" : e.getValue()));
                fields.put("hotAccessCount", String.valueOf(cache.getHotCount(cid)));
                cache.putHash(KEY_COURSE_PREFIX + cid, fields, TTL_COURSE_HASH);
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("key", KEY_COURSE_PREFIX + cid);
                p.put("fields", fields);
                previews.add(p);
            }
        }
        out.put("previews", previews);
        out.put("ttlSeconds", TTL_COURSE_HASH);
        out.put("dataStructure", "Hash");
        return out;
    }

    public Map<String, Object> getCourseHash(long courseId) {
        String key = KEY_COURSE_PREFIX + courseId;
        Map<Object, Object> hash = cache.getHash(key);
        boolean hit = !hash.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("dataStructure", "Hash");
        out.put("cacheHit", hit);
        if (hit) {
            out.put("fields", new LinkedHashMap<>(hash));
            out.put("source", "REDIS_CACHE");
            return out;
        }
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> r = jdbcTemplate.queryForMap(
                    "SELECT c.id AS courseId, COALESCE(c.name,'') AS courseName, COALESCE(c.category,'') AS category, " +
                    "COALESCE(m.name,'') AS majorName, COALESCE(c.semester,'') AS semester " +
                    "FROM course c LEFT JOIN major m ON m.id = c.major_id WHERE c.id = ?", courseId);
            Map<String, String> fields = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : r.entrySet()) fields.put(e.getKey(), String.valueOf(e.getValue() == null ? "" : e.getValue()));
            fields.put("hotAccessCount", String.valueOf(cache.getHotCount(courseId)));
            out.put("fields", fields);
            out.put("source", "TIDB_DATABASE");
            out.put("dbQueryMs", System.currentTimeMillis() - t0);
            if (!fields.isEmpty()) cache.putHash(key, fields, TTL_COURSE_HASH);
        } catch (Exception e) {
            out.put("fields", new LinkedHashMap<>());
            out.put("error", "课程不存在或查询失败：" + e.getMessage());
        }
        return out;
    }

    // ==================== ⑥ 行为统计缓存（String）：缓存前后耗时对比 ====================

    public Map<String, Object> behaviorCachePreview(Long userId) {
        String key = LearningAnalyticsService.overviewCacheKey(userId, null, null, null);
        Map<String, Object> info = cache.keyInfo(key);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("info", info);
        out.put("ttlSeconds", RedisCacheService.DEFAULT_TTL_SEC);
        out.put("dataStructure", "String(JSON)");
        out.put("description", "学习行为分析页 /api/analytics/behavior/overview 的真实聚合结果；首次请求查 TiDB 后写入 Redis，后续请求命中缓存直接返回。");
        return out;
    }

    /** 每组只用一个独立键。冷启动、回写和成对命中分别计时，不污染业务缓存。 */
    public Map<String,Object> comparePerformance(Long userId,int rounds) {
        if(!cache.ping())throw new IllegalStateException("Redis 不可用，取消对比");
        String key="zhitu:compare:"+UUID.randomUUID();
        String sql="SELECT e.course_id, e.event_type, c.name,COUNT(*) AS cnt, SUM(e.duration) AS sec FROM learning_behavior_event e LEFT JOIN course c ON c.id=e.course_id "+
            (userId==null?"":"WHERE e.user_id=? ")+"GROUP BY e.course_id,e.event_type,c.name ORDER BY sec DESC,e.course_id,e.event_type LIMIT 50";
        Object[] args=userId==null?new Object[0]:new Object[]{userId};
        Map<String,Object> out=new LinkedHashMap<>(); List<Map<String,Object>> detail=new ArrayList<>();
        long directSum=0,cacheSum=0;int valid=0;
        StringRedisTemplate t=cache.redis();
        try {
            if(t.opsForValue().get(key)!=null) throw new IllegalStateException("实验键已存在");
            long s=System.nanoTime();List<Map<String,Object>> base=jdbcTemplate.queryForList(sql,args);
            out.put("coldDirectDbMs",round2((System.nanoTime()-s)/1e6));
            s=System.nanoTime();t.opsForValue().set(key,objectMapper.writeValueAsString(base),90,TimeUnit.SECONDS);
            out.put("coldCacheWriteMs",RedisCacheService.round4((System.nanoTime()-s)/1e6));
            for(int i=1;i<=rounds;i++) {
                s=System.nanoTime(); List<Map<String,Object>> db=jdbcTemplate.queryForList(sql,args);long dn=System.nanoTime()-s;
                s=System.nanoTime();String cached=t.opsForValue().get(key);
                Object parsed=cached==null?null:objectMapper.readValue(cached,Object.class);long cn=System.nanoTime()-s;
                boolean match=cached!=null && objectMapper.writeValueAsString(db).equals(objectMapper.writeValueAsString(parsed));
                Map<String,Object> row=new LinkedHashMap<>();row.put("round",i);row.put("hit",match);
                row.put("path",match?"命中且一致":"失效或数据已变化，不计入均值");
                row.put("directDbMs",round2(dn/1e6));row.put("cachePathMs",RedisCacheService.round4(cn/1e6));detail.add(row);
                if(match){valid++;directSum+=dn;cacheSum+=cn;}
            }
        } catch(java.io.IOException e){ throw new IllegalStateException("缓存序列化失败",e); }
        finally {cache.evict(key);}
        out.put("rounds",rounds);out.put("validRounds",valid);out.put("detail",detail);
        out.put("directDbAvgMs",valid==0?null:round2(directSum/1e6/valid));
        out.put("cacheAvgMs",valid==0?null:RedisCacheService.round4(cacheSum/1e6/valid));
        out.put("speedupRatio",cacheSum==0?null:round2((double)directSum/cacheSum));
        out.put("note","课程×事件类型 Top50：TiDB 聚合与 Redis GET + JSON 解析成对比较；冷启动单列，校验一致的命中才计入均值。实验不计入业务命中率。");
        return out;
    }

    public Map<String,Object> clearAll(){
        if(!cache.ping())throw new IllegalStateException("Redis 不可用");
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("beforeKeys",cache.keyCount("zhitu:*"));
        out.put("deletedKeys",cache.deleteKeysByPattern("zhitu:*"));
        cache.resetStats();
        out.put("afterKeys",cache.keyCount("zhitu:*"));return out;
    }

    public Map<String, Object> refreshAll(Long userId) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        if(!cache.ping())throw new IllegalStateException("Redis 不可用，未刷新缓存");
        out.put("hotCourses", refreshHotCourses());
        out.put("durationRank", refreshDurationRank());
        out.put("profileHash", warmProfileHash(userId));
        out.put("courseHash", courseHashPreview());
        out.put("totalMs", System.currentTimeMillis() - t0);
        out.put("note", "已按当前 TiDB 真实数据主动回写热门课程 String/Set、学习时长 ZSet、学生画像 Hash 与课程 Hash 缓存");
        return out;
    }

    private Map<String, Object> refreshHotCourses() {
        // 先删除旧 key 强制回源再写入（让 getOrLoadJson 走未命中->查库->回写路径）
        cache.evict(RedisCacheService.KEY_HOT_COURSES_TOP10);
        Map<String, Object> res = getHotCoursesCached(false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", res.get("key"));
        out.put("count", res.get("value") instanceof List ? ((List<?>) res.get("value")).size() : 0);
        out.put("cached", res.get("cacheWritten"));
        return out;
    }

    private Map<String, Object> profileHashPreview(Long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        String key = KEY_PROFILE_PREFIX + userId;
        Map<Object, Object> h = cache.getHash(key);
        out.put("key", key);
        out.put("exists", !h.isEmpty());
        out.put("fieldCount", h.size());
        if (!h.isEmpty()) out.put("preview", h);
        return out;
    }

    private static Map<String, String> propertiesToMap(Properties p) {
        Map<String, String> m = new LinkedHashMap<>();
        if (p == null) return m;
        for (String name : p.stringPropertyNames()) m.put(name, p.getProperty(name));
        return m;
    }

    private static double parseD(String s) {
        try { return s == null ? 0 : Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
