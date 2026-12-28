<template>
  <div class="ba-page">
    <div class="ba-header">
      <div>
        <h1>海量学习行为分析（TiDB + MongoDB 跨库）</h1>
        <p class="sub">TiDB 聚合 learning_behavior_event 指标，MongoDB 回查 learning_event_context 原始会话上下文</p>
      </div>
      <div class="ba-controls">
        <el-radio-group v-model="scopeMode" size="small" @change="handleScopeChange">
          <el-radio-button label="GLOBAL">全平台</el-radio-button>
          <el-radio-button label="USER">指定学生</el-radio-button>
        </el-radio-group>
        <el-input v-if="scopeMode === 'USER'" v-model="inputUserId" size="small" placeholder="输入 user_id（如热点 3）"
          style="width: 170px" clearable @keyup.enter="loadAll" />
        <el-button v-if="scopeMode === 'USER'" size="small" type="primary" @click="loadAll">查询</el-button>
        <el-button v-if="scopeMode === 'USER'" size="small" text @click="useHotUser">热点用户示例</el-button>
      </div>
    </div>

    <div v-loading="loading" class="kpi-row">
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">学习行为事件总数</div>
        <div class="kpi-val">{{ fmtNum(summary.total_events) }}</div>
        <div class="kpi-foot">{{ summary.planCompleteRate ?? 0 }}% 为计划完成事件</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">累计学习时长（小时）</div>
        <div class="kpi-val">{{ fmtHours(summary.total_duration_sec) }}</div>
        <div class="kpi-foot">TiDB SUM(duration) 聚合</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">单次平均时长（秒）</div>
        <div class="kpi-val">{{ summary.avg_duration_sec ?? 0 }}</div>
        <div class="kpi-foot">覆盖 7 种行为事件类型</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">章节完成标记占比</div>
        <div class="kpi-val">{{ summary.completedFlagRate ?? 0 }}%</div>
        <div class="kpi-foot">基于 extra_data JSON 解析</div>
      </el-card>
    </div>

    <div class="cost-bar" v-if="cost.totalBackendMs !== undefined">
      <el-tag size="small" type="info">TiDB 汇总聚合 {{ cost.summaryQueryMs }} ms</el-tag>
      <el-tag size="small" type="info">后端接口总耗时 {{ cost.totalBackendMs }} ms</el-tag>
      <span class="cost-note">百万级行为表实时多维 GROUP BY 聚合</span>
    </div>

    <div class="chart-grid" v-loading="loading">
      <el-card shadow="never" class="chart-card">
        <template #header><span>月度活跃度趋势</span></template>
        <div ref="trendRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>7 种学习行为类型分布</span></template>
        <div ref="typeRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>热门课程 Top10（按事件数）</span></template>
        <div ref="courseRef" class="chart-box"></div>
      </el-card>
      <el-card shadow="never" class="chart-card">
        <template #header><span>终端设备分布</span></template>
        <div ref="deviceRef" class="chart-box"></div>
      </el-card>
    </div>

    <el-card shadow="never" class="cross-card">
      <template #header>
        <div class="cross-head">
          <span>跨库上下文联合查询（MongoDB 原始上下文 ↔ TiDB 事件行）</span>
          <div class="cross-meta" v-if="ctxData">
            <el-tag size="small" type="success">TiDB 精确匹配 {{ ctxData.matchedCount }} / {{ ctxData.totalContexts }} 条</el-tag>
            <el-tag size="small" type="info">回查耗时 {{ ctxData.costMs }} ms</el-tag>
            <el-button size="small" text type="primary" @click="loadContexts">换一批样本</el-button>
          </div>
        </div>
      </template>
      <el-table :data="ctxData?.items || []" size="small" stripe v-loading="ctxLoading">
        <el-table-column label="event_id" width="95">
          <template #default="{ row }">{{ row.tidb?.event_id ?? row.mongo?.eventId }}</template>
        </el-table-column>
        <el-table-column label="TiDB 事件类型" width="135">
          <template #default="{ row }"><el-tag size="small">{{ row.tidb?.event_type }}</el-tag></template>
        </el-table-column>
        <el-table-column label="用户 / 课程" width="125">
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
        <el-table-column label="Mongo 原始上下文与载荷预览" min-width="240" show-overflow-tooltip>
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
import { ref, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage } from 'element-plus'
import { getBehaviorOverviewApi, getBehaviorContextsApi } from '../api/analytics'

echarts.use([BarChart, LineChart, PieChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const scopeMode = ref('GLOBAL')
const inputUserId = ref('')
const loading = ref(false)
const ctxLoading = ref(false)
const summary = ref({})
const cost = ref({})
const ctxData = ref(null)

const trendRef = ref(null)
const typeRef = ref(null)
const courseRef = ref(null)
const deviceRef = ref(null)
let charts = []
let lastSeed = 0

function fmtNum(n) { return n == null ? '-' : Number(n).toLocaleString() }
function fmtHours(sec) { return sec == null ? '-' : (Number(sec) / 3600).toFixed(1) }
function formatCtx(m) {
  if (!m) return ''
  const ctx = m.context ? JSON.stringify(m.context) : ''
  return `${ctx} ${m.payloadPreview || ''}`
}

function currentUserId() {
  if (scopeMode.value !== 'USER') return null
  const v = Number(inputUserId.value)
  return v > 0 ? v : null
}

async function handleScopeChange() {
  if (scopeMode.value === 'USER' && !inputUserId.value) inputUserId.value = '3'
  await loadAll()
}
function useHotUser() {
  inputUserId.value = '3'
  loadAll()
}

async function loadAll() {
  loading.value = true
  try {
    const res = await getBehaviorOverviewApi(currentUserId())
    const d = res.data || {}
    summary.value = d.summary || {}
    cost.value = d.cost || {}
    await nextTick()
    renderCharts(d)
  } catch (e) {
    ElMessage.error('行为聚合查询失败：' + (e?.message || '请确认后端已启动'))
  } finally {
    loading.value = false
  }
  loadContexts()
}

async function loadContexts() {
  ctxLoading.value = true
  try {
    lastSeed = (lastSeed + 1000) % 50000
    const res = await getBehaviorContextsApi(12, currentUserId())
    ctxData.value = res.data
  } catch (e) {
    // 表格加载失败不弹阻断错误
  } finally {
    ctxLoading.value = false
  }
}

function renderCharts(d) {
  charts.forEach(c => c.dispose())
  charts = []
  if (!trendRef.value) return

  const trendChart = echarts.init(trendRef.value)
  trendChart.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 60, right: 20, top: 30, bottom: 40 },
    xAxis: { type: 'category', data: (d.monthlyTrend || []).map(x => x.month) },
    yAxis: { type: 'value' },
    series: [{ name: '事件次数', type: 'line', smooth: true, areaStyle: { opacity: 0.15 }, itemStyle: { color: '#4CAF50' }, data: (d.monthlyTrend || []).map(x => x.cnt) }]
  })

  const typeChart = echarts.init(typeRef.value)
  typeChart.setOption({
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    legend: { bottom: 0, type: 'scroll' },
    series: [{ type: 'pie', radius: ['38%', '65%'], center: ['50%', '44%'], label: { show: false }, data: (d.eventTypes || []).map(x => ({ name: x.event_type, value: x.cnt })) }]
  })

  const hot = (d.topCourses || []).slice().reverse()
  const courseChart = echarts.init(courseRef.value)
  courseChart.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 110, right: 30, top: 10, bottom: 25 },
    xAxis: { type: 'value' },
    yAxis: { type: 'category', data: hot.map(x => x.course_name), axisLabel: { width: 95, overflow: 'truncate' } },
    series: [{ type: 'bar', itemStyle: { color: '#42A5F5' }, data: hot.map(x => x.cnt) }]
  })

  const deviceChart = echarts.init(deviceRef.value)
  deviceChart.setOption({
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    legend: { bottom: 0 },
    series: [{ type: 'pie', radius: '60%', center: ['50%', '44%'], data: (d.devices || []).map(x => ({ name: x.device_type, value: x.cnt })) }]
  })
  charts = [trendChart, typeChart, courseChart, deviceChart]
}

function onResize() { charts.forEach(c => c.resize()) }
onMounted(() => {
  window.addEventListener('resize', onResize)
  loadAll()
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  charts.forEach(c => c.dispose())
})
</script>

<style scoped>
.ba-page { max-width: 1220px; margin: 0 auto; padding-bottom: 30px; }
.ba-header { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: flex-end; gap: 12px; margin-bottom: 18px; }
.ba-header h1 { font-size: 22px; color: var(--ink, #1f2937); margin-bottom: 6px; }
.sub { color: var(--mist, #6b7280); font-size: 13px; margin: 0; }
.ba-controls { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.kpi-row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px; margin-bottom: 12px; }
.kpi-label { font-size: 13px; color: var(--mist, #6b7280); }
.kpi-val { font-size: 28px; font-weight: 700; margin: 6px 0; color: var(--ink, #111827); }
.kpi-foot { font-size: 12px; color: var(--mist, #9ca3af); }
.cost-bar { display: flex; align-items: center; gap: 8px; margin-bottom: 16px; }
.cost-note { font-size: 12px; color: var(--mist, #9ca3af); }
.chart-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-bottom: 16px; }
.chart-box { height: 300px; width: 100%; }
.cross-head { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; }
.cross-meta { display: flex; align-items: center; gap: 8px; }
@media (max-width: 960px) {
  .kpi-row { grid-template-columns: 1fr 1fr; }
  .chart-grid { grid-template-columns: 1fr; }
}
</style>
