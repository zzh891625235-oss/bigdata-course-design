<template>
  <div class="oa-page">
    <div class="oa-header">
      <div>
        <h1>OULAD 学习行为大数据分析中心</h1>
        <p class="sub">真实公开数据：英国开放大学 OULAD · TiDB 千万级点击明细 × 资源维表 × 学籍学业结局维表联合分析</p>
      </div>
      <div class="oa-filters">
        <el-select v-model="codeModule" placeholder="全部课程模块" size="small" clearable style="width: 150px" @change="handleFilterChange">
          <el-option v-for="m in moduleOptions" :key="m" :label="'模块 ' + m" :value="m" />
        </el-select>
        <el-select v-model="codePresentation" placeholder="全部开课期次" size="small" clearable style="width: 140px" @change="handleFilterChange">
          <el-option v-for="p in presentationOptions" :key="p" :label="p" :value="p" />
        </el-select>
        <el-button size="small" type="primary" :loading="loading" @click="loadDashboard(false)">执行分析</el-button>
        <el-button size="small" plain :loading="loading" title="绕过缓存，强制重新向 TiDB 提交 SQL 聚合" @click="loadDashboard(true)">实时重算</el-button>
      </div>
    </div>

    <div class="status-bar" v-if="dashboard">
      <el-tag size="small" type="primary">筛选范围：{{ scopeLabel }}</el-tag>
      <el-tag v-if="cost.cacheHit" size="small" type="success">缓存命中 · 接口耗时 {{ cost.totalBackendMs }} ms</el-tag>
      <el-tag v-else size="small" type="warning">TiDB 并行 OLAP 计算 {{ cost.parallelWallMs }} ms · 总耗时 {{ cost.totalBackendMs }} ms</el-tag>
      <span class="status-note">点击「课程热力图」色块可直接联动筛选下方全部分析</span>
      <router-link to="/home/behavior" style="font-size:12px;color:var(--el-color-primary);text-decoration:none">TiDB 百万级 7 类行为统计与热点 Key 倾斜分析 →</router-link>
    </div>

    <!-- KPI 指标 -->
    <div class="kpi-row" v-loading="loading">
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">累计真实点击量（sum_click）</div>
        <div class="kpi-val blue">{{ fmtNum(kpi.totalClicks) }}</div>
        <div class="kpi-foot">学生×天×资源点击总和</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">行为日志记录数</div>
        <div class="kpi-val">{{ fmtNum(kpi.rowCount) }}</div>
        <div class="kpi-foot">learning_behavior_log 行数</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">覆盖去重学生数</div>
        <div class="kpi-val">{{ fmtNum(kpi.distinctStudents) }}</div>
        <div class="kpi-foot">COUNT DISTINCT student_id</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">覆盖学习资源数</div>
        <div class="kpi-val">{{ fmtNum(kpi.distinctSites) }}</div>
        <div class="kpi-foot">官方维表共 6,364 个资源</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">生均累计点击量</div>
        <div class="kpi-val blue">{{ fmtNum(kpi.avgClicksPerStudent) }}</div>
        <div class="kpi-foot">人均学习交互强度</div>
      </el-card>
      <el-card shadow="never" class="kpi-card">
        <div class="kpi-label">零点击选课关系占比</div>
        <div class="kpi-val warn">{{ kpi.zeroClickPairPct ?? 0 }}%</div>
        <div class="kpi-foot">选课 {{ fmtNum(kpi.enrolledPairs) }} 人次中 {{ fmtNum(kpi.zeroClickPairs) }} 无点击</div>
      </el-card>
    </div>

    <!-- 智能结论 -->
    <el-card shadow="never" class="insight-card" v-if="insights.length">
      <template #header>
        <div class="card-head">
          <span>数据分析结论摘要（由当前查询结果实时计算生成）</span>
          <el-tag size="small" effect="plain">汇报可直接引用</el-tag>
        </div>
      </template>
      <div class="insight-list">
        <div v-for="(text, idx) in insights" :key="idx" class="insight-item">
          <span class="insight-no">{{ idx + 1 }}</span>
          <span class="insight-text">{{ text }}</span>
        </div>
      </div>
    </el-card>

    <!-- 第一排：热力图 + 模块对比 -->
    <div class="grid-2">
      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>课程模块 × 开课期次 点击量热力图（全量 22 个期次）</span>
            <span class="hint">单位：次 · 点击色块下钻</span>
          </div>
        </template>
        <div ref="heatRef" class="chart-box chart-lg"></div>
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>七大课程模块总点击量与生均点击对比</span>
            <span class="hint">左轴：总点击量 · 右轴：生均点击</span>
          </div>
        </template>
        <div ref="moduleRef" class="chart-box chart-lg"></div>
      </el-card>
    </div>

    <!-- 第二排：节律 + 资源类型 -->
    <div class="grid-2">
      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>学期学习节律曲线（相对开课第 N 天）</span>
            <el-tag size="small" type="info" effect="plain">开课前预习占比 {{ rhythm.preCourseClicksPct ?? 0 }}%</el-tag>
          </div>
        </template>
        <div ref="dailyRef" class="chart-box chart-md"></div>
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>学习资源活动类型点击排行（关联 vle 维表）</span>
            <span class="hint">显示 Top 12 类型</span>
          </div>
        </template>
        <div ref="actRef" class="chart-box chart-md"></div>
      </el-card>
    </div>

    <!-- 第三排：学生二八分层 + 学业结局关联 -->
    <div class="grid-2">
      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>学生活跃度分层：人数占比 vs 点击量贡献</span>
            <span class="hint">验证热点倾斜与长尾效应</span>
          </div>
        </template>
        <div ref="tierRef" class="chart-box chart-md"></div>
        <div class="pareto-row" v-if="paretoItems.length">
          <div v-for="p in paretoItems" :key="p.label" class="pareto-chip">
            <span class="p-label">{{ p.label }} 学生贡献</span>
            <span class="p-val">{{ p.clickSharePct }}%</span>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="chart-card">
        <template #header>
          <div class="card-head">
            <span>学业结局与学习行为投入关联（关联学籍维表）</span>
            <span class="hint">均值计入零点击选课学生</span>
          </div>
        </template>
        <div ref="outcomeRef" class="chart-box chart-sm"></div>
        <el-table :data="outcomes" size="small" stripe class="outcome-table">
          <el-table-column prop="label" label="学业结局" min-width="120" />
          <el-table-column prop="enrolledCount" label="选课人次" width="85" />
          <el-table-column prop="zeroClickCount" label="零点击人次" width="90" />
          <el-table-column label="人均点击量" width="95">
            <template #default="{ row }">{{ fmtNum(row.avgClicks) }}</template>
          </el-table-column>
          <el-table-column prop="avgActiveDays" label="人均活跃天数" width="100" />
        </el-table>
      </el-card>
    </div>

    <!-- 个体学生下钻 -->
    <el-card shadow="never" class="student-card">
      <template #header>
        <div class="card-head">
          <span>学生个体档案与学习轨迹下钻（走 TiDB idx_student_date 联合索引）</span>
          <div class="stu-controls">
            <el-input v-model="studentInput" size="small" placeholder="输入 OULAD student_id" style="width: 190px" clearable @keyup.enter="queryStudent" />
            <el-button size="small" type="primary" :loading="stuLoading" @click="queryStudent">查询学生</el-button>
          </div>
        </div>
      </template>

      <div class="quick-stu">
        <span class="quick-label">典型学生快捷示例：</span>
        <el-button v-for="s in suggestedStudents" :key="s.studentId" size="small" round plain
          :type="String(studentId) === String(s.studentId) ? 'primary' : 'default'" @click="pickStudent(s.studentId)">
          {{ s.studentId }} · {{ s.tag }}
        </el-button>
      </div>

      <div v-if="stu" v-loading="stuLoading" class="stu-body">
        <div class="stu-top">
          <div class="stu-badges">
            <el-tag v-for="(it, i) in stu.info" :key="i" size="small" :type="resultTagType(it.finalResult)" class="info-tag">
              {{ it.codeModule }}/{{ it.codePresentation }} · {{ it.finalResultLabel }} · {{ it.gender }} · {{ it.ageBand }}
            </el-tag>
          </div>
          <div class="stu-kpis">
            <div class="sk-item"><span>累计点击</span><b>{{ fmtNum(stu.summary.totalClicks) }}</b></div>
            <div class="sk-item"><span>活跃天数</span><b>{{ stu.summary.activeDays }}</b></div>
            <div class="sk-item"><span>日志记录</span><b>{{ fmtNum(stu.summary.recordCount) }}</b></div>
            <div class="sk-item"><span>访问资源数</span><b>{{ stu.summary.siteCount }}</b></div>
            <div class="sk-item"><span>活跃日均点击</span><b>{{ stu.summary.avgDailyClicks }}</b></div>
            <div class="sk-item"><span>索引查询耗时</span><b class="green">{{ stu.costMs }} ms</b></div>
          </div>
        </div>
        <div class="grid-2 inner-grid">
          <div>
            <div class="sub-chart-title">该生每日点击时间序列（共 {{ stu.daily?.length || 0 }} 个有点击日期）</div>
            <div ref="stuDailyRef" class="chart-box chart-sm"></div>
          </div>
          <div>
            <div class="sub-chart-title">最常访问的学习资源 Top10（按 activity_type 标注）</div>
            <el-table :data="stu.topSites || []" size="small" stripe>
              <el-table-column prop="siteId" label="资源 ID (site_id)" width="130" />
              <el-table-column label="资源类型" min-width="150">
                <template #default="{ row }">{{ row.activityLabel }}({{ row.activityType }})</template>
              </el-table-column>
              <el-table-column label="累计点击" width="95">
                <template #default="{ row }">{{ fmtNum(row.clicks) }}</template>
              </el-table-column>
              <el-table-column prop="recordCount" label="访问天数" width="90" />
            </el-table>
          </div>
        </div>
      </div>
      <el-empty v-else-if="!stuLoading" description="输入 student_id 或点击上方典型学生示例开始下钻分析" :image-size="60" />
    </el-card>

    <div class="foot-note">
      数据与性能说明：① 点击日志与三张维表均来自 OULAD 官方压缩包原始 CSV，未做人工编造；
      ② 学业结局关联采用「TiDB 单表 GROUP BY 汇总 2.92 万学生-课程行 + 后端内存哈希关联 3.26 万维表行」，替代实测需 11.5s 的三键 JOIN + COUNT(DISTINCT)；
      ③ 5 组分析 SQL 并发提交 TiDB 执行，非强制重算结果缓存 10 分钟。
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, HeatmapChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent, VisualMapComponent, MarkLineComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage } from 'element-plus'
import { getOuladDashboardApi, getOuladStudentApi } from '../api/ouladAnalytics'

echarts.use([BarChart, LineChart, HeatmapChart, GridComponent, TooltipComponent, LegendComponent, VisualMapComponent, MarkLineComponent, CanvasRenderer])

const loading = ref(false)
const codeModule = ref('')
const codePresentation = ref('')
const dashboard = ref({})
const studentInput = ref('80868')
const studentId = ref(null)
const stuLoading = ref(false)
const stu = ref(null)

const heatRef = ref(null)
const moduleRef = ref(null)
const dailyRef = ref(null)
const actRef = ref(null)
const tierRef = ref(null)
const outcomeRef = ref(null)
const stuDailyRef = ref(null)
let chartInstances = []

const kpi = computed(() => dashboard.value.kpi || {})
const cost = computed(() => dashboard.value.cost || {})
const rhythm = computed(() => dashboard.value.rhythm || {})
const outcomes = computed(() => dashboard.value.outcomes || [])
const insights = computed(() => dashboard.value.insights || [])
const paretoItems = computed(() => dashboard.value.pareto?.items || [])
const suggestedStudents = computed(() => stu.value?.suggestedStudents || dashboard.value.suggestedStudents || [
  { studentId: 80868, tag: '超高活跃热点生' },
  { studentId: 630905, tag: '超高活跃热点生' },
  { studentId: 188278, tag: '中等活跃典型生' },
  { studentId: 159954, tag: '退课低活跃典型生' }
])

const moduleOptions = computed(() => {
  const set = new Set((dashboard.value.modules || []).map(m => m.codeModule))
  return Array.from(set).sort()
})
const presentationOptions = computed(() => {
  const set = new Set((dashboard.value.modules || []).map(m => m.codePresentation))
  return Array.from(set).sort()
})
const scopeLabel = computed(() => {
  const m = codeModule.value || '全部模块'
  const p = codePresentation.value || '全部期次'
  return `${m} / ${p}`
})

function fmtNum(v) {
  if (v === undefined || v === null) return '-'
  const n = Number(v)
  if (Number.isNaN(n)) return String(v)
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
}
function fmtWan(v) {
  const n = Number(v || 0)
  if (n >= 10000) return (n / 10000).toFixed(n >= 1000000 ? 0 : 1) + '万'
  return String(n)
}
function resultTagType(res) {
  if (res === 'Distinction') return 'success'
  if (res === 'Pass') return 'primary'
  if (res === 'Fail') return 'warning'
  if (res === 'Withdrawn') return 'danger'
  return 'info'
}

let lastDashData = null
function skinTextColors() {
  const cs = getComputedStyle(document.documentElement)
  return {
    label: (cs.getPropertyValue('--text-sub-c') || '').trim() || '#555',
    line: (cs.getPropertyValue('--border-c') || '').trim() || '#ccc'
  }
}
function themedAxis(axis) {
  if (!axis) return axis
  const tc = skinTextColors()
  const wrap = a => ({
    ...a,
    axisLabel: { ...(a.axisLabel || {}), color: tc.label },
    nameTextStyle: { ...(a.nameTextStyle || {}), color: tc.label },
    axisLine: { ...(a.axisLine || {}), lineStyle: { ...((a.axisLine && a.axisLine.lineStyle) || {}), color: tc.line } },
    splitLine: a.splitLine ? { ...a.splitLine, lineStyle: { ...((a.splitLine.lineStyle) || {}), opacity: 0.25 } } : a.splitLine
  })
  return Array.isArray(axis) ? axis.map(wrap) : wrap(axis)
}
function makeChart(el, option, onClick) {
  if (!el) return
  const c = echarts.init(el)
  const merged = { ...option, xAxis: themedAxis(option.xAxis), yAxis: themedAxis(option.yAxis), legend: { ...(option.legend || {}), textStyle: { color: skinTextColors().label } } }
  c.setOption(merged)
  if (onClick) c.on('click', onClick)
  chartInstances.push(c)
}

function renderDashboardCharts(d) {
  lastDashData = d
  chartInstances.forEach(c => c.dispose())
  chartInstances = []

  // 1. 热力图
  const mods = Array.from(new Set((d.modules || []).map(x => x.codeModule))).sort()
  const pres = Array.from(new Set((d.modules || []).map(x => x.codePresentation))).sort()
  const heatData = (d.modules || []).map(x => [pres.indexOf(x.codePresentation), mods.indexOf(x.codeModule), Number(x.totalClicks)])
  const maxHeat = heatData.reduce((m, x) => Math.max(m, x[2]), 1)
  makeChart(heatRef.value, {
    tooltip: {
      position: 'top',
      formatter: p => {
        const m = mods[p.value[1]]
        const pr = pres[p.value[0]]
        const row = (d.modules || []).find(x => x.codeModule === m && x.codePresentation === pr) || {}
        return `模块 ${m} · 期次 ${pr}<br/>总点击：<b>${fmtNum(row.totalClicks)}</b><br/>记录数：${fmtNum(row.recordCount)}<br/>选课人数：${fmtNum(row.studentCount)}<br/>生均点击：${row.avgClicksPerStudent}<br/>课程长度：${row.lengthDays} 天`
      }
    },
    grid: { left: 55, right: 20, top: 20, bottom: 75 },
    xAxis: { type: 'category', data: pres, splitArea: { show: true }, name: '期次' },
    yAxis: { type: 'category', data: mods, splitArea: { show: true }, name: '模块' },
    visualMap: {
      min: 0, max: maxHeat, calculable: true, orient: 'horizontal', left: 'center', bottom: 0,
      inRange: { color: ['#eef5ff', '#9cc3f5', '#3b7ddd', '#1E4FA8', '#0b2f6b'] },
      text: ['高点击', '低点击']
    },
    series: [{
      name: '点击量', type: 'heatmap', data: heatData,
      label: { show: true, formatter: p => fmtWan(p.value[2]), fontSize: 11, color: '#1a2230' },
      emphasis: { itemStyle: { shadowBlur: 8, shadowColor: 'rgba(0,0,0,0.25)' } }
    }]
  }, params => {
    if (!params.value) return
    const m = mods[params.value[1]]
    const p = pres[params.value[0]]
    codeModule.value = m
    codePresentation.value = p
    ElMessage.success(`已联动筛选模块 ${m} / 期次 ${p}，下方指标已重新聚合`)
    loadDashboard(false)
  })

  // 2. 模块汇总对比
  const ms = d.moduleSummary || []
  const modAvg = ms.map(item => {
    const rows = (d.modules || []).filter(x => x.codeModule === item.codeModule)
    const sumStu = rows.reduce((s, r) => s + Number(r.studentCount || 0), 0)
    return sumStu ? Math.round(Number(item.totalClicks) / sumStu) : 0
  })
  makeChart(moduleRef.value, {
    tooltip: { trigger: 'axis' },
    legend: { data: ['总点击量(万次)', '生均点击量(次)'], bottom: 0 },
    grid: { left: 60, right: 60, top: 35, bottom: 50 },
    xAxis: { type: 'category', data: ms.map(x => x.codeModule) },
    yAxis: [
      { type: 'value', name: '点击量(万次)' },
      { type: 'value', name: '生均点击(次)' }
    ],
    series: [
      { name: '总点击量(万次)', type: 'bar', barWidth: 28, itemStyle: { color: '#1E4FA8', borderRadius: [4, 4, 0, 0] },
        data: ms.map(x => +(Number(x.totalClicks) / 10000).toFixed(1)), label: { show: true, position: 'top', fontSize: 11 } },
      { name: '生均点击量(次)', type: 'line', yAxisIndex: 1, smooth: true, itemStyle: { color: '#E6A23C' },
        data: modAvg }
    ]
  })

  // 3. 学习节律
  const dt = d.dailyTrend || []
  makeChart(dailyRef.value, {
    tooltip: { trigger: 'axis', formatter: ps => `开课后第 ${ps[0].axisValue} 天<br/>点击量：${fmtNum(ps[0].data)}` },
    grid: { left: 65, right: 25, top: 30, bottom: 40 },
    xAxis: { type: 'category', name: '相对天数', data: dt.map(x => x.date) },
    yAxis: { type: 'value', name: '点击量', axisLabel: { formatter: v => (v / 10000) + '万' } },
    dataZoom: [{ type: 'inside' }],
    series: [{
      name: '日点击量', type: 'line', showSymbol: false, smooth: true,
      lineStyle: { color: '#1E4FA8', width: 2 },
      areaStyle: { color: 'rgba(30,79,168,0.14)' },
      data: dt.map(x => x.clicks),
      markLine: {
        symbol: 'none',
        data: [{ xAxis: dt.findIndex(x => Number(x.date) === 0), label: { formatter: '正式开课日', position: 'insideEndTop' } }],
        lineStyle: { color: '#D9534F', type: 'dashed' }
      }
    }]
  })

  // 4. 资源类型 Top12（倒序展示让第一名在最上面）
  const acts = (d.activityTypes || []).slice(0, 12).slice().reverse()
  makeChart(actRef.value, {
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' },
      formatter: ps => { const row = acts[ps[0].dataIndex]; return `${row.fullLabel}<br/>点击量：${fmtNum(row.totalClicks)} (${row.clickPct}%)<br/>涉及资源数：${row.distinctSites}` } },
    grid: { left: 135, right: 60, top: 15, bottom: 30 },
    xAxis: { type: 'value', name: '点击量', axisLabel: { formatter: v => (v / 10000) + '万' } },
    yAxis: { type: 'category', data: acts.map(x => x.label), axisLabel: { fontSize: 11 } },
    series: [{
      type: 'bar', barWidth: 14,
      itemStyle: { color: '#3b7ddd', borderRadius: [0, 4, 4, 0] },
      data: acts.map(x => x.totalClicks),
      label: { show: true, position: 'right', formatter: p => acts[p.dataIndex].clickPct + '%', fontSize: 11 }
    }]
  })

  // 5. 学生分层
  const tiers = d.studentTiers || []
  makeChart(tierRef.value, {
    tooltip: { trigger: 'axis' },
    legend: { data: ['学生人数占比(%)', '点击量贡献占比(%)'], bottom: 0 },
    grid: { left: 45, right: 20, top: 30, bottom: 50 },
    xAxis: { type: 'category', data: tiers.map(x => x.tier), axisLabel: { fontSize: 10, interval: 0, rotate: 12 } },
    yAxis: { type: 'value', name: '占比(%)' },
    series: [
      { name: '学生人数占比(%)', type: 'bar', itemStyle: { color: '#8ab4f8', borderRadius: [4, 4, 0, 0] }, data: tiers.map(x => x.studentPct) },
      { name: '点击量贡献占比(%)', type: 'bar', itemStyle: { color: '#1E4FA8', borderRadius: [4, 4, 0, 0] }, data: tiers.map(x => x.clickPct), label: { show: true, position: 'top', formatter: '{c}%', fontSize: 10 } }
    ]
  })

  // 6. 学业结局关联
  const os = d.outcomes || []
  makeChart(outcomeRef.value, {
    tooltip: { trigger: 'axis' },
    legend: { data: ['人均点击量(次)', '人均活跃天数(天)'], top: 0 },
    grid: { left: 55, right: 50, top: 35, bottom: 25 },
    xAxis: { type: 'category', data: os.map(x => x.label.split('(')[0]) },
    yAxis: [{ type: 'value', name: '次' }, { type: 'value', name: '天' }],
    series: [
      { name: '人均点击量(次)', type: 'bar', barWidth: 34, itemStyle: { color: '#1E4FA8', borderRadius: [4, 4, 0, 0] },
        data: os.map(x => x.avgClicks), label: { show: true, position: 'top', fontSize: 11 } },
      { name: '人均活跃天数(天)', type: 'line', yAxisIndex: 1, itemStyle: { color: '#67C23A' }, data: os.map(x => x.avgActiveDays) }
    ]
  })
}

async function loadDashboard(refresh = false) {
  loading.value = true
  try {
    const params = {}
    if (codeModule.value) params.codeModule = codeModule.value
    if (codePresentation.value) params.codePresentation = codePresentation.value
    if (refresh) params.refresh = true
    const res = await getOuladDashboardApi(params)
    dashboard.value = res.data || {}
    await nextTick()
    renderDashboardCharts(dashboard.value)
    if (refresh && !dashboard.value.cost?.cacheHit) {
      ElMessage.success(`实时 OLAP 重算完成：TiDB 并行计算 ${dashboard.value.cost?.parallelWallMs} ms`)
    }
  } catch (e) {
    ElMessage.error('OULAD 数据分析查询失败：' + (e?.message || '请检查后端与 TiDB 连接'))
  } finally {
    loading.value = false
  }
}

function handleFilterChange() {
  loadDashboard(false)
}

async function queryStudent() {
  const id = parseInt(studentInput.value, 10)
  if (!id || id <= 0) {
    ElMessage.warning('请输入有效的正整数 student_id')
    return
  }
  stuLoading.value = true
  studentId.value = id
  try {
    const res = await getOuladStudentApi(id)
    stu.value = res.data || null
    if (!stu.value || !stu.value.summary || Number(stu.value.summary.recordCount) === 0) {
      ElMessage.warning(`student_id = ${id} 在点击日志中未找到记录`)
    }
    await nextTick()
    renderStuDaily()
  } catch (e) {
    ElMessage.error('查询学生轨迹失败：' + (e?.message || '网络异常'))
  } finally {
    stuLoading.value = false
  }
}

function renderStuDaily() {
  if (!stu.value) return
  if (stuDailyRef.value) {
    // 销毁旧实例避免叠加
    echarts.dispose(stuDailyRef.value)
  }
  const list = stu.value.daily || []
  const c = echarts.init(stuDailyRef.value)
  c.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 55, right: 20, top: 20, bottom: 35 },
    xAxis: { type: 'category', name: '天数', data: list.map(x => x.date), axisLabel: { fontSize: 10 } },
    yAxis: { type: 'value', name: '点击' },
    dataZoom: [{ type: 'inside' }],
    series: [{ type: 'line', showSymbol: false, smooth: true, data: list.map(x => x.clicks), lineStyle: { color: '#1E4FA8' }, areaStyle: { color: 'rgba(30,79,168,0.12)' } }]
  })
}

function pickStudent(id) {
  studentInput.value = String(id)
  queryStudent()
}

function handleResize() {
  chartInstances.forEach(c => c.resize())
}

function onSkinChanged() {
  if (lastDashData) renderDashboardCharts(lastDashData)
}
onMounted(() => {
  window.addEventListener('skin-change', onSkinChanged)
  loadDashboard(false)
  queryStudent()
  window.addEventListener('resize', handleResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('skin-change', onSkinChanged)
  window.removeEventListener('resize', handleResize)
  chartInstances.forEach(c => c.dispose())
  chartInstances = []
})
</script>

<style scoped>
.oa-page { padding: 18px 22px 30px; max-width: 1560px; margin: 0 auto; }
.oa-header { display: flex; justify-content: space-between; align-items: flex-end; flex-wrap: wrap; gap: 14px; margin-bottom: 14px; }
.oa-header h1 { margin: 0 0 6px; font-size: 22px; color: var(--text-strong); }
.oa-header .sub { margin: 0; font-size: 13px; color: var(--text-sub-c); }
.oa-filters { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }

.status-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }
.status-note { font-size: 12px; color: var(--text-sub-c); margin-left: auto; }

.kpi-row { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 12px; margin-bottom: 14px; }
.kpi-card :deep(.el-card__body) { padding: 14px 16px; }
.kpi-label { font-size: 12px; color: var(--text-sub-c); }
.kpi-val { font-size: 25px; font-weight: 700; color: var(--text-strong); margin: 6px 0 4px; }
.kpi-val.blue { color: var(--signal); }
.kpi-val.warn { color: #d97706; }
.kpi-foot { font-size: 11.5px; color: var(--text-mute-c); }

.insight-card { margin-bottom: 14px; border: 1px solid var(--accent-border)!important; background: var(--accent-soft)!important; }
.card-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 14px; font-weight: 600; }
.hint { font-size: 12px; font-weight: 400; color: var(--text-mute-c); }
.insight-list { display: grid; gap: 8px; }
.insight-item { display: flex; align-items: flex-start; gap: 10px; line-height: 1.55; font-size: 13px; color: var(--text-body-c); }
.insight-no { flex: 0 0 20px; width: 20px; height: 20px; border-radius: 50%; background: #1E4FA8; color: #fff; font-size: 12px; font-weight: 600; display: inline-flex; align-items: center; justify-content: center; margin-top: 2px; }

.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; margin-bottom: 14px; }
.chart-card :deep(.el-card__header) { padding: 12px 16px; }
.chart-card :deep(.el-card__body) { padding: 10px 14px 14px; }
.chart-box { width: 100%; }
.chart-lg { height: 340px; }
.chart-md { height: 300px; }
.chart-sm { height: 230px; }

.pareto-row { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 6px; }
.pareto-chip { background: var(--subtle-bg-c); border-radius: 6px; padding: 7px 8px; text-align: center; display: flex; flex-direction: column; gap: 2px; }
.p-label { font-size: 11.5px; color: var(--text-sub-c); }
.p-val { font-size: 16px; font-weight: 700; color: var(--signal); }

.outcome-table { margin-top: 4px; }

.student-card { margin-bottom: 12px; }
.stu-controls { display: flex; gap: 8px; align-items: center; }
.quick-stu { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 14px; }
.quick-label { font-size: 12.5px; color: var(--text-sub-c); }
.stu-top { margin-bottom: 12px; }
.stu-badges { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 10px; }
.info-tag { margin-right: 0; }
.stu-kpis { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 10px; background: var(--subtle-bg-c); border-radius: 8px; padding: 10px 12px; }
.sk-item { display: flex; flex-direction: column; gap: 2px; }
.sk-item span { font-size: 11.5px; color: var(--text-sub-c); }
.sk-item b { font-size: 17px; color: var(--text-strong); }
.sk-item b.green { color: #16a34a; }
.inner-grid { margin-bottom: 0; }
.sub-chart-title { font-size: 12.5px; font-weight: 600; color: var(--text-strong); margin-bottom: 6px; }

.foot-note { font-size: 12px; color: var(--text-sub-c); line-height: 1.7; background: var(--subtle-bg-c); border-radius: 8px; padding: 10px 14px; }

@media (max-width: 1280px) {
  .kpi-row { grid-template-columns: repeat(3, 1fr); }
}
@media (max-width: 960px) {
  .grid-2 { grid-template-columns: 1fr; }
  .stu-kpis { grid-template-columns: repeat(3, 1fr); }
}
</style>
