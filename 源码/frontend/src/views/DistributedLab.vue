<template>
  <div class="dl-page">
    <!-- 顶部标题与运行状态 -->
    <div class="dl-hero">
      <div>
        <h1>分布式数据库容错与运行监控中心</h1>
        <p>基于真实 PD / TiDB 接口、MongoDB replSetGetStatus 与直连 hello 探针监控集群；支持受控 TiKV Raft 与 Mongo 选举演练、AI 服务降级实验，结果跨库存入 TiDB 与 MongoDB</p>
      </div>
      <div class="hero-actions">
        <el-tag :type="tidb.clusterStatus === 'HEALTHY' ? 'success' : 'danger'" effect="dark">TiDB/TiKV/PD：{{ tidb.clusterStatus || '...' }}</el-tag>
        <el-tag :type="mongo.rsStatus === 'HEALTHY' ? 'success' : 'warning'" effect="dark">Mongo {{ mongo.rsName || '' }}：{{ mongo.rsStatus || '...' }}</el-tag>
        <el-tag :type="redis.available ? 'success' : 'danger'" effect="dark">Redis：{{ redis.available ? (redis.status + ' · 单节点') : (redis.status || '...') }}</el-tag>
        <el-switch v-model="autoRefresh" active-text="自动刷新" size="small" />
        <el-button size="small" round :loading="loadingOverview" @click="loadOverview(true)">立即刷新</el-button>
      </div>
    </div>

    <!-- 正在进行的演练横幅（跨 Tab 常驻可见） -->
    <el-alert v-if="isDrillRunning" type="warning" :closable="false" class="mb14 running-banner" show-icon>
      <template #title>
        <b>故障演练正在执行（全局互斥保护中） · {{ drillProgress.stage }}</b>
        <span class="running-sub">已进行 {{ elapsedSec }} 秒 · 演练期间上方监控仍持续真实采集节点与主从变化</span>
      </template>
      <div class="running-tail">{{ latestDrillEvent }}</div>
    </el-alert>

    <el-tabs v-model="activeTab" class="dl-tabs" @tab-change="onTabChange">
      <!-- ================= 1. 集群实时监控 ================= -->
      <el-tab-pane label="集群运行监控" name="monitor">
        <div class="kpi6">
          <div class="kpi"><span>TiDB SQL 实例</span><b>{{ tidb.nodeCounts?.tidb ?? '-' }}</b><small>版本 {{ shortVer(tidb.tidbVersion) }} · {{ tidb.tidbReachable ? '在线' : '离线' }}</small></div>
          <div class="kpi"><span>TiKV 存储节点</span><b>{{ tidb.nodeCounts?.tikvUp ?? '-' }}/{{ tidb.nodeCounts?.tikv ?? '-' }}</b><small>Up 且心跳正常节点数</small></div>
          <div class="kpi"><span>PD 调度节点</span><b>{{ tidb.nodeCounts?.pdHealthy ?? '-' }}/{{ tidb.nodeCounts?.pd ?? '-' }}</b><small>当前 PD Leader：{{ tidb.pdLeader?.name || '-' }}</small></div>
          <div class="kpi"><span>Raft 副本因子</span><b>{{ tidb.maxReplicas ?? 3 }} 副本</b><small>多数派 = 2 · 最多容忍坏 1 节点</small></div>
          <div class="kpi"><span>Region 总数</span><b>{{ tidb.raftSummary?.totalRegions ?? '-' }}</b><small>Leader 合计 {{ totalLeadersSum }} 个</small></div>
          <div class="kpi"><span>Mongo 副本集</span><b>{{ mongo.rsName || '-' }} · {{ mongo.rsStatus }}</b><small>Primary {{ mongo.primaryCount }} / Secondary {{ mongo.secondaryCount }}</small></div>
          <div class="kpi"><span>Redis 内存缓存</span><b>{{ redis.available ? 'CONNECTED' : (redis.status || '-') }}</b><small>单节点 · 版本 {{ redis.redisVersion || '-' }} · 内存 {{ redis.usedMemoryHuman || '-' }} · 命中率 {{ redis.cacheStats?.hitRatePct ?? 0 }}%</small></div>
        </div>

        <!-- Redis 运行信息（第三数据库：内存缓存，单节点无高可用如实标注） -->
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row">
              <b>Redis 连接状态与运行信息（真实 INFO / PING，非核心数据唯一存储）</b>
              <div>
                <el-tag size="small" :type="redis.available ? 'success' : 'danger'">{{ redis.status || '...' }}</el-tag>
                <el-tag size="small" type="warning" class="ml6">拓扑：{{ redis.topology || 'SINGLE_NODE' }} · 高可用：{{ redis.highAvailability ? '是' : '否（如实标注）' }}</el-tag>
                <el-button size="small" text type="primary" @click="$router.push('/home/cache-center')">进入缓存中心 →</el-button>
              </div>
            </div>
          </template>
          <div v-if="redis.available" class="ct-grid">
            <div class="inst-chip">版本 {{ redis.redisVersion }}</div>
            <div class="inst-chip">模式 {{ redis.redisMode }}</div>
            <div class="inst-chip">端口 {{ redis.tcpPort || '-' }}</div>
            <div class="inst-chip">内存 {{ redis.usedMemoryHuman }} / 上限 {{ redis.maxMemoryHuman || '-' }}</div>
            <div class="inst-chip">淘汰策略 {{ redis.maxMemoryPolicy || '-' }}</div>
            <div class="inst-chip">连接客户端 {{ redis.connectedClients ?? '-' }}</div>
            <div class="inst-chip">累计命令 {{ redis.totalCommandsProcessed ?? '-' }}</div>
            <div class="inst-chip">即时 OPS {{ redis.instantaneousOpsPerSec ?? '-' }}</div>
            <div class="inst-chip">缓存命中 {{ redis.cacheStats?.hits ?? 0 }} / 未命中 {{ redis.cacheStats?.misses ?? 0 }}</div>
            <div class="inst-chip">命中率 {{ redis.cacheStats?.hitRatePct ?? 0 }}%</div>
            <div class="inst-chip">AOF {{ redis.aofEnabled === '1' ? '已开启' : (redis.aofEnabled === '0' ? '未开启' : '-') }}</div>
            <div class="inst-chip">最近 RDB {{ redis.rdbLastStatus || '-' }}</div>
          </div>
          <div v-else class="kv-strip">{{ redis.error || 'Redis 连接失败，业务自动降级为直接查询 TiDB/MongoDB' }}</div>
          <p class="ha-line">{{ redis.haNote || 'Redis 为单节点内存缓存，不具备副本/哨兵高可用；所有缓存 key 均有 TTL，可随时从 TiDB/MongoDB 重建。' }}</p>
        </el-card>

        <!-- TiKV 节点与 Leader 图 -->
        <div class="grid-2 mb14">
          <el-card shadow="never">
            <template #header>
              <div class="ch-row"><b>TiKV Store 实时状态（PD /pd/api/v1/stores）</b><el-tag size="small" type="info">采集耗时 {{ tidb.costMs }}ms</el-tag></div>
            </template>
            <el-table :data="tidb.stores || []" size="small" border>
              <el-table-column prop="storeId" label="ID" width="50" />
              <el-table-column prop="container" label="容器" width="115" />
              <el-table-column prop="stateName" label="PD状态" width="75">
                <template #default="{ row }"><el-tag size="small" :type="row.stateName === 'Up' ? 'success' : 'danger'">{{ row.stateName }}</el-tag></template>
              </el-table-column>
              <el-table-column label="心跳(秒前)" width="92">
                <template #default="{ row }"><span :style="{ color: row.heartbeatFresh ? 'inherit' : '#F56C6C' }">{{ row.heartbeatAgeSec }}</span></template>
              </el-table-column>
              <el-table-column prop="leaderCount" label="Leader" width="72" />
              <el-table-column prop="regionCount" label="Region" width="72" />
              <el-table-column label="已用/容量" min-width="130">
                <template #default="{ row }">{{ row.usedSize }} / {{ row.capacity }}</template>
              </el-table-column>
            </el-table>
            <div class="instance-line">
              <b>TiDB 实例：</b><span v-for="n in tidb.tidbNodes || []" :key="n.instance" class="inst-chip">{{ n.instance }} · {{ n.version }} · 运行 {{ n.uptime }}</span>
            </div>
            <div class="instance-line">
              <b>PD 成员健康：</b>
              <el-tag v-for="pm in tidb.pdMembers || []" :key="pm.name" size="small" :type="pm.health ? 'success' : 'danger'" class="mr6">{{ pm.name }} {{ pm.health ? '健康' : '异常' }}</el-tag>
            </div>
          </el-card>

          <el-card shadow="never">
            <template #header><b>TiKV Leader 与 Region 副本分布（ECharts）</b></template>
            <div ref="leaderChartRef" class="chart-box"></div>
          </el-card>
        </div>

        <!-- Raft 副本与协议说明 -->
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row"><b>Raft 副本状态与真实 Region 元数据（PD /pd/api/v1/regions）</b><span class="sub-tip">当前数据实时来自 PD</span></div>
          </template>
          <div class="grid-2">
            <div>
              <div class="sub-title">真实 Region Raft 副本与当前 Leader 样本</div>
              <el-table :data="tidb.sampleRegions || []" size="small" border>
                <el-table-column prop="id" label="Region ID" width="95" />
                <el-table-column label="Voter 副本所在 store_id" min-width="170">
                  <template #default="{ row }"><el-tag v-for="s in row.voterStoreIds" :key="'v'+s" size="small" class="mr4" type="info">store {{ s }}</el-tag></template>
                </el-table-column>
                <el-table-column label="当前 Leader" width="120">
                  <template #default="{ row }"><el-tag size="small" type="success">store {{ row.leaderStoreId }} (peer {{ row.leaderPeerId }})</el-tag></template>
                </el-table-column>
              </el-table>
              <div class="kv-strip">副本覆盖分布（每个 store 承担副本的 Region 数）：<b>{{ fmtObj(tidb.raftSummary?.replicaDistribution) }}</b></div>
            </div>
            <div class="principle-box">
              <div class="sub-title">{{ principles.raftTitle }}</div>
              <p v-for="(t, i) in principles.raftPoints || []" :key="'rp'+i" class="p-line">{{ t }}</p>
            </div>
          </div>
        </el-card>

        <!-- Mongo 副本集监控 -->
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row">
              <b>MongoDB 副本集监控（rs.status / hello 实时数据）</b>
              <el-tag size="small" :type="mongo.rsStatus === 'HEALTHY' ? 'success' : 'warning'">多数派 = {{ mongo.majorityRequired }} · 可容忍故障节点数 = {{ mongo.faultTolerantCount }}</el-tag>
            </div>
          </template>
          <div class="kv-strip">
            Replica Set 名称：<b>{{ mongo.rsName }}</b>　当前 Primary：<b>{{ mongo.primary }}</b>（{{ mongo.primaryContainer }}）
            　选举超时：<b>{{ mongo.electionInfo?.electionTimeoutMillis }} ms</b>　当前 electionId：<span class="mono-sm">{{ mongo.electionInfo?.electionId || '-' }}</span>
          </div>
          <el-table :data="mongo.members || []" size="small" border>
            <el-table-column prop="name" label="节点 IP:端口" min-width="175" />
            <el-table-column prop="container" label="对应容器" width="130" />
            <el-table-column label="角色" width="115">
              <template #default="{ row }"><el-tag size="small" :type="row.stateStr === 'PRIMARY' ? 'success' : 'primary'">{{ row.stateStr }}</el-tag></template>
            </el-table-column>
            <el-table-column label="健康" width="75"><template #default="{ row }">{{ row.health === 1 ? '健康(1)' : row.health }}</template></el-table-column>
            <el-table-column label="复制延迟(s)" width="105"><template #default="{ row }">{{ row.lagSec }}</template></el-table-column>
            <el-table-column prop="pingMs" label="ping(ms)" width="85" />
            <el-table-column prop="optimeAt" label="最近 oplog 时间" min-width="160" />
            <el-table-column prop="electionTimeAt" label="上次选举时间" min-width="160" />
          </el-table>
          <el-collapse class="mt10">
            <el-collapse-item :title="principles.mongoTitle" name="mongo">
              <p v-for="(t, i) in principles.mongoPoints || []" :key="'mp'+i" class="p-line">{{ t }}</p>
            </el-collapse-item>
          </el-collapse>
        </el-card>

        <!-- 容器运行状态 -->
        <el-card shadow="never">
          <template #header>
            <div class="ch-row"><b>虚拟机 Docker 容器运行状态（SSH 直连 docker inspect）</b><el-button size="small" text type="primary" @click="refreshContainers">强制刷新</el-button></div>
          </template>
          <div class="ct-grid">
            <div v-for="(v, k) in containers" :key="k" class="ct-item">
              <span class="dot" :class="v === true ? 'ok' : (v === false ? 'bad' : 'unk')"></span>{{ k }}
              <el-tag size="small" :type="v === true ? 'success' : 'danger'">{{ v === true ? 'Running' : (v === false ? 'Stopped' : '未知') }}</el-tag>
            </div>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- ================= 2. 分布式协议故障演练 ================= -->
      <el-tab-pane label="TiKV / Mongo 故障演练" name="drill">
        <el-alert type="info" :closable="false" class="mb14" show-icon
          title="安全约束：仅管理员可执行；3 副本集群只允许同时故障 1 个节点；演练前自动核验副本数、心跳新鲜度与剩余多数派；容器名严格白名单；全程全局互斥锁；停止动作放在 finally 中自动兜底恢复。" />
        <el-alert v-if="!isAdmin" type="warning" :closable="false" class="mb14" title="当前账号可查看真实监控和历史记录，故障演练仅管理员可执行。" />

        <div class="grid-2">
          <!-- TiKV Raft 实验 -->
          <el-card shadow="never" class="exp-card">
            <template #header><b>① TiKV Raft Leader 故障切换实验</b></template>
            <div class="form-line"><span class="fl-label">目标节点</span>
              <el-select v-model="tikvForm.container" size="small" placeholder="自动选择当前 Leader 最多的节点" clearable style="flex:1">
                <el-option v-for="s in tikvOptions" :key="s.value" :label="s.label" :value="s.value" />
              </el-select>
            </div>
            <div class="form-line"><span class="fl-label">停机时长</span><el-slider v-model="tikvForm.stopSeconds" :min="12" :max="30" show-input input-size="small" /></div>
            <div class="form-line"><span class="fl-label">恢复观察</span><el-slider v-model="tikvForm.recoverSeconds" :min="10" :max="25" show-input input-size="small" /></div>
            <div class="form-line">
              <el-checkbox v-model="tikvForm.confirm">我已确认当前 3 副本全部在线，允许模拟该节点宕机并自动恢复</el-checkbox>
            </div>
            <el-button type="danger" :loading="runningType === 'TIKV'" :disabled="!isAdmin || drillBusy || !tikvForm.confirm" @click="startTikvDrill">
              {{ runningType === 'TIKV' ? '演练执行中（自动恢复，请勿重复点击）...' : '执行 TiKV Raft 受控故障演练' }}
            </el-button>

            <div v-if="tikvResult" class="result-box">
              <div class="res-head">
                <el-tag :type="tikvResult.status === 'SUCCESS' ? 'success' : 'warning'">{{ tikvResult.status }}</el-tag>
                <b>#{{ tikvResult.id }} {{ tikvResult.experimentName }}</b>
              </div>
              <p class="res-meta">Mongo 归档 ID：{{ tikvResult.mongoId }} · 耗时 {{ ((tikvResult.durationMs || 0)/1000).toFixed(1) }}s</p>
              <div ref="tikvChartRef" class="chart-box short"></div>
              <el-table :data="tikvPhaseRows" size="small" border class="mt8">
                <el-table-column prop="phase" label="阶段" width="110" />
                <el-table-column prop="total" label="探针次数" width="85" />
                <el-table-column prop="ok" label="成功" width="70" />
                <el-table-column prop="fail" label="失败" width="70" />
                <el-table-column label="成功率" width="90"><template #default="{ row }">{{ row.successRatePct }}%</template></el-table-column>
                <el-table-column prop="p95Ms" label="P95(ms)" width="85" />
              </el-table>
              <p class="res-p"><b>数据验证：</b>{{ tikvResult.dataValidation?.conclusion }}</p>
              <p class="res-p"><b>恢复结果：</b>{{ tikvResult.recoveryResult?.conclusion }}</p>

              <template v-if="tikvDetail?.faultProcess">
                <div class="sub-title mt10">样本 Region Leader 迁移轨迹（故障前 → 停机期间）</div>
                <el-table :data="tikvDetail.faultProcess.sampleRegionLeaderTrack || []" size="small" border>
                  <el-table-column prop="regionId" label="Region" width="90" />
                  <el-table-column label="3 副本所在 store">
                    <template #default="{ row }">{{ (row.voterStoreIds || []).join(' / ') }}</template>
                  </el-table-column>
                  <el-table-column prop="leaderStoreBefore" label="故障前 Leader Store" width="130" />
                  <el-table-column label="停机时 Leader Store" width="130">
                    <template #default="{ row }"><el-tag size="small" type="success">{{ row.leaderStoreDuringStop }}</el-tag></template>
                  </el-table-column>
                </el-table>
                <el-collapse class="mt10">
                  <el-collapse-item title="查看 PD Raft 选举与重选相关原始日志摘录" name="pdlog">
                    <pre class="log-pre tall">{{ tikvDetail.faultProcess.raftElectionLogExcerpt || '未抓取到匹配行' }}</pre>
                  </el-collapse-item>
                </el-collapse>
              </template>
              <el-collapse class="mt8">
                <el-collapse-item title="查看完整实验执行日志" name="log">
                  <pre class="log-pre">{{ (tikvResult.logs || []).join('\n') }}</pre>
                </el-collapse-item>
              </el-collapse>
            </div>
          </el-card>

          <!-- MongoDB 副本集故障实验 -->
          <el-card shadow="never" class="exp-card">
            <template #header><b>② MongoDB Primary 故障与自动选举实验</b></template>
            <div class="kv-strip">当前 Primary：<b>{{ mongo.primary || '-' }}</b>（{{ mongo.primaryContainer }}）· 节点数 {{ mongo.memberCount }} · 多数派 {{ mongo.majorityRequired }}</div>
            <div class="form-line"><span class="fl-label">观察窗口</span><el-slider v-model="mongoForm.observeSeconds" :min="22" :max="40" show-input input-size="small" /></div>
            <div class="form-line"><span class="fl-label">恢复观察</span><el-slider v-model="mongoForm.recoverSeconds" :min="12" :max="25" show-input input-size="small" /></div>
            <div class="form-line">
              <el-checkbox v-model="mongoForm.confirm">我已确认当前 1P+2S 全健康，允许 docker kill 当前 Primary 并观察自动选举</el-checkbox>
            </div>
            <el-button type="danger" :loading="runningType === 'MONGO'" :disabled="!isAdmin || drillBusy || !mongoForm.confirm" @click="startMongoDrill">
              {{ runningType === 'MONGO' ? '副本集选举实验执行中...' : '执行 MongoDB Primary 选举实验' }}
            </el-button>

            <div v-if="mongoResult" class="result-box">
              <div class="res-head">
                <el-tag :type="mongoResult.status === 'SUCCESS' ? 'success' : 'warning'">{{ mongoResult.status }}</el-tag>
                <b>#{{ mongoResult.id }} {{ mongoResult.experimentName }}</b>
              </div>
              <p class="res-meta">Mongo 归档 ID：{{ mongoResult.mongoId }} · 选举耗时 {{ mongoResult.summaryMetrics?.electionCompleteMs ?? '-' }} ms</p>
              <div ref="mongoChartRef" class="chart-box short"></div>
              <div class="kv-strip">旧 Primary：<b>{{ mongoResult.summaryMetrics?.oldPrimary }}</b> → 新 Primary：<b>{{ mongoResult.summaryMetrics?.newPrimary }}</b></div>
              <el-table :data="mongoPhaseRows" size="small" border class="mt8">
                <el-table-column prop="phase" label="阶段" width="125" />
                <el-table-column prop="total" label="w:majority 写次数" width="125" />
                <el-table-column prop="ok" label="成功" width="70" />
                <el-table-column prop="fail" label="失败" width="70" />
                <el-table-column label="成功率" min-width="90"><template #default="{ row }">{{ row.successRatePct }}%</template></el-table-column>
              </el-table>
              <p class="res-p"><b>一致性核验：</b>{{ mongoResult.dataValidation?.conclusion }}</p>
              <p class="res-p"><b>恢复结果：</b>{{ mongoResult.recoveryResult?.conclusion }}</p>

              <template v-if="mongoKeyTimeline.length">
                <div class="sub-title mt10">直连 hello 选举状态演变关键节点（跨节点轮询，非缓存）</div>
                <el-table :data="mongoKeyTimeline" size="small" border max-height="280">
                  <el-table-column label="距开始(s)" width="95"><template #default="{ row }">{{ row.offsetSec }}</template></el-table-column>
                  <el-table-column v-for="mn in mongoMemberNames" :key="'tl'+mn" :label="mn.split(':')[1]" min-width="95">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.nodeStates[mn] === 'PRIMARY' ? 'success' : (row.nodeStates[mn] === 'UNREACHABLE' ? 'danger' : 'info')">{{ row.nodeStates[mn] }}</el-tag>
                    </template>
                  </el-table-column>
                </el-table>
              </template>
              <el-collapse class="mt8">
                <el-collapse-item title="查看完整实验执行日志" name="molog">
                  <pre class="log-pre">{{ (mongoResult.logs || []).join('\n') }}</pre>
                </el-collapse-item>
              </el-collapse>
            </div>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- ================= 3. AI 服务健康与降级 ================= -->
      <el-tab-pane label="AI 健康与降级实验" name="ai">
        <div class="grid-2 mb14">
          <el-card shadow="never">
            <template #header>
              <div class="ch-row"><b>AI 接口健康检查与超时/重试策略</b><el-button size="small" type="primary" plain :loading="aiChecking" @click="doAiHealthCheck">立即执行健康检查</el-button></div>
            </template>
            <template v-if="aiStatus">
              <div class="kv-strip">
                模型：<b>{{ aiStatus.businessStatus?.model }}</b> · Key 配置：<b>{{ aiStatus.health?.keyConfigured ? '已配置' : '未配置（业务默认离线兜底）' }}</b> · 超时阈值：<b>{{ aiStatus.health?.telemetry?.configuredTimeoutMs }} ms</b> · 最大重试：<b>{{ aiStatus.health?.telemetry?.configuredMaxRetries }} 次</b>
              </div>
              <p class="res-p">远端 AI 端点真实 HTTP 探测（{{ aiStatus.health?.systemApiUrl }}）：<b>{{ aiStatus.health?.remoteReachable ? '可达' : '不可达/连接超时' }}</b>（HTTP 状态 {{ aiStatus.health?.remoteProbe?.httpStatus || '-' }}，探测耗时 {{ aiStatus.health?.remoteLatencyMs }}ms）—— {{ aiStatus.health?.remoteProbe?.note }}</p>
              <div class="kpi5 mt10">
                <div class="mini-k"><span>请求尝试</span><b>{{ aiStatus.health?.telemetry?.attemptCount }}</b></div>
                <div class="mini-k"><span>失败次数</span><b class="red">{{ aiStatus.health?.telemetry?.failureCount }}</b></div>
                <div class="mini-k"><span>超时次数</span><b class="orange">{{ aiStatus.health?.telemetry?.timeoutCount }}</b></div>
                <div class="mini-k"><span>规则降级</span><b class="blue">{{ aiStatus.health?.telemetry?.fallbackCount }}</b></div>
                <div class="mini-k"><span>恢复确认</span><b class="green">{{ aiStatus.health?.telemetry?.recoveryCount }}</b></div>
              </div>
            </template>
          </el-card>

          <el-card shadow="never" class="exp-card">
            <template #header><b>AI 服务降级实验（正常 → 故障 → 离线规则 + 数据库可用 → 自动恢复）</b></template>
            <div class="form-line"><span class="fl-label">故障类型</span>
              <el-radio-group v-model="aiForm.faultMode" size="small">
                <el-radio-button label="HTTP_503">HTTP 503 不可用</el-radio-button>
                <el-radio-button label="TIMEOUT">响应超时</el-radio-button>
                <el-radio-button label="STOP_ENDPOINT">关闭端口拒绝连接</el-radio-button>
              </el-radio-group>
            </div>
            <div class="form-line"><span class="fl-label">故障持续</span><el-slider v-model="aiForm.durationSeconds" :min="8" :max="25" show-input input-size="small" /></div>
            <div class="form-line"><el-checkbox v-model="aiForm.confirm">确认执行内置 OpenAI 兼容端点故障注入（不影响外部服务，实验结束自动关闭端点）</el-checkbox></div>
            <el-button type="danger" :loading="runningType === 'AI'" :disabled="!isAdmin || drillBusy || !aiForm.confirm" @click="startAiDrill">
              {{ runningType === 'AI' ? 'AI 降级实验执行中...' : '执行 AI 降级与恢复实验' }}
            </el-button>
            <p class="sub-tip mt8">实验端点说明：后端在 127.0.0.1 随机端口启动真实 OpenAI 协议 HTTP 服务；正常阶段返回 [LAB-MOCK-AI] 标记的真实模型响应；故障阶段返回 503、睡眠触发客户端读超时或关闭监听端口触发连接拒绝；业务层 DeepSeekProvider 与规则规划器同步接受验证。</p>
          </el-card>
        </div>

        <!-- AI 降级实验结果 -->
        <el-card v-if="aiResult" shadow="never" class="mb14">
          <template #header>
            <div class="ch-row">
              <b>最近一次 AI 降级实验结果 #{{ aiResult.id }}（{{ aiResult.status }}）</b>
              <el-tag size="small" type="success">Mongo 归档 {{ aiResult.mongoId }}</el-tag>
            </div>
          </template>
          <div class="grid-2">
            <div>
              <div class="kv-strip">故障期探测：共 {{ aiSummary?.probeTotal }} 次，失败 {{ aiSummary?.probeFail }} 次（超时 {{ aiSummary?.timeoutSamples }} 次）· 恢复耗时 {{ aiSummary?.recoveryMs }} ms</div>
              <div ref="aiChartRef" class="chart-box short"></div>
              <p class="res-p"><b>数据与降级验证：</b>{{ aiResult.dataValidation?.conclusion }}</p>
              <p class="res-p"><b>恢复验证：</b>{{ aiResult.recoveryResult?.conclusion }}</p>
            </div>
            <div>
              <div class="sub-title">故障期间由规则引擎生成的 OFFLINE_RULE 基础学习规划（真实 TiDB 数据驱动）</div>
              <el-alert type="success" :closable="false" :title="aiDetail?.faultProcess?.summary?.rulePlan?.summary || '规则规划已生成'" class="mb8" />
              <ul class="rule-list">
                <li v-for="it in aiDetail?.faultProcess?.summary?.rulePlan?.items || []" :key="'ri'+it.seq">
                  <b>{{ it.estimatedMinutes }} 分钟</b> · {{ it.task }}
                </li>
              </ul>
              <div class="kv-strip">故障期规则兜底成功周期：{{ aiDetail?.faultProcess?.summary?.ruleFallbackSuccessCycles }} / {{ aiDetail?.faultProcess?.summary?.dbCheckCycles }}；数据库查询成功周期：{{ aiDetail?.faultProcess?.summary?.dbQuerySuccessCycles }} / {{ aiDetail?.faultProcess?.summary?.dbCheckCycles }}</div>
            </div>
          </div>
          <el-collapse class="mt10">
            <el-collapse-item title="查看实验过程日志" name="ailog">
              <pre class="log-pre">{{ (aiResult.logs || []).join('\n') }}</pre>
            </el-collapse-item>
          </el-collapse>
        </el-card>

        <!-- AI 失败与降级事件记录 -->
        <el-card shadow="never">
          <template #header>
            <div class="ch-row"><b>AI 失败 / 超时 / 降级 / 恢复记录（实时读自 TiDB ai_call_event 表）</b><el-button size="small" text type="primary" @click="loadAiPanel">刷新</el-button></div>
          </template>
          <el-table :data="aiEvents.events || []" size="small" border max-height="360">
            <el-table-column prop="created_at_str" label="时间" width="165" show-overflow-tooltip />
            <el-table-column prop="source" label="来源" width="165" show-overflow-tooltip />
            <el-table-column label="事件类型" width="105">
              <template #default="{ row }">
                <el-tag size="small" :type="row.event_type === 'FALLBACK' ? 'warning' : (row.event_type === 'RECOVERY' ? 'success' : (row.event_type === 'HEALTH' ? 'info' : 'danger'))">{{ row.event_type }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="attempt_no" label="第几次" width="75" />
            <el-table-column prop="latency_ms" label="耗时(ms)" width="85" />
            <el-table-column label="超时" width="65"><template #default="{ row }">{{ row.timeout_hit === '1' ? '是' : '否' }}</template></el-table-column>
            <el-table-column prop="error_msg" label="失败/错误原因" min-width="210" show-overflow-tooltip />
            <el-table-column prop="detail" label="处理与说明" min-width="230" show-overflow-tooltip />
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- ================= 4. 实验记录（跨库关联） ================= -->
      <el-tab-pane label="实验记录（跨库关联）" name="history">
        <el-card shadow="never">
          <template #header>
            <div class="ch-row">
              <b>历史实验记录（TiDB 元数据 + Mongo 详情文档双向关联）</b>
              <div>
                <el-select v-model="historyType" size="small" placeholder="全部类型" clearable style="width:190px;margin-right:8px" @change="loadHistory">
                  <el-option label="TiKV Raft 实验" value="TIKV_RAFT" />
                  <el-option label="MongoDB 选举实验" value="MONGO_RS" />
                  <el-option label="AI 降级实验" value="AI_DEGRADATION" />
                </el-select>
                <el-button size="small" @click="loadHistory">刷新</el-button>
              </div>
            </div>
          </template>
          <el-table :data="historyList" size="small" border v-loading="historyLoading">
            <el-table-column prop="id" label="ID" width="65" />
            <el-table-column prop="experiment_name" label="实验名称" min-width="230" show-overflow-tooltip />
            <el-table-column prop="target_container" label="目标容器" width="125" />
            <el-table-column prop="start_time_str" label="开始时间" width="165" show-overflow-tooltip />
            <el-table-column label="耗时" width="85"><template #default="{ row }">{{ ((row.duration_ms || 0)/1000).toFixed(1) }}s</template></el-table-column>
            <el-table-column label="状态" width="90">
              <template #default="{ row }"><el-tag size="small" :type="row.status === 'SUCCESS' ? 'success' : 'warning'">{{ row.status }}</el-tag></template>
            </el-table-column>
            <el-table-column width="155">
              <template #header>
                <el-tooltip content="TiKV/Mongo 实验统计故障窗口内业务探针成功数；AI 降级实验统计注入故障期间 AI 端点探测成功数（503/超时下预期接近 0，离线规则规划兜底成功率见「跨库详情」）" placement="top">
                  <span style="cursor:help;border-bottom:1px dashed currentColor">窗口探针成功/总数</span>
                </el-tooltip>
              </template>
              <template #default="{ row }">{{ row.probe_ok }}/{{ row.probe_total }}</template>
            </el-table-column>
            <el-table-column label="操作" width="190" fixed="right">
              <template #default="{ row }">
                <el-button size="small" text type="primary" @click="openDetail(row.id)">跨库详情</el-button>
                <el-button size="small" text type="success" @click="downloadExperimentExport(row.id, row.experiment_type)">导出 JSON</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 跨库实验详情弹窗 -->
    <el-dialog v-model="detailVisible" width="90%" top="4vh" :title="`实验跨库归档详情 #${detailData?.record?.id || ''}`">
      <template v-if="detailData">
        <el-alert type="info" :closable="false" class="mb10" :title="detailData.crossDbLink?.joinDescription" />
        <div class="kv-strip">
          TiDB 表：<b>{{ detailData.crossDbLink?.tidbTable }}</b>（主键 id=<b>{{ detailData.crossDbLink?.tidbPrimaryKey }}</b>，mongo_log_id={{ detailData.crossDbLink?.mongoObjectId }}）　↔　
          Mongo 集合：<b>{{ detailData.crossDbLink?.mongoCollection }}</b>（recordId={{ detailData.crossDbLink?.mongoRecordIdField }}）
        </div>
        <p class="res-p"><b>数据验证结果（TiDB 摘要列）：</b>{{ detailData.record?.data_verify_result }}</p>
        <p class="res-p"><b>恢复结果（TiDB 摘要列）：</b>{{ detailData.record?.recovery_result }}</p>
        <el-collapse>
          <el-collapse-item title="故障前状态快照（存于 Mongo beforeState）" name="b"><pre class="log-pre tall">{{ pretty(detailData.detail?.beforeState) }}</pre></el-collapse-item>
          <el-collapse-item title="故障过程与指标（存于 Mongo faultProcess，含选举时间线/探针统计）" name="d"><pre class="log-pre tall">{{ pretty(detailData.detail?.faultProcess) }}</pre></el-collapse-item>
          <el-collapse-item title="故障后状态与数据验证（afterState / dataValidation）" name="a"><pre class="log-pre tall">{{ pretty({ afterState: detailData.detail?.afterState, dataValidation: detailData.detail?.dataValidation, recoveryResult: detailData.detail?.recoveryResult }) }}</pre></el-collapse-item>
        </el-collapse>
        <div class="sub-title mt10">完整实验日志（Mongo logs 数组）</div>
        <pre class="log-pre">{{ (detailData.detail?.logs || []).join('\n') }}</pre>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import * as echarts from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import {
  getDistOverviewApi, getContainersApi, getDrillProgressApi,
  getAiDistStatusApi, runAiHealthCheckApi, getAiEventsApi,
  runTikvDrillApi, runMongoDrillApi, runAiDrillApi,
  getExperimentListApi, getExperimentDetailApi, downloadExperimentExport
} from '../api/distributed'

echarts.use([BarChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const activeTab = ref('monitor')
const isAdmin = computed(() => localStorage.getItem('role') === 'ADMIN')
const loadingOverview = ref(false)
const overview = ref(null)
const autoRefresh = ref(true)
const containers = ref({})
const drillProgress = ref({})
const runningType = ref('')

const aiStatus = ref(null)
const aiEvents = ref({ counters: {}, events: [] })
const aiChecking = ref(false)

const tikvForm = reactive({ container: '', stopSeconds: 16, recoverSeconds: 12, confirm: false })
const mongoForm = reactive({ observeSeconds: 26, recoverSeconds: 14, confirm: false })
const aiForm = reactive({ faultMode: 'HTTP_503', durationSeconds: 12, confirm: false })

const tikvResult = ref(null)
const tikvDetail = ref(null)
const mongoResult = ref(null)
const mongoDetail = ref(null)
const aiResult = ref(null)
const aiDetail = ref(null)

const historyType = ref('')
const historyList = ref([])
const historyLoading = ref(false)
const detailVisible = ref(false)
const detailData = ref(null)

const leaderChartRef = ref(null)
const tikvChartRef = ref(null)
const mongoChartRef = ref(null)
const aiChartRef = ref(null)
const charts = {}

let mainTimer = null
let progressTimer = null

const tidb = computed(() => overview.value?.tidb || {})
const mongo = computed(() => overview.value?.mongo || {})
const redis = computed(() => overview.value?.redis || {})
const principles = computed(() => overview.value?.protocolPrinciples || {})
const totalLeadersSum = computed(() => (tidb.value.stores || []).reduce((s, x) => s + (x.leaderCount || 0), 0))
const tikvOptions = computed(() => (tidb.value.stores || []).map(s => ({
  value: s.container, label: `${s.container}（store ${s.storeId} · Leader ${s.leaderCount}）`
})))
const isDrillRunning = computed(() => !!(drillProgress.value && drillProgress.value.running))
const drillBusy = computed(() => isDrillRunning.value || !!runningType.value)
const elapsedSec = computed(() => {
  const st = drillProgress.value.startEpochMs
  return st ? Math.max(0, Math.round((Date.now() - st) / 1000)) : 0
})
const latestDrillEvent = computed(() => {
  const ev = drillProgress.value.recentEvents || []
  return ev.length ? ev[ev.length - 1] : (drillProgress.value.stage || '')
})
const aiSummary = computed(() => aiResult.value?.summaryMetrics || {})

const mongoMemberNames = computed(() => (mongo.value.members || []).map(m => m.name))

function phaseRows(sm) {
  if (!sm) return []
  return [
    { phase: '故障前预热', ...(sm.probeBefore || {}) },
    { phase: '故障持续窗口', ...(sm.probeDuring || {}) },
    { phase: '恢复后观察', ...(sm.probeAfter || {}) }
  ]
}
const tikvPhaseRows = computed(() => phaseRows(tikvResult.value?.summaryMetrics))
const mongoPhaseRows = computed(() => phaseRows(mongoResult.value?.summaryMetrics))

const mongoKeyTimeline = computed(() => {
  const raw = mongoDetail.value?.faultProcess?.electionTimeline || []
  const out = []
  let prevKey = ''
  for (const p of raw) {
    const k = JSON.stringify(p.nodeStates || {})
    if (k !== prevKey) { out.push(p); prevKey = k }
  }
  return out.slice(0, 25)
})

function shortVer(v) { return v ? String(v).split('-').slice(-1)[0] : '-' }
function fmtObj(o) { return o ? Object.entries(o).map(([k, v]) => `store ${k}: ${v}`).join(' · ') : '-' }
function pretty(o) { try { return JSON.stringify(o, null, 2) } catch (e) { return String(o) } }
function axisColor() { return getComputedStyle(document.documentElement).getPropertyValue('--text-sub-c').trim() || '#909399' }

function renderBar(refObj, key, categories, series) {
  if (!refObj.value) return
  if (!charts[key]) charts[key] = echarts.init(refObj.value)
  charts[key].setOption({
    tooltip: { trigger: 'axis' },
    legend: { top: 0, textStyle: { color: axisColor() } },
    grid: { left: 45, right: 20, top: 35, bottom: 32 },
    xAxis: { type: 'category', data: categories, axisLabel: { color: axisColor() } },
    yAxis: { type: 'value', axisLabel: { color: axisColor() } },
    series
  }, true)
}

function renderMonitorChart() {
  if (activeTab.value !== 'monitor') return
  const stores = tidb.value.stores || []
  renderBar(leaderChartRef, 'leader',
    stores.map(s => s.storeId + '(' + String(s.address).split(':')[0] + ')'),
    [
      { name: 'Leader 数', type: 'bar', itemStyle: { color: '#2ecc71' }, data: stores.map(s => s.leaderCount) },
      { name: 'Region 副本数', type: 'bar', itemStyle: { color: '#409eff' }, data: stores.map(s => s.regionCount) }
    ])
}

function renderResultCharts() {
  if (tikvResult.value && tikvChartRef.value && activeTab.value === 'drill') {
    const m = tikvResult.value.summaryMetrics || {}
    renderBar(tikvChartRef, 'tikvRate', ['故障前', '停机窗口', '恢复后'], [
      { name: '读写成功率(%)', type: 'bar', itemStyle: { color: '#2ecc71' }, data: [m.probeBefore?.successRatePct ?? 0, m.probeDuring?.successRatePct ?? 0, m.probeAfter?.successRatePct ?? 0] },
      { name: '确认丢失(行)', type: 'bar', itemStyle: { color: '#f56c6c' }, data: [0, m.acknowledgedLost ?? 0, 0] }
    ])
  }
  if (mongoResult.value && mongoChartRef.value && activeTab.value === 'drill') {
    const m = mongoResult.value.summaryMetrics || {}
    renderBar(mongoChartRef, 'mongoRate', ['故障前', '选举窗口', '恢复后'], [
      { name: 'w:majority 成功率(%)', type: 'bar', itemStyle: { color: '#409eff' }, data: [m.probeBefore?.successRatePct ?? 0, m.probeDuring?.successRatePct ?? 0, m.probeAfter?.successRatePct ?? 0] },
      { name: '失败写入(次)', type: 'bar', itemStyle: { color: '#f56c6c' }, data: [m.probeBefore?.fail ?? 0, m.probeDuring?.fail ?? 0, m.probeAfter?.fail ?? 0] }
    ])
  }
  if (aiResult.value && aiChartRef.value && activeTab.value === 'ai') {
    const m = aiSummary.value
    renderBar(aiChartRef, 'aiRate', ['故障前正常', '故障窗口'], [
      { name: '探测成功(次)', type: 'bar', itemStyle: { color: '#2ecc71' }, data: [m.probeBefore?.ok ?? 0, m.probeDuring?.ok ?? 0] },
      { name: '探测失败(次)', type: 'bar', itemStyle: { color: '#f56c6c' }, data: [m.probeBefore?.fail ?? 0, m.probeDuring?.fail ?? 0] }
    ])
  }
}

function resizeCharts() {
  Object.values(charts).forEach(c => { try { c.resize() } catch (e) {} })
}

async function loadOverview(manual = false) {
  if (manual) loadingOverview.value = true
  try {
    const r = await getDistOverviewApi()
    overview.value = r.data
    drillProgress.value = r.data.drillProgress || {}
    containers.value = r.data.containers || {}
    await nextTick()
    renderMonitorChart()
  } catch (e) {
    if (manual) ElMessage.error('刷新集群监控失败：' + (e.message || ''))
  } finally {
    loadingOverview.value = false
  }
}

async function refreshContainers() {
  try {
    const r = await getContainersApi()
    containers.value = r.data || {}
    ElMessage.success('已重新读取 10 个容器真实运行状态')
  } catch (e) { ElMessage.error('读取容器状态失败') }
}

async function pollProgress() {
  if (!isDrillRunning.value) return
  try {
    const r = await getDrillProgressApi()
    drillProgress.value = r.data || {}
  } catch (e) {}
}

async function loadAiPanel() {
  try {
    const [s, e] = await Promise.all([getAiDistStatusApi(), getAiEventsApi(60)])
    aiStatus.value = s.data
    aiEvents.value = e.data || { counters: {}, events: [] }
  } catch (e) { console.warn(e) }
}

async function doAiHealthCheck() {
  aiChecking.value = true
  try {
    await runAiHealthCheckApi()
    await loadAiPanel()
    ElMessage.success('AI 健康检查已完成，探测记录已写入 ai_call_event')
  } catch (e) {
    ElMessage.error('健康检查失败：' + (e.message || ''))
  } finally { aiChecking.value = false }
}

async function confirmDrill(title, tip) {
  try {
    await ElMessageBox.confirm(tip, title, { confirmButtonText: '确认开始真实演练', cancelButtonText: '取消', type: 'warning' })
    return true
  } catch (e) { return false }
}

async function afterDrillSuccess(resData, kind) {
  ElMessage.success(`实验完成并已跨库归档（TiDB #${resData.id} ↔ Mongo ${resData.mongoId}）`)
  const detailRes = await getExperimentDetailApi(resData.id)
  const detailObj = detailRes.data?.detail || null
  if (kind === 'tikv') { tikvResult.value = resData; tikvDetail.value = detailObj }
  if (kind === 'mongo') { mongoResult.value = resData; mongoDetail.value = detailObj }
  if (kind === 'ai') { aiResult.value = resData; aiDetail.value = detailObj }
  await nextTick()
  renderResultCharts()
  await Promise.all([loadOverview(), loadHistory()])
  if (kind === 'ai') await loadAiPanel()
}

async function startTikvDrill() {
  if (!(await confirmDrill('TiKV Raft 故障演练确认', '将真实停止所选 TiKV 容器并持续读写探针，到期后自动 docker start 恢复。确认执行？'))) return
  runningType.value = 'TIKV'
  startProgressPolling()
  try {
    const r = await runTikvDrillApi({ ...tikvForm })
    await afterDrillSuccess(r.data, 'tikv')
    tikvForm.confirm = false
  } catch (e) {
    ElMessage.error(e.message || 'TiKV 演练失败')
  } finally {
    runningType.value = ''
    await loadOverview()
  }
}

async function startMongoDrill() {
  if (!(await confirmDrill('MongoDB Primary 选举实验确认', '将真实 docker kill 当前 Primary 容器并观察 Secondary 选举，随后重启原主。预计持续约 60~80 秒，确认执行？'))) return
  runningType.value = 'MONGO'
  startProgressPolling()
  try {
    const r = await runMongoDrillApi({ ...mongoForm })
    await afterDrillSuccess(r.data, 'mongo')
    mongoForm.confirm = false
  } catch (e) {
    ElMessage.error(e.message || 'MongoDB 演练失败')
  } finally {
    runningType.value = ''
    await loadOverview()
  }
}

async function startAiDrill() {
  if (!(await confirmDrill('AI 降级实验确认', '将通过内置 OpenAI 兼容 HTTP 端点模拟 AI 故障，验证重试、超时检测、规则兜底与恢复。确认执行？'))) return
  runningType.value = 'AI'
  startProgressPolling()
  try {
    const r = await runAiDrillApi({ ...aiForm })
    await afterDrillSuccess(r.data, 'ai')
    aiForm.confirm = false
  } catch (e) {
    ElMessage.error(e.message || 'AI 降级实验失败')
  } finally {
    runningType.value = ''
    await loadOverview()
  }
}

function startProgressPolling() {
  if (progressTimer) clearInterval(progressTimer)
  progressTimer = setInterval(pollProgress, 2000)
}

async function loadHistory() {
  historyLoading.value = true
  try {
    const r = await getExperimentListApi(historyType.value || undefined, 50)
    historyList.value = r.data || []
  } catch (e) { console.warn(e) } finally { historyLoading.value = false }
}

async function openDetail(id) {
  try {
    const r = await getExperimentDetailApi(id)
    detailData.value = r.data
    detailVisible.value = true
  } catch (e) { ElMessage.error('加载跨库实验详情失败') }
}

function onTabChange(name) {
  nextTick(() => {
    renderMonitorChart()
    renderResultCharts()
    resizeCharts()
  })
}

onMounted(() => {
  loadOverview()
  loadAiPanel()
  loadHistory()
  mainTimer = setInterval(() => {
    if (autoRefresh.value && activeTab.value === 'monitor' && !drillBusy.value) loadOverview()
  }, 6000)
  window.addEventListener('resize', resizeCharts)
  window.addEventListener('skin-change', handleSkinChange)
})

function handleSkinChange() {
  Object.keys(charts).forEach(k => { if (charts[k]) { try { charts[k].dispose() } catch (e) {} delete charts[k] } })
  renderMonitorChart()
  renderResultCharts()
}

onBeforeUnmount(() => {
  if (mainTimer) clearInterval(mainTimer)
  if (progressTimer) clearInterval(progressTimer)
  window.removeEventListener('resize', resizeCharts)
  window.removeEventListener('skin-change', handleSkinChange)
  Object.values(charts).forEach(c => { try { c.dispose() } catch (e) {} })
})
</script>

<style scoped>
.dl-page { max-width: 1440px; margin: 0 auto; }
.dl-hero { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 14px; flex-wrap: wrap; }
.dl-hero h1 { margin: 0 0 6px; font-size: 22px; color: var(--text-strong); }
.dl-hero p { margin: 0; font-size: 13px; color: var(--text-sub-c); line-height: 1.6; max-width: 900px; }
.hero-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.mb14 { margin-bottom: 14px; }
.mt10 { margin-top: 10px; }
.mt8 { margin-top: 8px; }
.mt6 { margin-top: 6px; }
.mr6 { margin-right: 6px; }
.mr4 { margin-right: 4px; }

.running-banner { border: 1px solid rgba(230,162,60,.4); }
.running-sub { margin-left: 12px; font-size: 12px; font-weight: normal; }
.running-tail { margin-top: 6px; font-size: 12px; font-family: Consolas, monospace; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.kpi6 { display: grid; grid-template-columns: repeat(6, 1fr); gap: 10px; margin-bottom: 14px; }
.kpi { background: var(--card-bg-c); border: 1px solid var(--border-c); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px; }
.kpi span { font-size: 12px; color: var(--text-sub-c); }
.kpi b { font-size: 19px; color: var(--text-strong); }
.kpi small { font-size: 11px; color: var(--text-sub-c); }

.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.ch-row { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.chart-box { height: 270px; }
.chart-box.short { height: 210px; margin-top: 8px; }

.instance-line { margin-top: 10px; font-size: 12px; color: var(--text-sub-c); }
.inst-chip { display: inline-block; background: var(--subtle-bg-c, rgba(128,128,128,.08)); padding: 2px 8px; border-radius: 4px; margin: 2px 6px 2px 0; color: var(--text-strong); }
.kv-strip { font-size: 12.5px; color: var(--text-sub-c); line-height: 1.8; padding: 8px 10px; background: var(--subtle-bg-c, rgba(128,128,128,.06)); border-radius: 6px; margin-bottom: 8px; }
.kv-strip b { color: var(--text-strong); }
.sub-title { font-size: 13.5px; font-weight: 600; color: var(--text-strong); margin-bottom: 8px; }
.sub-tip { font-size: 12px; color: var(--text-sub-c); line-height: 1.6; }
.principle-box { font-size: 12.5px; }
.p-line { font-size: 12px; color: var(--text-sub-c); line-height: 1.7; margin: 0 0 6px; }
.mono-sm { font-family: Consolas, monospace; font-size: 11px; color: var(--text-strong); word-break: break-all; }

.ct-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 8px; }
.ct-item { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--text-strong); background: var(--subtle-bg-c, rgba(128,128,128,.06)); padding: 7px 10px; border-radius: 6px; }
.dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.dot.ok { background: #2ecc71; } .dot.bad { background: #f56c6c; } .dot.unk { background: #909399; }

.exp-card { align-self: start; }
.form-line { margin-bottom: 10px; display: flex; align-items: center; gap: 10px; font-size: 13px; color: var(--text-strong); }
.fl-label { min-width: 62px; color: var(--text-sub-c); font-size: 12.5px; flex-shrink: 0; }
.result-box { margin-top: 14px; border-top: 1px dashed var(--el-border-color); padding-top: 12px; }
.res-head { display: flex; align-items: center; gap: 8px; color: var(--text-strong); font-size: 13px; margin-bottom: 4px; }
.res-meta { margin: 0 0 6px; font-size: 12px; color: var(--text-sub-c); }
.res-p { font-size: 12.5px; color: var(--text-strong); line-height: 1.65; margin: 8px 0 0; }

.log-pre { background: #101820; color: #b9f6ca; padding: 10px 12px; border-radius: 6px; font-size: 11.5px; line-height: 1.55; max-height: 240px; overflow: auto; white-space: pre-wrap; word-break: break-all; margin: 6px 0 0; }
.log-pre.tall { max-height: 340px; }

.kpi5 { display: grid; grid-template-columns: repeat(5, 1fr); gap: 8px; }
.mini-k { text-align: center; padding: 8px 4px; border-radius: 6px; background: var(--subtle-bg-c, rgba(128,128,128,.07)); }
.mini-k span { display: block; font-size: 11px; color: var(--text-sub-c); margin-bottom: 3px; }
.mini-k b { font-size: 18px; color: var(--text-strong); }
.red { color: #f56c6c !important; } .orange { color: #e6a23c !important; } .blue { color: #409eff !important; } .green { color: #2ecc71 !important; }
.rule-list { margin: 0; padding-left: 18px; font-size: 12.5px; color: var(--text-strong); line-height: 1.9; }
.ha-line { font-size: 12px; color: var(--text-sub-c); margin: 8px 0 0; line-height: 1.6; }
.ml6 { margin-left: 6px; }

.dl-page :deep(.el-tabs__item) { color: var(--text-sub-c); }
.dl-page :deep(.el-tabs__item.is-active) { color: var(--el-color-primary); }
.dl-page :deep(.el-tabs__nav-wrap::after) { background-color: var(--border-c); }
.dl-page :deep(.el-collapse),
.dl-page :deep(.el-collapse-item__header),
.dl-page :deep(.el-collapse-item__wrap) {
  background-color: transparent;
  color: var(--text-strong);
  border-color: var(--border-c);
}
.dl-page :deep(.el-collapse-item__header) { font-size: 12.5px; color: var(--text-strong); }
.dl-page :deep(.el-collapse-item__content) { color: var(--text-sub-c); }
.dl-page :deep(.el-dialog), .el-dialog.dl-dialog { background: var(--card-bg-c); }

@media (max-width: 1200px) {
  .kpi6 { grid-template-columns: repeat(3, 1fr); }
  .ct-grid { grid-template-columns: repeat(3, 1fr); }
}
@media (max-width: 900px) {
  .grid-2 { grid-template-columns: 1fr; }
  .ct-grid { grid-template-columns: repeat(2, 1fr); }
}
</style>
