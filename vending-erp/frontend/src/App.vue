<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElNotification } from 'element-plus'
import DataFreshnessBar from '@/components/DataFreshnessBar.vue'
import ScreenshotWidget from '@/components/ScreenshotWidget.vue'
import TourOverlay from '@/components/TourOverlay.vue'
import CofixDrawer from '@/components/cofix/CofixDrawer.vue'
import { useCofixBridge } from '@/lib/cofix'
import { importsApi, type ImportBatch } from '@/api/imports'
import { useTour } from '@/composables/useTour'
import { isOffline, pendingTasks, replayQueue, replaying } from '@/utils/offline-queue'
import { clearSession, getToken } from '@/utils/session'
import { useUsagePing } from '@/utils/useUsagePing'
// 2026-08-19 邀请码注册上线:身份来自登录会话
const sessionName = localStorage.getItem('vend_user_name') || ''
const sessionRole = localStorage.getItem('vend_user_role') || ''
const cofix = useCofixBridge()
useUsagePing()
function logout() { cofix.teardown(); clearSession(); window.location.href = '/login' }

/**
 * 应用骨架(对照 mockup V15 sidebar):深绿账房侧栏 + 米纸色主区。
 * 菜单分组与 mockup 对齐;未到里程碑的入口画出来标灰(卡位不可点),防"做没做"分不清。
 * M2-5:≤768px 视口自动进手机模式——侧栏收成汉堡抽屉,顶部常驻离线黄条(有暂存才出现)。
 */
const route = useRoute()
const router = useRouter()

/** 手机模式:汉堡抽屉开合;切路由自动收起 */
const menuOpen = ref(false)
watch(() => route.path, () => { menuOpen.value = false })

/**
 * 导航:围绕老板每天的活——进货、导销售、看库存、盘点、看报表;
 * 钱账 / 补货 / 任务 / BI / PDCA 等模块作为正常分组一并启用(2026-09-11 用户拍板:启用不删除)。
 */
const groups: { label?: string; items: { path?: string; ico: string; title: string; milestone?: string }[] }[] = [
  {
    items: [{ path: '/dashboard', ico: '🏠', title: '经营驾驶舱' }],
  },
  {
    label: '日常台账',
    items: [
      { path: '/import', ico: '📥', title: '导入中心' },
      { path: '/purchase', ico: '🚛', title: '采购入库' },
      { path: '/inventory', ico: '📦', title: '库存管理' },
      { path: '/stocktake', ico: '📋', title: '盘点' },
    ],
  },
  {
    label: '补货与任务',
    items: [
      { path: '/replenish', ico: '🤖', title: 'AI 补货提示' },
      { path: '/outbound', ico: '🚚', title: '出库上架' },
      { path: '/tasks', ico: '📅', title: '任务日历' },
    ],
  },
  {
    label: '钱账',
    items: [
      { path: '/money', ico: '💰', title: '资金与对账' },
      { path: '/suppliers', ico: '🏭', title: '供应商往来' },
      { path: '/assets', ico: '🏦', title: '资产家底' },
    ],
  },
  {
    label: '经营分析',
    items: [
      { path: '/bi', ico: '📊', title: 'BI 经营分析' },
      { path: '/monthly-report', ico: '🗓️', title: '月度报表' },
      { path: '/pdca', ico: '🔄', title: '改进循环 PDCA' },
    ],
  },
  {
    label: '系统',
    items: [
      { path: '/settings', ico: '⚙️', title: '设置中心' },
      { path: '/guide', ico: '🧭', title: '新手指引' },
    ],
  },
]

const isActive = (path?: string) =>
  !!path && (route.path === path || route.path.startsWith(path + '/')
    || (path === '/import' && route.name === 'product-detail')
    || (path === '/settings' && route.name === 'machine-detail')
    || (path === '/tasks' && route.name === 'staff-detail'))

/** 页面版本(构建时由 vite.config.ts 注入 git 信息):侧栏底部「版本 xxxxxxx」,点开对应 GitHub 提交 */
const REPO_URL = 'https://github.com/dgsf2027/vending-erp'
const gitSha = __GIT_SHA__
const gitDate = __GIT_DATE__ ? __GIT_DATE__.slice(0, 16).replace('T', ' ') : ''
const gitBranch = __GIT_BRANCH__
const buildTime = __BUILD_TIME__.slice(0, 16).replace('T', ' ')
const commitUrl = gitSha && gitSha !== 'unknown' ? `${REPO_URL}/commit/${gitSha}` : REPO_URL
const versionTitle = `分支 ${gitBranch || '?'} · 提交时间 ${gitDate || '?'} · 构建时间 ${buildTime}(UTC)· 点击打开 GitHub 提交`

/** 逐页浮层引导:首次进系统自动开一次;右下角「?」随时打开指引 */
const { autoStartOnce } = useTour()
onMounted(() => {
  setTimeout(autoStartOnce, 600)
  // 用户整天开着系统时，也能在定时任务完成后收到一次回执。
  window.setInterval(() => {
    if (!route.meta.public) void checkCrawlerImportNotice()
  }, 5 * 60 * 1000)
})
const openGuide = () => router.push('/guide')

/**
 * 每日爬虫导入回执：只认自动任务生成的 fanmaiji 文件名，避免把手工导入
 * 误报成“今日爬虫已完成”。同一批次只提示一次，提示点击后可直达导入中心。
 */
const crawlerNoticeKey = 'vend_crawler_import_notice'
let crawlerNoticeInFlight = false

function isCrawlerBatch(batch: ImportBatch | null): batch is ImportBatch {
  return !!batch && batch.fileName.startsWith('fanmaiji-sales-') && batch.batchStatus === '已导入'
}

async function checkCrawlerImportNotice() {
  if (crawlerNoticeInFlight || !localStorage.getItem('vend_token')) return
  crawlerNoticeInFlight = true
  try {
    const page = await importsApi.batches(1, 10, '出货明细')
    const batch = page.records.find(isCrawlerBatch)
    if (!batch) return
    const noticeKey = `${crawlerNoticeKey}:${batch.id}`
    if (localStorage.getItem(crawlerNoticeKey) === noticeKey) return

    const issue = batch.rowFail > 0
      ? `失败 ${batch.rowFail} 条，请到导入中心处理`
      : batch.rowDup > 0
        ? `重复跳过 ${batch.rowDup} 条`
        : '全部明细已写入'
    const businessDate = batch.fileName.match(/fanmaiji-sales-(\d{4}-\d{2}-\d{2})-/)?.[1]
    ElNotification({
      title: '每日爬虫数据已导入',
      message: `业务日期 ${businessDate ?? batch.periodRange ?? '—'} · ${issue}。已导入 ${batch.rowOk} 条销售记录，库存推算和经营报表已同步。点击查看导入批次。`,
      type: batch.rowFail > 0 ? 'warning' : 'success',
      duration: 0,
      position: 'top-right',
      onClick: () => router.push('/import'),
    })
    localStorage.setItem(crawlerNoticeKey, noticeKey)
  } catch {
    // 通知属于辅助信息，接口失败不影响主应用和已有页面加载。
  } finally {
    crawlerNoticeInFlight = false
  }
}

watch(
  () => `${route.fullPath}:${route.meta.public ? 'public' : 'private'}`,
  (current, previous) => {
    if (current !== previous && !route.meta.public) void checkCrawlerImportNotice()
    const token = getToken()
    if (!route.meta.public && token) {
      void cofix.initForSession({
        token,
        getActorName: () => localStorage.getItem('vend_user_name') || '',
        getLocationLabel: () => {
          const t = String(route.meta.title || '').trim()
          return t ? `${t} · ${route.path}` : route.path
        },
      })
    } else {
      cofix.teardown()
    }
  },
  { immediate: true },
)

function syncCofixSession() {
  const token = getToken()
  if (!route.meta.public && token) {
    void cofix.initForSession({
      token,
      getActorName: () => localStorage.getItem('vend_user_name') || '',
      getLocationLabel: () => {
        const t = String(route.meta.title || '').trim()
        return t ? `${t} · ${route.path}` : route.path
      },
    })
  } else {
    cofix.teardown()
  }
}

function onStorageSync(e: StorageEvent) {
  if (e.key === null || e.key === 'vend_token') {
    syncCofixSession()
  }
}

window.addEventListener('storage', onStorageSync)

onBeforeUnmount(() => {
  window.removeEventListener('storage', onStorageSync)
  cofix.teardown()
})
</script>

<template>
  <router-view v-if="route.meta.public" />
  <div v-else class="app-shell">
    <!-- 手机顶栏(≤768px 才显示):汉堡 + 标题 -->
    <header class="m-topbar">
      <button class="burger" aria-label="菜单" @click="menuOpen = !menuOpen">☰</button>
      <span class="m-title">园区小卖部 · 账房</span>
      <button
        v-if="cofix.state.enabled"
        type="button"
        class="m-cofix-btn"
        data-screenshot-ignore="true"
        data-testid="cofix-mobile-open-mine"
        aria-label="问题反馈与我的反馈"
        @click="cofix.openMine()"
      >
        💬 反馈
        <b v-if="cofix.pendingConfirmCount.value > 0" class="m-cofix-dot" data-testid="cofix-mobile-dot" />
      </button>
    </header>
    <div v-if="menuOpen" class="side-mask" @click="menuOpen = false"></div>
    <aside class="sidebar" :class="{ open: menuOpen }">
      <div class="logo">
        <h1>园区小卖部 · 账房</h1>
        <p>VENDING ERP · M1</p>
        <p class="who">{{ sessionName }}（{{ sessionRole }}） · <a href="#" @click.prevent="logout">退出</a></p>
      </div>
      <nav class="nav">
        <template v-for="(g, gi) in groups" :key="gi">
          <div v-if="g.label" class="grp">{{ g.label }}</div>
          <a
            v-for="it in g.items"
            :key="it.title"
            :data-tour="it.path ? it.path.slice(1) : undefined"
            :class="{ on: isActive(it.path), dim: !it.path }"
            @click="it.path && router.push(it.path)"
          >
            <span class="ico">{{ it.ico }}</span>{{ it.title }}
            <span v-if="it.milestone" class="ms">{{ it.milestone }}</span>
          </a>
        </template>
      </nav>
      <div class="side-foot">
        <DataFreshnessBar variant="badge" />
        <span class="foot-line">无登录(SSO 接入前占位)· 嵌入智慧园区</span>
        <a class="foot-ver" :href="commitUrl" target="_blank" rel="noopener" :title="versionTitle">
          版本 <code>{{ gitSha }}</code><template v-if="gitDate"> · {{ gitDate }}</template>
        </a>
      </div>
    </aside>
    <main class="main">
      <!-- 离线回传黄条(M2-5):断网或有暂存任务时常显,恢复自动重传 -->
      <div v-if="isOffline || pendingTasks.length" class="offline-bar" data-block="offline-bar">
        <template v-if="isOffline">📴 当前离线:录入存本机不丢,提交会离线暂存</template>
        <template v-else>🟡 网络已恢复</template>
        <template v-if="pendingTasks.length">
          · 暂存 <b>{{ pendingTasks.length }}</b> 条待回传,恢复后自动重传
          <button v-if="!isOffline" class="retry-btn" :disabled="replaying" @click="replayQueue()">
            {{ replaying ? '重传中…' : '立即重传' }}
          </button>
        </template>
      </div>
      <!-- 全站统一数据新鲜度水印(铁律1) + 右侧共修反馈入口 -->
      <div class="top-utility-row">
        <div class="top-utility-left">
          <DataFreshnessBar variant="bar" />
        </div>
        <div v-if="cofix.state.enabled" class="top-cofix-actions" data-screenshot-ignore="true">
          <button
            type="button"
            class="vend-cofix-btn"
            data-testid="cofix-open-submit"
            @click="cofix.openSubmit()"
          >
            问题反馈
          </button>
          <button
            type="button"
            class="vend-cofix-mine"
            data-testid="cofix-open-mine"
            @click="cofix.openMine()"
          >
            <span>我的反馈</span>
            <b
              v-if="cofix.pendingConfirmCount.value > 0"
              class="vend-cofix-badge"
              data-testid="cofix-confirm-badge"
            >
              {{ cofix.pendingConfirmCount.value }}
            </b>
          </button>
        </div>
      </div>
      <router-view />
    </main>

    <!-- 全局悬浮截图工具（模仿企业微信，可拖拽，Alt+A 快捷唤起） -->
    <ScreenshotWidget />
    <!-- 全局悬浮「?」:任意页右下角,点开新手指引 -->
    <button v-if="route.name !== 'guide'" class="help-fab" data-screenshot-ignore="true" title="不懂?点我打开指引" @click="openGuide">?</button>
    <!-- 逐页浮层引导遮罩(带我逛一圈) -->
    <TourOverlay />
    <CofixDrawer v-if="cofix.state.enabled" />
  </div>
</template>

<style>
html,
body,
#app {
  height: 100%;
  margin: 0;
}
body {
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  color: var(--ink);
  font-size: 14px;
}
.app-shell {
  display: flex;
  min-height: 100vh;
  background: var(--paper);
  background-image: radial-gradient(rgba(34, 49, 42, 0.035) 1px, transparent 1px);
  background-size: 22px 22px;
}
.sidebar {
  width: 216px;
  background: var(--green-deep);
  color: #e8efe9;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  position: sticky;
  top: 0;
  height: 100vh;
}
.sidebar .logo {
  padding: 22px 20px 18px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.12);
}
.sidebar .logo h1 {
  font-family: var(--serif);
  font-size: 19px;
  font-weight: 700;
  letter-spacing: 1px;
  color: #fff;
  margin: 0;
}
.sidebar .logo p {
  font-size: 11px;
  color: #9db8a8;
  margin: 4px 0 0;
  letter-spacing: 2px;
}
.sidebar .nav {
  flex: 1;
  padding: 14px 10px;
  overflow-y: auto;
}
.sidebar .nav a {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 8px;
  color: #c3d4c8;
  cursor: pointer;
  margin-bottom: 3px;
  font-size: 14px;
  transition: all 0.18s;
  text-decoration: none;
}
.sidebar .nav a .ico {
  font-size: 16px;
  width: 20px;
  text-align: center;
}
.sidebar .nav a:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}
.sidebar .nav a.on {
  background: var(--green);
  color: #fff;
  font-weight: 600;
  box-shadow: inset 3px 0 0 #8fd3ae;
}
.sidebar .nav a.dim {
  color: #7f987f;
  cursor: default;
}
.sidebar .nav a.dim:hover {
  background: transparent;
  color: #7f987f;
}
.sidebar .nav a .ms {
  margin-left: auto;
  font-size: 10px;
  background: rgba(255, 255, 255, 0.12);
  border-radius: 8px;
  padding: 1px 7px;
  letter-spacing: 1px;
}
.sidebar .nav .grp {
  font-size: 10px;
  color: #7f987f;
  letter-spacing: 3px;
  padding: 16px 14px 6px;
}

.side-foot {
  padding: 14px 16px;
  border-top: 1px solid rgba(255, 255, 255, 0.12);
  font-size: 11px;
  color: #88a191;
  line-height: 1.7;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.side-foot .foot-line {
  color: #5f7a6b;
}
.side-foot .foot-ver {
  color: #5f7a6b;
  text-decoration: none;
  font-variant-numeric: tabular-nums;
}
.side-foot .foot-ver code {
  font-family: var(--num, ui-monospace, monospace);
  color: #88a191;
}
.side-foot .foot-ver:hover {
  color: #c3d4c8;
  text-decoration: underline;
}
.main {
  flex: 1;
  padding: 26px 34px 60px;
  max-width: 1220px;
  min-width: 0;
}

/* 全局悬浮「?」帮助按钮(任意页右下角) */
.help-fab {
  position: fixed;
  right: 26px;
  bottom: 26px;
  z-index: 2000;
  width: 52px;
  height: 52px;
  border-radius: 50%;
  border: none;
  background: var(--green);
  color: #fff;
  font-family: var(--serif);
  font-size: 26px;
  font-weight: 700;
  cursor: pointer;
  box-shadow: 0 6px 18px rgba(28, 61, 47, 0.35);
  transition: transform 0.18s, box-shadow 0.18s;
}
.help-fab:hover {
  transform: translateY(-2px) scale(1.05);
  box-shadow: 0 8px 22px rgba(28, 61, 47, 0.45);
}
@media (max-width: 768px) {
  .help-fab {
    right: 16px;
    bottom: 16px;
    width: 46px;
    height: 46px;
    font-size: 22px;
  }
}

/* 离线回传黄条(M2-5,全局:盘点/配货单共用) */
.offline-bar {
  position: sticky;
  top: 0;
  z-index: 30;
  background: var(--amber-soft);
  color: var(--amber);
  border: 1px solid var(--amber);
  border-radius: 10px;
  padding: 9px 14px;
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 12px;
}
.offline-bar .retry-btn {
  margin-left: 8px;
  border: none;
  border-radius: 8px;
  background: var(--amber);
  color: #fff;
  font-weight: 700;
  padding: 4px 12px;
  cursor: pointer;
}

/* ============ M2-5 手机模式(≤768px):汉堡抽屉侧栏 ============ */
.m-topbar {
  display: none;
}
@media (max-width: 768px) {
  .m-topbar {
    display: flex;
    align-items: center;
    gap: 10px;
    position: fixed;
    top: 0;
    left: 0;
    right: 0;
    height: 52px;
    z-index: 40;
    background: var(--green-deep);
    color: #fff;
    padding: 0 12px;
  }
  .m-topbar .burger {
    font-size: 22px;
    background: none;
    border: none;
    color: #fff;
    padding: 6px 10px;
  }
  .m-topbar .m-title {
    font-family: var(--serif);
    font-size: 16px;
    font-weight: 700;
    letter-spacing: 1px;
  }
  .app-shell {
    padding-top: 52px;
  }
  .sidebar {
    position: fixed;
    top: 52px;
    left: 0;
    bottom: 0;
    height: auto;
    z-index: 40;
    transform: translateX(-100%);
    transition: transform 0.22s ease;
    box-shadow: 4px 0 18px rgba(0, 0, 0, 0.25);
  }
  .sidebar.open {
    transform: translateX(0);
  }
  .sidebar .logo {
    display: none; /* 顶栏已有标题,抽屉省一截高度 */
  }
  .side-mask {
    position: fixed;
    inset: 52px 0 0 0;
    z-index: 35;
    background: rgba(0, 0, 0, 0.4);
  }
  .main {
    padding: 14px 12px 40px;
  }
  .offline-bar {
    top: 56px; /* 贴在 52px 固定顶栏下面,不被盖住 */
    border-radius: 8px;
  }
}
.top-utility-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.top-utility-left {
  flex: 1 1 320px;
  min-width: 0;
}
.top-cofix-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  padding-top: 2px;
}
.vend-cofix-btn {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid rgba(28, 107, 75, 0.35);
  background: #ecfdf5;
  color: #1c6b4b;
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.vend-cofix-btn:hover {
  background: #d1fae5;
}
.vend-cofix-mine {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid #d4ddd7;
  background: #fff;
  color: #1c3d2f;
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  white-space: nowrap;
}
.vend-cofix-mine:hover {
  background: #f1f6f3;
}
.vend-cofix-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 17px;
  height: 17px;
  padding: 0 5px;
  border-radius: 999px;
  background: #b42318;
  color: #fff;
  font-size: 10.5px;
  font-weight: 700;
  line-height: 1;
}
.m-cofix-btn {
  position: relative;
  margin-left: auto;
  padding: 5px 10px;
  border-radius: 8px;
  border: 1px solid rgba(255, 255, 255, 0.28);
  background: rgba(255, 255, 255, 0.12);
  color: #fff;
  font: inherit;
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
}
.m-cofix-dot {
  position: absolute;
  top: 2px;
  right: 2px;
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: #ef4444;
  border: 1.5px solid var(--green-deep);
}
@media (max-width: 768px) {
  .top-cofix-actions {
    display: none;
  }
}
.who { font-size: 12px; opacity: .8; margin-top: 6px; }
.who a { color: inherit; text-decoration: underline; }
</style>
