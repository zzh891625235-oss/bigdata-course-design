<template>
  <div class="ba-page">
    <div class="ba-header">
      <div>
        <h1>百万级学习行为分析中心</h1>
        <p class="sub">模拟事件与系统记录 · 有效时长仅合并同一学生同日课程学习及测验的重叠区间，跨午夜截断；不是实际出勤时长。公开数据见「数据分析」。</p>
      </div>
    </div>

    <!-- 筛选栏：全平台/指定学生 + 时间范围 + 行为类型 -->
    <el-card shadow="never" class="filter-card">
      <div class="filter-grid">
        <div class="fg-item">
          <span class="fg-label">统计范围</span>
          <el-radio-group v-model="filters.scopeMode" size="small" @change="handleScopeChange">
            <el-radio-button label="GLOBAL">全平台统计</el-radio-button>
            <el-radio-button label="USER">指定学生</el-radio-button>
          </el-radio-group>
          <template v-if="filters.scopeMode === 'USER'">
            <el-input v-model="filters.userId" size="small" placeholder="user_id 如 3" style="width: 118px" clearable @keyup.enter="loadAll" />
            <el-button size="small" text type="primary" @click="useHotUser">热点学生 3</el-button>
          </template>
        </div>
        <div class="fg-item">
          <span class="fg-label">时间范围</span>
          <el-date-picker
            v-model="dateRange"
            type="daterange"
            size="small"
            value-format="YYYY-MM-DD"
            range-separator="至"
            start-placeholder="开始日期"
            end-placeholder="结束日期"
            style="width: 248px"
            :shortcuts="dateShortcuts"
            clearable
          />
        </div>
        <div class="fg-item">
          <span class="fg-label">行为类型</span>
          <el-select v-model="filters.eventType" size="small" style="width: 195px" @change="loadAll">
            <el-option label="全部行为类型（7 种）" value="ALL" />
            <el-option v-for="t in EVENT_TYPES" :key="t.value" :label="t.label" :value="t.value" />
          </el-select>
        </div>
        <div class="fg-item"><span class="fg-label">课程编号</span><el-input-number v-model="filters.courseId" :min="1" :precision="0" size="small" placeholder="全部课程" :controls="false" /></div>
        <div class="fg-item fg-actions">
          <el-button type="primary" size="small" :loading="loading" @click="loadAll">查询统计</el-button>
          <el-button size="small" @click="resetFilters">重置筛选</el-button>
        </div>
      </div>
    </el-card>

    <div v-loading="loading" class="kpi-row">
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">学习行为事件总数</div>
        <div class="kpi-val">{{ fmtNum(summary.total_events) }}</div>
        <div class="kpi-foot">TiDB 事件表 · 按筛选范围</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">去重学习时长（估算）</div>
        <div class="kpi-val">{{ fmtHours(summary.effective_duration_sec) }}<small class="unit">h</small></div>
        <div class="kpi-foot">原始事件累计 {{ fmtHours(summary.total_duration_sec) }} h</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">平均单次事件时长</div>
        <div class="kpi-val">{{ summary.avg_duration_sec ?? 0 }}<small class="unit">s</small></div>
        <div class="kpi-foot">AVG(duration) 秒</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">日均日活跃用户 DAU</div>
        <div class="kpi-val">{{ fmtNum(dauSummary.avgDau) }}</div>
        <div class="kpi-foot">峰值 {{ fmtNum(dauSummary.peakDau) }}（{{ dauSummary.peakDauDate || '-' }}）</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">任务完成率</div>
        <div class="kpi-val">{{ summary.taskCompletionPct == null ? '—' : summary.taskCompletionPct + '%' }}</div>
        <div class="kpi-foot">{{ summary.taskDone }} / {{ summary.taskTotal }} · 不按事件类型过滤</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">计划完成事件占比</div>
        <div class="kpi-val">{{ summary.planCompleteRate ?? 0 }}<small class="unit">%</small></div>
        <div class="kpi-foot">完成事件数 / 筛选后事件总数</div>
      </el-card>
    </div>

    <div class="cost-bar" v-if="cost.totalBackendMs !== undefined">
      <template v-if="!cacheInfo.hit"><el-tag size="small" type="info">TiDB 汇总聚合 {{ cost.summaryQueryMs }} ms</el-tag>
      <el-tag size="small" type="info">DAU 去重统计 {{ cost.dauQueryMs }} ms</el-tag>
      <el-tag size="small" type="info">行为分布 {{ cost.typeQueryMs }} ms</el-tag>
      <el-tag size="small" type="info">用户排行 {{ cost.rankQueryMs }} ms</el-tag>
      <el-tag size="small" type="success">统计生成 {{ cost.totalBackendMs }} ms</el-tag></template>
      <el-tag v-if="cacheInfo.hit === true" size="small" type="success" effect="dark">Redis 缓存命中 · 查询 {{ cacheInfo.lookupMs ?? '-' }} ms（TTL 300s）</el-tag>
      <el-tag v-else-if="cacheInfo.hit === false" size="small" type="warning">TiDB 回源 · {{ cacheInfo.written ? '已写入 Redis' : '未写入缓存' }}</el-tag>
      <span class="cost-note">明细以有 Mongo 上下文的事件为准</span>
    </div>

    <div class="chart-grid" v-loading="loading">
      <el-card shadow="never" class="chart-card">
        <template #header><span>月度学习行为趋势</span></template>
        <div ref="trendRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>七种学习行为分布</span></template>
        <div ref="typeRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>日活跃用户数（DAU）走势</span></template>
        <div ref="dauRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>热门课程 Top10</span></template>
        <div ref="courseRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>用户活跃度排行 Top20（前 10 展示）</span></template>
        <div ref="rankRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>终端设备分布</span></template>
        <div ref="deviceRef" class="chart-box"></div>
      </el-card>
    </div>

    <!-- 热点 Key 倾斜分析 -->
    <el-card shadow="never" class="hot-card" v-loading="loading">
      <template #header>
        <div class="hot-head">
          <span>热点 Key 倾斜分析（热点用户 vs 普通均值）</span>
          <el-tag size="small" type="warning">热点数据特征验证</el-tag>
        </div>
      </template>
      <div v-if="hotspot.top5Users" class="hot-body">
        <div class="hot-stats">
          <div class="hs-box"><b>{{ hotspot.top5SharePct }}%</b><span>Top5 用户事件占比</span></div>
          <div class="hs-box"><b>{{ hotspot.top5CourseSharePct }}%</b><span>Top5 课程事件占比</span></div>
          <div class="hs-box"><b>{{ fmtNum(hotspot.top5AvgEvents) }}</b><span>Top5 用户人均事件数</span></div>
          <div class="hs-box"><b>{{ hotspot.avgEventsPerUser }}</b><span>全平台人均事件数</span></div>
          <div class="hs-box highlight"><b>{{ fmtNum(hotspot.hotToAvgRatio) }}x</b><span>热点人均放大倍数</span></div>
        </div>
        <el-alert type="warning" :closable="false" show-icon class="hot-alert"
          :title="hotspot.conclusion" />
        <el-table :data="hotspot.top5Users" size="small" stripe>
          <el-table-column label="排名" type="index" width="70" />
          <el-table-column prop="userId" label="热点用户 user_id" width="150" />
          <el-table-column prop="eventCnt" label="事件数量" width="130">
            <template #default="{ row }">{{ fmtNum(row.eventCnt) }}</template>
          </el-table-column>
          <el-table-column prop="sharePct" label="占当前统计总量比例" min-width="180">
            <template #default="{ row }">
              <el-progress :percentage="Math.min(100, row.sharePct)" :stroke-width="14" />
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-card>

    <el-card shadow="never" class="cross-card">
      <template #header>
        <div class="cross-head">
          <span>跨库上下文联合查询（MongoDB 复杂学习上下文 ↔ TiDB 结构化事件行）</span>
          <div class="cross-meta" v-if="ctxData">
            <el-tag size="small" type="success">跨库 eventId 一致 {{ ctxData.matchedCount }} / {{ ctxData.totalContexts }}</el-tag>
            <el-tag size="small" type="info">Mongo {{ ctxData.mongoQueryMs }} ms + TiDB {{ ctxData.tidbBatchQueryMs }} ms</el-tag>
            <el-tag size="small">样本偏移 skip={{ ctxData.skip }}</el-tag>
            <el-button size="small" text type="primary" @click="nextContextPage">换一批样本</el-button>
          </div>
        </div>
      </template>
      <el-table :data="ctxData?.items || []" size="small" stripe v-loading="ctxLoading">
        <el-table-column label="event_id" width="95">
          <template #default="{ row }">{{ row.tidb?.event_id ?? row.mongo?.eventId }}</template>
        </el-table-column>
        <el-table-column label="TiDB 事件类型" width="150">
          <template #default="{ row }"><el-tag size="small">{{ row.tidb?.event_type }}</el-tag></template>
        </el-table-column>
        <el-table-column label="用户 / 课程" width="115">
          <template #default="{ row }">{{ row.tidb?.user_id }} / {{ row.tidb?.course_id }}</template>
        </el-table-column>
        <el-table-column label="时长(秒)" width="85">
          <template #default="{ row }">{{ row.tidb?.duration }}</template>
        </el-table-column>
        <el-table-column label="设备" width="80">
          <template #default="{ row }">{{ row.tidb?.device_type }}</template>
        </el-table-column>
        <el-table-column label="Mongo sessionId" width="185" show-overflow-tooltip>
          <template #default="{ row }">{{ row.mongo?.sessionId }}</template>
        </el-table-column>
        <el-table-column label="Mongo 上下文与原始载荷预览" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ formatCtx(row.mongo) }}</template>
        </el-table-column>
        <el-table-column label="跨库核对" width="95" fixed="right">
          <template #default="{ row }">
            <el-tag size="small" :type="row.matched ? 'success' : 'danger'">{{ row.matched ? '一致' : '不一致' }}</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage } from 'element-plus'
import { getBehaviorOverviewApi, getBehaviorContextsApi } from '../api/analytics'

echarts.use([BarChart, LineChart, PieChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const EVENT_TYPES = [
  { value: 'COURSE_STUDY', label: 'COURSE_STUDY 课程学习' },
  { value: 'VIEW_COURSE', label: 'VIEW_COURSE 课程浏览' },
  { value: 'CHECK_IN', label: 'CHECK_IN 学习打卡' },
  { value: 'QUIZ_SUBMIT', label: 'QUIZ_SUBMIT 测验提交' },
  { value: 'PLAN_COMPLETE', label: 'PLAN_COMPLETE 计划完成' },
  { value: 'COURSE_FAVORITE', label: 'COURSE_FAVORITE 课程收藏' },
  { value: 'COMPETITION_VIEW', label: 'COMPETITION_VIEW 竞赛浏览' }
]
const TYPE_CN = {
  COURSE_STUDY: '课程学习', VIEW_COURSE: '课程浏览', CHECK_IN: '学习打卡',
  QUIZ_SUBMIT: '测验提交', PLAN_COMPLETE: '计划完成', COURSE_FAVORITE: '课程收藏', COMPETITION_VIEW: '竞赛浏览'
}

const filters = reactive({ scopeMode: 'GLOBAL', userId: '', eventType: 'ALL' })
const dateRange = ref(null)
const loading = ref(false)
const ctxLoading = ref(false)
const summary = ref({})
const dauSummary = ref({})
const hotspot = ref({})
const cost = ref({})
const cacheInfo = ref({ hit: null, lookupMs: null })
const ctxData = ref(null)

const trendRef = ref(null)
const typeRef = ref(null)
const dauRef = ref(null)
const courseRef = ref(null)
const rankRef = ref(null)
const deviceRef = ref(null)
let charts = []
let ctxSkip = 0
let lastDashData = null

const dateShortcuts = [
  { text: '2025 上半年', value: [new Date('2025-01-01'), new Date('2025-06-30')] },
  { text: '2025 下半年', value: [new Date('2025-07-01'), new Date('2025-12-31')] },
  { text: '2026 年以来', value: [new Date('2026-01-01'), new Date('2026-12-31')] }
]

function fmtNum(n) { return n == null || n === '' ? '-' : Number(n).toLocaleString() }
function fmtHours(sec) { return sec == null ? '-' : (Number(sec) / 3600).toFixed(1) }
function formatCtx(m) {
  if (!m) return ''
  const ctx = m.context ? JSON.stringify(m.context) : ''
  return `${ctx} ${m.payloadPreview || ''}`
}

function themeColors() {
  const cs = getComputedStyle(document.documentElement)
  return {
    sub: cs.getPropertyValue('--text-sub-c').trim() || '#888',
    text: cs.getPropertyValue('--text-strong').trim() || '#333',
    signal: cs.getPropertyValue('--signal').trim() || '#4CAF50'
  }
}

function currentUserId() {
  if (filters.scopeMode !== 'USER') return null
  const v = Number(filters.userId)
  return v > 0 ? v : null
}

function currentParams() {
  return {
    userId: currentUserId(), courseId: filters.courseId || null,
    startDate: dateRange.value?.[0] || null,
    endDate: dateRange.value?.[1] || null,
    eventType: filters.eventType
  }
}

async function handleScopeChange() {
  if (filters.scopeMode === 'USER' && !filters.userId) filters.userId = '3'
  await loadAll()
}
function useHotUser() {
  filters.scopeMode = 'USER'
  filters.userId = '3'
  loadAll()
}
function resetFilters() {
  filters.scopeMode = 'GLOBAL'
  filters.userId = ''
  filters.courseId = undefined
  filters.eventType = 'ALL'
  dateRange.value = null
  ctxSkip = 0
  loadAll()
}

async function loadAll() {
  if (filters.scopeMode === 'USER' && filters.userId && Number(filters.userId) <= 0) {
    ElMessage.warning('请输入有效的 user_id（正整数）')
    return
  }
  loading.value = true
  ctxSkip = 0
  try {
    const res = await getBehaviorOverviewApi(currentParams())
    const d = res.data || {}
    lastDashData = d
    summary.value = d.summary || {}
    dauSummary.value = d.dauSummary || {}
    hotspot.value = d.hotspot || {}
    cost.value = d.cost || {}
    cacheInfo.value = { hit: d.cacheHit ?? null, written: d.cacheWritten, lookupMs: d.cacheLookupMs ?? null }
    await nextTick()
    renderCharts(d)
  } catch (e) {
    ElMessage.error('行为聚合查询失败：' + (e?.response?.data?.message || e?.message || '请确认后端已启动'))
  } finally {
    loading.value = false
  }
  loadContexts(false)
}

async function loadContexts(advance = false) {
  ctxLoading.value = true
  try {
    if (advance) ctxSkip = (ctxSkip + 12) % 60000
    const res = await getBehaviorContextsApi(12, currentUserId(), ctxSkip, filters.eventType, currentParams())
    ctxData.value = res.data
  } catch (e) {
    // 表格加载失败不弹阻断错误
  } finally {
    ctxLoading.value = false
  }
}
function nextContextPage() { loadContexts(true) }

function renderCharts(d) {
  charts.forEach(c => c.dispose())
  charts = []
  if (!trendRef.value) return
  const tc = themeColors()
  const axisBase = {
    axisLabel: { color: tc.sub },
    axisLine: { lineStyle: { color: tc.sub } }
  }
  const legendBase = { textStyle: { color: tc.sub } }

  const trendChart = echarts.init(trendRef.value)
  trendChart.setOption({
    tooltip: { trigger: 'axis' },
    legend: { ...legendBase, top: 0 },
    grid: { left: 64, right: 24, top: 36, bottom: 40 },
    xAxis: { type: 'category', data: (d.monthlyTrend || []).map(x => x.month), ...axisBase },
    yAxis: [{ type: 'value', name: '次数', ...axisBase, splitLine: { lineStyle: { color: 'rgba(128,128,128,0.12)' } } }, { type: 'value', name: '小时', ...axisBase, splitLine: { show: false } }],
    series: [
      { name: '行为次数', type: 'line', smooth: true, areaStyle: { opacity: 0.15 }, itemStyle: { color: tc.signal }, data: (d.monthlyTrend || []).map(x => x.cnt) },
      { name: '学习时长(h)', type: 'line', yAxisIndex: 1, smooth: true, itemStyle: { color: '#42A5F5' }, data: (d.monthlyTrend || []).map(x => (Number(x.total_duration_sec || 0) / 3600).toFixed(0)) }
    ]
  })

  const typeChart = echarts.init(typeRef.value)
  typeChart.setOption({
    tooltip: { trigger: 'item', formatter: p => `${p.name}<br/>${p.value.toLocaleString()} 次 (${p.percent}%)` },
    legend: { ...legendBase, bottom: 0, type: 'scroll' },
    series: [{
      type: 'pie', radius: ['38%', '64%'], center: ['50%', '44%'], label: { show: false },
      data: (d.eventTypes || []).map(x => ({ name: `${TYPE_CN[x.event_type] || x.event_type} ${x.event_type}`, value: x.cnt }))
    }]
  })

  const dauChart = echarts.init(dauRef.value)
  const dauData = (d.dailyActive || []).map(x => x.dau)
  dauChart.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 58, right: 24, top: 36, bottom: 44 },
    xAxis: { type: 'category', data: (d.dailyActive || []).map(x => x.day), ...axisBase },
    yAxis: { type: 'value', name: 'DAU', ...axisBase, splitLine: { lineStyle: { color: 'rgba(128,128,128,0.12)' } } },
    dataZoom: dauData.length > 60 ? [{ type: 'inside' }] : [],
    series: [{
      name: '日活跃用户 DAU', type: 'line', smooth: true, showSymbol: false,
      areaStyle: { opacity: 0.18 }, itemStyle: { color: '#26A69A' }, data: dauData,
      markLine: d.dauSummary?.avgDau ? { data: [{ type: 'average', name: '日均 DAU' }], lineStyle: { color: '#F59E0B' } } : undefined
    }]
  })

  const hot = (d.topCourses || []).slice().reverse()
  const courseChart = echarts.init(courseRef.value)
  courseChart.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 112, right: 34, top: 16, bottom: 28 },
    xAxis: { type: 'value', ...axisBase },
    yAxis: { type: 'category', data: hot.map(x => x.course_name), axisLabel: { color: tc.sub, width: 98, overflow: 'truncate' }, axisLine: { lineStyle: { color: tc.sub } } },
    series: [{ type: 'bar', itemStyle: { color: '#42A5F5' }, data: hot.map(x => x.cnt) }]
  })

  const ranks = (d.userRank || []).slice(0, 10).reverse()
  const rankChart = echarts.init(rankRef.value)
  rankChart.setOption({
    tooltip: { trigger: 'axis', formatter: ps => `user_id=${ranks[ps[0].dataIndex]?.user_id}<br/>事件数：${ps[0].value}` },
    grid: { left: 70, right: 34, top: 16, bottom: 28 },
    xAxis: { type: 'value', ...axisBase },
    yAxis: { type: 'category', data: ranks.map(x => '用户 #' + x.user_id), ...axisBase },
    series: [{ type: 'bar', itemStyle: { color: '#7E57C2' }, data: ranks.map(x => x.event_cnt) }]
  })

  const deviceChart = echarts.init(deviceRef.value)
  deviceChart.setOption({
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    legend: { ...legendBase, bottom: 0 },
    series: [{ type: 'pie', radius: '58%', center: ['50%', '44%'], data: (d.devices || []).map(x => ({ name: x.device_type, value: x.cnt })) }]
  })
  charts = [trendChart, typeChart, dauChart, courseChart, rankChart, deviceChart]
}

function onSkinChange() {
  if (lastDashData) renderCharts(lastDashData)
}
function onResize() { charts.forEach(c => c.resize()) }
onMounted(() => {
  window.addEventListener('resize', onResize)
  window.addEventListener('skin-change', onSkinChange)
  loadAll()
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  window.removeEventListener('skin-change', onSkinChange)
  charts.forEach(c => c.dispose())
})
</script>

<style scoped>
.ba-page { max-width: 1320px; margin: 0 auto; padding-bottom: 30px; }
.ba-header { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: flex-end; gap: 12px; margin-bottom: 14px; }
.ba-header h1 { font-size: 22px; color: var(--text-strong); margin-bottom: 6px; }
.sub { color: var(--text-sub-c); font-size: 13px; margin: 0; }
.filter-card { margin-bottom: 14px; }
.filter-grid { display: flex; flex-wrap: wrap; align-items: center; gap: 14px 22px; }
.fg-item { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.fg-label { font-size: 13px; color: var(--text-sub-c); white-space: nowrap; }
.fg-actions { margin-left: auto; }
.kpi-row { display: grid; grid-template-columns: repeat(6, 1fr); gap: 12px; margin-bottom: 12px; }
.kpi-label { font-size: 12.5px; color: var(--text-sub-c); }
.kpi-val { font-size: 25px; font-weight: 700; margin: 6px 0; color: var(--text-strong); }
.unit { font-size: 13px; font-weight: 400; margin-left: 3px; color: var(--text-sub-c); }
.kpi-foot { font-size: 11.5px; color: var(--text-sub-c); opacity: .85; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.cost-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 16px; }
.cost-note { font-size: 12px; color: var(--text-sub-c); }
.chart-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-bottom: 16px; }
.chart-box { height: 290px; width: 100%; }
.hot-card { margin-bottom: 16px; }
.hot-head { display: flex; justify-content: space-between; align-items: center; }
.hot-stats { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; margin-bottom: 12px; }
.hs-box { background: var(--accent-soft, rgba(139,195,74,.08)); border-radius: 8px; padding: 12px 14px; display: flex; flex-direction: column; gap: 4px; }
.hs-box b { font-size: 21px; color: var(--text-strong); }
.hs-box span { font-size: 12px; color: var(--text-sub-c); }
.hs-box.highlight { border: 1px solid var(--signal); }
.hs-box.highlight b { color: var(--signal); }
.hot-alert { margin-bottom: 12px; }
.cross-head { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; }
.cross-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
@media (max-width: 1180px) {
  .kpi-row { grid-template-columns: repeat(3, 1fr); }
}
@media (max-width: 960px) {
  .kpi-row { grid-template-columns: 1fr 1fr; }
  .hot-stats { grid-template-columns: repeat(2, 1fr); }
  .chart-grid { grid-template-columns: 1fr; }
  .fg-actions { margin-left: 0; }
}
</style>
