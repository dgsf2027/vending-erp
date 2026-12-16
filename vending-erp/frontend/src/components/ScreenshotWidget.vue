<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'

type ToolType = 'rect' | 'ellipse' | 'arrow' | 'pen' | 'mosaic' | 'text'
type ResizeHandle = 'nw' | 'n' | 'ne' | 'e' | 'se' | 's' | 'sw' | 'w'

interface Point {
  x: number
  y: number
}

interface Rect {
  x: number
  y: number
  w: number
  h: number
}

type Annotation =
  | { type: 'rect'; x: number; y: number; w: number; h: number; color: string; lineWidth: number }
  | { type: 'ellipse'; x: number; y: number; w: number; h: number; color: string; lineWidth: number }
  | { type: 'arrow'; x1: number; y1: number; x2: number; y2: number; color: string; lineWidth: number }
  | { type: 'pen'; points: Point[]; color: string; lineWidth: number }
  | { type: 'mosaic'; points: Point[]; brushSize: number }
  | { type: 'text'; x: number; y: number; text: string; color: string; fontSize: number }

const COLORS = ['#ff3b30', '#ff9500', '#ffd60a', '#34c759', '#1677ff', '#222222', '#ffffff']
const STROKE_SIZES = [
  { label: '细', value: 2, dot: 5 },
  { label: '中', value: 4, dot: 8 },
  { label: '粗', value: 7, dot: 12 },
]
const MOSAIC_SIZES = [
  { label: '小', value: 14, dot: 6 },
  { label: '中', value: 24, dot: 9 },
  { label: '大', value: 36, dot: 13 },
]
const FONT_SIZES = [
  { label: '小', value: 15 },
  { label: '中', value: 20 },
  { label: '大', value: 28 },
]

const FAB_STORAGE_KEY = 'vend_screenshot_fab_pos'

/* ================= 漂浮按钮拖拽与定位 ================= */
const fabPos = reactive<{ x: number; y: number }>({ x: -1, y: -1 })
const fabDragging = ref(false)
let fabStartPointer = { x: 0, y: 0 }
let fabStartPos = { x: 0, y: 0 }
let fabMoved = false

function clampFab(x: number, y: number) {
  const maxX = Math.max(12, window.innerWidth - 68)
  const maxY = Math.max(12, window.innerHeight - 68)
  return {
    x: Math.min(Math.max(12, x), maxX),
    y: Math.min(Math.max(12, y), maxY),
  }
}

function initFabPos() {
  try {
    const raw = localStorage.getItem(FAB_STORAGE_KEY)
    if (raw) {
      const parsed = JSON.parse(raw)
      if (typeof parsed?.x === 'number' && typeof parsed?.y === 'number') {
        const clamped = clampFab(parsed.x, parsed.y)
        fabPos.x = clamped.x
        fabPos.y = clamped.y
        return
      }
    }
  } catch {
    // ignore storage errors
  }
  const clamped = clampFab(window.innerWidth - 78, window.innerHeight - 148)
  fabPos.x = clamped.x
  fabPos.y = clamped.y
}

function onFabPointerDown(e: PointerEvent) {
  if (e.button !== 0 || capturing.value) return
  fabDragging.value = true
  fabMoved = false
  fabStartPointer = { x: e.clientX, y: e.clientY }
  fabStartPos = { x: fabPos.x, y: fabPos.y }
  ;(e.currentTarget as HTMLElement)?.setPointerCapture?.(e.pointerId)
}

function onFabPointerMove(e: PointerEvent) {
  if (!fabDragging.value) return
  const dx = e.clientX - fabStartPointer.x
  const dy = e.clientY - fabStartPointer.y
  if (Math.hypot(dx, dy) > 5) fabMoved = true
  if (fabMoved) {
    const clamped = clampFab(fabStartPos.x + dx, fabStartPos.y + dy)
    fabPos.x = clamped.x
    fabPos.y = clamped.y
  }
}

function onFabPointerUp() {
  if (!fabDragging.value) return
  fabDragging.value = false
  if (fabMoved) {
    try {
      localStorage.setItem(FAB_STORAGE_KEY, JSON.stringify({ x: fabPos.x, y: fabPos.y }))
    } catch {
      // ignore
    }
  } else {
    void startCapture()
  }
}

/* ================= 截图主状态 ================= */
const capturing = ref(false)
const active = ref(false)
const viewW = ref(window.innerWidth)
const viewH = ref(window.innerHeight)

const overlayCanvasRef = ref<HTMLCanvasElement | null>(null)
let capturedCanvas: HTMLCanvasElement | null = null
let capturedImageData: ImageData | null = null
let captureScaleX = 1
let captureScaleY = 1

const selection = reactive<Rect>({ x: 0, y: 0, w: 0, h: 0 })
const hasSelection = ref(false)
const isSelecting = ref(false)

const activeTool = ref<ToolType | null>(null)
const strokeColor = ref('#ff3b30')
const strokeWidth = ref(4)
const mosaicSize = ref(24)
const fontSize = ref(20)

const annotations = ref<Annotation[]>([])
const draftAnnotation = ref<Annotation | null>(null)

/* 文字输入浮框 */
const textEditor = reactive<{
  open: boolean
  x: number
  y: number
  value: string
}>({
  open: false,
  x: 0,
  y: 0,
  value: '',
})
const textInputRef = ref<HTMLTextAreaElement | null>(null)

/* 提取文字面板（对应企业微信 [文/A] 按钮） */
const ocrPanel = reactive<{
  open: boolean
  text: string
}>({
  open: false,
  text: '',
})

/* 鼠标拖拽交互状态 */
type DragMode = 'none' | 'create' | 'move' | 'resize' | 'draw'
let dragMode: DragMode = 'none'
let activeHandle: ResizeHandle | null = null
let dragOrigin = { x: 0, y: 0 }
let rectOrigin: Rect = { x: 0, y: 0, w: 0, h: 0 }

/* ================= 捕获页面 ================= */
async function startCapture() {
  if (capturing.value || active.value) return
  capturing.value = true
  try {
    // 等待漂浮按钮切换至捕获状态前先隐藏自身（ignoreElements 也会过滤）
    const vw = window.innerWidth
    const vh = window.innerHeight
    const dpr = Math.min(window.devicePixelRatio || 1, 2)
    viewW.value = vw
    viewH.value = vh

    const { default: html2canvas } = await import('html2canvas')
    const canvas = await html2canvas(document.body, {
      x: window.scrollX,
      y: window.scrollY,
      width: vw,
      height: vh,
      windowWidth: document.documentElement.clientWidth,
      windowHeight: document.documentElement.clientHeight,
      scale: dpr,
      useCORS: true,
      allowTaint: false,
      logging: false,
      backgroundColor: '#f6f3ec',
      ignoreElements: (el) => el instanceof Element && el.hasAttribute('data-screenshot-ignore'),
      onclone: (clonedDoc) => {
        const sidebar = clonedDoc.querySelector('.sidebar') as HTMLElement | null
        if (sidebar && window.scrollY > 0 && window.innerWidth > 768) {
          sidebar.style.position = 'relative'
          sidebar.style.top = `${window.scrollY}px`
        }
      },
    })

    capturedCanvas = canvas
    captureScaleX = canvas.width / vw
    captureScaleY = canvas.height / vh
    const ctx = canvas.getContext('2d', { willReadFrequently: true })
    capturedImageData = ctx ? ctx.getImageData(0, 0, canvas.width, canvas.height) : null

    resetSession()
    active.value = true
    await nextTick()
    renderOverlay()
  } catch (err) {
    console.error('Screenshot capture failed:', err)
    ElMessage.error('页面截图初始化失败，请重试')
  } finally {
    capturing.value = false
  }
}

function resetSession() {
  selection.x = 0
  selection.y = 0
  selection.w = 0
  selection.h = 0
  hasSelection.value = false
  isSelecting.value = false
  activeTool.value = null
  annotations.value = []
  draftAnnotation.value = null
  textEditor.open = false
  textEditor.value = ''
  ocrPanel.open = false
  ocrPanel.text = ''
  dragMode = 'none'
  activeHandle = null
}

function closeCapture() {
  active.value = false
  resetSession()
  capturedCanvas = null
  capturedImageData = null
}

function selectFullScreen() {
  selection.x = 0
  selection.y = 0
  selection.w = viewW.value
  selection.h = viewH.value
  hasSelection.value = true
  isSelecting.value = false
  renderOverlay()
}

/* ================= 渲染叠加画布 ================= */
function renderOverlay() {
  const canvas = overlayCanvasRef.value
  if (!canvas || !capturedCanvas) return
  const dpr = Math.min(window.devicePixelRatio || 1, 2)
  const targetW = Math.round(viewW.value * dpr)
  const targetH = Math.round(viewH.value * dpr)
  if (canvas.width !== targetW || canvas.height !== targetH) {
    canvas.width = targetW
    canvas.height = targetH
  }
  const ctx = canvas.getContext('2d')
  if (!ctx) return

  ctx.save()
  ctx.scale(dpr, dpr)

  // 1. 画底层页面截图
  ctx.drawImage(capturedCanvas, 0, 0, viewW.value, viewH.value)

  // 2. 在选区外画暗色遮罩，选区内保持原色并绘制标注
  if (hasSelection.value && selection.w > 1 && selection.h > 1) {
    const { x, y, w, h } = selection
    // 先在选区裁剪区域内绘制标注
    ctx.save()
    ctx.beginPath()
    ctx.rect(x, y, w, h)
    ctx.clip()
    for (const item of annotations.value) {
      drawAnnotation(ctx, item, 0, 0)
    }
    if (draftAnnotation.value) {
      drawAnnotation(ctx, draftAnnotation.value, 0, 0)
    }
    ctx.restore()

    // 选区外遮罩（四块矩形避免 evenodd 兼容问题）
    ctx.fillStyle = 'rgba(0, 0, 0, 0.42)'
    ctx.fillRect(0, 0, viewW.value, y)
    ctx.fillRect(0, y + h, viewW.value, Math.max(0, viewH.value - (y + h)))
    ctx.fillRect(0, y, x, h)
    ctx.fillRect(x + w, y, Math.max(0, viewW.value - (x + w)), h)
  } else {
    ctx.fillStyle = 'rgba(0, 0, 0, 0.42)'
    ctx.fillRect(0, 0, viewW.value, viewH.value)
  }

  ctx.restore()
}

function sampleCapturedColor(vx: number, vy: number): string {
  if (!capturedImageData || !capturedCanvas) return '#cccccc'
  const px = Math.min(capturedCanvas.width - 1, Math.max(0, Math.round(vx * captureScaleX)))
  const py = Math.min(capturedCanvas.height - 1, Math.max(0, Math.round(vy * captureScaleY)))
  const idx = (py * capturedCanvas.width + px) * 4
  const d = capturedImageData.data
  return `rgb(${d[idx]}, ${d[idx + 1]}, ${d[idx + 2]})`
}

function drawAnnotation(ctx: CanvasRenderingContext2D, item: Annotation, offsetX: number, offsetY: number) {
  ctx.save()
  if (item.type === 'rect') {
    ctx.strokeStyle = item.color
    ctx.lineWidth = item.lineWidth
    ctx.lineJoin = 'miter'
    ctx.strokeRect(item.x - offsetX, item.y - offsetY, item.w, item.h)
  } else if (item.type === 'ellipse') {
    const cx = item.x - offsetX + item.w / 2
    const cy = item.y - offsetY + item.h / 2
    const rx = Math.abs(item.w) / 2
    const ry = Math.abs(item.h) / 2
    if (rx > 0.5 && ry > 0.5) {
      ctx.strokeStyle = item.color
      ctx.lineWidth = item.lineWidth
      ctx.beginPath()
      ctx.ellipse(cx, cy, rx, ry, 0, 0, Math.PI * 2)
      ctx.stroke()
    }
  } else if (item.type === 'arrow') {
    drawWeComArrow(
      ctx,
      item.x1 - offsetX,
      item.y1 - offsetY,
      item.x2 - offsetX,
      item.y2 - offsetY,
      item.color,
      item.lineWidth,
    )
  } else if (item.type === 'pen') {
    if (item.points.length >= 2) {
      ctx.strokeStyle = item.color
      ctx.lineWidth = item.lineWidth
      ctx.lineCap = 'round'
      ctx.lineJoin = 'round'
      ctx.beginPath()
      ctx.moveTo(item.points[0].x - offsetX, item.points[0].y - offsetY)
      for (let i = 1; i < item.points.length; i++) {
        const prev = item.points[i - 1]
        const curr = item.points[i]
        const mx = (prev.x + curr.x) / 2 - offsetX
        const my = (prev.y + curr.y) / 2 - offsetY
        ctx.quadraticCurveTo(prev.x - offsetX, prev.y - offsetY, mx, my)
      }
      const last = item.points[item.points.length - 1]
      ctx.lineTo(last.x - offsetX, last.y - offsetY)
      ctx.stroke()
    }
  } else if (item.type === 'mosaic') {
    const block = Math.max(8, Math.round(item.brushSize * 0.48))
    const radius = Math.max(1, Math.floor(item.brushSize / block / 2))
    const drawn = new Set<string>()

    const paintAround = (px: number, py: number) => {
      const gx0 = Math.floor(px / block)
      const gy0 = Math.floor(py / block)
      for (let dy = -radius; dy <= radius; dy++) {
        for (let dx = -radius; dx <= radius; dx++) {
          const gx = gx0 + dx
          const gy = gy0 + dy
          const key = `${gx},${gy}`
          if (drawn.has(key)) continue
          drawn.add(key)
          const cellX = gx * block
          const cellY = gy * block
          ctx.fillStyle = sampleCapturedColor(cellX + block / 2, cellY + block / 2)
          ctx.fillRect(cellX - offsetX, cellY - offsetY, block + 0.5, block + 0.5)
        }
      }
    }

    for (let i = 0; i < item.points.length; i++) {
      const p = item.points[i]
      if (i === 0) {
        paintAround(p.x, p.y)
      } else {
        const prev = item.points[i - 1]
        const dist = Math.hypot(p.x - prev.x, p.y - prev.y)
        const steps = Math.max(1, Math.ceil(dist / (block * 0.5)))
        for (let s = 1; s <= steps; s++) {
          const t = s / steps
          paintAround(prev.x + (p.x - prev.x) * t, prev.y + (p.y - prev.y) * t)
        }
      }
    }
  } else if (item.type === 'text') {
    ctx.fillStyle = item.color
    ctx.font = `600 ${item.fontSize}px -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif`
    ctx.textBaseline = 'top'
    const lines = item.text.split('\n')
    const lineHeight = Math.round(item.fontSize * 1.35)
    lines.forEach((line, i) => {
      ctx.fillText(line, item.x - offsetX, item.y - offsetY + i * lineHeight)
    })
  }
  ctx.restore()
}

/** 企业微信风格实心锥形箭头 */
function drawWeComArrow(
  ctx: CanvasRenderingContext2D,
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  color: string,
  lineWidth: number,
) {
  const dx = x2 - x1
  const dy = y2 - y1
  const len = Math.hypot(dx, dy)
  if (len < 4) return

  const angle = Math.atan2(dy, dx)
  const headLen = Math.min(len * 0.45, Math.max(14, lineWidth * 4.2))
  const headHalfW = headLen * 0.48
  const neckHalfW = Math.max(2, lineWidth * 0.65)
  const tailHalfW = Math.max(1, lineWidth * 0.28)
  const neckLen = Math.max(0, len - headLen * 0.78)

  ctx.save()
  ctx.translate(x1, y1)
  ctx.rotate(angle)
  ctx.fillStyle = color
  ctx.beginPath()
  ctx.moveTo(0, -tailHalfW)
  ctx.lineTo(neckLen, -neckHalfW)
  ctx.lineTo(len - headLen, -headHalfW)
  ctx.lineTo(len, 0)
  ctx.lineTo(len - headLen, headHalfW)
  ctx.lineTo(neckLen, neckHalfW)
  ctx.lineTo(0, tailHalfW)
  ctx.closePath()
  ctx.fill()
  ctx.restore()
}

/* ================= 选区 / 移动 / 缩放 / 标注交互 ================= */
function clamp(val: number, min: number, max: number) {
  return Math.min(Math.max(val, min), max)
}

function isInsideSelection(x: number, y: number) {
  return (
    hasSelection.value &&
    x >= selection.x &&
    x <= selection.x + selection.w &&
    y >= selection.y &&
    y <= selection.y + selection.h
  )
}

function onOverlayMouseDown(e: MouseEvent) {
  if (e.button !== 0) return
  if (textEditor.open) {
    commitTextEditor()
    return
  }

  const x = clamp(e.clientX, 0, viewW.value)
  const y = clamp(e.clientY, 0, viewH.value)

  // 尚无选区：拖拽创建选区
  if (!hasSelection.value) {
    dragMode = 'create'
    isSelecting.value = true
    dragOrigin = { x, y }
    selection.x = x
    selection.y = y
    selection.w = 0
    selection.h = 0
    hasSelection.value = true
    renderOverlay()
    return
  }

  // 已有选区且点击在选区内部
  if (isInsideSelection(x, y)) {
    if (activeTool.value) {
      if (activeTool.value === 'text') {
        openTextEditor(x, y)
        return
      }
      dragMode = 'draw'
      dragOrigin = { x, y }
      startDraftAnnotation(x, y)
      renderOverlay()
      return
    }
    // 未选工具：拖拽移动选区
    dragMode = 'move'
    dragOrigin = { x, y }
    rectOrigin = { ...selection }
    return
  }

  // 点击选区外且尚未画过标注：重新框选
  if (annotations.value.length === 0) {
    dragMode = 'create'
    isSelecting.value = true
    dragOrigin = { x, y }
    selection.x = x
    selection.y = y
    selection.w = 0
    selection.h = 0
    ocrPanel.open = false
    renderOverlay()
  }
}

function onHandleMouseDown(handle: ResizeHandle, e: MouseEvent) {
  e.stopPropagation()
  if (e.button !== 0) return
  if (textEditor.open) commitTextEditor()
  dragMode = 'resize'
  activeHandle = handle
  dragOrigin = { x: e.clientX, y: e.clientY }
  rectOrigin = { ...selection }
}

function onWindowMouseMove(e: MouseEvent) {
  if (!active.value || dragMode === 'none') return
  const x = clamp(e.clientX, 0, viewW.value)
  const y = clamp(e.clientY, 0, viewH.value)

  if (dragMode === 'create') {
    selection.x = Math.min(dragOrigin.x, x)
    selection.y = Math.min(dragOrigin.y, y)
    selection.w = Math.abs(x - dragOrigin.x)
    selection.h = Math.abs(y - dragOrigin.y)
    renderOverlay()
  } else if (dragMode === 'move') {
    const dx = x - dragOrigin.x
    const dy = y - dragOrigin.y
    selection.x = clamp(rectOrigin.x + dx, 0, viewW.value - rectOrigin.w)
    selection.y = clamp(rectOrigin.y + dy, 0, viewH.value - rectOrigin.h)
    renderOverlay()
  } else if (dragMode === 'resize' && activeHandle) {
    let left = rectOrigin.x
    let top = rectOrigin.y
    let right = rectOrigin.x + rectOrigin.w
    let bottom = rectOrigin.y + rectOrigin.h
    if (activeHandle.includes('w')) left = x
    if (activeHandle.includes('e')) right = x
    if (activeHandle.includes('n')) top = y
    if (activeHandle.includes('s')) bottom = y
    selection.x = Math.min(left, right)
    selection.y = Math.min(top, bottom)
    selection.w = Math.max(12, Math.abs(right - left))
    selection.h = Math.max(12, Math.abs(bottom - top))
    renderOverlay()
  } else if (dragMode === 'draw' && draftAnnotation.value) {
    const cx = clamp(x, selection.x, selection.x + selection.w)
    const cy = clamp(y, selection.y, selection.y + selection.h)
    updateDraftAnnotation(cx, cy)
    renderOverlay()
  }
}

function onWindowMouseUp() {
  if (!active.value || dragMode === 'none') return
  if (dragMode === 'create') {
    isSelecting.value = false
    if (selection.w < 10 || selection.h < 10) {
      hasSelection.value = false
      selection.w = 0
      selection.h = 0
    }
    renderOverlay()
  } else if (dragMode === 'draw' && draftAnnotation.value) {
    const item = draftAnnotation.value
    const valid =
      (item.type === 'rect' && (Math.abs(item.w) > 3 || Math.abs(item.h) > 3)) ||
      (item.type === 'ellipse' && (Math.abs(item.w) > 3 || Math.abs(item.h) > 3)) ||
      (item.type === 'arrow' && Math.hypot(item.x2 - item.x1, item.y2 - item.y1) > 6) ||
      (item.type === 'pen' && item.points.length >= 2) ||
      (item.type === 'mosaic' && item.points.length >= 1)
    if (valid) {
      annotations.value.push(item)
    }
    draftAnnotation.value = null
    renderOverlay()
  }
  dragMode = 'none'
  activeHandle = null
}

function startDraftAnnotation(x: number, y: number) {
  const tool = activeTool.value
  if (tool === 'rect') {
    draftAnnotation.value = { type: 'rect', x, y, w: 0, h: 0, color: strokeColor.value, lineWidth: strokeWidth.value }
  } else if (tool === 'ellipse') {
    draftAnnotation.value = { type: 'ellipse', x, y, w: 0, h: 0, color: strokeColor.value, lineWidth: strokeWidth.value }
  } else if (tool === 'arrow') {
    draftAnnotation.value = { type: 'arrow', x1: x, y1: y, x2: x, y2: y, color: strokeColor.value, lineWidth: strokeWidth.value }
  } else if (tool === 'pen') {
    draftAnnotation.value = { type: 'pen', points: [{ x, y }], color: strokeColor.value, lineWidth: strokeWidth.value }
  } else if (tool === 'mosaic') {
    draftAnnotation.value = { type: 'mosaic', points: [{ x, y }], brushSize: mosaicSize.value }
  }
}

function updateDraftAnnotation(x: number, y: number) {
  const item = draftAnnotation.value
  if (!item) return
  if (item.type === 'rect' || item.type === 'ellipse') {
    item.x = Math.min(dragOrigin.x, x)
    item.y = Math.min(dragOrigin.y, y)
    item.w = Math.abs(x - dragOrigin.x)
    item.h = Math.abs(y - dragOrigin.y)
  } else if (item.type === 'arrow') {
    item.x2 = x
    item.y2 = y
  } else if (item.type === 'pen' || item.type === 'mosaic') {
    const last = item.points[item.points.length - 1]
    if (!last || Math.hypot(x - last.x, y - last.y) >= 2) {
      item.points.push({ x, y })
    }
  }
}

/* ================= 文字标注 ================= */
function openTextEditor(x: number, y: number) {
  textEditor.x = clamp(x, selection.x + 4, Math.max(selection.x + 4, selection.x + selection.w - 110))
  textEditor.y = clamp(y - 10, selection.y + 4, Math.max(selection.y + 4, selection.y + selection.h - 36))
  textEditor.value = ''
  textEditor.open = true
  void nextTick(() => {
    textInputRef.value?.focus()
  })
}

function commitTextEditor() {
  if (!textEditor.open) return
  const val = textEditor.value.trim()
  if (val) {
    annotations.value.push({
      type: 'text',
      x: textEditor.x + 4,
      y: textEditor.y + 3,
      text: val,
      color: strokeColor.value,
      fontSize: fontSize.value,
    })
  }
  textEditor.open = false
  textEditor.value = ''
  renderOverlay()
}

function cancelTextEditor() {
  textEditor.open = false
  textEditor.value = ''
}

function onTextKeyDown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    e.stopPropagation()
    cancelTextEditor()
  } else if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
    e.preventDefault()
    commitTextEditor()
  }
}

/* ================= 工具栏操作 ================= */
function toggleTool(tool: ToolType) {
  if (textEditor.open) commitTextEditor()
  activeTool.value = activeTool.value === tool ? null : tool
}

function undoAnnotation() {
  if (textEditor.open) {
    cancelTextEditor()
    return
  }
  if (annotations.value.length === 0) return
  annotations.value.pop()
  renderOverlay()
}

/** 提取选区文字（直接读取底层 DOM 文本节点，零延迟 100% 准确） */
function extractSelectionText() {
  if (!hasSelection.value) return
  if (textEditor.open) commitTextEditor()

  const selLeft = selection.x
  const selTop = selection.y
  const selRight = selection.x + selection.w
  const selBottom = selection.y + selection.h

  interface TextPiece {
    text: string
    left: number
    top: number
    cy: number
    height: number
  }
  const pieces: TextPiece[] = []

  const overlapsSelection = (r: DOMRect) => {
    if (r.width <= 0 || r.height <= 0) return false
    const interW = Math.min(r.right, selRight) - Math.max(r.left, selLeft)
    const interH = Math.min(r.bottom, selBottom) - Math.max(r.top, selTop)
    if (interW <= 0 || interH <= 0) return false
    const ratio = (interW * interH) / (r.width * r.height)
    const cx = r.left + r.width / 2
    const cy = r.top + r.height / 2
    const centerIn = cx >= selLeft && cx <= selRight && cy >= selTop && cy <= selBottom
    return centerIn || ratio >= 0.35
  }

  const isIgnoredElement = (el: Element | null) => {
    if (!el) return true
    if (el.closest('[data-screenshot-ignore]')) return true
    const tag = el.tagName
    if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'SVG') return true
    const style = window.getComputedStyle(el)
    if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return true
    return false
  }

  const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT)
  let node: Node | null
  while ((node = walker.nextNode())) {
    const raw = node.textContent?.replace(/\s+/g, ' ').trim()
    if (!raw) continue
    const parent = node.parentElement
    if (isIgnoredElement(parent)) continue

    const range = document.createRange()
    range.selectNodeContents(node)
    const rect = range.getBoundingClientRect()
    if (overlapsSelection(rect)) {
      pieces.push({
        text: raw,
        left: rect.left,
        top: rect.top,
        cy: rect.top + rect.height / 2,
        height: rect.height,
      })
    }
  }

  // 同时读取选区内的输入框文字（如入库单编辑弹窗）
  document.querySelectorAll('input, textarea').forEach((el) => {
    if (isIgnoredElement(el)) return
    const input = el as HTMLInputElement | HTMLTextAreaElement
    if (input.type === 'hidden' || input.type === 'checkbox' || input.type === 'radio') return
    const val = input.value?.trim()
    if (!val) return
    const rect = input.getBoundingClientRect()
    if (overlapsSelection(rect)) {
      pieces.push({
        text: val,
        left: rect.left,
        top: rect.top,
        cy: rect.top + rect.height / 2,
        height: rect.height,
      })
    }
  })

  if (pieces.length === 0) {
    ocrPanel.text = ''
    ocrPanel.open = true
    ElMessage.info('选区内未检测到可提取的文字')
    return
  }

  // 按视觉行聚类，从上到下、从左到右拼接
  pieces.sort((a, b) => a.cy - b.cy || a.left - b.left)
  const rows: { cy: number; height: number; items: TextPiece[] }[] = []
  for (const p of pieces) {
    const row = rows.find((r) => Math.abs(r.cy - p.cy) <= Math.max(10, Math.min(r.height, p.height) * 0.65))
    if (row) {
      row.items.push(p)
      row.cy = (row.cy * (row.items.length - 1) + p.cy) / row.items.length
    } else {
      rows.push({ cy: p.cy, height: p.height, items: [p] })
    }
  }

  const lines = rows.map((row) => {
    row.items.sort((a, b) => a.left - b.left)
    return row.items.map((it) => it.text).join('  ')
  })

  ocrPanel.text = lines.join('\n')
  ocrPanel.open = true
}

async function copyExtractedText() {
  if (!ocrPanel.text) return
  try {
    await navigator.clipboard.writeText(ocrPanel.text)
    ElMessage.success('文字已复制到剪贴板')
  } catch {
    ElMessage.warning('浏览器限制了自动复制，请手动全选复制')
  }
}

/* ================= 导出与复制图片 ================= */
function buildCroppedCanvas(): HTMLCanvasElement | null {
  if (!capturedCanvas || !hasSelection.value || selection.w < 2 || selection.h < 2) return null
  if (textEditor.open) commitTextEditor()

  const { x, y, w, h } = selection
  const out = document.createElement('canvas')
  out.width = Math.max(1, Math.round(w * captureScaleX))
  out.height = Math.max(1, Math.round(h * captureScaleY))

  const ctx = out.getContext('2d')
  if (!ctx) return null

  // 1. 高清裁剪底图
  ctx.drawImage(
    capturedCanvas,
    x * captureScaleX,
    y * captureScaleY,
    w * captureScaleX,
    h * captureScaleY,
    0,
    0,
    out.width,
    out.height,
  )

  // 2. 按相同倍率绘制全部标注
  ctx.save()
  ctx.scale(captureScaleX, captureScaleY)
  for (const item of annotations.value) {
    drawAnnotation(ctx, item, x, y)
  }
  ctx.restore()

  return out
}

function canvasToBlob(canvas: HTMLCanvasElement): Promise<Blob | null> {
  return new Promise((resolve) => canvas.toBlob((blob) => resolve(blob), 'image/png'))
}

function downloadBlob(blob: Blob) {
  const now = new Date()
  const pad = (n: number) => String(n).padStart(2, '0')
  const stamp = `${now.getFullYear()}${pad(now.getMonth() + 1)}${pad(now.getDate())}-${pad(now.getHours())}${pad(now.getMinutes())}${pad(now.getSeconds())}`
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `页面截图-${stamp}.png`
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function saveScreenshot() {
  const out = buildCroppedCanvas()
  if (!out) return
  const blob = await canvasToBlob(out)
  if (!blob) {
    ElMessage.error('生成图片失败，请重试')
    return
  }
  downloadBlob(blob)
  ElMessage.success('截图已保存到本地')
  closeCapture()
}

async function copyAndFinish() {
  const out = buildCroppedCanvas()
  if (!out) return
  const blob = await canvasToBlob(out)
  if (!blob) {
    ElMessage.error('生成图片失败，请重试')
    return
  }
  try {
    if (navigator.clipboard && typeof ClipboardItem !== 'undefined') {
      await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })])
      ElMessage.success('截图已复制到剪贴板，可直接 Ctrl+V 粘贴发送')
      closeCapture()
      return
    }
  } catch {
    // 浏览器不支持或未授权限时自动降级为下载
  }
  downloadBlob(blob)
  ElMessage.warning('当前浏览器限制直接复制图片，已为你自动下载保存')
  closeCapture()
}

function onSelectionDblClick() {
  if (!activeTool.value && !textEditor.open) {
    void copyAndFinish()
  }
}

/* ================= 工具栏与尺寸条自适应定位 ================= */
const showToolbar = computed(() => hasSelection.value && !isSelecting.value && selection.w >= 12 && selection.h >= 12)

const toolbarPlacement = computed<'below' | 'above' | 'inside'>(() => {
  const toolbarTotalH = activeTool.value ? 96 : 52
  if (selection.y + selection.h + 10 + toolbarTotalH <= viewH.value) return 'below'
  if (selection.y - 10 - toolbarTotalH >= 0) return 'above'
  return 'inside'
})

const toolbarStyle = computed(() => {
  const estimatedW = 468
  const rightAlignedLeft = selection.x + selection.w - estimatedW
  const left = clamp(rightAlignedLeft, 12, Math.max(12, viewW.value - estimatedW - 12))

  let top = selection.y + selection.h + 10
  if (toolbarPlacement.value === 'above') {
    top = selection.y - 52
  } else if (toolbarPlacement.value === 'inside') {
    top = Math.min(viewH.value - 58, selection.y + selection.h - 54)
  }
  return {
    left: `${Math.round(left)}px`,
    top: `${Math.round(top)}px`,
  }
})

const subToolbarStyle = computed(() => {
  const baseTop = parseInt(toolbarStyle.value.top, 10)
  const subTop = toolbarPlacement.value === 'above' ? baseTop - 44 : baseTop + 48
  return {
    left: toolbarStyle.value.left,
    top: `${Math.round(clamp(subTop, 8, viewH.value - 46))}px`,
  }
})

const sizeBadgeStyle = computed(() => {
  const top = selection.y >= 28 ? selection.y - 26 : selection.y + 6
  const left = clamp(selection.x, 8, Math.max(8, viewW.value - 110))
  return {
    left: `${Math.round(left)}px`,
    top: `${Math.round(top)}px`,
  }
})

const selectionCursor = computed(() => {
  if (!activeTool.value) return 'move'
  if (activeTool.value === 'text') return 'text'
  return 'crosshair'
})

/* ================= 全局快捷键与窗口缩放 ================= */
function onKeyDown(e: KeyboardEvent) {
  // Alt+A 快捷唤起截图（对齐企业微信默认快捷键）
  if (!active.value && e.altKey && !e.ctrlKey && !e.metaKey && e.key.toLowerCase() === 'a') {
    const tag = (e.target as HTMLElement)?.tagName
    if (tag === 'INPUT' || tag === 'TEXTAREA' || (e.target as HTMLElement)?.isContentEditable) return
    e.preventDefault()
    void startCapture()
    return
  }

  if (!active.value) return

  if (e.key === 'Escape') {
    e.preventDefault()
    if (textEditor.open) {
      cancelTextEditor()
    } else if (ocrPanel.open) {
      ocrPanel.open = false
    } else {
      closeCapture()
    }
  } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'z') {
    if (textEditor.open) return
    e.preventDefault()
    undoAnnotation()
  } else if (e.key === 'Enter' && !textEditor.open && showToolbar.value) {
    e.preventDefault()
    void copyAndFinish()
  }
}

function onWindowResize() {
  const clamped = clampFab(fabPos.x, fabPos.y)
  fabPos.x = clamped.x
  fabPos.y = clamped.y
}

const HANDLES: ResizeHandle[] = ['nw', 'n', 'ne', 'e', 'se', 's', 'sw', 'w']

onMounted(() => {
  initFabPos()
  window.addEventListener('mousemove', onWindowMouseMove)
  window.addEventListener('mouseup', onWindowMouseUp)
  window.addEventListener('keydown', onKeyDown)
  window.addEventListener('resize', onWindowResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('mousemove', onWindowMouseMove)
  window.removeEventListener('mouseup', onWindowMouseUp)
  window.removeEventListener('keydown', onKeyDown)
  window.removeEventListener('resize', onWindowResize)
})
</script>

<template>
  <!-- 可拖拽悬浮截图按钮（忽略截图采集，避免把按钮自身截进去） -->
  <button
    v-if="!active && fabPos.x >= 0"
    type="button"
    class="shot-fab"
    :class="{ loading: capturing, dragging: fabDragging }"
    :style="{ left: `${fabPos.x}px`, top: `${fabPos.y}px` }"
    data-screenshot-ignore="true"
    title="页面截图（Alt+A · 支持框选标注/马赛克/提取文字 · 按住可拖动位置）"
    @pointerdown="onFabPointerDown"
    @pointermove="onFabPointerMove"
    @pointerup="onFabPointerUp"
    @pointercancel="onFabPointerUp"
  >
    <svg v-if="!capturing" class="shot-fab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">
      <circle cx="6" cy="6" r="2.7" />
      <circle cx="6" cy="18" r="2.7" />
      <line x1="20" y1="4" x2="8.12" y2="15.88" />
      <line x1="14.47" y1="14.48" x2="20" y2="20" />
      <line x1="8.12" y1="8.12" x2="12" y2="12" />
    </svg>
    <span v-else class="shot-fab-spin"></span>
    <span class="shot-fab-label">{{ capturing ? '截图中' : '截图' }}</span>
  </button>

  <!-- 全屏企业微信风格截图覆盖层 -->
  <Teleport to="body">
    <div
      v-if="active"
      class="shot-overlay"
      data-screenshot-ignore="true"
      @mousedown="onOverlayMouseDown"
    >
      <canvas ref="overlayCanvasRef" class="shot-canvas" />

      <!-- 顶部操作提示条 -->
      <div v-if="!hasSelection" class="shot-top-tip" @mousedown.stop>
        <span>拖动鼠标框选截图区域 · Esc 退出</span>
        <button type="button" class="shot-full-btn" @click="selectFullScreen">截取当前全屏</button>
      </div>

      <!-- 选区蓝框 + 8 个拖拽控点 + 实时尺寸 -->
      <template v-if="hasSelection && selection.w > 1 && selection.h > 1">
        <div class="shot-size-badge" :style="sizeBadgeStyle" @mousedown.stop>
          {{ Math.round(selection.w) }} × {{ Math.round(selection.h) }}
        </div>

        <div
          class="shot-selection"
          :style="{
            left: `${selection.x}px`,
            top: `${selection.y}px`,
            width: `${selection.w}px`,
            height: `${selection.h}px`,
            cursor: selectionCursor,
          }"
          @dblclick.stop="onSelectionDblClick"
        >
          <span
            v-for="h in HANDLES"
            :key="h"
            class="shot-handle"
            :class="`h-${h}`"
            @mousedown="onHandleMouseDown(h, $event)"
          />
        </div>
      </template>

      <!-- 行内文字标注输入框 -->
      <textarea
        v-if="textEditor.open"
        ref="textInputRef"
        v-model="textEditor.value"
        class="shot-text-input"
        placeholder="输入文字..."
        rows="1"
        :style="{
          left: `${textEditor.x}px`,
          top: `${textEditor.y}px`,
          color: strokeColor,
          fontSize: `${fontSize}px`,
        }"
        @mousedown.stop
        @keydown="onTextKeyDown"
        @blur="commitTextEditor"
      />

      <!-- 企业微信风格悬浮工具栏 -->
      <div
        v-if="showToolbar"
        class="shot-toolbar"
        :style="toolbarStyle"
        @mousedown.stop
      >
        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'rect' }"
          title="矩形框"
          @click="toggleTool('rect')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6">
            <rect x="3" y="3.5" width="14" height="13" rx="1.8" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'ellipse' }"
          title="椭圆 / 圆形"
          @click="toggleTool('ellipse')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6">
            <circle cx="10" cy="10" r="7" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'arrow' }"
          title="箭头"
          @click="toggleTool('arrow')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <line x1="4" y1="16" x2="15.5" y2="4.5" />
            <polyline points="8.5 4.5 15.5 4.5 15.5 11.5" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'pen' }"
          title="画笔涂鸦"
          @click="toggleTool('pen')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <path d="M13.8 3.6a1.7 1.7 0 0 1 2.4 2.4L7.4 14.8 3.5 16l1.2-3.9 9.1-8.5z" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'mosaic' }"
          title="马赛克（遮挡敏感信息）"
          @click="toggleTool('mosaic')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5">
            <rect x="3" y="3" width="14" height="14" rx="1.8" />
            <rect x="4" y="4" width="6" height="6" fill="currentColor" stroke="none" />
            <rect x="10" y="10" width="6" height="6" fill="currentColor" stroke="none" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          :class="{ on: activeTool === 'text' }"
          title="文字标注"
          @click="toggleTool('text')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round">
            <line x1="4.5" y1="4.5" x2="15.5" y2="4.5" />
            <line x1="10" y1="4.5" x2="10" y2="16" />
          </svg>
        </button>

        <span class="tb-div" />

        <button
          type="button"
          class="tb-btn"
          :class="{ on: ocrPanel.open }"
          title="提取选区文字"
          @click="extractSelectionText"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">
            <path d="M3.5 6.5V4.5a1 1 0 0 1 1-1h2" />
            <path d="M13.5 3.5h2a1 1 0 0 1 1 1v2" />
            <path d="M16.5 13.5v2a1 1 0 0 1-1 1h-2" />
            <path d="M6.5 16.5h-2a1 1 0 0 1-1-1v-2" />
            <path d="M6.2 7h4.6M8.5 5.5V7m-1.5 0c.3 1.8 1.2 3.1 2.7 4m-.2-4c-.4 1.8-1.4 3.1-3 4" />
            <path d="M11 14.2l1.8-4.4 1.8 4.4M11.6 12.8h2.4" />
          </svg>
        </button>

        <span class="tb-div" />

        <button
          type="button"
          class="tb-btn"
          :disabled="annotations.length === 0"
          title="撤销 (Ctrl+Z)"
          @click="undoAnnotation"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <polyline points="7 5 3.5 8.5 7 12" />
            <path d="M3.5 8.5h8.2a4.3 4.3 0 0 1 0 8.6H9" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          title="保存图片到本地"
          @click="saveScreenshot"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <line x1="10" y1="3.5" x2="10" y2="12.5" />
            <polyline points="6.5 9.2 10 12.7 13.5 9.2" />
            <line x1="4" y1="16" x2="16" y2="16" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn"
          title="退出截图 (Esc)"
          @click="closeCapture"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round">
            <line x1="5" y1="5" x2="15" y2="15" />
            <line x1="15" y1="5" x2="5" y2="15" />
          </svg>
        </button>

        <button
          type="button"
          class="tb-btn tb-confirm"
          title="完成并复制到剪贴板 (Enter)"
          @click="copyAndFinish"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
            <polyline points="4 10.5 8.2 14.5 16.5 5.8" />
          </svg>
        </button>
      </div>

      <!-- 二级参数栏（线宽 / 马赛克大小 / 字号 / 颜色） -->
      <div
        v-if="showToolbar && activeTool"
        class="shot-subbar"
        :style="subToolbarStyle"
        @mousedown.stop.prevent
      >
        <template v-if="activeTool === 'mosaic'">
          <span class="sub-label">粗细</span>
          <button
            v-for="s in MOSAIC_SIZES"
            :key="s.value"
            type="button"
            class="sub-size-btn"
            :class="{ on: mosaicSize === s.value }"
            :title="`马赛克${s.label}`"
            @click="mosaicSize = s.value"
          >
            <span class="sub-dot" :style="{ width: `${s.dot}px`, height: `${s.dot}px` }" />
          </button>
        </template>

        <template v-else-if="activeTool === 'text'">
          <span class="sub-label">字号</span>
          <button
            v-for="f in FONT_SIZES"
            :key="f.value"
            type="button"
            class="sub-font-btn"
            :class="{ on: fontSize === f.value }"
            @click="fontSize = f.value"
          >
            {{ f.label }}
          </button>
          <span class="tb-div" />
          <button
            v-for="c in COLORS"
            :key="c"
            type="button"
            class="sub-color-btn"
            :class="{ on: strokeColor === c, light: c === '#ffffff' }"
            :style="{ backgroundColor: c }"
            @click="strokeColor = c"
          />
        </template>

        <template v-else>
          <button
            v-for="s in STROKE_SIZES"
            :key="s.value"
            type="button"
            class="sub-size-btn"
            :class="{ on: strokeWidth === s.value }"
            :title="`线条${s.label}`"
            @click="strokeWidth = s.value"
          >
            <span class="sub-dot" :style="{ width: `${s.dot}px`, height: `${s.dot}px` }" />
          </button>
          <span class="tb-div" />
          <button
            v-for="c in COLORS"
            :key="c"
            type="button"
            class="sub-color-btn"
            :class="{ on: strokeColor === c, light: c === '#ffffff' }"
            :style="{ backgroundColor: c }"
            @click="strokeColor = c"
          />
        </template>
      </div>

      <!-- 提取文字结果浮窗 -->
      <div v-if="ocrPanel.open" class="shot-ocr-panel" @mousedown.stop>
        <div class="ocr-head">
          <span>提取选区文字</span>
          <div class="ocr-actions">
            <button v-if="ocrPanel.text" type="button" class="ocr-copy-btn" @click="copyExtractedText">
              复制文字
            </button>
            <button type="button" class="ocr-close-btn" @click="ocrPanel.open = false">✕</button>
          </div>
        </div>
        <textarea
          v-model="ocrPanel.text"
          class="ocr-body"
          placeholder="选区内暂无可识别文本"
          readonly
        />
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
/* 漂浮截图按钮：默认贴在右下角「?」上方，支持自由拖拽 */
.shot-fab {
  position: fixed;
  z-index: 2001;
  width: 52px;
  height: 52px;
  border-radius: 50%;
  border: 1px solid rgba(47, 110, 82, 0.22);
  background: #fffdf8;
  color: var(--green, #2f6e52);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 1px;
  cursor: pointer;
  user-select: none;
  touch-action: none;
  box-shadow: 0 6px 18px rgba(28, 61, 47, 0.2);
  transition: transform 0.16s, box-shadow 0.16s, background-color 0.16s, color 0.16s;
}
.shot-fab:hover {
  background: var(--green, #2f6e52);
  color: #fff;
  transform: translateY(-2px) scale(1.04);
  box-shadow: 0 8px 22px rgba(28, 61, 47, 0.34);
}
.shot-fab.dragging {
  cursor: grabbing;
  transform: scale(1.06);
  transition: none;
}
.shot-fab.loading {
  cursor: wait;
  opacity: 0.85;
}
.shot-fab-icon {
  width: 20px;
  height: 20px;
}
.shot-fab-label {
  font-size: 10px;
  font-weight: 700;
  line-height: 1;
  letter-spacing: 0.5px;
}
.shot-fab-spin {
  width: 16px;
  height: 16px;
  border: 2px solid currentColor;
  border-top-color: transparent;
  border-radius: 50%;
  animation: shot-spin 0.7s linear infinite;
}
@keyframes shot-spin {
  to { transform: rotate(360deg); }
}

/* 全屏截图蒙层 */
.shot-overlay {
  position: fixed;
  inset: 0;
  z-index: 99999;
  cursor: crosshair;
  user-select: none;
  overflow: hidden;
}
.shot-canvas {
  display: block;
  width: 100vw;
  height: 100vh;
}

/* 顶部提示条 */
.shot-top-tip {
  position: fixed;
  top: 18px;
  left: 50%;
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 16px;
  border-radius: 999px;
  background: rgba(24, 30, 36, 0.86);
  color: #fff;
  font-size: 13px;
  box-shadow: 0 6px 20px rgba(0, 0, 0, 0.28);
  backdrop-filter: blur(8px);
}
.shot-full-btn {
  border: 1px solid rgba(255, 255, 255, 0.3);
  background: rgba(255, 255, 255, 0.14);
  color: #fff;
  border-radius: 999px;
  padding: 3px 11px;
  font-size: 12px;
  cursor: pointer;
  transition: background-color 0.15s;
}
.shot-full-btn:hover {
  background: #1677ff;
  border-color: #1677ff;
}

/* 实时尺寸角标 */
.shot-size-badge {
  position: fixed;
  padding: 2px 8px;
  border-radius: 4px;
  background: rgba(20, 24, 30, 0.8);
  color: #fff;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  line-height: 1.5;
  pointer-events: none;
}

/* 选区企业微信蓝框 + 8 控点 */
.shot-selection {
  position: fixed;
  box-sizing: border-box;
  border: 1.5px solid #2979ff;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, 0.25);
}
.shot-handle {
  position: absolute;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #fff;
  border: 1.5px solid #2979ff;
  box-sizing: border-box;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.3);
}
.shot-handle.h-nw { left: -5px; top: -5px; cursor: nwse-resize; }
.shot-handle.h-n  { left: calc(50% - 4.5px); top: -5px; cursor: ns-resize; }
.shot-handle.h-ne { right: -5px; top: -5px; cursor: nesw-resize; }
.shot-handle.h-e  { right: -5px; top: calc(50% - 4.5px); cursor: ew-resize; }
.shot-handle.h-se { right: -5px; bottom: -5px; cursor: nwse-resize; }
.shot-handle.h-s  { left: calc(50% - 4.5px); bottom: -5px; cursor: ns-resize; }
.shot-handle.h-sw { left: -5px; bottom: -5px; cursor: nesw-resize; }
.shot-handle.h-w  { left: -5px; top: calc(50% - 4.5px); cursor: ew-resize; }

/* 行内文字标注框 */
.shot-text-input {
  position: fixed;
  min-width: 110px;
  max-width: 380px;
  padding: 2px 6px;
  border: 1px dashed #2979ff;
  border-radius: 3px;
  background: rgba(255, 255, 255, 0.22);
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  font-weight: 600;
  line-height: 1.35;
  outline: none;
  resize: both;
  z-index: 3;
}

/* 企业微信风格白底主工具栏 */
.shot-toolbar {
  position: fixed;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 5px 8px;
  border-radius: 8px;
  background: #f8f9fb;
  border: 1px solid rgba(15, 23, 42, 0.08);
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.24);
  z-index: 5;
}
.tb-btn {
  width: 34px;
  height: 32px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: #2c3540;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  padding: 0;
  transition: background-color 0.14s, color 0.14s;
}
.tb-btn svg {
  width: 19px;
  height: 19px;
}
.tb-btn:hover:not(:disabled) {
  background: rgba(22, 119, 255, 0.1);
  color: #1677ff;
}
.tb-btn.on {
  background: rgba(22, 119, 255, 0.14);
  color: #1677ff;
}
.tb-btn:disabled {
  color: #bcc3cc;
  cursor: not-allowed;
}
.tb-btn.tb-confirm {
  color: #1677ff;
}
.tb-btn.tb-confirm:hover {
  background: #1677ff;
  color: #fff;
}
.tb-div {
  width: 1px;
  height: 18px;
  background: #dcdfe6;
  margin: 0 4px;
}

/* 二级属性栏（粗细 / 字号 / 颜色） */
.shot-subbar {
  position: fixed;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 10px;
  border-radius: 8px;
  background: #f8f9fb;
  border: 1px solid rgba(15, 23, 42, 0.08);
  box-shadow: 0 6px 18px rgba(0, 0, 0, 0.2);
  z-index: 5;
}
.sub-label {
  font-size: 12px;
  color: #64748b;
  margin-right: 2px;
}
.sub-size-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  padding: 0;
}
.sub-size-btn:hover,
.sub-size-btn.on {
  background: rgba(22, 119, 255, 0.14);
}
.sub-dot {
  display: block;
  border-radius: 50%;
  background: #475569;
}
.sub-size-btn.on .sub-dot {
  background: #1677ff;
}
.sub-font-btn {
  height: 24px;
  padding: 0 8px;
  border: 1px solid #d5dce6;
  border-radius: 5px;
  background: #fff;
  color: #334155;
  font-size: 12px;
  cursor: pointer;
}
.sub-font-btn.on {
  border-color: #1677ff;
  background: rgba(22, 119, 255, 0.12);
  color: #1677ff;
  font-weight: 600;
}
.sub-color-btn {
  width: 18px;
  height: 18px;
  border-radius: 4px;
  border: 2px solid transparent;
  cursor: pointer;
  padding: 0;
  transition: transform 0.12s;
}
.sub-color-btn.light {
  box-shadow: inset 0 0 0 1px #cbd5e1;
}
.sub-color-btn:hover {
  transform: scale(1.12);
}
.sub-color-btn.on {
  border-color: #1677ff;
  box-shadow: 0 0 0 2px rgba(22, 119, 255, 0.25);
}

/* 提取文字结果浮窗 */
.shot-ocr-panel {
  position: fixed;
  right: 24px;
  top: 24px;
  width: 340px;
  max-width: calc(100vw - 32px);
  background: #fff;
  border-radius: 10px;
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.28);
  border: 1px solid #e2e8f0;
  overflow: hidden;
  z-index: 6;
}
.ocr-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  font-size: 13px;
  font-weight: 600;
  color: #1e293b;
}
.ocr-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.ocr-copy-btn {
  border: none;
  border-radius: 6px;
  background: #1677ff;
  color: #fff;
  font-size: 12px;
  font-weight: 600;
  padding: 4px 10px;
  cursor: pointer;
}
.ocr-copy-btn:hover {
  background: #0958d9;
}
.ocr-close-btn {
  border: none;
  background: transparent;
  color: #64748b;
  font-size: 14px;
  cursor: pointer;
  padding: 2px 4px;
}
.ocr-close-btn:hover {
  color: #0f172a;
}
.ocr-body {
  display: block;
  width: 100%;
  height: 220px;
  box-sizing: border-box;
  border: none;
  padding: 12px 14px;
  font-size: 13px;
  line-height: 1.6;
  color: #1e293b;
  resize: vertical;
  outline: none;
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
}

@media (max-width: 768px) {
  .shot-fab {
    width: 46px;
    height: 46px;
  }
  .shot-toolbar {
    max-width: calc(100vw - 16px);
    overflow-x: auto;
  }
}
</style>
