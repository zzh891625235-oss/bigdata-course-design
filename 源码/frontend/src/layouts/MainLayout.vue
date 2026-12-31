<template>
  <div class="main-layout">
    <!-- 全局动态背景：成长知识网络 -->
    <AppBackground />

    <header class="header">
      <div class="header-inner">
        <div class="logo" @click="$router.push('/home')">
          <span class="logo-dot"></span>
          <span class="logo-word">ZHITU</span>
        </div>
        <nav class="nav">
          <router-link to="/home" class="nav-item" exact-active-class="active">首页</router-link>
          <router-link to="/home/plan" class="nav-item" active-class="active">AI成长规划</router-link>
          <router-link to="/home/courses" class="nav-item" active-class="active">专业学习</router-link>
          <router-link to="/home/bilibili" class="nav-item" active-class="active">B站课堂</router-link>
          <router-link to="/home/competitions" class="nav-item" active-class="active">竞赛中心</router-link>
          <router-link to="/home/career" class="nav-item" active-class="active">发展方向</router-link>
          <router-link to="/home/assistant" class="nav-item" active-class="active">AI助手</router-link>
          <router-link to="/home/growth" class="nav-item" active-class="active">成长档案</router-link>
          <router-link to="/home/resume" class="nav-item" active-class="active">AI简历</router-link>
          <router-link to="/home/behavior" class="nav-item" active-class="active">行为分析</router-link>
          <router-link to="/home/oulad-analytics" class="nav-item" active-class="active">数据分析</router-link>
          <router-link to="/home/storage-bench" class="nav-item" active-class="active">存储测试</router-link>
          <router-link to="/home/cache-center" class="nav-item" active-class="active">缓存中心</router-link>
          <router-link to="/home/distributed" class="nav-item" active-class="active">分布式实验</router-link>
        </nav>

        <div class="header-right">
          <!-- 皮肤主题切换：T 恤轮廓图标 -->
          <el-popover placement="bottom-end" :width="318" trigger="click" popper-class="skin-popover">
            <template #reference>
              <div class="icon-btn skin-btn" :title="'皮肤主题：' + currentSkin.name">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M8.6 3.6L3.8 6.4L1.9 10.7L5.5 12.3L7.2 9.6L7.2 20.2L16.8 20.2L16.8 9.6L18.5 12.3L22.1 10.7L20.2 6.4L15.4 3.6C14.7 5.1 13.5 5.8 12 5.8C10.5 5.8 9.3 5.1 8.6 3.6Z" />
                </svg>
              </div>
            </template>
            <div class="skin-panel">
              <div class="skin-panel-head">
                <span class="sp-title">皮肤主题</span>
                <span class="sp-sub">共 {{ skins.length }} 款 · 点击即换</span>
              </div>
              <div class="skin-grid">
                <div v-for="s in skins" :key="s.id" class="skin-card" :class="{ active: currentSkinId === s.id }" @click="selectSkin(s.id)">
                  <div class="skin-thumb" :style="{ background: s.preview.bg, borderColor: 'rgba(128,140,165,.25)' }">
                    <span class="st-accent" :style="{ background: s.preview.accent }"></span>
                    <span class="st-card" :style="{ background: s.preview.card }"></span>
                  </div>
                  <div class="skin-info">
                    <span class="skin-name">{{ s.name }}</span>
                    <el-icon v-if="currentSkinId === s.id" class="skin-check" :size="13"><Check /></el-icon>
                  </div>
                </div>
              </div>
              <div class="skin-panel-foot">自动记忆你的选择，刷新页面保持生效</div>
            </div>
          </el-popover>

          <!-- 站内通知 -->
          <el-popover placement="bottom-end" :width="330" trigger="click" @show="loadNotifications">
            <template #reference>
              <div class="icon-btn notify-btn" title="通知">
                <el-icon :size="15"><Bell /></el-icon>
                <span v-if="unread > 0" class="badge">{{ unread > 99 ? '99+' : unread }}</span>
              </div>
            </template>
            <div class="notify-panel">
              <div class="np-head">
                <span>通知</span>
                <el-button text size="small" :disabled="unread === 0" @click="handleReadAll">全部已读</el-button>
              </div>
              <div class="np-body" v-if="notifications.length">
                <div v-for="n in notifications" :key="n.id" class="np-item"
                  :class="{ unread: !n.isRead }" @click="handleRead(n)">
                  <div class="np-title">{{ n.title }}</div>
                  <div class="np-content">{{ n.content }}</div>
                  <div class="np-time">{{ formatNotifyTime(n.createdAt) }}</div>
                </div>
              </div>
              <div v-else class="np-empty">暂无通知</div>
            </div>
          </el-popover>

          <!-- 管理员入口：仅 ADMIN 角色可见，后端 /api/admin/** 也会二次校验 -->
          <router-link v-if="isAdmin" to="/home/admin" class="icon-btn" title="管理后台">
            <el-icon :size="15"><DataAnalysis /></el-icon>
          </router-link>

          <router-link to="/home/settings" class="icon-btn" title="API设置">
            <el-icon :size="15"><Setting /></el-icon>
          </router-link>

          <el-dropdown trigger="click" placement="bottom-end">
            <div class="user-chip">
              <el-avatar :size="26" icon="UserFilled" />
              <span>{{ userStore.userInfo?.nickname || '同学' }}</span>
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="$router.push('/home/growth')"><el-icon><User /></el-icon>我的档案</el-dropdown-item>
                <el-dropdown-item @click="$router.push('/init')"><el-icon><Edit /></el-icon>更新档案</el-dropdown-item>
                <el-dropdown-item @click="$router.push('/home/settings')"><el-icon><Setting /></el-icon>API设置</el-dropdown-item>
                <el-dropdown-item v-if="isAdmin" @click="$router.push('/home/admin')"><el-icon><DataAnalysis /></el-icon>管理后台</el-dropdown-item>
                <el-dropdown-item divided @click="handleLogout"><el-icon><SwitchButton /></el-icon>退出</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </div>
    </header>

    <main class="main-content">
      <!-- 档案未建立时，所有模块顶部都给一条明确的下一步引导，而不是让人面对空页面 -->
      <div v-if="showProfileTip" class="profile-tip">
        <span class="pt-icon">✦</span>
        <span class="pt-text">还没建立 AI 成长档案，规划、简历和竞赛推荐暂时无法按你的专业生成。</span>
        <el-button size="small" type="primary" round @click="router.push('/init')">去完善档案</el-button>
        <button class="pt-close" title="本次不再提示" @click="dismissProfileTip">×</button>
      </div>
      <!-- 模块切换时的一道信号扫光，把上一页和下一页「连」起来 -->
      <div class="route-sweep" :key="route.path"></div>
      <router-view v-slot="{ Component }">
        <transition name="page"><component :is="Component" /></transition>
      </router-view>
    </main>

    <!-- 全系统统一页脚：品牌介绍 + 功能导航 + 资源提示 -->
    <footer class="app-footer">
      <div class="footer-inner">
        <div class="footer-top">
          <div class="footer-brand">
            <div class="fb-logo">
              <span class="fb-dot"></span>
              <span class="fb-word">ZHITU</span>
              <span class="fb-cn">智途</span>
            </div>
            <p class="fb-desc">面向大学生的 AI 成长规划平台——从专业学习、竞赛规划到简历与 AI 助手，把每一步成长都落到可追溯的数据上。</p>
          </div>

          <div class="footer-cols">
            <div class="footer-col">
              <h4>功能导航</h4>
              <router-link to="/home/plan">AI 成长规划</router-link>
              <router-link to="/home/courses">专业学习</router-link>
              <router-link to="/home/bilibili">B 站课堂</router-link>
              <router-link to="/home/competitions">竞赛中心</router-link>
              <router-link to="/home/assistant">AI 助手</router-link>
            </div>
            <div class="footer-col">
              <h4>成长工具</h4>
              <router-link to="/home/growth">成长档案</router-link>
              <router-link to="/home/resume">AI 简历</router-link>
              <router-link to="/home/career">发展方向</router-link>
              <router-link to="/home/settings">API 设置</router-link>
            </div>
            <div class="footer-col">
              <h4>关于智途</h4>
              <span>资源以搜索直达，避免视频失效</span>
              <span>AI 建议均可追溯至真实数据</span>
              <span>个人 Key 按账号隔离保存</span>
            </div>
          </div>
        </div>

        <div class="footer-tip">
          <span class="ft-dot"></span>
          <span>课程资源采用「课程名 + UP 主」搜索直达，避免视频下架导致 BV 号失效；你也可以在 <router-link to="/home/assistant" class="footer-inline-link">AI 助手</router-link> 里直接问「高数去哪学」，AI 会检索资源库并给出可追溯的链接。</span>
        </div>

        <div class="footer-copy">
          <span>© 2026 智途 AI · ZHITU · 用数据规划成长，让每一步都</span><router-link to="/home/growth" class="footer-link">有迹可循</router-link>
        </div>
      </div>
    </footer>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useUserStore } from '../stores/user'
import { Setting, User, Edit, SwitchButton, Bell, DataAnalysis, Check } from '@element-plus/icons-vue'
import { getNotificationsApi, getUnreadCountApi, markReadApi, markAllReadApi } from '../api/notification'
import { getProfileApi } from '../api/profile'
import AppBackground from '../components/AppBackground.vue'
import { SKINS, getSkinMeta, applySkin } from '../utils/theme'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

const notifications = ref([])
const unread = ref(0)
const showProfileTip = ref(false)
const skins = SKINS
const currentSkinId = ref(document.documentElement.getAttribute('data-skin') || 'dark-emerald')
const currentSkin = computed(() => getSkinMeta(currentSkinId.value))

function selectSkin(id) {
  applySkin(id)
  currentSkinId.value = id
}
const PROFILE_TIP_KEY = 'zhitu_profile_tip_dismissed'
let pollTimer = null

const isAdmin = computed(() => (userStore.userInfo?.role || localStorage.getItem('role')) === 'ADMIN')

onMounted(async () => {
  if (!userStore.userInfo) await userStore.fetchUserInfo()
  await loadUnread()
  await checkProfileReady()
  // 通知不是实时性很强的功能，60 秒轮询一次即可
  pollTimer = setInterval(loadUnread, 60000)
})

/** 初始化完成后从 /init 回来，或切换到别的模块时，重新确认提示条是否该收起 */
watch(() => route.path, () => {
  if (!sessionStorage.getItem(PROFILE_TIP_KEY)) checkProfileReady()
})

async function checkProfileReady() {
  if (sessionStorage.getItem(PROFILE_TIP_KEY)) return
  try {
    const p = (await getProfileApi()).data
    showProfileTip.value = !p || !p.majorId
  } catch (e) {
    showProfileTip.value = false
  }
}

function dismissProfileTip() {
  showProfileTip.value = false
  sessionStorage.setItem(PROFILE_TIP_KEY, '1')
}

onUnmounted(() => {
  if (pollTimer) clearInterval(pollTimer)
})

async function loadUnread() {
  try {
    unread.value = (await getUnreadCountApi()).data?.count || 0
  } catch (e) {
    // 静默失败：未读数拿不到不应影响主流程
  }
}

async function loadNotifications() {
  try {
    notifications.value = (await getNotificationsApi()).data || []
  } catch (e) {
    notifications.value = []
  }
}

async function handleRead(item) {
  if (item.isRead) return
  try {
    await markReadApi(item.id)
    item.isRead = true
    unread.value = Math.max(0, unread.value - 1)
  } catch (e) {
    // 失败时保持原状
  }
}

async function handleReadAll() {
  try {
    await markAllReadApi()
    notifications.value.forEach(n => { n.isRead = true })
    unread.value = 0
  } catch (e) {
    // 失败时保持原状
  }
}

function formatNotifyTime(value) {
  if (!value) return ''
  return String(value).replace('T', ' ').substring(5, 16)
}

function handleLogout() {
  userStore.logout()
  router.push('/')
}
</script>

<style scoped>
.main-layout{display:flex;flex-direction:column;min-height:100vh;position:relative}

/* 未初始化档案的全局引导条：细、可关闭、不遮挡内容 */
.profile-tip{
  display:flex;align-items:center;gap:10px;max-width:1200px;width:calc(100% - 48px);
  margin:14px auto 0;padding:9px 14px;border-radius:10px;font-size:12.5px;
  color:#F5C97A;background:rgba(245,165,36,.08);border:1px solid rgba(245,165,36,.24);
}
.profile-tip .pt-icon{color:#F5C97A;flex-shrink:0;font-size:13px}
.profile-tip .pt-text{flex:1;min-width:0;overflow-wrap:anywhere;line-height:1.5}
.pt-close{
  margin-left:2px;background:transparent;border:0;color:inherit;opacity:.55;
  cursor:pointer;font-size:17px;line-height:1;padding:2px 4px;flex-shrink:0;
}
.pt-close:hover{opacity:1}
@media (max-width:820px){
  .profile-tip{width:calc(100% - 24px);flex-wrap:wrap}
}

/* 信号扫光：每次切模块扫过一道主题色光 */
.route-sweep{position:absolute;top:0;left:0;right:0;height:1px;pointer-events:none;overflow:hidden;z-index:2}
.route-sweep::after{content:'';position:absolute;top:0;left:0;width:38%;height:100%;background:linear-gradient(90deg,transparent,var(--signal),transparent);opacity:.7;animation:sweep 1.1s cubic-bezier(.16,1,.3,1) forwards}
@keyframes sweep{0%{transform:translateX(-110%);opacity:0}18%{opacity:.8}100%{transform:translateX(300%);opacity:0}}

.header{position:sticky;top:0;z-index:100;background:var(--header-bg);backdrop-filter:blur(20px) saturate(1.2);-webkit-backdrop-filter:blur(20px) saturate(1.2);border-bottom:1px solid var(--border-soft);transition:background .3s ease}
.header-inner{max-width:1380px;margin:0 auto;display:flex;align-items:center;padding:0 16px;height:52px;gap:8px}
.logo{display:flex;align-items:center;gap:8px;cursor:pointer;flex-shrink:0}
.logo-dot{width:5px;height:5px;border-radius:50%;background:var(--signal);animation:breathe 4s ease-in-out infinite}
.logo-word{font-size:13px;font-weight:600;color:var(--text-strong);letter-spacing:.15em}
.nav{display:flex;gap:2px;flex:1;overflow-x:auto}
.nav::-webkit-scrollbar{display:none}
.nav-item{padding:5px 7px;border-radius:6px;font-size:12.5px;font-weight:400;color:var(--text-sub-c);white-space:nowrap;transition:all var(--transition-fast)}
.nav-item:hover{color:var(--text-strong);background:var(--hover-bg-c)}
.nav-item.active{color:var(--signal);background:var(--signal-dim);font-weight:500}
.header-right{display:flex;align-items:center;gap:4px;margin-left:auto;flex-shrink:0}
.icon-btn{width:30px;height:30px;border-radius:6px;display:flex;align-items:center;justify-content:center;color:var(--text-sub-c);transition:all var(--transition-fast);position:relative;cursor:pointer}
.icon-btn:hover{color:var(--signal);background:var(--hover-bg-c)}
.skin-btn svg{transition:transform .25s ease}
.skin-btn:hover svg{transform:rotate(-8deg) scale(1.08)}
.notify-btn{cursor:pointer}
.badge{position:absolute;top:1px;right:1px;min-width:14px;height:14px;padding:0 3px;border-radius:7px;background:#EF5350;color:#fff;font-size:9px;line-height:14px;text-align:center;font-weight:600}
.user-chip{display:flex;align-items:center;gap:6px;cursor:pointer;padding:2px 8px 2px 2px;border-radius:16px;font-size:13px;color:var(--text-sub-c);transition:all var(--transition-fast)}
.user-chip:hover{background:var(--hover-bg-c);color:var(--text-strong)}
.main-content{flex:1;max-width:1200px;width:100%;margin:0 auto;padding:24px;position:relative;z-index:1}

/* 全系统统一页脚：深色分栏信息区 */
.app-footer{position:relative;z-index:1;border-top:1px solid var(--border-soft);background:var(--footer-bg);margin-top:12px;transition:background .3s ease}
.footer-inner{max-width:1200px;margin:0 auto;padding:34px 24px 24px}
.footer-top{display:flex;align-items:flex-start;justify-content:space-between;gap:48px}
.footer-brand{flex:0 0 380px;min-width:0}
.fb-logo{display:flex;align-items:center;gap:8px;margin-bottom:14px}
.fb-dot{width:7px;height:7px;border-radius:50%;background:var(--signal);flex-shrink:0}
.fb-word{font-size:14px;font-weight:600;letter-spacing:.16em;color:var(--text-strong)}
.fb-cn{font-size:14px;font-weight:600;letter-spacing:.08em;color:var(--text-strong)}
.fb-desc{margin:0;font-size:12.5px;line-height:1.9;color:var(--text-sub-c)}
.footer-cols{flex:1;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:32px;min-width:0}
.footer-col{display:flex;flex-direction:column;gap:10px;min-width:0}
.footer-col h4{margin:0 0 4px;font-size:13px;font-weight:600;color:var(--text-strong);letter-spacing:.02em}
.footer-col a,.footer-col span{font-size:12.5px;line-height:1.5;color:var(--text-sub-c);transition:color var(--transition-fast);overflow-wrap:anywhere}
.footer-col a:hover{color:var(--signal)}
.footer-tip{display:flex;align-items:flex-start;gap:10px;margin-top:28px;padding:12px 16px;border-radius:10px;background:var(--subtle-bg-c);border:1px solid var(--border-soft);font-size:12px;line-height:1.8;color:var(--text-sub-c)}
.ft-dot{width:6px;height:6px;border-radius:50%;background:var(--signal);flex-shrink:0;margin-top:7px}
.footer-inline-link{color:var(--signal);font-weight:500}
.footer-inline-link:hover{text-decoration:underline}
.footer-copy{margin-top:18px;font-size:12px;color:var(--text-mute-c);letter-spacing:.02em}
.footer-link{color:#6FA8FF;transition:opacity var(--transition-fast)}
.footer-link:hover{opacity:.8}
:global(html[data-mode="light"]) .footer-link{color:#2563EB}

/* 皮肤选择面板（popover 在 scoped 下用 :deep 或全局样式） */
.skin-panel{display:flex;flex-direction:column;gap:10px}
.skin-panel-head{display:flex;align-items:baseline;justify-content:space-between;padding:2px 2px 8px;border-bottom:1px solid var(--border-soft)}
.sp-title{font-size:13.5px;font-weight:600;color:var(--text-strong)}
.sp-sub{font-size:11px;color:var(--text-mute-c)}
.skin-grid{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.skin-card{border:1.5px solid var(--border);border-radius:9px;padding:8px;cursor:pointer;transition:all .2s ease;background:var(--subtle-bg-c)}
.skin-card:hover{border-color:var(--accent-border);transform:translateY(-1px)}
.skin-card.active{border-color:var(--signal);background:var(--signal-dim)}
.skin-thumb{height:44px;border-radius:6px;border:1px solid;position:relative;overflow:hidden;margin-bottom:6px;padding:7px;display:flex;flex-direction:column;justify-content:flex-end}
.st-accent{position:absolute;top:7px;left:7px;width:26px;height:4px;border-radius:3px}
.st-card{display:block;width:70%;height:14px;border-radius:4px;box-shadow:0 2px 5px rgba(0,0,0,.12)}
.skin-info{display:flex;align-items:center;justify-content:space-between}
.skin-name{font-size:12px;font-weight:500;color:var(--text-strong)}
.skin-check{color:var(--signal)}
.skin-panel-foot{font-size:10.5px;color:var(--text-mute-c);text-align:center;padding-top:2px}

/* 通知面板（popover 内容） */
.notify-panel{max-height:400px;display:flex;flex-direction:column}
.np-head{display:flex;align-items:center;justify-content:space-between;padding-bottom:8px;border-bottom:1px solid var(--border-soft);font-size:13px;color:var(--text-strong)}
.np-body{overflow-y:auto;margin-top:4px}
.np-item{padding:9px 10px;border-radius:7px;cursor:pointer;transition:background .2s}
.np-item:hover{background:var(--hover-bg-c)}
.np-item.unread{background:var(--signal-dim)}
.np-title{font-size:13px;color:var(--text-strong);font-weight:500;margin-bottom:3px;display:flex;align-items:center;gap:6px}
.np-item.unread .np-title::before{content:'';width:5px;height:5px;border-radius:50%;background:var(--signal);flex-shrink:0}
.np-content{font-size:12px;color:var(--text-sub-c);line-height:1.55;font-weight:300}
.np-time{font-size:10px;color:var(--text-mute-c);margin-top:4px}
.np-empty{text-align:center;padding:32px 0;color:var(--text-mute-c);font-size:13px}

@media (max-width:820px){
  .header-inner{flex-wrap:wrap;height:auto;min-height:50px;padding:0 14px;gap:8px;padding-top:6px}
  .logo-word{display:none}
  .header-right{margin-left:auto}
  .nav{order:3;flex:1 0 100%;gap:0;padding-bottom:6px}
  .nav-item{padding:6px 11px;font-size:12px}
  .main-content{padding:14px}
  .footer-inner{padding:22px 16px 18px}
  .footer-top{flex-direction:column;gap:24px}
  .footer-brand{flex:none;max-width:none}
  .footer-cols{gap:20px 18px}
  .footer-col{gap:8px}
  .footer-tip{margin-top:20px;padding:10px 12px}
}
@media (max-width:560px){
  .footer-cols{grid-template-columns:repeat(2,minmax(0,1fr))}
  .footer-copy{line-height:1.8}
}
</style>
