<template>
  <div class="cc-page">
    <div class="cc-hero">
      <div>
        <h1>Redis 缓存与热点数据优化中心</h1>
        <p>第三种数据库能力落地：基于真实 TiDB/MongoDB 数据源，使用 Redis String / Hash / Sorted Set / Set / List 五类数据结构实现热门课程缓存、学习统计缓存、学生画像缓存、学习时长排行榜与热点访问计数，并真实统计命中率与缓存前后耗时</p>
      </div>
      <div class="hero-actions">
        <el-button size="small" type="success" plain round :loading="busy.refresh" @click="doRefreshAll">回写全部业务缓存</el-button>
        <el-button size="small" :loading="loading" round @click="loadOverview()">刷新面板</el-button>
        <el-button size="small" type="warning" plain round @click="doClearAll">清空缓存（不删源数据）</el-button>
      </div>
    </div>

    <!-- Redis 连接状态（区分连接成功/失败，如实标注单节点无高可用） -->
    <el-alert v-if="!redisAvailable" type="error" :closable="false" show-icon class="mb14"
      title="Redis 连接失败（UNREACHABLE）：业务已自动降级为直接查询 TiDB/MongoDB；请检查 VM 上 zhitu-redis 容器与 REDIS_HOST/REDIS_PORT 环境变量" />
    <el-card v-else shadow="never" class="mb14 conn-card">
      <div class="conn-grid">
        <div><span>Redis 连接状态</span><b class="ok">CONNECTED</b><small>Redis {{ conn.redisVersion }} · {{ conn.redisMode }}</small></div>
        <div><span>地址 / 端口</span><b class="mono">{{ redisHostLabel }}</b><small>单节点，无副本/哨兵</small></div>
        <div><span>采用策略</span><b>内存缓存层</b><small>maxmemory {{ conn.maxMemoryHuman || '-' }} · {{ conn.maxMemoryPolicy || '-' }}</small></div>
        <div><span>当前内存</span><b>{{ conn.usedMemoryHuman || '-' }}</b><small>运行 {{ conn.uptimeInDays ?? '-' }} 天 · 客户端 {{ conn.connectedClients ?? '-' }}</small></div>
        <div><span>累计命令数</span><b>{{ conn.totalCommandsProcessed ?? '-' }}</b><small>即时 OPS {{ conn.instantaneousOpsPerSec ?? '-' }}</small></div>
        <div><span>高可用能力</span><b class="warn-text">未开启（如实标注）</b><small>数据可随时从 TiDB 重建</small></div>
      </div>
      <p class="ha-note">{{ conn.haNote }}</p>
    </el-card>

    <!-- KPI：命中统计 + Key 空间 -->
    <div class="kpi6">
      <div class="kpi"><span>缓存命中次数</span><b>{{ stats.hits ?? 0 }}</b><small>HIT（String/Hash/ZSet 全部命中）</small></div>
      <div class="kpi"><span>缓存未命中次数</span><b>{{ stats.misses ?? 0 }}</b><small>MISS → 回源 TiDB 并回写</small></div>
      <div class="kpi"><span>缓存命中率</span><b class="green">{{ stats.hitRatePct ?? 0 }}%</b><small>命中 / (命中 + 未命中)</small></div>
      <div class="kpi"><span>缓存平均读耗时</span><b>{{ stats.avgCacheReadMs ?? 0 }} ms</b><small>单次 Redis 读取实测</small></div>
      <div class="kpi"><span>当前缓存 Key 数</span><b>{{ keySpace.totalKeys ?? 0 }}</b><small>前缀扫描 zhitu:*</small></div>
      <div class="kpi"><span>TTL 配置</span><b>30s ~ 30min</b><small>全部缓存 key 均设置过期时间</small></div>
    </div>

    <el-tabs v-model="activeTab" class="dl-tabs">
      <!-- ================= 1. 热门课程与热点访问 ================= -->
      <el-tab-pane label="热门课程缓存与热点访问" name="hot">
        <div class="grid-2">
          <el-card shadow="never">
            <template #header>
              <div class="ch-row"><b>① 热门课程缓存（Redis String JSON + Set 集合）</b>
                <div>
                  <el-tag size="small" :type="hotMeta.cacheHit ? 'success' : 'warning'">{{ hotMeta.cacheHit ? '缓存命中 REDIS_CACHE' : '未命中 → TiDB 回源' }}</el-tag>
                  <el-button size="small" text type="primary" :loading="busy.hot" @click="loadHot(true)">强制回源刷新</el-button>
                </div>
              </div>
            </template>
            <div class="meta-line">Key：<code>zhitu:stats:hot_courses_top10</code> · TTL {{ hotMeta.ttlSeconds || 300 }}s · 读耗时 {{ hotMeta.cacheLookupMs ?? hotMeta.dbQueryMs ?? '-' }} ms · 数据结构 String(JSON) + Set zhitu:courses:hot</div>
            <el-table :data="hotCourses" size="small" border max-height="360">
              <el-table-column prop="courseId" label="课程ID" width="75" />
              <el-table-column prop="courseName" label="课程名" min-width="140" show-overflow-tooltip />
              <el-table-column label="行为次数">
                <template #default="{ row }">{{ fmtNum(row.eventCount ?? 0) }}</template>
              </el-table-column>
              <el-table-column label="累计时长(h)"><template #default="{ row }">{{ ((row.totalDurationSec || 0)/3600).toFixed(1) }}</template></el-table-column>
              <el-table-column label="热点访问计数（Redis INCR）" width="140">
                <template #default="{ row }"><b class="green">{{ row.hotAccessCount ?? 0 }}</b> <el-button size="small" text type="primary" @click="touchCourse(row)">+1 访问</el-button></template>
              </el-table-column>
            </el-table>
          </el-card>

          <el-card shadow="never">
            <template #header><b>② 热点课程访问计数与最近访问记录（String INCR + List）</b></template>
            <div class="sub-title">Redis 原始计数（真实读取 zhitu:hot:course:{id} 与 zhitu:recent:course_access）</div>
            <el-table :data="hotCounts" size="small" border>
              <el-table-column prop="key" label="计数器 Key" min-width="190" />
              <el-table-column prop="count" label="访问次数" width="95" />
              <el-table-column prop="ttl" label="TTL(秒)" width="85" />
            </el-table>
            <div class="sub-title mt10">最近访问 List（LPUSH 裁剪保留最近 50 条）</div>
            <div class="recent-box">
              <div v-for="(r, i) in recentAccess" :key="i" class="recent-line">{{ r }}</div>
              <el-empty v-if="!recentAccess.length" description="暂无访问记录，点击左边「+1 访问」写入" :image-size="48" />
            </div>
            <div class="sub-title mt10">Struct 结构使用一览</div>
            <div class="struct-grid">
              <span><b>String</b> 统计缓存 / 概览缓存 / 热点计数</span>
              <span><b>Hash</b> 学生画像 / 课程信息</span>
              <span><b>Sorted Set</b> 学习时长排行榜</span>
              <span><b>Set</b> 热门课程集合 / 标签</span>
              <span><b>List</b> 最近访问记录</span>
            </div>
          </el-card>
        </div>
      </el-tab-pane>

      <!-- ================= 2. 学生学习数据缓存 Hash ================= -->
      <el-tab-pane label="学生学习数据缓存（Hash）" name="profile">
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row"><b>③ 学生画像 Hash 缓存（zhitu:profile:hash:{userId}）</b>
              <div class="ctrl-inline">
                <el-input-number v-model="profileUserId" :min="1" size="small" />
                <el-button size="small" type="primary" :loading="busy.profile" @click="loadProfile">读取（命中缓存）</el-button>
                <el-button size="small" type="success" plain :loading="busy.profile" @click="warmProfile">写入/刷新 Hash 缓存</el-button>
              </div>
            </div>
          </template>
          <el-descriptions :column="4" border size="small">
            <el-descriptions-item label="返回来源"><el-tag :type="profileData.source === 'REDIS_CACHE' ? 'success' : 'warning'" size="small">{{ profileData.source || '-' }}</el-tag></el-descriptions-item>
            <el-descriptions-item label="缓存命中">{{ profileData.cacheHit ? '是（Redis Hash）' : '否（回源 TiDB）' }}</el-descriptions-item>
            <el-descriptions-item label="查询耗时">{{ profileData.cacheLookupMs ?? profileData.dbQueryMs ?? '-' }} ms</el-descriptions-item>
            <el-descriptions-item label="TTL">1800 秒</el-descriptions-item>
          </el-descriptions>
          <div v-if="profileData.fields && Object.keys(profileData.fields).length" class="hash-grid mt10">
            <div v-for="(v, k) in profileData.fields" :key="k" class="hash-item"><span>{{ k }}</span><b>{{ v }}</b></div>
          </div>
          <el-empty v-else description="Redis 中暂无该学生画像缓存，点击「写入/刷新 Hash 缓存」或再次读取将回源并回写" :image-size="60" />
        </el-card>
        <el-card shadow="never">
          <template #header><b>④ 课程信息 Hash 缓存预览（zhitu:course:hash:{courseId}）</b></template>
          <div class="course-hash-grid">
            <div v-for="p in courseHashes" :key="p.key" class="course-hash-card">
              <div class="ch-key">{{ p.key }}</div>
              <div v-for="(v, k) in p.fields" :key="k" class="ch-row-kv"><span>{{ k }}</span><b>{{ v }}</b></div>
            </div>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- ================= 3. 学习时长排行榜 ZSet ================= -->
      <el-tab-pane label="学习时长排行榜（ZSet）" name="rank">
        <el-card shadow="never">
          <template #header>
            <div class="ch-row"><b>⑤ 学习时长排行榜（Sorted Set：zhitu:rank:study_duration）</b>
              <div>
                <el-tag size="small" :type="rankMeta.cacheHit ? 'success' : 'warning'">{{ rankMeta.cacheHit ? 'ZREVRANGE 命中缓存' : '未命中 → TiDB 聚合' }}</el-tag>
                <el-button size="small" text type="primary" :loading="busy.rank" @click="loadRank(true)">强制重建 ZSet</el-button>
              </div>
            </div>
          </template>
          <div class="meta-line">来源：TiDB <code>learning_behavior_event</code> 100 万行按 user_id 聚合累计学习时长 · ZSet score = 累计秒数 · TTL {{ rankMeta.ttlSeconds || 120 }}s · 读耗时 {{ rankMeta.lookupMs ?? rankMeta.dbQueryMs ?? '-' }} ms · 成员数 {{ rankMeta.entryCount ?? durationRank.length }}</div>
          <el-table :data="durationRank" size="small" border max-height="460">
            <el-table-column prop="rank" label="排名" width="65" />
            <el-table-column prop="member" label="成员（ZSet member）" min-width="120" />
            <el-table-column label="累计时长(小时)">
              <template #default="{ row }"><b class="green">{{ row.totalDurationHours }}</b></template>
            </el-table-column>
            <el-table-column label="score（累计秒数）">
              <template #default="{ row }">{{ fmtNum(Math.round(row.score || 0)) }}</template>
            </el-table-column>
            <el-table-column prop="eventCount" label="行为事件数">
              <template #default="{ row }">{{ row.eventCount ? fmtNum(row.eventCount) : '-' }}</template>
            </el-table-column>
            <el-table-column label="时长条形对比">
              <template #default="{ row }">
                <div class="bar-track"><div class="bar-fill" :style="{ width: barWidth(row) + '%' }"></div></div>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>

      <!-- ================= 4. 缓存前后性能对比 ================= -->
      <el-tab-pane label="缓存命中率与前后性能对比" name="compare">
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row"><b>⑥ 直查 TiDB vs Redis 缓存命中 · 真实耗时对比</b>
              <div class="ctrl-inline">
                <span>对比轮次</span>
                <el-input-number v-model="compareRounds" :min="1" :max="10" size="small" />
                <el-button size="small" type="primary" :loading="busy.compare" @click="doCompare">执行对比</el-button>
                <el-button size="small" text @click="loadCompareCachePreview">查看行为统计缓存 key</el-button>
                <el-button size="small" type="warning" plain :loading="busy.evict" @click="doEvictBehavior">演示缓存失效（删行为统计 key）</el-button>
              </div>
            </div>
          </template>
          <div class="grid-2" v-if="compareData">
            <div>
              <div class="result-strip">
                <div><b>{{ compareData.directDbAvgMs }} ms</b><span>直查 TiDB 平均耗时</span></div>
                <div><b class="green">{{ compareData.cacheAvgMs }} ms</b><span>Redis 缓存命中平均耗时</span></div>
                <div><b class="green">{{ compareData.speedupRatio }}×</b><span>速度提升倍数（实测）</span></div>
              </div>
              <div class="sub-note">冷启动（首次未命中）：查 TiDB {{ compareData.coldDirectDbMs }} ms → 回写 Redis {{ compareData.coldCacheWriteMs }} ms；随后 {{ compareData.rounds }} 轮全部走缓存命中对比</div>
              <el-table :data="compareData.detail" size="small" border max-height="260" class="mt10">
                <el-table-column prop="round" label="轮次" width="65" />
                <el-table-column prop="path" label="路径" min-width="230" show-overflow-tooltip />
                <el-table-column prop="directDbMs" label="直查库(ms)" width="100" />
                <el-table-column prop="cachePathMs" label="缓存路径(ms)" width="105" />
                <el-table-column prop="hit" label="命中" width="65"><template #default="{ row }">{{ row.hit === undefined ? '-' : (row.hit ? '是' : '否') }}</template></el-table-column>
              </el-table>
              <p class="note">{{ compareData.note }}</p>
            </div>
            <div>
              <div ref="compareChartRef" class="chart-box"></div>
            </div>
          </div>
          <el-empty v-else description="点击右上角「执行对比」真实测量直接查库与缓存命中的耗时差异" :image-size="60" />
        </el-card>
        <el-card shadow="never">
          <template #header><b>行为统计缓存（String）实时状态</b></template>
          <div v-if="behaviorPreview" class="kv-strip">
            Key：<code>{{ behaviorPreview.key }}</code> · TTL {{ behaviorPreview.ttlSeconds }}s · 当前状态：{{ behaviorPreview.info?.exists ? ('已缓存（剩余 TTL ' + behaviorPreview.info.ttlSeconds + 's）') : '未缓存（下次访问行为分析页将回源写入）' }} · {{ behaviorPreview.description }}
          </div>
          <div class="kv-strip">
            行为分析页「/home/behavior」返回体现在包含 <code>cacheSource</code>（REDIS_CACHE / TIDB_DATABASE）、<code>cacheHit</code>、<code>cacheLookupMs</code>，页面成本栏会显示「Redis 缓存命中 · 查询 X ms」。操作：先点「演示缓存失效」，再打开行为分析页两次即可观察 未命中回源 → 命中缓存 的完整过程。
          </div>
        </el-card>
      </el-tab-pane>

      <!-- ================= 5. Key 空间、TTL 与清理 ================= -->
      <el-tab-pane label="Key 空间 / TTL / 缓存清理" name="space">
        <el-card shadow="never" class="mb14">
          <template #header>
            <div class="ch-row"><b>⑦ Redis Key 空间（前缀 zhitu:*）与 TTL 机制</b>
              <el-button size="small" text type="primary" :loading="loading" @click="loadOverview()">立即刷新</el-button>
            </div>
          </template>
          <div class="ttl-line">
            <el-tag v-for="(v, k) in ttlConfig" :key="k" size="small" type="info" class="mr4">{{ k }}：{{ v }}s</el-tag>
          </div>
          <el-table :data="keySpace.keys || []" size="small" border max-height="380" class="mt10">
            <el-table-column prop="key" label="Key" min-width="330" />
            <el-table-column prop="type" label="数据类型" width="120" />
            <el-table-column label="TTL(秒)" width="120">
              <template #default="{ row }">{{ row.ttlSeconds === -1 ? '永不过期（仅metrics）' : row.ttlSeconds }}</template>
            </el-table-column>
          </el-table>
        </el-card>
        <el-card shadow="never">
          <template #header><b>⑧ 缓存清理与刷新</b></template>
          <div class="op-row">
            <el-button type="primary" :loading="busy.refresh" @click="doRefreshAll">回写全部业务缓存（热门课程 / 排行榜 / 画像 / 课程）</el-button>
            <el-button v-if="isAdmin" type="warning" plain :loading="busy.clear" @click="doClearAll">清空 zhitu:* 业务缓存</el-button>
            <el-button v-if="isAdmin" :loading="busy.resetStats" @click="doResetStats">重置命中率统计</el-button>
            <span v-if="!isAdmin" class="note">缓存清理和统计重置仅管理员可执行。</span>
          </div>
          <p class="note">缓存清理只删除 Redis 中的 zhitu:* 业务缓存 key（含命中统计），不会改动 TiDB / MongoDB 源数据；下次业务请求会自动回源并重新写入缓存，因此缓存层不属于核心原始数据的唯一存储位置。</p>
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, nextTick, onUnmounted } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '../stores/user'
import {
  getCacheOverviewApi, getHotCoursesApi, touchHotCourseApi, getProfileCacheApi, warmProfileCacheApi,
  getDurationRankCacheApi, getBehaviorPreviewCacheApi, getCacheCompareApi, evictBehaviorCacheApi,
  clearCacheApi, refreshCacheApi, resetCacheStatsApi
} from '../api/cacheCenter'

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const userStore = useUserStore()
const isAdmin = computed(() => (userStore.userInfo?.role || localStorage.getItem('role')) === 'ADMIN')
const activeTab = ref('hot')
const loading = ref(false)
const busy = reactive({ refresh: false, clear: false, resetStats: false, hot: false, profile: false, rank: false, compare: false, evict: false })

const redisAvailable = ref(false)
const conn = ref({})
const stats = ref({})
const keySpace = ref({})
const ttlConfig = ref({})
const hotCourses = ref([])
const hotMeta = ref({})
const hotCounts = ref([])
const recentAccess = ref([])
const durationRank = ref([])
const rankMeta = ref({})
const profileUserId = ref(null)
const profileData = ref({})
const courseHashes = ref([])
const compareRounds = ref(3)
const compareData = ref(null)
const behaviorPreview = ref(null)

const compareChartRef = ref(null)
let compareChart = null
let resizeHandler = null

const redisHostLabel = computed(() => {
  const c = conn.value || {}
  return (c.host ? c.host + ':' + c.port : '-')
})

function fmtNum(n) { return n == null ? '-' : Number(n).toLocaleString() }
function barWidth(row) {
  const arr = durationRank.value || []
  const max = Math.max(...arr.map(x => Number(x.score) || 0), 1)
  return Math.max(2, Math.round((Number(row.score) || 0) * 100 / max))
}
function themeText() {
  const cs = getComputedStyle(document.documentElement)
  return cs.getPropertyValue('--text-sub-c').trim() || '#888'
}

function renderCompareChart() {
  if (!compareChartRef.value || !compareData.value) return
  if (compareChart) { compareChart.dispose(); compareChart = null }
  compareChart = echarts.init(compareChartRef.value)
  const rows = (compareData.value.detail || []).filter(r => r.path !== 'COLD_MISS_QUERY_TIDB_THEN_WRITE_REDIS')
  compareChart.setOption({
    textStyle: { color: themeText() },
    tooltip: { trigger: 'axis' },
    legend: { data: ['直查 TiDB (ms)', 'Redis 缓存命中 (ms)'], top: 0 },
    grid: { left: 70, right: 30, top: 45, bottom: 35 },
    xAxis: { type: 'category', data: rows.map(r => '第' + r.round + '轮') },
    yAxis: { type: 'value', name: 'ms' },
    series: [
      { name: '直查 TiDB (ms)', type: 'bar', itemStyle: { color: '#FF9800' }, data: rows.map(r => Number(r.directDbMs) || 0) },
      { name: 'Redis 缓存命中 (ms)', type: 'bar', itemStyle: { color: '#4CAF50' }, data: rows.map(r => Number(r.cachePathMs) || 0) }
    ]
  })
}

async function loadOverview(refresh = false) {
  loading.value = true
  try {
    const r = await getCacheOverviewApi(refresh)
    const d = r.data || {}
    redisAvailable.value = !!d.redisAvailable
    conn.value = d.connection || {}
    stats.value = d.stats || {}
    keySpace.value = d.keySpace || {}
    ttlConfig.value = d.ttlConfig || {}
    hotCourses.value = Array.isArray(d.hotCourses) ? d.hotCourses : ((d.hotCourses && d.hotCourses.value) || [])
    hotMeta.value = d.hotCoursesMeta || {}
    durationRank.value = Array.isArray(d.durationRank) ? d.durationRank : ((d.durationRank && d.durationRank.value) || [])
    rankMeta.value = d.durationRankMeta || {}
    const previews = (d.courseHashPreview && d.courseHashPreview.previews) || []
    courseHashes.value = previews
    const ph = d.profileHashPreview || {}
    if (ph.preview && Object.keys(ph.preview).length) {
      profileData.value = { source: 'REDIS_CACHE', cacheHit: true, fields: ph.preview }
    }
    await loadHotCounts()
  } catch (e) {
    ctxError(e)
  } finally { loading.value = false }
}

async function loadHotCounts() {
  try {
    const top = (hotCourses.value || []).slice(0, 6)
    const newCounts = []
    for (const row of top) {
      if (!row.courseId) continue
      newCounts.push({ key: 'zhitu:hot:course:' + row.courseId, count: row.hotAccessCount ?? 0, ttl: '≤3600' })
    }
    hotCounts.value = newCounts
  } catch (e) { hotCounts.value = [] }
}

async function loadHot(force = false) {
  busy.hot = true
  try {
    const r = await getHotCoursesApi(force)
    const d = r.data || {}
    hotMeta.value = d
    hotCourses.value = Array.isArray(d.value) ? d.value : (d.value || [])
    await loadHotCounts()
    if (d.cacheHit) ElMessage.success('热门课程来自 Redis 缓存')
    else if (d.cacheWritten) ElMessage.success(force ? '已强制回源刷新热门课程缓存' : '未命中，已回源 TiDB 并回写缓存')
    else ElMessage.warning('已回源 TiDB，但 Redis 未确认写入')
    await refreshStatsOnly()
  } catch (e) { ctxError(e) } finally { busy.hot = false }
}

async function touchCourse(row) {
  try {
    const r = await touchHotCourseApi(row.courseId, row.courseName)
    row.hotAccessCount = r.data?.hotAccessCount ?? ((row.hotAccessCount || 0) + 1)
    await loadHotCounts()
    await refreshStatsOnly()
  } catch (e) { ctxError(e) }
}

async function loadProfile() {
  busy.profile = true
  try {
    const r = await getProfileCacheApi(profileUserId.value)
    profileData.value = r.data || {}
    if (profileData.value.cacheHit) ElMessage.success('画像来自 Redis Hash 缓存')
    else if (profileData.value.cacheWritten) ElMessage.success('画像未命中，已回源 TiDB 并回写 Hash')
    else ElMessage.warning('已回源查询，但 Redis 未确认写入')
    await refreshStatsOnly()
  } catch (e) { ctxError(e) } finally { busy.profile = false }
}

async function warmProfile() {
  busy.profile = true
  try {
    const r = await warmProfileCacheApi(profileUserId.value)
    profileData.value = r.data || {}
    if (r.data?.cacheWritten) ElMessage.success('已按 TiDB/MongoDB 真实数据写入学生画像 Hash 缓存')
    else ElMessage.warning('已查询真实数据，但 Redis 未确认写入，请检查连接或学生画像')
    await loadOverview()
  } catch (e) { ctxError(e) } finally { busy.profile = false }
}

async function loadRank(refresh = false) {
  busy.rank = true
  try {
    const r = await getDurationRankCacheApi(refresh)
    const d = r.data || {}
    rankMeta.value = d
    durationRank.value = d.value || d.rank || []
    if (d.cacheHit) ElMessage.success('排行榜来自 Redis ZSet 缓存')
    else if (d.cacheWritten) ElMessage.success('排行榜未命中，已由 TiDB 真实聚合后写入 ZSet')
    else ElMessage.warning('排行榜已回源 TiDB，但 Redis 未确认写入')
    await refreshStatsOnly()
  } catch (e) { ctxError(e) } finally { busy.rank = false }
}

async function doCompare() {
  busy.compare = true
  try {
    const r = await getCacheCompareApi(compareRounds.value)
    compareData.value = r.data || null
    await refreshStatsOnly()
    await nextTick()
    renderCompareChart()
  } catch (e) { ctxError(e) } finally { busy.compare = false }
}

async function loadCompareCachePreview() {
  try {
    const r = await getBehaviorPreviewCacheApi(null)
    behaviorPreview.value = r.data || null
  } catch (e) { ctxError(e) }
}

async function doEvictBehavior() {
  busy.evict = true
  try {
    const r = await evictBehaviorCacheApi(null)
    ElMessage.success('已删除行为统计缓存 key 共 ' + (r.data?.deletedKeys ?? 0) + ' 个')
    await loadCompareCachePreview()
  } catch (e) { ctxError(e) } finally { busy.evict = false }
}

async function doRefreshAll() {
  busy.refresh = true
  try {
    const r = await refreshCacheApi()
    ElMessage.success('已回写全部业务缓存（' + (r.data?.totalMs ?? '-') + ' ms）')
    await loadOverview()
  } catch (e) { ctxError(e) } finally { busy.refresh = false }
}

async function doClearAll() {
  try {
    await ElMessageBox.confirm('确认清空 Redis 中 zhitu:* 业务缓存？不会删除 TiDB/MongoDB 中的任何业务数据，下次访问会自动回源重建。', '缓存清理确认', { type: 'warning' })
  } catch { return }
  busy.clear = true
  try {
    const r = await clearCacheApi()
    ElMessage.success('已清空缓存：清理前 ' + (r.data?.beforeKeys ?? 0) + ' 个 key，清理后 ' + (r.data?.afterKeys ?? 0) + ' 个')
    compareData.value = null
    profileData.value = {}
    await loadOverview()
  } catch (e) { ctxError(e) } finally { busy.clear = false }
}

async function doResetStats() {
  busy.resetStats = true
  try {
    const r = await resetCacheStatsApi()
    stats.value = r.data || {}
    ElMessage.success('命中率统计已重置')
  } catch (e) { ctxError(e) } finally { busy.resetStats = false }
}

async function refreshStatsOnly() {
  try { const o = (await getCacheOverviewApi(false)).data || {}; stats.value = o.stats || stats.value } catch (e) {}
}

function ctxError(e) {
  ElMessage.error('操作失败：' + (e?.response?.data?.message || e?.message || '请检查后端与 Redis 连接'))
}

onMounted(async () => {
  if (!userStore.userInfo) await userStore.fetchUserInfo()
  profileUserId.value = Number(userStore.userInfo?.id) || null
  await loadOverview()
  if (profileUserId.value) await loadProfile()
  await loadCompareCachePreview()
  resizeHandler = () => { if (compareChart) compareChart.resize() }
  window.addEventListener('resize', resizeHandler)
  window.addEventListener('skin-change', resizeHandler)
})
onUnmounted(() => {
  window.removeEventListener('resize', resizeHandler)
  window.removeEventListener('skin-change', resizeHandler)
  if (compareChart) { compareChart.dispose(); compareChart = null }
})
</script>

<style scoped>
.cc-page { max-width: 1440px; margin: 0 auto; }
.cc-hero { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; margin-bottom: 14px; flex-wrap: wrap; }
.cc-hero h1 { margin: 0 0 6px; font-size: 22px; color: var(--text-strong); }
.cc-hero p { margin: 0; font-size: 13px; color: var(--text-sub-c); line-height: 1.6; max-width: 940px; }
.hero-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.mb14 { margin-bottom: 14px; }
.mt10 { margin-top: 10px; }
.mr4 { margin-right: 4px; }
.conn-card :deep(.el-card__body) { padding: 14px 18px; }
.conn-grid { display: grid; grid-template-columns: repeat(6, 1fr); gap: 10px; }
.conn-grid > div { background: var(--subtle-bg-c); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px; }
.conn-grid span { font-size: 12px; color: var(--text-sub-c); }
.conn-grid b { font-size: 16px; color: var(--text-strong); }
.conn-grid small { font-size: 11px; color: var(--text-sub-c); }
.conn-grid b.ok { color: #2ecc71; }
.conn-grid b.warn-text { color: #e6a23c; font-size: 14px; }
.ha-note { margin: 10px 0 0; font-size: 12px; color: var(--text-sub-c); line-height: 1.6; }
.kpi6 { display: grid; grid-template-columns: repeat(6, 1fr); gap: 10px; margin-bottom: 14px; }
.kpi { background: var(--card-bg-c); border: 1px solid var(--border-c); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px; }
.kpi span { font-size: 12px; color: var(--text-sub-c); }
.kpi b { font-size: 19px; color: var(--text-strong); }
.kpi b.green { color: #2ecc71; }
.kpi small { font-size: 11px; color: var(--text-sub-c); }
.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.ch-row { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.ctrl-inline { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--text-sub-c); }
.meta-line { font-size: 12px; color: var(--text-sub-c); margin-bottom: 8px; line-height: 1.6; }
.meta-line code { color: var(--text-strong); }
.sub-title { font-size: 13px; font-weight: 600; color: var(--text-strong); margin-bottom: 6px; }
.sub-note { font-size: 12px; color: var(--text-sub-c); margin-top: 6px; line-height: 1.6; }
.note { font-size: 12px; color: var(--text-sub-c); line-height: 1.65; margin: 8px 0 0; }
.kv-strip { font-size: 12.5px; color: var(--text-sub-c); line-height: 1.75; padding: 8px 10px; background: var(--subtle-bg-c); border-radius: 6px; margin-bottom: 8px; word-break: break-all; }
.kv-strip code { color: var(--text-strong); }
.green { color: #2ecc71; }
.mono { font-family: Consolas, monospace; font-size: 13px; }
.recent-box { max-height: 210px; overflow: auto; background: var(--subtle-bg-c); border-radius: 6px; padding: 8px 10px; }
.recent-line { font-size: 11.5px; color: var(--text-sub-c); line-height: 1.7; font-family: Consolas, monospace; }
.struct-grid { display: flex; flex-wrap: wrap; gap: 6px; }
.struct-grid span { font-size: 11.5px; padding: 4px 8px; border-radius: 5px; background: var(--subtle-bg-c); color: var(--text-sub-c); }
.struct-grid b { color: var(--text-strong); }
.hash-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; }
.hash-item { background: var(--subtle-bg-c); border-radius: 6px; padding: 8px 10px; display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.hash-item span { font-size: 11px; color: var(--text-sub-c); }
.hash-item b { font-size: 13px; color: var(--text-strong); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.course-hash-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; }
.course-hash-card { background: var(--subtle-bg-c); border-radius: 8px; padding: 10px 12px; }
.ch-key { font-family: Consolas, monospace; font-size: 12px; color: var(--text-strong); margin-bottom: 6px; }
.ch-row-kv { display: flex; justify-content: space-between; font-size: 12px; color: var(--text-sub-c); padding: 2px 0; gap: 8px; }
.ch-row-kv b { color: var(--text-strong); font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.bar-track { height: 8px; width: 100%; background: var(--subtle-bg-c); border-radius: 4px; overflow: hidden; }
.bar-fill { height: 100%; border-radius: 4px; background: linear-gradient(90deg, #2ecc71, #a5d6a7); }
.result-strip { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; }
.result-strip > div { background: var(--subtle-bg-c); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px; }
.result-strip b { font-size: 20px; color: var(--text-strong); }
.result-strip b.green { color: #2ecc71; }
.result-strip span { font-size: 11.5px; color: var(--text-sub-c); }
.chart-box { height: 300px; width: 100%; }
.ttl-line { display: flex; flex-wrap: wrap; gap: 6px; }
.op-row { display: flex; flex-wrap: wrap; gap: 10px; }
.dl-tabs :deep(.el-tabs__item) { color: var(--text-sub-c); }
.dl-tabs :deep(.el-tabs__item.is-active) { color: var(--el-color-primary); }
.dl-tabs :deep(.el-tabs__nav-wrap::after) { background-color: var(--border-c); }
@media (max-width: 1200px) {
  .conn-grid { grid-template-columns: repeat(3, 1fr); }
  .kpi6 { grid-template-columns: repeat(3, 1fr); }
  .hash-grid { grid-template-columns: repeat(2, 1fr); }
  .course-hash-grid { grid-template-columns: 1fr; }
}
@media (max-width: 900px) {
  .grid-2 { grid-template-columns: 1fr; }
}
</style>
