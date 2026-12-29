<template>
  <div class="growth-page">
    <div class="page-hero">
      <h1><el-icon><DataAnalysis /></el-icon> 学生成长档案与跨库关联分析</h1>
      <p>TiDB 学生档案 / 课程进度 / 打卡 / 竞赛证书项目记录 + MongoDB AI 成长总结 / 简历项目描述 / 执行反馈心得 / 历史成长快照</p>
    </div>

    <div class="tab-bar">
      <div class="tab-item" :class="{ active: tab === 'archive' }" @click="switchTab('archive')">
        <el-icon><FolderOpened /></el-icon> 跨库成长档案
      </div>
      <div class="tab-item" :class="{ active: tab === 'plan' }" @click="switchTab('plan')">
        <el-icon><Calendar /></el-icon> 学习计划与打卡
      </div>
    </div>

    <!-- 成长档案视图 -->
    <template v-if="tab === 'archive'">
      <div class="action-bar">
        <el-button type="primary" round :loading="crossLoading" @click="loadCross(true)">实时跨库汇总（TiDB+Mongo）</el-button>
        <el-button type="success" round :loading="snapLoading" @click="generateSnapshot">生成成长档案快照新版本（存 Mongo）</el-button>
        <el-button round :loading="resumeLoading" @click="generateResume">同步生成 AI 简历（存 Mongo 多版本）</el-button>
      </div>

      <!-- 历史版本与能力对比工具栏 -->
      <el-card shadow="never" class="mb14">
        <div class="ver-bar">
          <span class="vb-label">Mongo 历史成长档案版本：</span>
          <template v-if="versions.length">
            <el-select v-model="selectedVersion" size="small" style="width: 270px" @change="selectArchiveVersion">
              <el-option v-for="v in versions" :key="v.version" :label="`v${v.version} · ${v.createdAt} · ${v.mode}`" :value="v.version" />
            </el-select>
            <span class="vb-label">对比版本</span>
            <el-select v-model="compareTarget" size="small" placeholder="选择对比版本" style="width: 240px">
              <el-option v-for="v in versions" :key="'c'+v.version" :label="`v${v.version} · ${v.createdAt}`" :value="v.version" />
            </el-select>
            <el-button size="small" type="primary" plain :disabled="!compareTarget || !selectedVersion || compareTarget === selectedVersion" @click="runArchiveCompare">
              对比能力变化
            </el-button>
            <el-button v-if="viewingSnapshot" size="small" text type="primary" @click="loadCross(true)">返回实时跨库汇总</el-button>
          </template>
          <span v-else class="vb-empty">尚未保存快照，点击上方「生成成长档案快照新版本」创建 v1（快照追加存储，永不覆盖）</span>
        </div>
      </el-card>

      <div v-loading="crossLoading">
        <template v-if="cross">
          <!-- 学生基本信息（TiDB） -->
          <el-card shadow="never" class="mb14 stu-card">
            <div class="stu-line">
              <b>{{ cross.student?.name }}</b>
              <el-tag size="small">{{ cross.student?.school }}</el-tag>
              <el-tag size="small" type="success">{{ cross.student?.majorName }}</el-tag>
              <el-tag size="small" type="info">年级 {{ cross.student?.grade }}</el-tag>
              <el-tag size="small" type="warning">GPA {{ cross.student?.gpa || '-' }}</el-tag>
              <el-tag v-if="viewingSnapshot" size="small" type="success">快照 v{{ cross.version }} · {{ cross.mode }}</el-tag>
              <span class="cross-ctx">{{ cross.contextSummary }}</span>
            </div>
          </el-card>

          <!-- AI 能力总结 -->
          <el-card shadow="never" class="mb14 summary-card">
            <template #header>
              <div class="card-head-row">
                <b>个人能力总结（融合 MongoDB 历史总结/执行反馈与 TiDB 实时统计）</b>
                <el-tag size="small" :type="cross.mode === 'LLM' ? 'success' : 'warning'">{{ cross.mode === 'LLM' ? '大模型总结' : '跨库规则总结' }}</el-tag>
              </div>
            </template>
            <p class="summary-text">{{ cross.summary || liveSummary }}</p>
          </el-card>

          <!-- 6 个 KPI -->
          <div class="kpi6">
            <div class="kpi"><span>计划完成率</span><b>{{ cross.stats?.planCompletionRate }}%</b><small>{{ cross.stats?.planCompleted }}/{{ cross.stats?.planTotal }} 项</small></div>
            <div class="kpi"><span>近30天行为事件</span><b>{{ fmtNum(cross.stats?.events30d) }}</b><small>截至 {{ cross.stats?.activityWindowEnd || '-' }} · 活跃 {{ cross.stats?.activeDays30d }} 天</small></div>
            <div class="kpi"><span>近30天学习时长</span><b>{{ cross.stats?.studyHours30d }}h</b><small>模拟学习、测验区间去重估算</small></div>
            <div class="kpi"><span>个人竞赛成果</span><b>{{ cross.stats?.competitionCount }}</b><small>本人录入 · 含批量流水 {{ fmtNum(cross.stats?.rawCompetitionCount) }}</small></div>
            <div class="kpi"><span>个人项目 / 证书</span><b>{{ cross.stats?.projectCount }} / {{ cross.stats?.certificateCount }}</b><small>仅计本人录入成果</small></div>
            <div class="kpi"><span>课程进度/完成</span><b>{{ cross.stats?.avgProgress }}%</b><small>{{ cross.stats?.completedCourses }} 项完成</small></div>
          </div>

          <!-- 5 张 ECharts -->
          <div class="chart-grid">
            <el-card shadow="never"><template #header><b>① 学习能力雷达图（六维真实指标）</b></template><div ref="radarRef" class="chart-box"></div></el-card>
            <el-card shadow="never"><template #header><b>② 学习时间趋势图（近 6 个月学习小时）</b></template><div ref="trendRef" class="chart-box"></div></el-card>
            <el-card shadow="never"><template #header><b>③ 竞赛与实践参与统计（个人录入成果）</b></template><div class="basis-tip">{{ cross.stats?.personalBasis }}</div><div ref="compRef" class="chart-box short"></div></el-card>
            <el-card shadow="never"><template #header><b>④ 课程完成情况</b></template><div class="basis-tip">{{ cross.charts?.courseBasis }}</div><div ref="courseRef" class="chart-box short"></div></el-card>
            <el-card shadow="never" class="span2"><template #header><b>⑤ 个人成长进度（累计学习行为里程碑）</b></template><div class="basis-tip">{{ cross.charts?.growthBasis }}</div><div ref="progressRef" class="chart-box progress-box"></div></el-card>
          </div>

          <!-- 雷达公式说明 -->
          <el-collapse class="mb14 formula-collapse">
            <el-collapse-item title="查看六维能力分数计算公式（全部由真实数据库字段计算，非写死分数）" name="1">
              <ul class="formula-list"><li v-for="(f, k) in cross.abilityFormulas" :key="k"><b>{{ k }}：</b>{{ f }}</li></ul>
            </el-collapse-item>
          </el-collapse>

          <!-- MongoDB 数据来源展示 -->
          <el-card shadow="never" class="mb14">
            <template #header><b>MongoDB 跨库数据来源明细（AI 成长总结 / 简历项目描述 / 执行反馈心得 / 对话关注点）</b></template>
            <div class="mongo-grid">
              <div class="mg-item"><b>简历 AI 成长总结（resume 集合）</b><p>{{ cross.mongoSources?.resumeSummary || '该生简历尚未生成 summary（可点击上方同步生成 AI 简历）' }}</p></div>
              <div class="mg-item"><b>简历项目描述（resume.content.projects）</b><p>{{ cross.mongoSources?.resumeProjects?.length ? cross.mongoSources.resumeProjects.join('；') : '暂无简历项目条目' }}</p></div>
              <div class="mg-item"><b>计划执行反馈心得（ai_plan.feedback）</b><p>{{ cross.mongoSources?.planFeedbackSamples?.length ? cross.mongoSources.planFeedbackSamples.join('；') : '暂无执行反馈记录（可在 AI 成长规划页提交反馈）' }}</p></div>
              <div class="mg-item"><b>近期对话学习关注点（chat_message）</b><p>{{ cross.mongoSources?.chatHighlights?.length ? cross.mongoSources.chatHighlights.join('；') : '暂无近期对话记录' }}</p></div>
            </div>
          </el-card>

          <!-- 课程与竞赛/项目/证书汇总 -->
          <el-card shadow="never" class="mb14">
            <template #header><b>课程学习情况与竞赛 / 项目 / 证书经历汇总</b></template>
            <p class="course-analysis">{{ cross.courseAnalysis }}</p>
            <p class="course-analysis">{{ cross.stats?.personalBasis }}；{{ cross.stats?.activityBasis }}</p>
            <div class="rec3">
              <div>
                <b class="rec-h">🏆 竞赛记录（TiDB {{ cross.stats?.competitionCount }} 项）</b>
                <ul class="rec-list"><li v-for="(r, i) in cross.stats?.competitionList || []" :key="i">{{ r.title }} <small>{{ r.record_date }}</small></li><li v-if="!cross.stats?.competitionList?.length" class="empty-li">暂无竞赛记录</li></ul>
              </div>
              <div>
                <b class="rec-h">💻 项目经历（TiDB {{ cross.stats?.projectCount }} 项）</b>
                <ul class="rec-list"><li v-for="(r, i) in cross.stats?.projectList || []" :key="i">{{ r.title }} <small>{{ r.record_date }}</small></li><li v-if="!cross.stats?.projectList?.length" class="empty-li">暂无项目记录</li></ul>
              </div>
              <div>
                <b class="rec-h">📜 证书记录（TiDB {{ cross.stats?.certificateCount }} 项）</b>
                <ul class="rec-list"><li v-for="(r, i) in cross.stats?.certificateList || []" :key="i">{{ r.title }} <small>{{ r.record_date }}</small></li><li v-if="!cross.stats?.certificateList?.length" class="empty-li">暂无证书记录</li></ul>
              </div>
            </div>
          </el-card>
        </template>
      </div>

      <ImageRecordImport @saved="reloadArchive" />

      <!-- 原添加记录功能保留 -->
      <el-card shadow="never" class="add-record-card">
        <template #header><div class="card-head"><el-icon><Plus /></el-icon> 添加成长记录（写入 TiDB growth_record，添加后可刷新跨库统计）</div></template>
        <div class="add-form">
          <el-select v-model="newType" placeholder="类型" style="width:140px">
            <el-option label="竞赛" value="COMPETITION" />
            <el-option label="项目" value="PROJECT" />
            <el-option label="证书" value="CERTIFICATE" />
            <el-option label="实习" value="INTERNSHIP" />
            <el-option label="获奖" value="AWARD" />
          </el-select>
          <el-input v-model="newTitle" placeholder="标题（如：蓝桥杯省级二等奖）" />
          <el-input v-model="newDesc" placeholder="描述（可选）" />
          <el-button type="primary" @click="handleAdd" :loading="adding">添加并刷新</el-button>
        </div>
      </el-card>

      <div class="archive-records" v-if="archive?.records && Object.keys(archive.records).length">
        <div class="archive-group" v-for="(items, type) in archive.records" :key="type">
          <div class="group-header"><span class="group-name">{{ typeLabel(type) }}（TiDB growth_record）</span><span class="group-count">{{ items.length }} 项</span></div>
          <div class="group-items">
            <div class="g-item" v-for="item in items.slice(0, 6)" :key="item.id">
              <span class="gi-title">{{ item.title }}</span>
              <span class="gi-desc" v-if="item.description">{{ item.description.slice(0, 60) }}</span>
              <span class="gi-date">{{ item.date }}</span>
            </div>
          </div>
        </div>
      </div>
    </template>

    <!-- 学习计划视图（原有打卡与计划功能完整保留） -->
    <template v-if="tab === 'plan'">
      <div class="checkin-section">
        <el-card shadow="never" class="checkin-card">
          <template #header><div class="card-head"><el-icon><Edit /></el-icon> 今日学习打卡</div></template>
          <div class="checkin-form">
            <el-input v-model="recordContent" placeholder="学了什么？" size="large" />
            <div class="checkin-row">
              <el-input-number v-model="recordMinutes" :min="5" :max="480" :step="5" size="large" />
              <span class="checkin-unit">分钟</span>
              <el-select v-model="recordCourseId" :placeholder="courseOptions.length ? '课程' : '暂无课程数据'" size="large" style="width:180px">
                <el-option v-for="c in courseOptions" :key="c.id" :label="c.name" :value="c.id" />
              </el-select>
              <el-button type="primary" size="large" @click="handleCheckin" :loading="checkingIn">打卡</el-button>
            </div>
          </div>
        </el-card>
      </div>

      <div class="analysis-panel" v-if="analysis">
        <div class="analysis-card">
          <div class="analysis-info">
            <h3>AI 学习分析</h3>
            <p>{{ analysis.consistency }}</p>
            <div class="analysis-stats">
              <span>{{ analysis.totalMinutes }} 分钟</span>
              <span>{{ analysis.coursesCovered }} 门课程</span>
              <span>{{ analysis.recordCount }} 条记录</span>
            </div>
            <p class="analysis-suggest">{{ analysis.suggestion }}</p>
          </div>
        </div>
      </div>

      <div class="plan-section">
        <div class="plan-header">
          <h3>学习计划</h3>
          <el-button type="primary" size="small" round @click="handleGenerate" :loading="generating">
            {{ plan.length ? '重新规划' : 'AI 生成' }}
          </el-button>
        </div>
        <div class="plan-timeline" v-if="plan.length">
          <div class="plan-day" v-for="(item, idx) in plan" :key="idx" :class="{ today: idx === 0 }">
            <div class="day-marker"><div class="day-dot"></div><div class="day-line" v-if="idx < plan.length - 1"></div></div>
            <div class="day-card">
              <div class="day-label">{{ formatDate(item.date) }}</div>
              <div class="day-task">{{ item.content }}</div>
            </div>
          </div>
        </div>
        <el-empty v-else description="AI 将根据你的学习情况生成学习计划" :image-size="60" />
      </div>
    </template>

    <!-- 能力变化对比弹窗 -->
    <el-dialog v-model="cmpVisible" :title="`成长档案能力变化对比：v${cmpData?.fromVersion} → v${cmpData?.toVersion}`" width="920px">
      <template v-if="cmpData">
        <p class="cmp-meta">时间：{{ cmpData.fromCreatedAt }} → {{ cmpData.toCreatedAt }}</p>
        <div ref="cmpRadarRef" class="cmp-radar"></div>
        <el-table :data="cmpData.deltas" size="small" border>
          <el-table-column prop="dim" label="能力维度" width="160" />
          <el-table-column prop="fromScore" :label="`v${cmpData.fromVersion} 得分`" />
          <el-table-column prop="toScore" :label="`v${cmpData.toVersion} 得分`" />
          <el-table-column label="能力变化 (Δ)">
            <template #default="{ row }">
              <el-tag size="small" :type="row.delta > 0 ? 'success' : (row.delta < 0 ? 'danger' : 'info')">
                {{ row.delta > 0 ? '+' : '' }}{{ row.delta }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { DataAnalysis, Edit, Calendar, FolderOpened, Plus } from '@element-plus/icons-vue'
import { getStudyPlanApi, generateStudyPlanApi, recordStudyApi } from '../api/studyplan'
import {
  getArchiveApi, addGrowthRecordApi, getCrossSummaryApi, generateArchiveSnapshotApi,
  getArchiveVersionsApi, getArchiveVersionApi, compareArchiveVersionsApi
} from '../api/growth'
import { generateResumeApi } from '../api/resume'
import ImageRecordImport from '../components/ImageRecordImport.vue'
import { getProfileApi } from '../api/profile'
import { getCoursesApi } from '../api/course'
import { ElMessage } from 'element-plus'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart, RadarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent, RadarComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([BarChart, LineChart, PieChart, RadarChart, GridComponent, TooltipComponent, LegendComponent, RadarComponent, CanvasRenderer])

const tab = ref('archive')
const plan = ref([])
const analysis = ref(null)
const archive = ref(null)
const generating = ref(false)
const checkingIn = ref(false)
const adding = ref(false)
const recordContent = ref('')
const recordMinutes = ref(30)
const recordCourseId = ref(null)
const newType = ref('COMPETITION')
const newTitle = ref('')
const newDesc = ref('')
const courseOptions = ref([])

const cross = ref(null)
const crossLoading = ref(false)
const snapLoading = ref(false)
const resumeLoading = ref(false)
const versions = ref([])
const selectedVersion = ref(null)
const compareTarget = ref(null)
const viewingSnapshot = ref(false)
const cmpVisible = ref(false)
const cmpData = ref(null)

const radarRef = ref(null)
const trendRef = ref(null)
const compRef = ref(null)
const courseRef = ref(null)
const progressRef = ref(null)
const cmpRadarRef = ref(null)
let chartInst = {}

const liveSummary = computed(() => {
  if (!cross.value) return ''
  const s = cross.value.stats || {}
  return `基于实时跨库汇总：该生计划完成率 ${s.planCompletionRate}%，近 30 天产生学习行为 ${s.events30d} 次（累计 ${s.studyHours30d} 小时，活跃 ${s.activeDays30d} 天）；已记录竞赛 ${s.competitionCount} 项、项目 ${s.projectCount} 项、证书 ${s.certificateCount} 个。点击「生成成长档案快照新版本」可生成带 AI 总结的持久化档案快照。`
})

function fmtNum(n) { return n == null ? '0' : Number(n).toLocaleString() }
function tc() {
  const cs = getComputedStyle(document.documentElement)
  return cs.getPropertyValue('--text-sub-c').trim() || '#888'
}

function makeChart(refEl, key, option) {
  if (!refEl) return
  if (chartInst[key]) chartInst[key].dispose()
  const c = echarts.init(refEl)
  option.textStyle = { color: tc() }
  c.setOption(option)
  chartInst[key] = c
}

function renderCharts() {
  const d = cross.value
  if (!d || tab.value !== 'archive') return
  const charts = d.charts || {}
  const dims = d.abilityOrder || Object.keys(d.abilityScores || {})

  makeChart(radarRef.value, 'radar', {
    tooltip: {},
    radar: { indicator: dims.map(k => ({ name: k, max: 100 })), radius: '64%', axisName: { color: tc(), fontSize: 12 } },
    series: [{ type: 'radar', areaStyle: { opacity: 0.25 }, itemStyle: { color: '#4CAF50' }, data: [{ value: dims.map(k => d.abilityScores[k]), name: '能力得分' }] }]
  })

  const st = charts.studyTrend || []
  makeChart(trendRef.value, 'trend', {
    tooltip: { trigger: 'axis' },
    grid: { left: 50, right: 24, top: 30, bottom: 32 },
    xAxis: { type: 'category', data: st.map(x => x.month) },
    yAxis: { type: 'value', name: '小时' },
    series: [{ name: '学习时长(h)', type: 'line', smooth: true, areaStyle: { opacity: 0.2 }, itemStyle: { color: '#42A5F5' }, data: st.map(x => x.hours) }]
  })

  const cs = charts.compStats || []
  makeChart(compRef.value, 'comp', {
    tooltip: { trigger: 'axis' },
    grid: { left: 44, right: 20, top: 28, bottom: 32 },
    xAxis: { type: 'category', data: cs.map(x => x.name) },
    yAxis: { type: 'value', minInterval: 1 },
    series: [{ type: 'bar', barWidth: 34, itemStyle: { color: '#AB47BC' }, data: cs.map(x => x.value) }]
  })

  makeChart(courseRef.value, 'course', {
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    legend: { bottom: 0, type: 'scroll' },
    series: [{ type: 'pie', radius: ['32%', '58%'], center: ['50%', '44%'], data: charts.courseCompletion || [] }]
  })

  const gp = charts.growthProgress || []
  makeChart(progressRef.value, 'progress', {
    tooltip: { trigger: 'axis' },
    grid: { left: 50, right: 30, top: 30, bottom: 36 },
    xAxis: { type: 'category', data: gp.map(x => x.name) },
    yAxis: { type: 'value', minInterval: 1 },
    series: [{ name: '累计成长量', type: 'line', smooth: true, areaStyle: { opacity: 0.22 }, itemStyle: { color: '#26A69A' }, data: gp.map(x => x.value) }]
  })
}

async function loadVersions() {
  try { versions.value = (await getArchiveVersionsApi()).data || [] } catch (e) {}
}

async function loadCross(reloadList = false) {
  crossLoading.value = true
  try {
    const res = await getCrossSummaryApi()
    cross.value = res.data
    viewingSnapshot.value = false
    selectedVersion.value = null
    if (reloadList) await reloadArchive()
    await loadVersions()
    await nextTick()
    renderCharts()
  } catch (e) {
    ElMessage.error('跨库成长档案加载失败：' + (e?.message || ''))
  } finally { crossLoading.value = false }
}

async function generateSnapshot() {
  snapLoading.value = true
  try {
    const res = await generateArchiveSnapshotApi()
    cross.value = res.data
    viewingSnapshot.value = true
    selectedVersion.value = res.data.version
    await loadVersions()
    await nextTick()
    renderCharts()
    ElMessage.success(`成长档案 v${res.data.version} 快照已保存到 MongoDB growth_archive（历史版本全部保留）`)
  } catch (e) { ElMessage.error('生成成长档案快照失败：' + (e?.message || '')) }
  finally { snapLoading.value = false }
}

async function selectArchiveVersion(v) {
  try {
    const res = await getArchiveVersionApi(v)
    if (res.data) {
      cross.value = res.data
      viewingSnapshot.value = true
      await nextTick()
      renderCharts()
    }
  } catch (e) { ElMessage.error('加载历史版本失败') }
}

async function runArchiveCompare() {
  try {
    cmpData.value = (await compareArchiveVersionsApi(selectedVersion.value, compareTarget.value)).data
    cmpVisible.value = true
    await nextTick()
    const d = cmpData.value
    const dims = d.abilityOrder || []
    makeChart(cmpRadarRef.value, 'cmpRadar', {
      tooltip: {}, legend: { bottom: 0 },
      radar: { indicator: dims.map(k => ({ name: k, max: 100 })), radius: '62%', axisName: { color: tc() } },
      series: [{
        type: 'radar',
        data: [
          { value: dims.map(k => d.fromScores[k]), name: `v${d.fromVersion}`, itemStyle: { color: '#90A4AE' }, areaStyle: { opacity: 0.1 } },
          { value: dims.map(k => d.toScores[k]), name: `v${d.toVersion}`, itemStyle: { color: '#4CAF50' }, areaStyle: { opacity: 0.2 } }
        ]
      }]
    })
  } catch (e) { ElMessage.error('能力对比失败') }
}

async function generateResume() {
  resumeLoading.value = true
  try {
    await generateResumeApi()
    ElMessage.success('AI 简历已生成并写入 MongoDB resume 新版本（可前往「AI简历」页查看/编辑/导出）')
    if (!viewingSnapshot.value) await loadCross(false)
  } catch (e) { ElMessage.error('AI 简历生成失败') }
  finally { resumeLoading.value = false }
}

function switchTab(t) {
  tab.value = t
  if (t === 'archive') nextTick(() => renderCharts())
}
async function loadCourses() {
  try {
    const profile = (await getProfileApi()).data
    const majorId = profile?.majorId
    if (!majorId) return
    const list = (await getCoursesApi(majorId)).data || []
    courseOptions.value = list.map(c => ({ id: c.id, name: c.name }))
    if (courseOptions.value.length && recordCourseId.value == null) recordCourseId.value = courseOptions.value[0].id
  } catch (e) {}
}
function formatDate(d) {
  const date = new Date(d); const diff = Math.ceil((date - new Date()) / 86400000)
  if (diff === 0) return '今天'; if (diff === 1) return '明天'
  return `${date.getMonth() + 1}/${date.getDate()}`
}
function typeLabel(t) {
  return { COMPETITION: '竞赛经历', PROJECT: '项目经历', CERTIFICATE: '证书', INTERNSHIP: '实习经历', AWARD: '获奖记录', HONOR: '荣誉记录' }[t] || t
}
async function reloadArchive() {
  try { archive.value = (await getArchiveApi()).data } catch (e) {}
}
async function handleGenerate() {
  generating.value = true
  try { plan.value = (await generateStudyPlanApi(7)).data; ElMessage.success('计划已生成') }
  catch (e) { if (!/档案|初始化/.test(e?.message || '')) ElMessage.error('生成失败') }
  finally { generating.value = false }
}
async function handleCheckin() {
  if (!recordContent.value.trim()) { ElMessage.warning('请输入学习内容'); return }
  if (recordCourseId.value == null) { ElMessage.warning('请选择打卡课程'); return }
  checkingIn.value = true
  try {
    const payload = { content: recordContent.value, minutes: recordMinutes.value, courseId: recordCourseId.value }
    const res = await recordStudyApi(payload)
    analysis.value = res.data; recordContent.value = ''; ElMessage.success('打卡成功')
  } catch (e) {} finally { checkingIn.value = false }
}
async function handleAdd() {
  if (!newTitle.value.trim()) { ElMessage.warning('请输入标题'); return }
  adding.value = true
  try {
    await addGrowthRecordApi({ recordType: newType.value, title: newTitle.value, description: newDesc.value, recordDate: new Date().toISOString().split('T')[0] })
    newTitle.value = ''; newDesc.value = ''
    ElMessage.success('已写入 TiDB growth_record 并刷新跨库档案')
    await loadCross(true)
  } catch (e) {} finally { adding.value = false }
}

function onResize() { Object.values(chartInst).forEach(c => c.resize()) }
function onSkinChange() { if (cross.value && tab.value === 'archive') renderCharts() }
onMounted(async () => {
  window.addEventListener('resize', onResize)
  window.addEventListener('skin-change', onSkinChange)
  try { plan.value = (await getStudyPlanApi()).data } catch (e) {}
  await loadCourses()
  await loadCross(true)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  window.removeEventListener('skin-change', onSkinChange)
  Object.values(chartInst).forEach(c => c.dispose())
})
</script>

<style scoped>
.growth-page { max-width: 1180px; margin: 0 auto; padding-bottom: 20px; }
.page-hero { text-align: center; padding: 18px 0 14px; }
.page-hero h1 { font-size: 24px; font-weight: 700; display: flex; align-items: center; justify-content: center; gap: 8px; color: var(--text-strong); }
.page-hero p { color: var(--text-sub-c); margin-top: 6px; font-size: 13px; }
.tab-bar { display: flex; justify-content: center; gap: 4px; margin: 0 auto 16px; background: var(--seg-track, rgba(128,128,128,.12)); border-radius: 10px; padding: 4px; width: fit-content; }
.tab-item { display: flex; align-items: center; gap: 6px; padding: 8px 20px; border-radius: 8px; cursor: pointer; font-size: 13.5px; font-weight: 500; color: var(--text-sub-c); }
.tab-item.active { background: var(--seg-active, #fff); color: var(--signal); font-weight: 600; box-shadow: 0 2px 6px rgba(0,0,0,.08); }
.action-bar { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 14px; }
.mb14 { margin-bottom: 14px; }
.ver-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; font-size: 13px; }
.vb-label { color: var(--text-strong); font-weight: 500; }
.vb-empty { color: var(--text-sub-c); }
.stu-line { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 14px; color: var(--text-strong); }
.cross-ctx { font-size: 12px; color: var(--text-sub-c); width: 100%; margin-top: 4px; }
.card-head-row { display: flex; justify-content: space-between; align-items: center; font-size: 13.5px; color: var(--text-strong); }
.summary-text { font-size: 14px; line-height: 1.8; color: var(--text-strong); margin: 0; }
.kpi6 { display: grid; grid-template-columns: repeat(6, 1fr); gap: 10px; margin-bottom: 14px; }
.kpi { background: var(--subtle-bg-c, rgba(128,128,128,.06)); border: 1px solid var(--border, rgba(128,128,128,.15)); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 3px; }
.kpi span { font-size: 12px; color: var(--text-sub-c); }
.kpi b { font-size: 20px; color: var(--text-strong); }
.kpi small { font-size: 11px; color: var(--text-sub-c); }
.chart-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-bottom: 14px; }
.span2 { grid-column: span 2; }
.chart-box { height: 290px; }
.chart-box.short { height: 255px; }
.progress-box { height: 240px; }
.basis-tip { font-size: 12px; color: var(--text-sub-c); margin-bottom: 4px; }
.formula-collapse { border-radius: 8px; }
.formula-list { margin: 0; padding-left: 18px; font-size: 12.5px; color: var(--text-sub-c); line-height: 1.8; }
.mongo-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.mg-item { background: var(--accent-soft, rgba(139,195,74,.06)); padding: 10px 12px; border-radius: 8px; }
.mg-item b { font-size: 12.5px; color: var(--text-strong); }
.mg-item p { font-size: 12px; color: var(--text-sub-c); line-height: 1.6; margin: 6px 0 0; }
.course-analysis { font-size: 13px; color: var(--text-sub-c); margin: 0 0 12px; }
.rec3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; }
.rec-h { font-size: 13px; color: var(--text-strong); }
.rec-list { list-style: none; padding: 0; margin: 8px 0 0; }
.rec-list li { font-size: 12.5px; color: var(--text-strong); padding: 6px 0; border-bottom: 1px dashed var(--border, rgba(128,128,128,.2)); }
.rec-list li small { color: var(--text-sub-c); margin-left: 4px; }
.empty-li { color: var(--text-sub-c) !important; }
.add-form { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.add-form .el-input { flex: 1; min-width: 150px; }
.card-head { font-size: 14px; color: var(--text-strong); }
.archive-records { display: flex; flex-direction: column; gap: 12px; margin-top: 14px; }
.archive-group { border: 1px solid var(--border, rgba(128,128,128,.2)); border-radius: 8px; overflow: hidden; }
.group-header { display: flex; justify-content: space-between; padding: 10px 14px; background: var(--subtle-bg-c, rgba(128,128,128,.06)); font-size: 13px; color: var(--text-strong); }
.group-count { color: var(--text-sub-c); font-size: 12px; }
.group-items { padding: 4px 14px; }
.g-item { display: flex; align-items: center; gap: 12px; padding: 8px 0; border-bottom: 1px solid var(--border, rgba(128,128,128,.12)); font-size: 13px; color: var(--text-strong); }
.g-item:last-child { border-bottom: none; }
.gi-title { font-weight: 600; min-width: 180px; }
.gi-desc { color: var(--text-sub-c); flex: 1; font-size: 12px; }
.gi-date { color: var(--text-sub-c); font-size: 12px; }
.checkin-card { margin-bottom: 16px; }
.checkin-form { display: flex; flex-direction: column; gap: 12px; }
.checkin-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.analysis-panel { margin-bottom: 18px; }
.analysis-card { padding: 18px 22px; border-radius: 10px; border: 1px solid var(--border); background: var(--subtle-bg-c); color: var(--text-strong); }
.analysis-stats { display: flex; gap: 18px; margin: 8px 0; font-size: 13px; color: var(--text-sub-c); }
.analysis-suggest { background: var(--accent-soft); padding: 8px 12px; border-radius: 8px; font-size: 13px; color: var(--signal); }
.plan-header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 14px; color: var(--text-strong); }
.plan-timeline { display: flex; flex-direction: column; }
.plan-day { display: flex; gap: 14px; }
.day-marker { display: flex; flex-direction: column; align-items: center; width: 24px; }
.day-dot { width: 12px; height: 12px; border-radius: 50%; border: 2px solid var(--signal); background: var(--subtle-bg-c); margin-top: 18px; }
.day-line { width: 2px; flex: 1; background: var(--border); min-height: 16px; }
.day-card { flex: 1; padding: 10px 14px; border: 1px solid var(--border); border-radius: 8px; margin-bottom: 8px; }
.day-label { font-weight: 600; font-size: 13px; color: var(--signal); }
.day-task { font-size: 14px; color: var(--text-strong); margin-top: 4px; }
.cmp-radar { height: 340px; }
.cmp-meta { font-size: 13px; color: var(--text-sub-c); }

@media (max-width: 980px) {
  .kpi6 { grid-template-columns: repeat(3, 1fr); }
  .chart-grid, .mongo-grid, .rec3 { grid-template-columns: 1fr; }
  .span2 { grid-column: auto; }
}
</style>
