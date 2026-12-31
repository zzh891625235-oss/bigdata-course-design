<template>
  <div class="plan-page">
    <div class="plan-hero">
      <h1>跨数据库 AI 动态学习规划</h1>
      <p>融合 TiDB 学生档案 / 课程进度 / 打卡完成率 / 近30天学习行为 与 MongoDB 历史规划版本 / 执行反馈 / 对话上下文，动态生成与调整五类学习计划</p>
      <div class="seg-bar">
        <button v-for="t in PLAN_TYPES" :key="t.value" type="button"
          class="seg-btn" :class="{ active: planType === t.value }" @click="switchType(t.value)">
          {{ t.label }}
        </button>
      </div>
    </div>

    <!-- 跨库学习行为事实与动态调整预策略 -->
    <el-card shadow="never" class="insight-card" v-loading="insightLoading">
      <template #header>
        <div class="card-head-row">
          <b>跨库行为融合依据与动态调整引擎（TiDB 实时查询 + MongoDB 上下文）</b>
          <el-button size="small" text type="primary" @click="loadInsight">刷新跨库指标</el-button>
        </div>
      </template>
      <template v-if="insight.facts">
        <div class="fact-grid">
          <div class="fact-box">
            <span class="f-label">课程平均进度（{{ insight.facts.learningRecord?.source === 'learning_behavior_event' ? 'behavior_event 兜底' : 'learning_record' }}）</span>
            <b>{{ insight.facts.learningRecord?.avg_progress ?? 0 }}%</b>
            <small>已学完 {{ insight.facts.learningRecord?.completed_courses ?? 0 }} / {{ insight.facts.learningRecord?.total_courses ?? 0 }} 门</small>
          </div>
          <div class="fact-box">
            <span class="f-label">近 7 天计划完成率（study_plan）</span>
            <b>{{ insight.adjustment?.completionRate7d != null ? insight.adjustment.completionRate7d + '%' : '暂无记录' }}</b>
            <small>完成 {{ insight.facts.studyPlan?.completed_7d ?? 0 }} / {{ insight.facts.studyPlan?.plans_7d ?? 0 }} 项</small>
          </div>
          <div class="fact-box">
            <span class="f-label">累计课程学习时长</span>
            <b>{{ fmtNum(insight.facts.learningRecord?.total_study_minutes) }} min</b>
            <small>截至最新数据日的30天事件 {{ fmtNum(insight.facts.behavior30d?.events_30d) }} 次</small>
          </div>
          <div class="fact-box">
            <span class="f-label">薄弱课程（进度 &lt; 60%）</span>
            <b>{{ insight.facts.weakCourses?.length || 0 }} 门</b>
            <small>{{ weakSummary }}</small>
          </div>
          <div class="fact-box">
            <span class="f-label">竞赛经历与库内赛事</span>
            <b>{{ insight.facts.competitionRecords ?? 0 }} 项</b>
            <small>Mongo 上下文采样 {{ insight.facts.mongoContextSamples?.length || 0 }} 条</small>
          </div>
        </div>
        <div class="adj-preview">
          <b>调整策略预判：</b>
          <ul><li v-for="(a, i) in insight.adjustment?.actions || []" :key="i">{{ a }}</li></ul>
        </div>
      </template>
    </el-card>

    <div class="gen-bar">
      <el-button type="primary" size="large" round :loading="generating" @click="handleGenerate">
        {{ generating ? '跨库读取与生成中...' : '生成新版「' + currentTypeLabel + '」（保留旧版本）' }}
      </el-button>
      <span class="gen-tip">TiDB 聚合行为 + Mongo 参考历史/反馈 → LLM 或离线规则兜底，版本追加写 ai_plan</span>
    </div>

    <!-- 历史版本与对比 -->
    <el-card shadow="never" class="ver-card">
      <template #header>
        <div class="card-head-row">
          <span>MongoDB 规划历史版本（当前类型共 {{ versions.length }} 版，全量保留不覆盖）</span>
          <div class="ver-ops">
            <el-button v-if="viewingVersion !== null" size="small" text type="primary" @click="viewLatest">返回最新版本</el-button>
            <el-button size="small" round :disabled="versions.length < 2" @click="openCompare">历史版本对比</el-button>
          </div>
        </div>
      </template>
      <div v-if="versions.length" class="ver-tags">
        <el-tag v-for="v in versions" :key="v.version" size="small" class="ver-tag"
          :type="viewingVersion === v.version ? 'success' : (v.mode === 'OFFLINE_RULE' ? 'warning' : 'info')"
          :effect="viewingVersion === v.version ? 'dark' : 'plain'" @click="selectVersion(v.version)">
          v{{ v.version }} · {{ v.mode === 'OFFLINE_RULE' ? '离线规则' : (v.mode === 'LLM' ? 'LLM' : v.mode) }}
          <template v-if="v.feedback"> · 已反馈{{ v.executionRate != null ? '(' + v.executionRate + '%)' : '' }}</template>
        </el-tag>
      </div>
      <el-empty v-else description="该类型下尚未生成规划，点击上方按钮生成第一版" :image-size="50" />
      <div v-if="contextSummaryTip" class="ver-ctx">跨库参考来源：{{ contextSummaryTip }}</div>
      <div v-if="viewingVersion !== null && currentMeta" class="ver-ctx">当前查看：v{{ viewingVersion }}（{{ currentMeta.createdAt }}）<template v-if="currentMeta.feedback">｜本版执行反馈：{{ currentMeta.feedback }}</template></div>
    </el-card>

    <!-- 规划正文 -->
    <template v-if="plan">
      <div class="plan-intro"><b>规划概述：</b>{{ plan.overview }}</div>
      <el-card v-if="activeDynamicAdjustment" shadow="never" class="dyn-card">
        <template #header><b>本次生成采用的动态调整策略（结合 TiDB 行为计算）</b></template>
        <ul class="dyn-list"><li v-for="(a, i) in activeDynamicAdjustment.actions || []" :key="i">{{ a }}</li></ul>
      </el-card>

      <div class="years">
        <div class="yc" v-for="(sec, idx) in viewSections" :key="idx" :class="{ current: sec.isCurrent }">
          <div class="yc-top">
            <span class="yc-badge">{{ idx + 1 }}</span>
            <div class="yc-head"><h3>{{ sec.title }}<template v-if="sec.theme"> · {{ sec.theme }}</template></h3></div>
          </div>
          <div class="yc-body">
            <div class="yg" v-if="sec.goals?.length"><span class="yl">目标</span><div class="yt"><span class="yt-t" v-for="g in sec.goals" :key="g">{{ g }}</span></div></div>
            <div class="yg" v-if="sec.tasks?.length"><span class="yl">任务</span><div class="yt"><span class="yt-t course" v-for="t in sec.tasks" :key="t">{{ t }}</span></div></div>
            <div class="yg" v-if="sec.courses?.length"><span class="yl">课程</span><div class="yt"><span class="yt-t course" v-for="c in sec.courses" :key="c">{{ c }}</span></div></div>
            <div class="yg" v-if="sec.skills?.length"><span class="yl">技能</span><div class="yt"><span class="yt-t skill" v-for="s in sec.skills" :key="s">{{ s }}</span></div></div>
            <div class="yg" v-if="sec.resources?.length"><span class="yl">资源</span><div class="yt"><span class="yt-t" v-for="r in sec.resources" :key="r">{{ r }}</span></div></div>
            <div class="yg" v-if="sec.competitions?.length"><span class="yl">竞赛</span><div class="yt"><span class="yt-t comp" v-for="c in sec.competitions" :key="c">{{ c }}</span></div></div>
            <div v-if="sec.tips" class="yc-tip">{{ sec.tips }}</div>
          </div>
        </div>
      </div>

      <div v-if="plan.adjustments?.length" class="adj-changes">
        <el-card shadow="never"><template #header><b>相对旧版的调整说明</b></template>
          <ul class="dyn-list"><li v-for="(s, i) in plan.adjustments" :key="i">{{ s }}</li></ul>
        </el-card>
      </div>

      <div class="plan-foot">
        <el-card v-if="plan.risks?.length" shadow="never"><template #header><b>风险提醒</b></template>
          <div class="rks"><div class="rk" v-for="(r, i) in plan.risks" :key="i"><span class="rk-n">{{ i + 1 }}</span><span>{{ r }}</span></div></div>
        </el-card>
        <el-card v-if="plan.certificates?.length" shadow="never"><template #header><b>推荐证书</b></template>
          <div class="certs"><div class="ce" v-for="(c, i) in plan.certificates" :key="i">{{ c }}</div></div>
        </el-card>
      </div>

      <!-- 执行反馈与修改记录 -->
      <el-card v-if="activeVersionNumber != null" shadow="never" class="fb-card">
        <template #header><b>执行反馈与版本修改记录（写回 MongoDB ai_plan 对应版本，供下次生成参考）</b></template>
        <div v-if="currentMeta?.feedback" class="old-fb">
          最近一次反馈：<el-tag size="small" type="success">完成度 {{ currentMeta.executionRate ?? 0 }}%</el-tag> {{ currentMeta.feedback }}
        </div>
        <div class="fb-row">
          <span>自评执行完成度</span>
          <el-slider v-model="fbRate" :min="0" :max="100" show-input style="flex: 1; max-width: 420px" />
        </div>
        <el-input v-model="fbText" type="textarea" :rows="2" maxlength="500" show-word-limit
          placeholder="例如：本周高数前两章已完成，但英语单词计划完成率偏低，下周希望减少新任务量并优先补薄弱点..." />
        <div style="margin-top: 10px; display: flex; gap: 10px; align-items: center">
          <el-button type="primary" size="small" :loading="fbSubmitting" @click="submitFeedback">提交反馈到当前版本 v{{ activeVersionNumber }}</el-button>
          <span class="gen-tip">提交只更新本版的 feedback / executionRate 并追加 modifyHistory，不覆盖规划正文</span>
        </div>
        <div v-if="modifyHistory.length" class="mh-list">
          <div class="sub-title">修改与反馈轨迹（modifyHistory）</div>
          <div v-for="(m, i) in modifyHistory" :key="i" class="mh-item">[{{ m.time }}] {{ m.action }}：{{ m.detail }}</div>
        </div>
      </el-card>
    </template>
    <el-empty v-if="!plan && !generating" :description="'尚未生成「' + currentTypeLabel + '」，点击上方按钮开始跨库生成'" :image-size="80" />

    <!-- 版本对比弹窗 -->
    <el-dialog v-model="compareVisible" title="历史规划版本对比（后端 /api/plan/compare 实时比对）" width="1120px" top="4vh">
      <div class="cmp-select-bar">
        <span>基准版本 A</span>
        <el-select v-model="cmpFrom" size="small" style="width: 160px">
          <el-option v-for="v in versions" :key="v.version" :label="'v' + v.version + ' · ' + v.createdAt" :value="v.version" />
        </el-select>
        <span>对比版本 B</span>
        <el-select v-model="cmpTo" size="small" style="width: 160px">
          <el-option v-for="v in versions" :key="v.version" :label="'v' + v.version + ' · ' + v.createdAt" :value="v.version" />
        </el-select>
        <el-button type="primary" size="small" :loading="cmpLoading" @click="runCompare">执行对比</el-button>
      </div>

      <template v-if="cmpResult">
        <div class="cmp-diff-summary">
          <el-tag type="success">B 新增要点 {{ cmpResult.addedInTo?.length || 0 }} 项</el-tag>
          <el-tag type="danger">B 移除/未再建议 {{ cmpResult.removedInFrom?.length || 0 }} 项</el-tag>
        </div>
        <div v-if="cmpResult.addedInTo?.length || cmpResult.removedInFrom?.length" class="cmp-diff-tags">
          <div v-if="cmpResult.addedInTo?.length" style="margin-bottom:6px">
            <b class="add-txt">B 新增：</b><el-tag v-for="x in cmpResult.addedInTo" :key="'a'+x" type="success" size="small" style="margin:2px 4px">{{ x }}</el-tag>
          </div>
          <div v-if="cmpResult.removedInFrom?.length">
            <b class="rm-txt">A 独有：</b><el-tag v-for="x in cmpResult.removedInFrom" :key="'r'+x" type="danger" size="small" style="margin:2px 4px">{{ x }}</el-tag>
          </div>
        </div>
        <div class="cmp-cols">
          <div class="cmp-col" v-for="side in ['from', 'to']" :key="side">
            <div class="cmp-col-head">
              <b>{{ side === 'from' ? '版本 A：v' + cmpResult[side]?.version : '版本 B：v' + cmpResult[side]?.version }}</b>
              <span>{{ cmpResult[side]?.createdAt }} · {{ cmpResult[side]?.mode }}</span>
            </div>
            <p class="cmp-ov">{{ cmpResult[side]?.content?.overview }}</p>
            <div v-if="cmpResult[side]?.feedback" class="cmp-fb">执行反馈：{{ cmpResult[side].feedback }}（完成度 {{ cmpResult[side].executionRate }}%）</div>
            <div v-for="(sec, idx) in sectionsOf(cmpResult[side]?.content)" :key="idx" class="cmp-sec">
              <div class="cmp-sec-title">{{ sec.title }}<template v-if="sec.theme"> · {{ sec.theme }}</template></div>
              <ul>
                <li v-for="(it, ii) in sec.goals.concat(sec.tasks || [], sec.courses || [])" :key="ii"
                  :class="{ 'hl-add': side === 'to' && addedSet.has(it), 'hl-rm': side === 'from' && removedSet.has(it) }">{{ it }}</li>
              </ul>
            </div>
          </div>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import {
  generatePlanApi, getLatestPlanApi, getPlanVersionsApi, getPlanVersionApi,
  submitPlanFeedbackApi, comparePlanVersionsApi, getBehaviorInsightApi
} from '../api/plan'
import { getProfileApi } from '../api/profile'
import { ElMessage } from 'element-plus'

const PLAN_TYPES = [
  { value: 'FOUR_YEAR', label: '四年成长规划' },
  { value: 'WEEK', label: '本周学习计划' },
  { value: 'MONTH', label: '本月学习计划' },
  { value: 'WEAK', label: '薄弱知识点提升' },
  { value: 'COMPETITION', label: '竞赛准备计划' }
]
const YEAR_LABELS = { freshman: '大一', sophomore: '大二', junior: '大三', senior: '大四' }

const planType = ref('FOUR_YEAR')
const plan = ref(null)
const generating = ref(false)
const versions = ref([])
const viewingVersion = ref(null)
const activeVersionNumber = ref(null)
const contextSummaryTip = ref('')
const currentMeta = ref(null)
const modifyHistory = ref([])
const currentGrade = ref('')

const insight = ref({})
const insightLoading = ref(false)
const fbText = ref('')
const fbRate = ref(80)
const fbSubmitting = ref(false)

const compareVisible = ref(false)
const cmpFrom = ref(null)
const cmpTo = ref(null)
const cmpResult = ref(null)
const cmpLoading = ref(false)

const currentTypeLabel = computed(() => PLAN_TYPES.find(t => t.value === planType.value)?.label || '规划')
const weakSummary = computed(() => {
  const w = insight.value.facts?.weakCourses || []
  return w.length ? w.slice(0, 2).map(x => `${x.course_name}(${x.progress}%)`).join('、') : '无进度<60%课程'
})
const activeDynamicAdjustment = computed(() => plan.value?.dynamicAdjustment || insight.value.adjustment || null)

function sectionsOf(content) {
  if (!content) return []
  if (content.freshman) {
    return Object.keys(YEAR_LABELS).filter(k => content[k]).map(k => ({
      title: YEAR_LABELS[k], theme: content[k].theme || '', goals: content[k].goals || [],
      courses: content[k].courses || [], skills: content[k].skills || [],
      competitions: content[k].competitions || [], tasks: [], tips: content[k].tips || ''
    }))
  }
  if (Array.isArray(content.sections)) {
    return content.sections.map((s, i) => ({
      title: s.title || ('阶段 ' + (i + 1)), theme: s.theme || '', goals: s.goals || [],
      tasks: s.tasks || [], courses: [], skills: s.skills || [], resources: s.resources || [], competitions: s.competitions || [], tips: s.tips || ''
    }))
  }
  // 兜底渲染模型自由返回的其它对象型分组
  return Object.keys(content)
    .filter(k => !['overview', 'risks', 'certificates', 'adjustments', 'planType', 'dynamicAdjustment'].includes(k) && content[k] && typeof content[k] === 'object' && !Array.isArray(content[k]))
    .map(k => ({ title: k, theme: content[k].theme || '', goals: content[k].goals || [], tasks: content[k].tasks || [], courses: content[k].courses || [], skills: content[k].skills || [], resources: [], competitions: content[k].competitions || [], tips: content[k].tips || '' }))
}

const viewSections = computed(() => {
  const list = sectionsOf(plan.value)
  list.forEach(s => { s.isCurrent = Object.values(YEAR_LABELS).includes(s.title) && s.title === currentGrade.value })
  return list
})

function fmtNum(n) { return n == null ? '0' : Number(n).toLocaleString() }

const addedSet = computed(() => new Set(cmpResult.value?.addedInTo || []))
const removedSet = computed(() => new Set(cmpResult.value?.removedInFrom || []))

async function switchType(pt) {
  planType.value = pt
  plan.value = null
  viewingVersion.value = null
  activeVersionNumber.value = null
  modifyHistory.value = []
  fbText.value = ''
  contextSummaryTip.value = ''
  await loadVersionsAndLatest()
}

async function loadVersions() {
  try { versions.value = (await getPlanVersionsApi(planType.value)).data || [] } catch (e) {}
}

async function loadVersionsAndLatest() {
  await loadVersions()
  try {
    const res = await getLatestPlanApi(planType.value)
    const d = res.data
    if (d && d.content) {
      plan.value = d.content
      viewingVersion.value = d.version
      activeVersionNumber.value = d.version
      currentMeta.value = versions.value.find(x => x.version === d.version) || d
      contextSummaryTip.value = d.contextSummary || ''
      modifyHistory.value = d.modifyHistory || []
    } else {
      plan.value = null
      viewingVersion.value = null
      activeVersionNumber.value = null
    }
  } catch (e) {}
}

async function loadInsight() {
  insightLoading.value = true
  try { insight.value = (await getBehaviorInsightApi()).data || {} } catch (e) {}
  finally { insightLoading.value = false }
}

onMounted(async () => {
  try { const profile = (await getProfileApi()).data; currentGrade.value = profile?.grade || '' } catch (e) {}
  await Promise.all([loadVersionsAndLatest(), loadInsight()])
})

async function handleGenerate() {
  generating.value = true
  try {
    const res = await generatePlanApi(planType.value)
    plan.value = res.data
    await loadVersions()
    viewingVersion.value = null
    await viewLatest()
    ElMessage.success(`「${currentTypeLabel.value}」已生成并追加新版本（历史版本全部保留）`)
  } catch (e) {
    if (!/档案|初始化/.test(e?.message || '')) ElMessage.error('生成失败：' + (e?.response?.data?.message || e?.message || '请稍后重试'))
  } finally {
    generating.value = false
  }
}

async function selectVersion(v) {
  try {
    const res = await getPlanVersionApi(v, planType.value)
    if (res.data) {
      plan.value = res.data
      viewingVersion.value = v
      activeVersionNumber.value = v
      currentMeta.value = versions.value.find(x => x.version === v) || null
      contextSummaryTip.value = currentMeta.value?.contextSummary || ''
      fbText.value = currentMeta.value?.feedback || ''
      fbRate.value = currentMeta.value?.executionRate ?? 80
      try {
        const latest = (await getLatestPlanApi(planType.value)).data
        // 拉取该版本 modifyHistory（对比接口或重新读取详情）——直接通过 compare 单版本获取完整元信息
        const cmp = (await comparePlanVersionsApi(planType.value, v, v)).data
        modifyHistory.value = cmp?.from?.modifyHistory || []
      } catch (err) { modifyHistory.value = [] }
    }
  } catch (e) { ElMessage.error('加载历史版本失败') }
}

async function viewLatest() {
  try {
    const res = await getLatestPlanApi(planType.value)
    const d = res.data
    if (d && d.content) {
      plan.value = d.content
      viewingVersion.value = null
      activeVersionNumber.value = d.version
      currentMeta.value = versions.value.find(x => x.version === d.version) || d
      contextSummaryTip.value = d.contextSummary || ''
      modifyHistory.value = d.modifyHistory || []
      fbText.value = currentMeta.value?.feedback || ''
      fbRate.value = currentMeta.value?.executionRate ?? 80
    } else {
      plan.value = null
      activeVersionNumber.value = null
    }
  } catch (e) {}
}

async function submitFeedback() {
  if (!fbText.value.trim()) { ElMessage.warning('请填写执行反馈内容'); return }
  if (activeVersionNumber.value == null) { ElMessage.warning('请先选择要反馈的版本'); return }
  fbSubmitting.value = true
  try {
    const res = await submitPlanFeedbackApi({
      planType: planType.value, version: activeVersionNumber.value,
      feedback: fbText.value, executionRate: fbRate.value
    })
    modifyHistory.value = res.data.modifyHistory || []
    currentMeta.value = { ...(currentMeta.value || {}), feedback: res.data.feedback, executionRate: res.data.executionRate }
    await loadVersions()
    ElMessage.success('执行反馈已写入 MongoDB，下次生成将参考该反馈动态调整')
  } catch (e) { ElMessage.error('反馈保存失败：' + (e?.response?.data?.message || e?.message || '')) }
  finally { fbSubmitting.value = false }
}

function openCompare() {
  if (versions.value.length < 2) return
  cmpFrom.value = versions.value[versions.value.length - 1].version
  cmpTo.value = versions.value[0].version
  cmpResult.value = null
  compareVisible.value = true
  runCompare()
}

async function runCompare() {
  if (cmpFrom.value == null || cmpTo.value == null) return
  cmpLoading.value = true
  try {
    cmpResult.value = (await comparePlanVersionsApi(planType.value, cmpFrom.value, cmpTo.value)).data
  } catch (e) { ElMessage.error('版本对比失败') }
  finally { cmpLoading.value = false }
}
</script>

<style scoped>
.plan-page { max-width: 1080px; margin: 0 auto; padding-bottom: 20px; }
.plan-hero { text-align: center; padding: 18px 0 16px; }
.plan-hero h1 { font-size: 25px; font-weight: 700; color: var(--text-strong); margin-bottom: 8px; }
.plan-hero p { color: var(--text-sub-c); font-size: 13.5px; max-width: 860px; margin: 0 auto 16px; line-height: 1.6; }
.seg-bar { display: inline-flex; background: var(--seg-track, rgba(128,128,128,.12)); padding: 4px; border-radius: 10px; flex-wrap: wrap; gap: 4px; }
.seg-btn { border: none; background: transparent; color: var(--text-sub-c); font-size: 13.5px; font-weight: 500; padding: 7px 16px; border-radius: 8px; cursor: pointer; transition: all .18s; }
.seg-btn.active { background: var(--seg-active, #fff); color: var(--signal); font-weight: 600; box-shadow: 0 2px 8px rgba(0,0,0,.08); }
.card-head-row { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 13.5px; color: var(--text-strong); }
.insight-card { margin-bottom: 14px; }
.fact-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 10px; }
.fact-box { background: var(--accent-soft, rgba(139,195,74,.08)); padding: 10px 12px; border-radius: 8px; display: flex; flex-direction: column; gap: 3px; }
.fact-box b { font-size: 19px; color: var(--text-strong); }
.f-label { font-size: 11.5px; color: var(--text-sub-c); }
.fact-box small { font-size: 11px; color: var(--text-sub-c); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.adj-preview { margin-top: 10px; font-size: 12.5px; color: var(--text-sub-c); }
.adj-preview ul, .dyn-list { margin: 4px 0 0; padding-left: 20px; color: var(--text-sub-c); line-height: 1.7; font-size: 12.5px; }
.gen-bar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.gen-tip { font-size: 12px; color: var(--text-sub-c); }
.ver-card { margin-bottom: 14px; }
.ver-ops { display: flex; align-items: center; gap: 6px; }
.ver-tags { display: flex; flex-wrap: wrap; gap: 7px; }
.ver-tag { cursor: pointer; }
.ver-ctx { margin-top: 10px; font-size: 12px; color: var(--text-sub-c); }
.plan-intro { padding: 14px 20px; border-radius: var(--radius, 10px); background: var(--accent-soft, rgba(139,195,74,.08)); margin-bottom: 14px; font-size: 14px; color: var(--text-strong); line-height: 1.7; }
.dyn-card { margin-bottom: 14px; }
.years { display: flex; flex-direction: column; gap: 12px; margin-bottom: 16px; }
.yc { background: var(--subtle-bg-c, rgba(128,128,128,.05)); border-radius: 10px; border: 1px solid var(--border, rgba(128,128,128,.2)); padding: 18px 22px; }
.yc.current { border-color: var(--signal); }
.yc-top { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; }
.yc-badge { width: 30px; height: 30px; border-radius: 8px; display: flex; align-items: center; justify-content: center; background: var(--signal); color: #fff; font-weight: 700; font-size: 14px; }
.yc-head h3 { font-size: 15.5px; margin: 0; color: var(--text-strong); }
.yc-body { display: flex; flex-direction: column; gap: 8px; }
.yg { display: flex; align-items: flex-start; gap: 10px; }
.yl { font-size: 12px; font-weight: 600; color: var(--text-sub-c); min-width: 32px; padding-top: 4px; }
.yt { display: flex; flex-wrap: wrap; gap: 5px; }
.yt-t { padding: 3px 10px; border-radius: 20px; font-size: 12.5px; background: var(--accent-soft); color: var(--text-strong); }
.yt-t.course { color: var(--signal); }
.yt-t.skill { color: #66BB6A; }
.yt-t.comp { color: #EF5350; }
.yc-tip { padding: 8px 12px; border-radius: 6px; background: rgba(245,165,36,.10); border-left: 2px solid rgba(245,165,36,.5); font-size: 12.5px; color: var(--text-sub-c); }
.plan-foot { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin: 14px 0; }
.rks { display: flex; flex-direction: column; gap: 6px; }
.rk { display: flex; align-items: center; gap: 8px; font-size: 13px; color: var(--text-sub-c); }
.rk-n { width: 20px; height: 20px; border-radius: 5px; font-size: 11px; display: flex; align-items: center; justify-content: center; background: var(--accent-soft); color: var(--signal); }
.certs { display: grid; grid-template-columns: 1fr 1fr; gap: 7px; }
.ce { padding: 8px 10px; border-radius: 6px; font-size: 13px; color: var(--text-sub-c); background: var(--accent-soft); }
.fb-card { margin-bottom: 20px; }
.old-fb { font-size: 13px; color: var(--text-sub-c); margin-bottom: 10px; }
.fb-row { display: flex; align-items: center; gap: 14px; font-size: 13px; color: var(--text-strong); margin-bottom: 8px; }
.mh-list { margin-top: 14px; border-top: 1px dashed var(--border, rgba(128,128,128,.3)); padding-top: 10px; }
.sub-title { font-size: 12.5px; font-weight: 600; color: var(--text-strong); margin-bottom: 6px; }
.mh-item { font-size: 12px; color: var(--text-sub-c); padding: 3px 0; }
.cmp-select-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; font-size: 13px; }
.cmp-diff-summary { display: flex; gap: 8px; margin-bottom: 8px; }
.cmp-diff-tags { font-size: 12px; margin-bottom: 12px; }
.add-txt { color: #43A047; }
.rm-txt { color: #E53935; }
.cmp-cols { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; max-height: 58vh; overflow: auto; }
.cmp-col { border: 1px solid var(--border, rgba(128,128,128,.25)); border-radius: 8px; padding: 14px; }
.cmp-col-head { display: flex; justify-content: space-between; font-size: 13px; color: var(--text-strong); }
.cmp-col-head span { color: var(--text-sub-c); font-size: 12px; }
.cmp-ov { font-size: 13px; color: var(--text-strong); background: var(--accent-soft); padding: 8px; border-radius: 6px; }
.cmp-fb { font-size: 12px; color: var(--signal); margin-bottom: 8px; }
.cmp-sec { margin-bottom: 10px; }
.cmp-sec-title { font-weight: 600; font-size: 13px; color: var(--text-strong); }
.cmp-sec ul { margin: 4px 0; padding-left: 20px; font-size: 12.5px; color: var(--text-sub-c); }
.cmp-sec li { padding: 2px 4px; }
.cmp-sec li.hl-add { background: rgba(67,160,71,.15); color: #43A047; border-radius: 4px; }
.cmp-sec li.hl-rm { background: rgba(229,57,53,.12); color: #E53935; border-radius: 4px; text-decoration: line-through; }

@media (max-width: 960px) {
  .fact-grid { grid-template-columns: repeat(2, 1fr); }
  .plan-foot, .cmp-cols { grid-template-columns: 1fr; }
}
</style>
