<template>
  <div class="sb-page">
    <div class="sb-hero">
      <div>
        <h1>异构数据库存储性能测试中心</h1>
        <p>针对虚拟机 TiDB（3 副本 TiKV）与 MongoDB 三节点副本集执行真实压测：批量写、四类单查询、10/50/100 并发、热点读写、大文档与空间统计，结果自动落 TiDB 持久化</p>
      </div>
      <div class="hero-actions">
        <el-button size="small" type="success" plain round :loading="loadingAny" @click="runFullDemo">一键依次跑核心套件</el-button>
        <el-button size="small" round @click="loadHistory">刷新记录</el-button>
        <el-button v-if="isAdmin" size="small" type="warning" plain round @click="cleanBench">清空压测残留数据</el-button>
      </div>
    </div>

    <!-- 1. 批量写入 + 2. 单查询 -->
    <div class="grid-2">
      <el-card shadow="never" class="panel">
        <template #header><b>① 批量写入吞吐（自增主键 vs AUTO_RANDOM 对照）</b></template>
        <div class="ctrl-row">
          <span>目标表</span>
          <el-radio-group v-model="bw.tableType" size="small">
            <el-radio-button label="AUTO_INC">bench_write_test（自增）</el-radio-button>
            <el-radio-button label="AUTO_RANDOM">bench_write_opt（AUTO_RANDOM）</el-radio-button>
          </el-radio-group>
        </div>
        <div class="ctrl-row">
          <span>写入行数</span>
          <el-radio-group v-model="bw.totalRows" size="small">
            <el-radio-button :label="1000">1000</el-radio-button>
            <el-radio-button :label="10000">10000</el-radio-button>
            <el-radio-button :label="50000">50000</el-radio-button>
            <el-radio-button :label="100000">100000</el-radio-button>
          </el-radio-group>
        </div>
        <div class="ctrl-row">
          <span>并发数</span>
          <el-radio-group v-model="bw.concurrency" size="small">
            <el-radio-button :label="10">10</el-radio-button>
            <el-radio-button :label="50">50</el-radio-button>
            <el-radio-button :label="100">100</el-radio-button>
          </el-radio-group>
          <el-button type="primary" size="small" :loading="bwLoading" @click="doBatchWrite">执行批量写</el-button>
        </div>
        <div v-if="lastBw" class="result-strip">
          <div><b>{{ lastBw.stats.qps }}</b><span>写入吞吐(行/s)</span></div>
          <div><b>{{ lastBw.stats.elapsedSec }} s</b><span>总耗时</span></div>
          <div><b>{{ lastBw.stats.p95Ms }} ms</b><span>P95 批次延迟</span></div>
          <div><b>{{ lastBw.stats.totalOps }} / {{ lastBw.stats.failCount }}</b><span>成功行 / 失败批</span></div>
        </div>
      </el-card>

      <el-card shadow="never" class="panel">
        <template #header><b>② 单查询测试（主键点查 / 普通索引 / 范围 / Mongo 条件）</b></template>
        <div class="ctrl-row">
          <span>查询类型</span>
          <el-select v-model="sq.workload" size="small" style="width: 270px">
            <el-option label="主键点查询（event_id 等值）" value="POINT_READ" />
            <el-option label="普通索引查询（idx_event_user_time）" value="INDEX_READ" />
            <el-option label="范围查询（idx_event_time 时间区间）" value="RANGE_READ" />
            <el-option label="MongoDB 条件查询（userId 复合索引）" value="MONGO_COND_READ" />
          </el-select>
        </div>
        <div class="ctrl-row">
          <span>并发数</span>
          <el-radio-group v-model="sq.concurrency" size="small">
            <el-radio-button :label="10">10</el-radio-button>
            <el-radio-button :label="50">50</el-radio-button>
            <el-radio-button :label="100">100</el-radio-button>
          </el-radio-group>
          <span>时长</span>
          <el-input-number v-model="sq.durationSec" :min="1" :max="10" size="small" />
          <el-button type="primary" size="small" :loading="sqLoading" @click="doSingleQuery">执行单查询测试</el-button>
        </div>
        <div v-if="lastSq" class="result-strip">
          <div><b>{{ lastSq.stats.qps }}</b><span>QPS</span></div>
          <div><b>{{ lastSq.stats.p50Ms }} ms</b><span>P50</span></div>
          <div><b>{{ lastSq.stats.p95Ms }} ms</b><span>P95</span></div>
          <div><b>{{ lastSq.stats.p99Ms }} ms</b><span>P99</span></div>
        </div>
        <div v-if="lastSq" class="sub-note">
          请求总数 {{ lastSq.stats.totalRequests }} ｜ 成功 {{ lastSq.stats.successCount }} ｜ 失败 {{ lastSq.stats.failCount }} ｜ 错误率 {{ lastSq.stats.errorRatePct }}%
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
            <el-select v-model="cs.workload" size="small" style="width: 260px">
              <el-option label="主键点读 (POINT_READ)" value="POINT_READ" />
              <el-option label="普通索引查询 (INDEX_READ)" value="INDEX_READ" />
              <el-option label="范围查询 (RANGE_READ)" value="RANGE_READ" />
              <el-option label="MongoDB 条件查询 (MONGO_COND_READ)" value="MONGO_COND_READ" />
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
          <el-table-column prop="label" label="测试项" min-width="210" show-overflow-tooltip />
          <el-table-column prop="concurrency" label="并发" width="65" />
          <el-table-column prop="totalRequests" label="请求总数" width="95" />
          <el-table-column prop="totalOps" label="成功数" width="95" />
          <el-table-column prop="failCount" label="失败数" width="75" />
          <el-table-column prop="qps" label="QPS / 吞吐" width="115" sortable />
          <el-table-column prop="avgMs" label="平均(ms)" width="90" />
          <el-table-column prop="p50Ms" label="P50(ms)" width="85" />
          <el-table-column prop="p95Ms" label="P95(ms)" width="85" />
          <el-table-column prop="p99Ms" label="P99(ms)" width="85" />
          <el-table-column prop="errorRatePct" label="错误率(%)" width="90" />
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
            <div class="ctrl-inline">
              <span>并发</span>
              <el-select v-model="hsConc" size="small" style="width: 82px">
                <el-option :value="10" label="10" />
                <el-option :value="20" label="20" />
                <el-option :value="50" label="50" />
                <el-option :value="100" label="100" />
              </el-select>
              <el-button type="primary" size="small" :loading="hsLoading" @click="doHotspot">执行热点读写对比</el-button>
            </div>
          </div>
        </template>
        <el-table v-if="hotData.length" :data="hotData" size="small" border>
          <el-table-column prop="label" label="负载模式（普通 vs 热点）" min-width="180" show-overflow-tooltip />
          <el-table-column prop="qps" label="QPS" width="90" />
          <el-table-column prop="p95Ms" label="P95(ms)" width="85" />
          <el-table-column prop="p99Ms" label="P99(ms)" width="85" />
        </el-table>
        <div ref="hotChartRef" v-show="hotData.length" class="big-chart"></div>
      </el-card>

      <el-card shadow="never" class="panel">
        <template #header><b>⑤ MongoDB 大文档读写测试</b></template>
        <div class="ctrl-row">
          <span>文档大小</span>
          <el-radio-group v-model="bd.docSizeKb" size="small">
            <el-radio-button :label="10">10KB</el-radio-button>
            <el-radio-button :label="50">50KB</el-radio-button>
            <el-radio-button :label="120">120KB</el-radio-button>
            <el-radio-button :label="500">500KB</el-radio-button>
          </el-radio-group>
        </div>
        <div class="ctrl-row">
          <span>写入篇数</span>
          <el-input-number v-model="bd.writeDocs" :min="50" :max="1000" :step="50" size="small" />
          <span>并发</span>
          <el-select v-model="bd.concurrency" size="small" style="width: 80px">
            <el-option :value="10" label="10" />
            <el-option :value="20" label="20" />
            <el-option :value="50" label="50" />
          </el-select>
          <el-button type="primary" size="small" :loading="bdLoading" @click="doBigDoc">执行大文档测试</el-button>
        </div>
        <div v-if="bdResult" class="bd-res">
          <el-descriptions :column="2" border size="small">
            <el-descriptions-item label="写入吞吐">{{ bdResult.writeStats.qps }} docs/s</el-descriptions-item>
            <el-descriptions-item label="读取吞吐">{{ bdResult.readStats.qps }} docs/s</el-descriptions-item>
            <el-descriptions-item label="写入 P50/P99">{{ bdResult.writeStats.p50Ms }} / {{ bdResult.writeStats.p99Ms }} ms</el-descriptions-item>
            <el-descriptions-item label="读取 P50/P99">{{ bdResult.readStats.p50Ms }} / {{ bdResult.readStats.p99Ms }} ms</el-descriptions-item>
            <el-descriptions-item label="写入后逻辑大小">{{ bdResult.spaceAfterWrite.logicalMB }} MB</el-descriptions-item>
            <el-descriptions-item label="WiredTiger 磁盘占用">{{ bdResult.spaceAfterWrite.storageMB }} MB（压缩 {{ bdResult.spaceAfterWrite.compressionRatioPct }}%）</el-descriptions-item>
          </el-descriptions>
        </div>
      </el-card>
    </div>

    <!-- 5.5 Redis 性能测试（功能二：三数据库压测扩展） -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="panel-head">
          <b>⑤-B Redis 性能测试（String 批量写 / 单条读 / 并发读 / 并发写 / 大 Value；与 TiDB、MongoDB 同台对比）</b>
          <div class="ctrl-inline">
            <el-select v-model="rd.mode" size="small" style="width: 200px">
              <el-option label="Pipeline 批量写 (BATCH_WRITE)" value="BATCH_WRITE" />
              <el-option label="单条 GET 查询 (POINT_READ)" value="POINT_READ" />
              <el-option label="并发 GET 查询 (CONCURRENT_READ)" value="CONCURRENT_READ" />
              <el-option label="并发单条写 (CONCURRENT_WRITE)" value="CONCURRENT_WRITE" />
              <el-option label="大 Value 读写 (LARGE_VALUE)" value="LARGE_VALUE" />
            </el-select>
            <span>并发</span>
            <el-radio-group v-model="rd.concurrency" size="small">
              <el-radio-button :label="10">10</el-radio-button>
              <el-radio-button :label="50">50</el-radio-button>
              <el-radio-button :label="100">100</el-radio-button>
            </el-radio-group>
            <span>操作数</span>
            <el-input-number v-model="rd.totalOps" :min="rd.mode === 'LARGE_VALUE' ? 1 : 1000" :max="rd.mode === 'LARGE_VALUE' ? rdLargeMax : 200000" :step="rd.mode === 'LARGE_VALUE' ? 100 : 1000" size="small" />
            <template v-if="rd.mode === 'LARGE_VALUE'">
              <span>大小(KB)</span>
              <el-input-number v-model="rd.valueSizeKb" :min="10" :max="500" :step="10" size="small" />
            </template>
            <el-button type="primary" size="small" :loading="rdLoading" @click="doRedisBench">执行 Redis 测试</el-button>
          </div>
        </div>
      </template>
      <div v-if="rdResult" class="bd-res">
        <el-descriptions :column="4" border size="small">
          <el-descriptions-item label="测试模式">{{ rdResult.type }}</el-descriptions-item>
          <el-descriptions-item label="并发">{{ rdResult.stats?.concurrency }}</el-descriptions-item>
          <el-descriptions-item label="QPS / 吞吐">{{ rdResult.stats?.qps }} {{ rdResult.stats?.throughput }}</el-descriptions-item>
          <el-descriptions-item label="总耗时">{{ rdResult.stats?.elapsedSec }} s</el-descriptions-item>
          <el-descriptions-item label="平均响应">{{ rdResult.stats?.avgMs }} ms</el-descriptions-item>
          <el-descriptions-item label="P50 / P95 / P99">{{ rdResult.stats?.p50Ms }} / {{ rdResult.stats?.p95Ms }} / {{ rdResult.stats?.p99Ms }} ms</el-descriptions-item>
          <el-descriptions-item label="成功 / 失败">{{ rdResult.stats?.successCount }} / {{ rdResult.stats?.failCount }}</el-descriptions-item>
          <el-descriptions-item label="错误率">{{ rdResult.stats?.errorRatePct }}%</el-descriptions-item>
          <el-descriptions-item v-if="rdResult.readStats" label="大 Value 读取 QPS">{{ rdResult.readStats?.qps }}（P99 {{ rdResult.readStats?.p99Ms }}ms）</el-descriptions-item>
          <el-descriptions-item v-if="rdResult.writeStats" label="大 Value 写入 QPS">{{ rdResult.writeStats?.qps }}（P99 {{ rdResult.writeStats?.p99Ms }}ms）</el-descriptions-item>
          <el-descriptions-item label="数据结构" :span="2">{{ rdResult.dataStructure }}</el-descriptions-item>
        </el-descriptions>
      </div>
      <el-empty v-else description="选择 Redis 测试模式并执行——数据只写入专属前缀 zhitu:bench:redis:*（可一键清理，不触碰业务缓存）" :image-size="60" />
    </el-card>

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
          <div class="sub-title">TiDB 关系表空间（数据量 / 数据空间 / 索引空间）</div>
          <el-table :data="space.tidbTables.slice(0, 14)" size="small" max-height="340">
            <el-table-column prop="name" label="表名" min-width="165" show-overflow-tooltip />
            <el-table-column prop="rows" label="数据量(行)" width="110">
              <template #default="{ row }">{{ fmtNum(row.rows) }}</template>
            </el-table-column>
            <el-table-column prop="dataMB" label="数据空间(MB)" width="110" />
            <el-table-column prop="indexMB" label="索引空间(MB)" width="110" />
          </el-table>
        </div>
        <div>
          <div class="sub-title">MongoDB 集合压缩与占用</div>
          <el-table :data="space.mongoCollections" size="small" max-height="340">
            <el-table-column prop="collection" label="集合名称" min-width="145" show-overflow-tooltip />
            <el-table-column prop="count" label="文档数量" width="100">
              <template #default="{ row }">{{ fmtNum(row.count) }}</template>
            </el-table-column>
            <el-table-column prop="sizeMB" label="逻辑(MB)" width="95" />
            <el-table-column prop="storageMB" label="磁盘(MB)" width="95" />
            <el-table-column prop="compressionRatioPct" label="压缩率(%)" width="100" />
          </el-table>
        </div>
      </div>
      <p v-if="space" class="note">{{ space.note }}</p>
    </el-card>

    <!-- 7. 持久化测试历史与性能趋势 -->
    <el-card shadow="never" class="panel">
      <template #header>
        <div class="panel-head">
          <b>⑦ 测试历史记录与性能趋势（已持久化到 TiDB storage_bench_record）</b>
          <div class="hero-actions">
            <el-button size="small" round type="primary" plain @click="exportServer('csv')">导出 CSV</el-button>
            <el-button size="small" round type="success" plain @click="exportServer('json')">导出 JSON（含原始日志）</el-button>
          </div>
        </div>
      </template>
      <div v-if="historyList.length" ref="histChartRef" class="hist-chart"></div>
      <el-table :data="historyList" size="small" stripe max-height="420" border>
        <el-table-column prop="endTime" label="结束时间" width="170" show-overflow-tooltip />
        <el-table-column prop="label" label="测试项" min-width="220" show-overflow-tooltip />
        <el-table-column label="并发" width="65">
          <template #default="{ row }">{{ mainStat(row, 'concurrency') }}</template>
        </el-table-column>
        <el-table-column label="QPS/吞吐" width="105">
          <template #default="{ row }">{{ mainStat(row, 'qps') }}</template>
        </el-table-column>
        <el-table-column label="P50" width="75">
          <template #default="{ row }">{{ mainStat(row, 'p50Ms') }}</template>
        </el-table-column>
        <el-table-column label="P95" width="75">
          <template #default="{ row }">{{ mainStat(row, 'p95Ms') }}</template>
        </el-table-column>
        <el-table-column label="P99" width="75">
          <template #default="{ row }">{{ mainStat(row, 'p99Ms') }}</template>
        </el-table-column>
        <el-table-column label="成功/失败" width="110">
          <template #default="{ row }">{{ mainStat(row, 'totalOps') }} / {{ mainStat(row, 'failCount') }}</template>
        </el-table-column>
        <el-table-column label="操作" width="130" fixed="right">
          <template #default="{ row }">
            <el-button size="small" text type="primary" @click="showDetail(row.recordId)">结果与日志</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog v-model="detailVisible" :title="detail?.label || '测试详情'" width="780px" top="6vh">
      <template v-if="detail">
        <el-descriptions :column="2" border size="small" style="margin-bottom: 12px">
          <el-descriptions-item label="测试类型">{{ detail.type }}</el-descriptions-item>
          <el-descriptions-item label="记录 ID">{{ detail.recordId }}</el-descriptions-item>
          <el-descriptions-item label="开始时间">{{ detail.startTime }}</el-descriptions-item>
          <el-descriptions-item label="结束时间">{{ detail.endTime }}</el-descriptions-item>
          <el-descriptions-item label="测试参数" :span="2">
            <code>{{ detail.paramsJson }}</code>
          </el-descriptions-item>
        </el-descriptions>
        <div class="sub-title">原始压测日志（压测过程实时采样）</div>
        <pre class="raw-log-box">{{ detail.rawLog }}</pre>
        <div class="hero-actions" style="margin-top: 10px; justify-content: flex-end">
          <el-button size="small" type="primary" plain @click="downloadRawLog">下载原始日志 .log</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, nextTick, onBeforeUnmount, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { ElMessage } from 'element-plus'
import {
  runBatchWriteApi, runReadTestApi, runConcurrencySuiteApi, runHotspotSuiteApi, runBigDocApi,
  runRedisBenchApi, getBenchSpaceApi, getBenchHistoryApi, getBenchHistoryDetailApi, cleanupBenchApi, downloadBenchExport
} from '../api/storageBench'

echarts.use([BarChart, LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

const bw = reactive({ tableType: 'AUTO_INC', concurrency: 10, totalRows: 10000 })
const sq = reactive({ workload: 'POINT_READ', concurrency: 10, durationSec: 3 })
const cs = reactive({ workload: 'POINT_READ', durationSec: 3 })
const hsConc = ref(20)
const bd = reactive({ docSizeKb: 120, writeDocs: 100, concurrency: 20 })
const rd = reactive({ mode: 'BATCH_WRITE', concurrency: 50, totalOps: 50000, valueSizeKb: 50 })
watch(() => rd.mode, mode => {
  if (mode === 'LARGE_VALUE') rd.totalOps = Math.min(rd.totalOps, Math.max(1, Math.floor(32768 / rd.valueSizeKb)))
})
watch(() => rd.valueSizeKb, kb => {
  if (rd.mode === 'LARGE_VALUE') rd.totalOps = Math.min(rd.totalOps, Math.max(1, Math.floor(32768 / kb)))
})

const bwLoading = ref(false), sqLoading = ref(false), csLoading = ref(false), hsLoading = ref(false), bdLoading = ref(false), spLoading = ref(false), rdLoading = ref(false)
const loadingAny = computed(() => bwLoading.value || sqLoading.value || csLoading.value || hsLoading.value || bdLoading.value || rdLoading.value)
const isAdmin = computed(() => localStorage.getItem('role') === 'ADMIN')
const rdLargeMax = computed(() => Math.max(1, Math.min(2000, Math.floor(32768 / rd.valueSizeKb))))
let coreSuiteRunning = false
let coreSuiteFailed = false

const lastBw = ref(null), lastSq = ref(null), bdResult = ref(null), space = ref(null), rdResult = ref(null)
const suiteData = ref([]), hotData = ref([]), historyList = ref([])
const detailVisible = ref(false), detail = ref(null)

const latChartRef = ref(null), suiteChartRef = ref(null), hotChartRef = ref(null), histChartRef = ref(null)
let chartInst = {}

function fmtNum(n) { return n == null ? '-' : Number(n).toLocaleString() }
function mainStat(row, k) {
  if (row.stats && row.stats[k] !== undefined) return row.stats[k]
  if (row.writeStats && row.writeStats[k] !== undefined) return row.writeStats[k]
  return '-'
}
function statRow(x) {
  const s = x.stats || {}
  return {
    timestamp: x.timestamp || x.endTime, label: x.label,
    totalRequests: s.totalRequests ?? s.totalOps, totalOps: s.totalOps, failCount: s.failCount,
    concurrency: s.concurrency, qps: s.qps, avgMs: s.avgMs, p50Ms: s.p50Ms, p95Ms: s.p95Ms, p99Ms: s.p99Ms,
    errorRatePct: s.errorRatePct ?? 0
  }
}

function themeText() {
  const cs = getComputedStyle(document.documentElement)
  return cs.getPropertyValue('--text-sub-c').trim() || '#888'
}

function makeChart(refEl, key, option) {
  if (!refEl) return
  if (chartInst[key]) chartInst[key].dispose()
  const c = echarts.init(refEl)
  option.textStyle = { color: themeText() }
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

function renderHistoryTrend() {
  if (!histChartRef.value) return
  const rows = historyList.value.slice(0, 20).reverse()
  makeChart(histChartRef.value, 'hist', {
    tooltip: { trigger: 'axis' },
    legend: { data: ['QPS/吞吐', 'P95(ms)'], top: 0 },
    grid: { left: 70, right: 65, top: 36, bottom: 50 },
    xAxis: { type: 'category', data: rows.map(r => String(r.endTime || '').slice(11, 19)), axisLabel: { rotate: 25 } },
    yAxis: [{ type: 'value', name: 'QPS' }, { type: 'value', name: 'P95ms' }],
    series: [
      { name: 'QPS/吞吐', type: 'line', smooth: true, areaStyle: { opacity: 0.12 }, itemStyle: { color: '#4CAF50' }, data: rows.map(r => Number(mainStat(r, 'qps')) || 0) },
      { name: 'P95(ms)', type: 'line', yAxisIndex: 1, itemStyle: { color: '#FF9800' }, data: rows.map(r => Number(mainStat(r, 'p95Ms')) || 0) }
    ]
  })
}

async function doBatchWrite() {
  bwLoading.value = true
  try {
    const r = await runBatchWriteApi(bw)
    lastBw.value = r.data
    await loadHistory()
    ElMessage.success('批量写入完成：' + r.data.stats.qps + ' 行/秒（已保存至历史表）')
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('批量写测试失败：' + (e?.message || '')) }
  finally { bwLoading.value = false }
}

async function doSingleQuery() {
  sqLoading.value = true
  try {
    const r = await runReadTestApi({ workload: sq.workload, concurrency: sq.concurrency, durationSec: sq.durationSec })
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
    ElMessage.success('单查询测试完成，原始日志已持久化')
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('单查询测试失败：' + (e?.message || '')) }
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
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('并发梯度测试失败') }
  finally { csLoading.value = false }
}

async function doHotspot() {
  hsLoading.value = true
  try {
    const r = await runHotspotSuiteApi({ concurrency: hsConc.value, durationSec: 3 })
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
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('热点对比失败') }
  finally { hsLoading.value = false }
}

async function doBigDoc() {
  bdLoading.value = true
  try {
    const r = await runBigDocApi(bd)
    bdResult.value = r.data
    await loadHistory()
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('大文档测试失败') }
  finally { bdLoading.value = false }
}

async function doRedisBench() {
  rdLoading.value = true
  try {
    const r = await runRedisBenchApi({ ...rd })
    rdResult.value = r.data
    await loadHistory()
    ElMessage.success('Redis 测试完成：' + (r.data?.stats?.qps ?? '-') + ' ' + (r.data?.stats?.throughput || 'ops/s') + '（已落库）')
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('Redis 测试失败：' + (e?.response?.data?.message || e?.message || '')) }
  finally { rdLoading.value = false }
}

async function loadSpace() {
  spLoading.value = true
  try { space.value = (await getBenchSpaceApi()).data } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('空间统计失败') }
  finally { spLoading.value = false }
}

async function loadHistory() {
  try {
    historyList.value = (await getBenchHistoryApi()).data || []
    await nextTick()
    renderHistoryTrend()
  } catch (e) {}
}

async function showDetail(id) {
  if (!id) return
  try {
    detail.value = (await getBenchHistoryDetailApi(id)).data
    detailVisible.value = true
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('加载历史详情失败') }
}

function downloadRawLog() {
  if (!detail.value) return
  const blob = new Blob([detail.value.rawLog || ''], { type: 'text/plain;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = `bench-raw-${detail.value.recordId}.log`
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 2000)
}

async function exportServer(format) {
  try {
    await downloadBenchExport(format)
    ElMessage.success('导出完成')
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('导出失败') }
}

async function cleanBench() {
  try {
    const r = await cleanupBenchApi()
    ElMessage.success(r.data.message || '已清理压测专用数据')
    await loadSpace()
  } catch (e) { if (coreSuiteRunning) coreSuiteFailed = true; ElMessage.error('清理失败') }
}

async function runFullDemo() {
  coreSuiteRunning = true
  coreSuiteFailed = false
  try {
    await doBatchWrite()
    await doSingleQuery()
    await doConcurrency()
    await doHotspot()
    await doBigDoc()
    await doRedisBench()
    await loadSpace()
  } finally {
    coreSuiteRunning = false
  }
  if (coreSuiteFailed) ElMessage.error('核心压测套件存在失败项，请根据各项错误提示检查后重试')
  else ElMessage.success('核心压测套件（TiDB / MongoDB / Redis）已全部执行完毕')
}

function onResize() { Object.values(chartInst).forEach(c => c.resize()) }
onMounted(() => { window.addEventListener('resize', onResize); loadHistory(); loadSpace() })
onBeforeUnmount(() => { window.removeEventListener('resize', onResize); Object.values(chartInst).forEach(c => c.dispose()) })
</script>

<style scoped>
.sb-page { max-width: 1320px; margin: 0 auto; padding-bottom: 30px; }
.sb-hero { display: flex; justify-content: space-between; align-items: flex-end; flex-wrap: wrap; gap: 12px; margin-bottom: 18px; }
.sb-hero h1 { font-size: 23px; color: var(--text-strong); margin-bottom: 6px; }
.sb-hero p { color: var(--text-sub-c); font-size: 13px; margin: 0; max-width: 900px; }
.hero-actions { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
.grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }
.panel { margin-bottom: 14px; }
.panel-head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.ctrl-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 13px; margin-bottom: 12px; color: var(--text-strong); }
.ctrl-inline { display: flex; align-items: center; gap: 8px; font-size: 12.5px; }
.result-strip { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; background: var(--accent-soft, rgba(76,175,80,.08)); border-radius: 8px; padding: 12px; margin-top: 8px; text-align: center; }
.result-strip b { display: block; font-size: 17px; color: var(--text-strong); }
.result-strip span { font-size: 12px; color: var(--text-sub-c); }
.sub-note { font-size: 12px; color: var(--text-sub-c); margin-top: 8px; }
.mini-chart { height: 180px; margin-top: 10px; }
.big-chart { height: 290px; margin-top: 14px; }
.hist-chart { height: 240px; margin-bottom: 14px; }
.sub-title { font-size: 13px; font-weight: 600; margin-bottom: 8px; color: var(--text-strong); }
.note { font-size: 12px; color: var(--text-sub-c); margin: 10px 0 0; }
.raw-log-box { background: var(--subtle-bg-c, rgba(0,0,0,.06)); color: var(--text-strong); padding: 12px; border-radius: 8px; font-size: 12px; line-height: 1.6; max-height: 380px; overflow: auto; white-space: pre-wrap; word-break: break-all; margin: 0; }
@media (max-width: 980px) { .grid-2 { grid-template-columns: 1fr; } }
</style>
