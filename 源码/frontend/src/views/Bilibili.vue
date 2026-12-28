<template>
  <div class="bili-page">
    <div class="page-hero">
      <h1><el-icon><VideoPlay /></el-icon> B站课堂 · 公开课推荐</h1>
      <p>{{ majorName ? `${majorName} · 为你精选的 B 站公开课` : '为你的专业精选的 B 站公开课' }}</p>
    </div>

    <!-- 分段切换：对齐竞赛中心（居中/配色/尺寸/字重） -->
    <div class="tab-bar">
      <div class="tab-item" :class="{ active: activeTab === 'all' }" @click="activeTab = 'all'">
        <el-icon><List /></el-icon> 全部课程
      </div>
      <div class="tab-item" :class="{ active: activeTab === 'rec' }" @click="activeTab = 'rec'">
        <el-icon><MagicStick /></el-icon> 按专业推荐
        <span class="tab-badge" v-if="recommendations.length">{{ recommendations.length }}</span>
      </div>
    </div>

    <!-- 全部课程视图（资源库） -->
    <template v-if="activeTab === 'all'">
      <div class="section">
        <div class="section-head">
          <h2>全部公开课资源库</h2>
          <span class="section-sub">
            共 {{ totalCount }} 门 · 覆盖全部 175 个专业 · 每页 6 门
            <template v-if="activeCategory || searchKeyword"> · 当前筛选出 {{ resources.length }} 门</template>
          </span>
        </div>

        <div class="filter-bar">
          <div class="cat-chips">
            <button class="chip" :class="{ active: activeCategory === '' }" @click="filterCategory('')">全部</button>
            <button class="chip" v-for="(count, cat) in categories" :key="cat"
              :class="{ active: activeCategory === cat }" @click="filterCategory(cat)">
              {{ cat }} <span class="chip-count">{{ count }}</span>
            </button>
          </div>
          <el-input v-model="searchKeyword" placeholder="搜课程 / UP主 / 关键词，如 Python、高数" clearable
            class="search-input" @keyup.enter="handleSearch" @clear="handleSearch">
            <template #append>
              <el-button @click="handleSearch"><el-icon><Search /></el-icon></el-button>
            </template>
          </el-input>
        </div>

        <div class="card-grid" v-if="resources.length">
          <div class="bili-card" v-for="r in pagedResources" :key="r.id">
            <div class="card-top">
              <el-tag size="small" effect="plain" class="cat-tag">{{ r.category }}</el-tag>
              <el-tag :type="diffTag(r.difficulty)" size="small" effect="plain">{{ diffLabel(r.difficulty) }}</el-tag>
            </div>
            <h4 class="card-title">{{ r.title }}</h4>
            <p class="card-desc">{{ r.description }}</p>
            <div class="card-footer">
              <span class="up-name"><el-icon><UserFilled /></el-icon> {{ r.uploader }}</span>
              <a :href="r.url" target="_blank" rel="noopener" class="go-btn">去B站学习 ↗</a>
            </div>
          </div>
        </div>
        <div class="empty-tip" v-else>
          <el-icon><Search /></el-icon>
          <span v-if="searchKeyword">没有匹配「{{ searchKeyword }}」的资源，换个关键词试试（也可以在 AI 助手里直接问）</span>
          <span v-else>当前分类暂无课程，换个分类看看</span>
        </div>

        <!-- 每页 6 个 + 分页导航 -->
        <div class="pager-wrap" v-if="resources.length">
          <el-pagination
            layout="total, prev, pager, next"
            :current-page="resPage"
            :page-size="PAGE_SIZE"
            :total="resources.length"
            @current-change="onResPage"
          />
        </div>
      </div>
    </template>

    <!-- 按专业推荐视图 -->
    <template v-if="activeTab === 'rec'">
      <div v-if="recommendations.length" class="section">
        <div class="section-head">
          <h2><span class="spark">✦</span> 按你的专业推荐</h2>
          <span class="section-sub" v-if="majorName">
            「{{ majorName }}」在资源库中有 {{ exactTotal }} 门直接对口课程 · 本批优先展示 {{ exactPicked }} 门专业对口课，
            相近专业最多 3 门、通用技能最多 2 门 · 每页 6 门
          </span>
        </div>
        <div class="card-grid">
          <div class="bili-card rec" v-for="r in pagedRecs" :key="'rec-' + r.id">
            <div class="card-top">
              <el-tag size="small" effect="dark" class="cat-tag">{{ r.category }}</el-tag>
              <el-tag :type="diffTag(r.difficulty)" size="small" effect="plain">{{ diffLabel(r.difficulty) }}</el-tag>
            </div>
            <h4 class="card-title">{{ r.title }}</h4>
            <p class="card-desc">{{ r.description }}</p>
            <div class="match-line">
              <span class="match-label" :class="scoreClass(r.score)">{{ r.matchLabel || labelOf(r.score) }}</span>
              <span class="match-score">{{ r.score }}分</span>
              <span class="match-reason">{{ r.matchReason }}</span>
            </div>
            <div class="card-footer">
              <span class="up-name"><el-icon><UserFilled /></el-icon> {{ r.uploader }}</span>
              <a :href="r.url" target="_blank" rel="noopener" class="go-btn">去B站学习 ↗</a>
            </div>
          </div>
        </div>
        <div class="pager-wrap">
          <el-pagination
            layout="total, prev, pager, next"
            :current-page="recPage"
            :page-size="PAGE_SIZE"
            :total="recommendations.length"
            @current-change="p => (recPage = p)"
          />
        </div>
      </div>

      <!-- 推荐空态：严格区分「已选专业」与「未建档」 -->
      <div v-else class="rec-empty">
        <div class="re-icon"><el-icon :size="28"><component :is="majorName ? InfoFilled : FolderAdd" /></el-icon></div>
        <template v-if="majorName">
          <h3>「{{ majorName }}」暂无专属推荐结果</h3>
          <p>你已在个人档案中选择了专业「{{ majorName }}」，但当前资源库暂未命中该专业的对口或相近推荐。你可以切换到「全部课程」按分类或关键词查找，也可以前往 AI 助手提问。</p>
        </template>
        <template v-else>
          <h3>还未完善个人档案专业</h3>
          <p>你当前还未在个人档案中选择专业，系统暂时无法判断你的专业方向。先花 1 分钟建立成长档案，即可获得按专业精确匹配的公开课推荐。</p>
        </template>
        <div class="re-actions">
          <el-button v-if="!majorName" type="primary" round @click="router.push('/init')">去完善档案</el-button>
          <el-button v-else round @click="router.push('/init')">检查专业设置</el-button>
          <el-button type="primary" :plain="!majorName" round @click="activeTab = 'all'">浏览全部课程</el-button>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { VideoPlay, Search, UserFilled, List, MagicStick, InfoFilled, FolderAdd } from '@element-plus/icons-vue'
import { getBilibiliCategoriesApi, getBilibiliResourcesApi, getBilibiliRecommendApi } from '../api/bilibili'

const router = useRouter()
const PAGE_SIZE = 6
const activeTab = ref('all')
const recommendations = ref([])
const resources = ref([])
const categories = ref({})
const totalCount = ref(0)
const majorName = ref('')
const exactTotal = ref(0)
const exactPicked = ref(0)
const activeCategory = ref('')
const searchKeyword = ref('')
const resPage = ref(1)
const recPage = ref(1)

const pagedResources = computed(() => {
  const start = (resPage.value - 1) * PAGE_SIZE
  return resources.value.slice(start, start + PAGE_SIZE)
})

const pagedRecs = computed(() => {
  const start = (recPage.value - 1) * PAGE_SIZE
  return recommendations.value.slice(start, start + PAGE_SIZE)
})

function diffTag(d) {
  if (d === 'BEGINNER') return 'success'
  if (d === 'INTERMEDIATE') return 'warning'
  return 'danger'
}
function diffLabel(d) {
  if (d === 'BEGINNER') return '入门'
  if (d === 'INTERMEDIATE') return '进阶'
  return '高级'
}
function scoreClass(s) {
  if (s >= 100) return 'exact'
  if (s >= 80) return 'related'
  return 'open'
}
function labelOf(s) {
  if (s >= 100) return '专业对口'
  if (s >= 80) return '相近专业'
  return '通用技能'
}

function filterCategory(cat) {
  activeCategory.value = cat
  resPage.value = 1
  loadResources()
}

function handleSearch() {
  resPage.value = 1
  loadResources()
}

function onResPage(p) {
  resPage.value = p
}

async function loadResources() {
  try {
    const params = { limit: 1000 }
    if (activeCategory.value) params.category = activeCategory.value
    if (searchKeyword.value.trim()) params.keyword = searchKeyword.value.trim()
    const res = await getBilibiliResourcesApi(params)
    resources.value = res.data || []
    const maxPage = Math.max(1, Math.ceil(resources.value.length / PAGE_SIZE))
    if (resPage.value > maxPage) resPage.value = maxPage
  } catch (e) {
    resources.value = []
  }
}

onMounted(async () => {
  try {
    const cat = await getBilibiliCategoriesApi()
    categories.value = cat.data?.categories || {}
    totalCount.value = cat.data?.total || 0
  } catch (e) { /* 忽略，筛选条降级为空 */ }

  try {
    const rec = await getBilibiliRecommendApi()
    recommendations.value = rec.data?.recommendations || []
    majorName.value = rec.data?.majorName || ''
    exactTotal.value = rec.data?.exactTotal || 0
    exactPicked.value = rec.data?.exactPicked || 0
  } catch (e) { /* 未初始化档案时推荐区走空态 */ }

  loadResources()
})
</script>

<style scoped>
.bili-page { max-width: 1100px; margin: 0 auto; }
.page-hero { text-align: center; padding: 32px 0 22px; }
.page-hero h1 { font-size: 26px; font-weight: 700; display: flex; align-items: center; justify-content: center; gap: 10px; color: var(--text-strong); }
.page-hero p { color: var(--text-secondary); margin-top: 6px; font-size: 14px; }

/* 分段切换：与竞赛中心完全一致（居中/配色/尺寸/字重） */
.tab-bar { display: flex; justify-content: center; gap: 4px; margin-bottom: 28px; background: var(--seg-track); border-radius: 12px; padding: 4px; width: fit-content; margin-left: auto; margin-right: auto; }
.tab-item {
  display: flex; align-items: center; gap: 6px; padding: 10px 22px; border-radius: 10px;
  cursor: pointer; font-size: 14px; font-weight: 500; color: var(--text-sub-c); transition: all .2s;
}
.tab-item.active { background: var(--seg-active); color: var(--signal); box-shadow: var(--seg-active-shadow); }
.tab-item:hover:not(.active) { color: var(--text-strong); }
.tab-badge {
  background: var(--signal); color: var(--on-signal); border-radius: 10px;
  padding: 1px 7px; font-size: 11px; font-weight: 600; line-height: 1.45;
}

.section { margin-bottom: 24px; }
.section-head { display: flex; align-items: baseline; gap: 12px; margin-bottom: 16px; flex-wrap: wrap; }
.section-head h2 { font-size: 18px; font-weight: 700; color: var(--text-strong); }
.spark { color: var(--signal); margin-right: 2px; }
.section-sub { font-size: 12px; color: var(--text-muted); }

.card-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(320px, 100%), 1fr)); gap: 16px; }

.bili-card {
  background: var(--glass); border: 1.5px solid var(--border); border-radius: var(--radius);
  padding: 18px 20px; display: flex; flex-direction: column; gap: 10px;
  transition: all var(--transition); box-shadow: var(--shadow-sm);
}
.bili-card:hover { transform: translateY(-3px); box-shadow: var(--shadow-lg); border-color: var(--accent-border); }
.bili-card.rec { border-color: var(--accent-border); }

.card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.cat-tag { background: var(--accent-soft); color: var(--signal); border-color: transparent; flex-shrink: 0; }
.card-title { font-size: 15px; font-weight: 600; line-height: 1.4; word-break: break-word; color: var(--text-strong); }
.card-desc { font-size: 12px; color: var(--text-muted); line-height: 1.6; flex: 1; word-break: break-word; }

.match-line { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.match-label { font-size: 11px; font-weight: 700; padding: 2px 8px; border-radius: 10px; flex-shrink: 0; white-space: nowrap; }
.match-label.exact { color: #2FA36B; background: rgba(45, 200, 130, .14); }
.match-label.related { color: var(--signal); background: var(--signal-dim); }
.match-label.open { color: var(--text-sub-c); background: var(--subtle-bg-c); }
.match-score { font-size: 11px; color: var(--text-muted); flex-shrink: 0; white-space: nowrap; }
.match-reason { font-size: 11.5px; color: var(--text-secondary); word-break: break-word; min-width: 0; }

.card-footer { display: flex; justify-content: space-between; align-items: center; margin-top: 4px; gap: 10px; }
.up-name { font-size: 12px; color: var(--text-muted); display: flex; align-items: center; gap: 4px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.go-btn {
  font-size: 12.5px; font-weight: 600; color: var(--signal); text-decoration: none;
  padding: 5px 12px; border-radius: 6px; background: var(--signal-dim);
  transition: all var(--transition); flex-shrink: 0; white-space: nowrap;
}
.go-btn:hover { background: var(--accent-soft); filter: brightness(1.08); }

.filter-bar { display: flex; gap: 16px; margin-bottom: 20px; flex-wrap: wrap; align-items: center; }
.cat-chips { display: flex; gap: 6px; flex-wrap: wrap; flex: 1; }
.chip {
  font-size: 12px; padding: 5px 12px; border-radius: 14px; cursor: pointer;
  background: var(--card-bg-c); color: var(--text-secondary);
  border: 1px solid var(--border); transition: all var(--transition-fast);
}
.chip:hover { color: var(--text-strong); border-color: var(--accent-border); }
.chip.active { color: var(--signal); border-color: var(--signal); background: var(--signal-dim); font-weight: 600; }
.chip-count { opacity: .65; font-size: 11px; }
.search-input { width: 280px; }

.empty-tip {
  display: flex; align-items: center; justify-content: center; gap: 8px;
  padding: 40px; color: var(--text-muted); font-size: 13px;
  border: 1px dashed var(--border); border-radius: var(--radius);
}

/* 推荐空态卡片 */
.rec-empty {
  max-width: 640px; margin: 10px auto 30px; text-align: center;
  padding: 38px 30px 32px; border-radius: var(--radius-lg);
  background: var(--glass); border: 1px solid var(--border); box-shadow: var(--shadow-sm);
}
.re-icon {
  width: 56px; height: 56px; border-radius: 50%; margin: 0 auto 14px;
  display: flex; align-items: center; justify-content: center;
  color: var(--signal); background: var(--signal-dim);
}
.rec-empty h3 { font-size: 17px; font-weight: 600; color: var(--text-strong); margin-bottom: 10px; }
.rec-empty p { font-size: 13px; color: var(--text-secondary); line-height: 1.7; margin-bottom: 22px; }
.re-actions { display: flex; justify-content: center; gap: 12px; flex-wrap: wrap; }

@media (max-width: 560px) {
  .search-input { width: 100%; }
}
</style>
