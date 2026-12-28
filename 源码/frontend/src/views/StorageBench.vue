<template>
  <div class="sb-page">
    <div class="sb-hero">
      <div>
        <h1>存储性能测试中心</h1>
        <p>针对虚拟机 TiDB（3 副本 TiKV）与 MongoDB 集群执行真实压测：批量写、单查询、并发 10/50/100、热点读写、大文档读写与空间统计</p>
      </div>
      <div class="hero-actions">
        <el-button size="small" type="success" plain round :loading="loadingAny" @click="runFullDemo">一键依次跑核心套件</el-button>
        <el-button size="small" round @click="loadHistory">刷新记录</el-button>
        <el-button size="small" type="warning" plain round @click="cleanBench">清空压测残留数据</el-button>
      </div>
    </div>

    <!-- 1. 批量写入 + 2. 单查询 -->
    <div class="grid-2">
      <el-card shadow="never" class="panel">
        <template #header><b>① 批量写入吞吐（自增主键 vs AUTO_RANDOM 对照）</b></template>
        <div class="ctrl-row">
          <span>目标表</span>
          <el-radio-group v-model="bw.tableType" size="small">
            <el-radio-button label="AUTO_INC">bench_write_test (自增)</el-radio-button>
            <el-radio-button label="AUTO_RANDOM">bench_write_opt (AUTO_RANDOM)</el-radio-button>
          </el-radio-group>
        </div>
        <div class="ctrl-row">
          <span>并发数</span>
          <el-input-number v-model="bw.concurrency" :min="1" :max="100" size="small" />
          <span>写入行数</span>
          <el-input-number v-model="bw.totalRows" :min="2000" :max="100000" :step="2000" size="small" />
          <el-button type="primary" size="small" :loading="bwLoading" @click="doBatchWrite">执行批量写</el-button>
        </div>
        <div v-if="lastBw" class="result-strip">
          <div><b>{{ lastBw.stats.throughput === 'ROWS_PER_SEC' ? (lastBw.stats.qps + ' 行/秒') : '' }}</b><span>写入吞吐</span></div>
          <div><b>{{ lastBw.stats.elapsedSec }} s</b><span>总耗时</span></div>
          <div><b>{{ lastBw.stats.p95Ms }} ms</b><span>P95 批次延迟</span></div>
          <div><b>{{ lastBw.stats.successRatePct }}%</b><span>批次成功率</span></div>
        </div>
      </el-card>

      <el-card shadow="never" class="panel">
        <template #header><b>② 单查询延迟测试（learning_behavior_event 百万行点查）</b></template>
        <div class="ctrl-row">
          <span>并发数</span>
          <el-input-number v-model="sq.concurrency" :min="1" :max="100" size="small" />
          <span>持续秒数</span>
          <el-input-number v-model="sq.durationSec" :min="1" :max="10" size="small" />
          <el-button type="primary" size="small" :loading="sqLoading" @click="doSingleQuery">执行单查询压测</el-button>
        </div>
        <div v-if="lastSq" class="result-strip">
          <div><b>{{ lastSq.stats.qps }}</b><span>QPS</span></div>
          <div><b>{{ lastSq.stats.p50Ms }} ms</b><span>P50</span></div>
          <div><b>{{ lastSq.stats.p95Ms }} ms</b><span>P95</span></div>
          <div><b>{{ lastSq.stats.p99Ms }} ms</b><span>P99</span></div>
        </div>
        <div ref="latChartRef" v-show="lastSq" class="mini-chart"></div>
      </el-card>
    </div>

    <!-- 3. 并发 10/50/100 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="panel-head">
          <b>③ 并发梯度压测（10 / 50 / 100 对比）</b>
          <div class="ctrl-inline">
            <el-select v-model="cs.workload" size="small" style="width: 220px">
              <el-option label="主键点读 (POINT_READ)" value="POINT_READ" />
              <el-option label="热点课程读 (HOT_READ)" value="HOT_READ" />
              <el-option label="单行写入 (POINT_WRITE)" value="POINT_WRITE" />
            </el-select>
            <span>每档时长</span>
            <el-input-number v-model="cs.durationSec" :min="2" :max="10" size="small" />
            <el-button type="primary" size="small" :loading="csLoading" @click="doConcurrency">执行 10/50/100 梯度</el-button>
          </div>
        </div>
      </template>
      <div v-if="suiteData.length">
        <el-table :data="suiteData" size="small" border>
          <el-table-column prop="label" label="测试项" min-width="200" />
          <el-table-column prop="concurrency" label="并发" width="70" />
          <el-table-column prop="qps" label="QPS / 吞吐" width="120" sortable />
          <el-table-column prop="avgMs" label="平均(ms)" width="95" />
          <el-table-column prop="p50Ms" label="P50(ms)" width="90" />
          <el-table-column prop="p95Ms" label="P95(ms)" width="90" />
          <el-table-column prop="p99Ms" label="P99(ms)" width="90" />
          <el-table-column prop="totalOps" label="完成请求数" width="115" />
        </el-table>
        <div ref="suiteChartRef" class="big-chart"></div>
      </div>
      <el-empty v-else description="点击右上角「执行 10/50/100 梯度」生成并发对比表与趋势图" :image-size="60" />
    </el-card>

    <!-- 4. 热点读写 + 5. 大文档 -->
    <div class="grid-2">
      <el-card shadow="never" class="panel">
        <template #header>
          <div class="panel-head">
            <b>④ 热点读写对比</b>
            <el-button type="primary" size="small" :loading="hsLoading" @click="doHotspot">执行热点读写对比</el-button>
          </div>
        </template>
        <el-table v-if="hotData.length" :data="hotData" size="small" border>
          <el-table-column prop="label" label="负载模式" min-width="155" />
          <el-table-column prop="qps" label="QPS" width="90" />
          <el-table-column prop="p95Ms" label="P95(ms)" width="85" />
          <el-table-column prop="p99Ms" label="P99(ms)" width="85" />
        </el-table>
        <div ref="hotChartRef" v-show="hotData.length" class="big-chart"></div>
      </el-card>

      <el-card shadow="never" class="panel">
        <template #header><b>⑤ MongoDB 大文档读写测试</b></template>
        <div class="ctrl-row">
          <span>文档大小(KB)</span>
          <el-select v-model="bd.docSizeKb" size="small" style="width: 100px">
            <el-option :value="60" label="60 KB" />
            <el-option :value="120" label="120 KB" />
            <el-option :value="180" label="180 KB" />
          </el-select>
          <span>写/读</span>
          <el-input-number v-model="bd.writeDocs" :min="50" :max="1000" :step="50" size="small" />
          <el-button type="primary" size="small" :loading="bdLoading" @click="doBigDoc">执行大文档测试</el-button>
        </div>
        <div v-if="bdResult" class="bd-res">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="写入吞吐">{{ bdResult.writeStats.qps }} docs/s</el-descriptions-item>
            <el-descriptions-item label="读取吞吐">{{ bdResult.readStats.qps }} docs/s</el-descriptions-item>
            <el-descriptions-item label="写入 P95/P99">{{ bdResult.writeStats.p95Ms }} / {{ bdResult.writeStats.p99Ms }} ms</el-descriptions-item>
            <el-descriptions-item label="读取 P95/P99">{{ bdResult.readStats.p95Ms }} / {{ bdResult.readStats.p99Ms }} ms</el-descriptions-item>
            <el-descriptions-item label="写入后逻辑大小">{{ bdResult.spaceAfterWrite.logicalMB }} MB</el-descriptions-item>
            <el-descriptions-item label="WiredTiger 压缩后">{{ bdResult.spaceAfterWrite.storageMB }} MB（压缩 {{ bdResult.spaceAfterWrite.compressionRatioPct }}%）</el-descriptions-item>
          </el-descriptions>
        </div>
      </el-card>
    </div>

    <!-- 6. 空间统计 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="panel-head">
          <b>⑥ 存储空间统计</b>
          <el-button size="small" type="primary" plain :loading="spLoading" @click="loadSpace">刷新空间统计</el-button>
        </div>
      </template>
      <div class="grid-2" v-if="space">
        <div>
          <div class="sub-title">TiDB 主要关系表空间（单副本逻辑值）</div>
          <el-table :data="space.tidbTables.slice(0, 10)" size="small" max-height="320">
            <el-table-column prop="name" label="表名" min-width="180" show-overflow-tooltip />
            <el-table-column prop="dataMB" label="数据(MB)" width="100" />
            <el-table-column prop="indexMB" label="索引(MB)" width="100" />
          </el-table>
        </div>
        <div>
          <div class="sub-title">MongoDB 集合压缩与占用</div>
          <el-table :data="space.mongoCollections" size="small">
            <el-table-column prop="collection" label="集合名" min-width="150" />
            <el-table-column prop="count" label="文档数" width="100" />
            <el-table-column prop="sizeMB" label="逻辑(MB)" width="95" />
            <el-table-column prop="storageMB" label="磁盘(MB)" width="95" />
            <el-table-column prop="compressionRatioPct" label="压缩率(%)" width="100" />
          </el-table>
        </div>
      </div>
      <p v-if="space" class="note">{{ space.note }}</p>
    </el-card>

    <!-- 全部测试历史汇总表 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="panel-head">
          <b>全部测试记录汇总表</b>
          <el-button size="small" round @click="exportCsv">导出汇总 CSV</el-button>
        </div>
      </template>
      <el-table :data="allRows" size="small" stripe max-height="380" border>
        <el-table-column prop="timestamp" label="时间" width="155" />
        <el-table-column prop="label" label="测试项" min-width="220" show-overflow-tooltip />
        <el-table-column prop="concurrency" label="并发" width="65" />
        <el-table-column prop="qps" label="QPS/吞吐" width="105" sortable />
        <el-table-column prop="avgMs" label="Avg(ms)" width="85" />
        <el-table-column prop="p50Ms" label="P50(ms)" width="85" />
        <el-table-column prop="p95Ms" label="P95(ms)" width="85" />
        <el-table-column prop="p99Ms" label="P99(ms)" width="85" />
        <el-table-column prop="totalOps" label="完成数" width="95" />
        <el-table-column prop="failCount" label="失败数" width="75" />
      </el-table>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, nextTick, onBeforeUnmount } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage } from 'element-plus'
import { runBatchWriteApi, runReadTestApi, runConcurrencySuiteApi, runHotspotSuiteApi, runBigDocApi, getBenchSpaceApi, getBenchHistoryApi, cleanupBenchApi } from '../api/storageBench'

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const bw = reactive({ tableType: 'AUTO_INC', concurrency: 10, totalRows: 10000 })
const sq = reactive({ concurrency: 10, durationSec: 3 })
const cs = reactive({ workload: 'POINT_READ', durationSec: 3 })
const bd = reactive({ docSizeKb: 120, writeDocs: 300 })

const bwLoading = ref(false), sqLoading = ref(false), csLoading = ref(false), hsLoading = ref(false), bdLoading = ref(false), spLoading = ref(false)
const loadingAny = computed(() => bwLoading.value || sqLoading.value || csLoading.value || hsLoading.value || bdLoading.value)

const lastBw = ref(null), lastSq = ref(null), bdResult = ref(null), space = ref(null)
const suiteData = ref([]), hotData = ref([]), historyList = ref([])

const latChartRef = ref(null), suiteChartRef = ref(null), hotChartRef = ref(null)
let chartInst = {}

function statRow(x) { return { timestamp: x.timestamp, label: x.label, ...(x.stats || {}) } }
const allRows = computed(() => {
  const direct = historyList.value.filter(x => x.stats).map(statRow)
  return direct
})

function makeChart(refEl, key, option) {
  if (!refEl) return
  if (chartInst[key]) chartInst[key].dispose()
  const c = echarts.init(refEl)
  c.setOption(option)
  chartInst[key] = c
}

function renderSuiteChart() {
  const rows = suiteData.value
  makeChart(suiteChartRef.value, 'suite', {
    tooltip: { trigger: 'axis' },
    legend: { data: ['QPS / 吞吐', 'P95(ms)', 'P99(ms)'], top: 0 },
    grid: { left: 70, right: 65, top: 35, bottom: 35 },
    xAxis: { type: 'category', data: rows.map(r => '并发 ' + r.concurrency) },
    yAxis: [{ type: 'value', name: 'QPS' }, { type: 'value', name: 'ms' }],
    series: [
      { name: 'QPS / 吞吐', type: 'bar', itemStyle: { color: '#4CAF50' }, data: rows.map(r => r.qps) },
      { name: 'P95(ms)', type: 'line', yAxisIndex: 1, itemStyle: { color: '#FF9800' }, data: rows.map(r => r.p95Ms) },
      { name: 'P99(ms)', type: 'line', yAxisIndex: 1, itemStyle: { color: '#F44336' }, data: rows.map(r => r.p99Ms) }
    ]
  })
}

async function doBatchWrite() {
  bwLoading.value = true
  try {
    const r = await runBatchWriteApi(bw)
    lastBw.value = r.data
    await loadHistory()
    ElMessage.success('批量写入完成：' + r.data.stats.qps + ' 行/秒')
  } catch (e) { ElMessage.error('批量写测试失败：' + (e?.message || '')) }
  finally { bwLoading.value = false }
}

async function doSingleQuery() {
  sqLoading.value = true
  try {
    const r = await runReadTestApi({ workload: 'POINT_READ', concurrency: sq.concurrency, durationSec: sq.durationSec })
    lastSq.value = r.data
    await loadHistory()
    await nextTick()
    const s = r.data.stats
    makeChart(latChartRef.value, 'lat', {
      tooltip: {}, grid: { left: 50, right: 20, top: 15, bottom: 25 },
      xAxis: { type: 'category', data: ['P50', 'P90', 'P95', 'P99', 'Max'] },
      yAxis: { type: 'value', name: 'ms' },
      series: [{ type: 'bar', itemStyle: { color: '#42A5F5' }, data: [s.p50Ms, s.p90Ms, s.p95Ms, s.p99Ms, s.maxMs] }]
    })
  } catch (e) { ElMessage.error('单查询测试失败') }
  finally { sqLoading.value = false }
}

async function doConcurrency() {
  csLoading.value = true
  try {
    const r = await runConcurrencySuiteApi({ workload: cs.workload, levels: [10, 50, 100], durationSec: cs.durationSec })
    suiteData.value = (r.data.items || []).map(statRow)
    await loadHistory()
    await nextTick()
    renderSuiteChart()
  } catch (e) { ElMessage.error('并发梯度测试失败') }
  finally { csLoading.value = false }
}

async function doHotspot() {
  hsLoading.value = true
  try {
    const r = await runHotspotSuiteApi({ concurrency: 20, durationSec: 3 })
    hotData.value = (r.data.items || []).map(statRow)
    await loadHistory()
    await nextTick()
    makeChart(hotChartRef.value, 'hot', {
      tooltip: { trigger: 'axis' }, legend: { data: ['QPS', 'P95(ms)'], top: 0 },
      grid: { left: 60, right: 60, top: 35, bottom: 45 },
      xAxis: { type: 'category', data: hotData.value.map(x => x.label.split(' · ')[0]), axisLabel: { interval: 0, fontSize: 11 } },
      yAxis: [{ type: 'value', name: 'QPS' }, { type: 'value', name: 'P95ms' }],
      series: [
        { name: 'QPS', type: 'bar', itemStyle: { color: '#26A69A' }, data: hotData.value.map(x => x.qps) },
        { name: 'P95(ms)', type: 'line', yAxisIndex: 1, itemStyle: { color: '#EF5350' }, data: hotData.value.map(x => x.p95Ms) }
      ]
    })
  } catch (e) { ElMessage.error('热点对比失败') }
  finally { hsLoading.value = false }
}

async function doBigDoc() {
  bdLoading.value = true
  try {
    const r = await runBigDocApi(bd)
    bdResult.value = r.data
    await loadHistory()
  } catch (e) { ElMessage.error('大文档测试失败') }
  finally { bdLoading.value = false }
}

async function loadSpace() {
  spLoading.value = true
  try { space.value = (await getBenchSpaceApi()).data } catch (e) { ElMessage.error('空间统计失败') }
  finally { spLoading.value = false }
}

async function loadHistory() {
  try { historyList.value = (await getBenchHistoryApi()).data || [] } catch (e) {}
}

async function cleanBench() {
  try {
    const r = await cleanupBenchApi()
    ElMessage.success(r.data.message || '已清理压测专用数据')
    await loadSpace()
  } catch (e) { ElMessage.error('清理失败') }
}

async function runFullDemo() {
  await doSingleQuery()
  await doConcurrency()
  await doHotspot()
  await doBigDoc()
  await loadSpace()
  ElMessage.success('核心压测套件已全部执行完毕')
}

function exportCsv() {
  const head = ['时间', '测试项', '并发', '吞吐(QPS或行每秒)', '平均延迟ms', 'P50ms', 'P90ms', 'P95ms', 'P99ms', '完成数', '失败数']
  const lines = [head.join(',')]
  for (const r of allRows.value) {
    lines.push([r.timestamp, '"' + r.label + '"', r.concurrency, r.qps, r.avgMs, r.p50Ms, r.p90Ms, r.p95Ms, r.p99Ms, r.totalOps, r.failCount].join(','))
  }
  const blob = new Blob(['﻿' + lines.join('\n')], { type: 'text/csv;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = 'storage-bench-summary.csv'
  a.click()
}

function onResize() { Object.values(chartInst).forEach(c => c.resize()) }
onMounted(() => { window.addEventListener('resize', onResize); loadHistory(); loadSpace() })
onBeforeUnmount(() => { window.removeEventListener('resize', onResize); Object.values(chartInst).forEach(c => c.dispose()) })
</script>

<style scoped>
.sb-page { max-width: 1260px; margin: 0 auto; padding-bottom: 30px; }
.sb-hero { display: flex; justify-content: space-between; align-items: flex-end; flex-wrap: wrap; gap: 12px; margin-bottom: 18px; }
.sb-hero h1 { font-size: 23px; color: var(--ink, #1f2937); margin-bottom: 6px; }
.sb-hero p { color: var(--mist, #6b7280); font-size: 13px; margin: 0; }
.hero-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.panel { margin-bottom: 14px; }
.panel-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.ctrl-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 13px; margin-bottom: 12px; }
.ctrl-inline { display: flex; align-items: center; gap: 8px; font-size: 12.5px; }
.result-strip { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; background: rgba(76,175,80,.07); border-radius: 8px; padding: 12px; margin-top: 8px; text-align: center; }
.result-strip b { display: block; font-size: 17px; color: var(--ink, #1f2937); }
.result-strip span { font-size: 12px; color: var(--mist, #6b7280); }
.mini-chart { height: 190px; margin-top: 10px; }
.big-chart { height: 290px; margin-top: 14px; }
.sub-title { font-size: 13px; font-weight: 600; margin-bottom: 8px; color: var(--ink); }
.note { font-size: 12px; color: var(--mist); margin: 10px 0 0; }
@media (max-width: 980px) { .grid-2 { grid-template-columns: 1fr; } }
</style>
