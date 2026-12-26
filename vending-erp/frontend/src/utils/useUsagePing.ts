import { onMounted, onUnmounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { getToken } from '@/utils/session'

const COOLDOWN_MS = 30_000
let lastSentKey = ''
let lastSentAt = 0
let enteredAt = Date.now()
let currentMod = ''

function pathToModule(path: string): string | null {
  if (!path || path.startsWith('/login') || path.startsWith('/sso/callback')) return null
  if (path.startsWith('/purchase') || path.startsWith('/suppliers')) return 'purchase'
  if (path.startsWith('/import') || path.startsWith('/products')) return 'sales'
  if (path.startsWith('/inventory') || path.startsWith('/stocktake') || path.startsWith('/outbound')) return 'stock'
  if (path.startsWith('/replenish') || path.startsWith('/machines') || path.startsWith('/tasks')) return 'replenish'
  if (path.startsWith('/dashboard') || path.startsWith('/reports') || path.startsWith('/finance') || path.startsWith('/cash')) return 'finance'
  if (path.startsWith('/expense') || path.startsWith('/claim')) return 'expense'
  if (path.startsWith('/settings')) return 'system'
  return 'stock'
}

function sendPing(moduleKey: string, activeSec = 0): void {
  const token = getToken()
  if (!token || !moduleKey) return
  const client = window.innerWidth <= 768 ? 'mobile' : 'pc'
  const now = Date.now()
  const dedupeKey = `${moduleKey}:${client}`
  if (activeSec === 0 && dedupeKey === lastSentKey && now - lastSentAt < COOLDOWN_MS) return
  lastSentKey = dedupeKey
  lastSentAt = now
  fetch('/api/usage/ping', {
    method: 'POST',
    keepalive: true,
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
    body: JSON.stringify({ module: moduleKey, client, activeSec: Math.max(0, Math.min(300, Math.round(activeSec))) }),
  }).catch(() => undefined)
}

export function useUsagePing(): void {
  const route = useRoute()
  const flushCurrent = (): void => {
    if (!currentMod) return
    const sec = Math.min(300, Math.max(0, (Date.now() - enteredAt) / 1000))
    if (sec >= 3) sendPing(currentMod, sec)
    enteredAt = Date.now()
  }
  watch(() => route.path, (newPath) => {
    flushCurrent()
    const mod = pathToModule(newPath)
    currentMod = mod ?? ''
    enteredAt = Date.now()
    if (mod) sendPing(mod, 0)
  }, { immediate: true })
  const onVis = (): void => {
    if (document.visibilityState === 'hidden') flushCurrent()
    else enteredAt = Date.now()
  }
  onMounted(() => document.addEventListener('visibilitychange', onVis))
  onUnmounted(() => { flushCurrent(); document.removeEventListener('visibilitychange', onVis) })
}
