package com.zhitu.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhitu.service.RedisCacheService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 验证 Redis 缓存基础服务在「Redis 不可用」场景下的降级安全：
 * 所有方法（getString/getOrLoadJson/recordLookup/stats/ding）都不应抛出异常，
 * getOrLoadJson 未命中时仍返回源数据并标注 source=TIDB_DATABASE，业务接口不受 Redis 故障影响。
 */
class RedisCacheServiceTest {

    private RedisCacheService offlineService() {
        // 构造一个没有 StringRedisTemplate Bean 的容器：模拟 spring.redis 不可用/未装配
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        ObjectProvider<StringRedisTemplate> provider = factory.getBeanProvider(StringRedisTemplate.class);
        return new RedisCacheService(provider, new ObjectMapper());
    }

    @Test
    void pingReturnsFalseWhenRedisProviderMissing() {
        RedisCacheService svc = offlineService();
        assertThat(svc.ping()).isFalse();
        assertThat(svc.redis()).isNull();
    }

    @Test
    void getOrLoadJsonFallsBackToLoaderWhenRedisDown() {
        RedisCacheService svc = offlineService();
        Map<String, Object> wrapped = svc.getOrLoadJson("zhitu:test:key", 60, () -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("ok", true);
            m.put("total", 123);
            return m;
        });
        assertThat(wrapped.get("source")).isEqualTo("TIDB_DATABASE");
        assertThat(wrapped.get("cacheHit")).isEqualTo(false);
        assertThat(wrapped.get("cacheWritten")).isNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> val = (Map<String, Object>) wrapped.get("value");
        assertThat(val.get("total")).isEqualTo(123);
        assertThat(wrapped).containsKey("dbQueryMs");
    }

    @Test
    void statsAndEvictionAreSafeWhenRedisDown() {
        RedisCacheService svc = offlineService();
        svc.recordLookup(true, 1000L);
        svc.recordLookup(false, 2000L);
        Map<String, Object> st = svc.stats();
        assertThat((Long) st.get("hits")).isEqualTo(1L);
        assertThat((Long) st.get("misses")).isEqualTo(1L);
        assertThat((Double) st.get("hitRatePct")).isEqualTo(50.0);
        assertThat(st.get("redisAvailable")).isEqualTo(false);
        svc.evict("zhitu:test:key");
        svc.evictPrefix("zhitu:test:");
        assertThat(svc.keyCount("zhitu:*")).isEqualTo(0L);
    }

    @Test
    void hitRateComputationIsExact() {
        RedisCacheService svc = offlineService();
        for (int i = 0; i < 7; i++) svc.recordLookup(true, 500L);
        for (int i = 0; i < 3; i++) svc.recordLookup(false, 500L);
        Map<String, Object> st = svc.stats();
        assertThat((Double) st.get("hitRatePct")).isEqualTo(70.0);
        assertThat((Long) st.get("totalLookups")).isEqualTo(10L);
    }
}
