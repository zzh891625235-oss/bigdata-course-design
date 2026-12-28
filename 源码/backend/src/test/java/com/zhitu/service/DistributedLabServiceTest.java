package com.zhitu.service;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 功能五纯函数单测：Raft 多数派阈值、Region 副本与多数派存活分析、容器白名单映射与探针统计。
 */
class DistributedLabServiceTest {

    @Test
    void quorumAndContainerWhitelistMatchSafetyRules() {
        assertThat(DistributedLabService.computeQuorum(3)).isEqualTo(2);
        assertThat(DistributedLabService.computeQuorum(5)).isEqualTo(3);
        assertThat(DistributedLabService.isAllowedTikvContainer("zhitu-tikv1")).isTrue();
        assertThat(DistributedLabService.isAllowedTikvContainer("zhitu-mongo")).isFalse();
        assertThat(DistributedLabService.isAllowedTikvContainer("rm -rf /")).isFalse();
        assertThat(DistributedLabService.isAllowedMongoContainer("zhitu-mongo3")).isTrue();
        assertThat(DistributedLabService.containerForMongoPort("192.168.71.129:27018")).isEqualTo("zhitu-mongo2");
        assertThat(DistributedLabService.containerForMongoPort("192.168.71.129:27017")).isEqualTo("zhitu-mongo");
        assertThat(DistributedLabService.containerForMongoPort("127.0.0.1:9999")).isNull();
        assertThat(DistributedLabService.containerForTikvAddress("tikv3:20160")).isEqualTo("zhitu-tikv3");
    }

    private Map<String, Object> region(long id, long leaderPeer, int leaderStore, List<Integer> voterStores) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("leaderPeerId", leaderPeer);
        m.put("leaderStoreId", leaderStore);
        m.put("voterStoreIds", voterStores);
        return m;
    }

    @Test
    void raftMajorityRemainsAvailableWithOneStoreDownAndLeadersReelect() {
        List<Map<String, Object>> before = new ArrayList<>();
        before.add(region(1L, 101L, 1, Arrays.asList(1, 4, 11)));
        before.add(region(2L, 102L, 1, Arrays.asList(1, 4, 11)));
        before.add(region(3L, 103L, 4, Arrays.asList(1, 4, 11)));

        List<Map<String, Object>> during = new ArrayList<>();
        // store 1 停止，原本 store=1 的 Region 1、2 的 Leader 迁到 store 4
        during.add(region(1L, 102L, 4, Arrays.asList(1, 4, 11)));
        during.add(region(2L, 103L, 4, Arrays.asList(1, 4, 11)));
        during.add(region(3L, 103L, 4, Arrays.asList(1, 4, 11)));

        Map<String, Object> res = DistributedLabService.analyzeRaftRegions(before, during, new HashSet<>(Arrays.asList(4, 11)), 1);
        assertThat(res.get("leaderPeerChangedRegions")).isEqualTo(2);
        assertThat(res.get("leaderStoreChangedRegions")).isEqualTo(2);
        assertThat(res.get("regionsBelowQuorum")).isEqualTo(0);
        assertThat(res.get("minSurvivingVoters")).isEqualTo(2);
        assertThat(res.get("targetLeaderCount")).isEqualTo(0);

        // 若停 2 个 store（1 与 4），剩余 1 个 store 不满足多数派，分析器必须准确识别全部低于多数派
        Map<String, Object> twoDown = DistributedLabService.analyzeRaftRegions(before, before, new HashSet<>(Arrays.asList(11)), 1);
        assertThat(twoDown.get("regionsBelowQuorum")).isEqualTo(3);
    }

    @Test
    void probeStatsComputesSuccessRateAndPercentiles() {
        List<long[]> samples = Arrays.asList(
                new long[]{1000L, 1L, 10L}, new long[]{1100L, 1L, 20L},
                new long[]{1200L, 1L, 30L}, new long[]{1300L, 0L, 0L},
                new long[]{5000L, 1L, 50L} // 窗口外样本
        );
        Map<String, Object> st = DistributedLabService.computeProbeStats(samples, 1000L, 2000L, "窗口");
        assertThat(st.get("total")).isEqualTo(4);
        assertThat(st.get("ok")).isEqualTo(3);
        assertThat(st.get("fail")).isEqualTo(1);
        assertThat(st.get("successRatePct")).isEqualTo(75.0);
        assertThat(st.get("p50Ms")).isEqualTo(20.0);
        assertThat(st.get("maxMs")).isEqualTo(30L);
    }
}
