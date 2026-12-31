import { computed, shallowRef, triggerRef } from 'vue'
import http from '../api/http'
import { streamSse } from '../api/aiV2'

export type RouteKey =
  | 'source.list' | 'file.browser' | 'pipeline.hub'
  | 'etl.canvas' | 'realtime.canvas' | 'spider.canvas'
  | 'form.workbench' | 'quality.dashboard' | 'service.dev'
  | 'portal.product'
  | 'assistant.home'

export interface PageAdapter {
  routeKey: RouteKey
  targetRef: string
  revision: number
  capabilities: string[]
  priority?: 'layout' | 'view'
  getContext?: () => Record<string, any>
  onCommand?: (action: string, args: Record<string, any>) => Promise<Record<string, any>>
}

type PageNavigator = (routeKey: RouteKey, targetRef?: string) => Promise<void>

const SENSITIVE_KEYS = new Set([
  'password', 'passwd', 'pwd', 'secret', 'appsecret', 'token',
  'accesstoken', 'refreshtoken', 'apikey', 'privatekey', 'credential'
])

function generateTabId(): string {
  return 'tab-' + (typeof crypto !== 'undefined' && 'randomUUID' in crypto
    ? crypto.randomUUID().slice(0, 10)
    : Math.random().toString(36).slice(2, 10))
}

let tabId = sessionStorage.getItem('omni_tab_id') || (() => {
  const id = generateTabId()
  sessionStorage.setItem('omni_tab_id', id)
  return id
})()

// 复制标签页检测：若同一 tabId 已被存活旧标签占用，自动分配新 tabId 并重新登记（P05 协议）
let tabChannel: BroadcastChannel | null = null
function initDuplicateTabGuard() {
  if (typeof BroadcastChannel === 'undefined' || tabChannel) return
  tabChannel = new BroadcastChannel('omni_page_tab_v1')
  const instanceNonce = generateTabId()
  tabChannel.onmessage = (evt: MessageEvent) => {
    const msg = evt.data
    if (!msg || msg.nonce === instanceNonce) return
    if (msg.type === 'TAB_PING' && msg.tabId === tabId) {
      tabChannel?.postMessage({ type: 'TAB_PONG', tabId, nonce: instanceNonce })
    } else if (msg.type === 'TAB_PONG' && msg.tabId === tabId) {
      tabId = generateTabId()
      sessionStorage.setItem('omni_tab_id', tabId)
      if (activeAdapter) {
        void registerPageAdapter(activeAdapter)
      }
    }
  }
  tabChannel.postMessage({ type: 'TAB_PING', tabId, nonce: instanceNonce })
}
initDuplicateTabGuard()

const activePageRef = shallowRef('')
let activeAdapter: PageAdapter | null = null
let streamAbort: AbortController | null = null
let reconnectTimer: number | undefined
let revisionSyncTimer: number | undefined
let lastSyncedPageRef = ''
let lastSyncedRevision = -1
let lastSyncedTargetRef = ''
let registerEpoch = 0
let navigatorFn: PageNavigator | null = null
const handledCommands = new Set<string>()
const mountWaiters: Array<{ routeKey: RouteKey; targetRef?: string; resolve: (info: { pageRef: string; revision: number; targetRef: string }) => void }> = []

export function setPageNavigator(fn: PageNavigator | null) {
  navigatorFn = fn
}

export function getActivePageRef(): string {
  return activePageRef.value
}

const pageNames: Record<Exclude<RouteKey, 'assistant.home'>, string> = {
  'source.list': '数据源管理',
  'file.browser': '文件管理',
  'pipeline.hub': '采集与整编',
  'etl.canvas': '离线 ETL 画布',
  'realtime.canvas': '实时整编画布',
  'spider.canvas': '数据采集画布',
  'form.workbench': '数据填报',
  'quality.dashboard': '数据质量',
  'service.dev': '数据服务',
  'portal.product': '数据产品',
}

// 只有登记成功的页面可关联。画布上下文在计算属性内读取，节点选择和改名无需提升版本号。
export const activePageDisplay = computed(() => {
  if (!activePageRef.value || !activeAdapter || activeAdapter.routeKey === 'assistant.home') return
  const name = pageNames[activeAdapter.routeKey]
  if (!activeAdapter.routeKey.endsWith('.canvas')) return { name, selection: '' }
  const context = activeAdapter.getContext?.() || {}
  const label = String(context.selectedNodeLabel || '').trim()
  return {
    name: String(context.name || '').trim() || name,
    selection: context.selectedNodeId ? (label ? `已选中“${label}”` : '已选中节点') : '',
  }
})

export function getActivePageDescriptor() {
  if (!activeAdapter || !activePageRef.value) return undefined
  const context = activeAdapter.getContext?.() || {}
  return {
    dirty: Boolean(context.dirty),
    selection: context.selectedNodeId ? [context.selectedNodeId] : [],
    pageRef: activePageRef.value,
    tabId,
    routeKey: activeAdapter.routeKey,
    targetRef: activeAdapter.targetRef,
    revision: activeAdapter.revision
  }
}

export function setLocalPageRevision(revision: number, targetRef?: string): void {
  if (!activeAdapter) return
  if (activeAdapter.revision === revision && (targetRef === undefined || targetRef === activeAdapter.targetRef)) return
  activeAdapter.revision = revision
  if (targetRef !== undefined) {
    activeAdapter.targetRef = targetRef
  }
  triggerRef(activePageRef)
}

async function flushPageRevision(pageRef: string, revision: number, targetRef: string): Promise<void> {
  if (!pageRef || pageRef !== activePageRef.value) return
  if (lastSyncedPageRef === pageRef && lastSyncedRevision === revision && lastSyncedTargetRef === targetRef) {
    return
  }
  try {
    await http.patch(`/ai/v2/pages/${encodeURIComponent(pageRef)}`, {
      revision,
      targetRef
    })
    if (pageRef !== activePageRef.value) return
    lastSyncedPageRef = pageRef
    lastSyncedRevision = revision
    lastSyncedTargetRef = targetRef
  } catch {
    // ignore transient sync failure
  }
}

export async function notifyPageRevision(
  revision: number,
  targetRef?: string,
  options?: { immediate?: boolean; debounceMs?: number }
): Promise<void> {
  if (!activeAdapter) return
  setLocalPageRevision(revision, targetRef)
  if (!activePageRef.value) return
  const pageRef = activePageRef.value
  const finalTarget = activeAdapter.targetRef

  if (revisionSyncTimer) {
    window.clearTimeout(revisionSyncTimer)
    revisionSyncTimer = undefined
  }
  if (options?.immediate) {
    await flushPageRevision(pageRef, revision, finalTarget)
    return
  }
  const delay = options?.debounceMs ?? 600
  revisionSyncTimer = window.setTimeout(() => {
    revisionSyncTimer = undefined
    void flushPageRevision(pageRef, activeAdapter?.revision ?? revision, activeAdapter?.targetRef ?? finalTarget)
  }, delay)
}

export async function registerPageAdapter(adapter: PageAdapter): Promise<string> {
  const incomingPriority = adapter.priority || 'view'
  // 防止 MainLayout 兜底注册覆盖同路由已挂载的精细化业务视图适配器
  if (incomingPriority === 'layout' && activeAdapter?.priority === 'view' && activeAdapter.routeKey === adapter.routeKey) {
    return activePageRef.value
  }

  const myEpoch = ++registerEpoch

  const caps = Array.from(new Set([...(adapter.capabilities || []), 'get_context', 'navigate']))
  const normalized: PageAdapter = { ...adapter, priority: incomingPriority, capabilities: caps }
  activeAdapter = normalized
  await unregisterInternal(false)
  if (myEpoch !== registerEpoch) return activePageRef.value

  try {
    const { revision, targetRef } = normalized
    const res: any = await http.post('/ai/v2/pages', {
      tabId,
      routeKey: normalized.routeKey,
      targetRef,
      revision,
      capabilities: normalized.capabilities
    })
    if (myEpoch !== registerEpoch) {
      if (res?.pageRef) {
        void http.delete(`/ai/v2/pages/${encodeURIComponent(res.pageRef)}`).catch(() => {})
      }
      return activePageRef.value
    }
    activePageRef.value = res?.pageRef || ''
    if (activePageRef.value) {
      lastSyncedPageRef = activePageRef.value
      lastSyncedRevision = revision
      lastSyncedTargetRef = targetRef
      if (revision !== normalized.revision || targetRef !== normalized.targetRef) {
        void flushPageRevision(activePageRef.value, normalized.revision, normalized.targetRef)
      }
      startCommandLoop(activePageRef.value, myEpoch)
      resolveMountWaiters(normalized.routeKey, activePageRef.value, normalized.revision, normalized.targetRef)
    }
  } catch {
    if (myEpoch === registerEpoch) {
      activePageRef.value = ''
    }
  }
  return activePageRef.value
}

export async function unregisterPageAdapter(expectedRouteKey?: RouteKey): Promise<void> {
  if (expectedRouteKey && activeAdapter && activeAdapter.routeKey !== expectedRouteKey) {
    return
  }
  ++registerEpoch
  await unregisterInternal(true)
}

async function unregisterInternal(clearAdapter: boolean): Promise<void> {
  if (revisionSyncTimer) {
    window.clearTimeout(revisionSyncTimer)
    revisionSyncTimer = undefined
  }
  if (reconnectTimer) {
    window.clearTimeout(reconnectTimer)
    reconnectTimer = undefined
  }
  if (streamAbort) {
    streamAbort.abort()
    streamAbort = null
  }
  const ref = activePageRef.value
  activePageRef.value = ''
  lastSyncedPageRef = ''
  lastSyncedRevision = -1
  lastSyncedTargetRef = ''
  if (clearAdapter) {
    activeAdapter = null
  }
  handledCommands.clear()
  if (ref) {
    try {
      await http.delete(`/ai/v2/pages/${encodeURIComponent(ref)}`)
    } catch {
      // ignore offline unregister
    }
  }
}

function resolveMountWaiters(routeKey: RouteKey, pageRef: string, revision: number, targetRef: string) {
  for (let i = mountWaiters.length - 1; i >= 0; i--) {
    if (mountWaiters[i].routeKey === routeKey && (!mountWaiters[i].targetRef || mountWaiters[i].targetRef === targetRef)) {
      const waiter = mountWaiters.splice(i, 1)[0]
      waiter.resolve({ pageRef, revision, targetRef })
    }
  }
}

function waitForRouteMount(routeKey: RouteKey, targetRef?: string, timeoutMs = 4000): Promise<{ pageRef: string; revision: number; targetRef: string } | null> {
  return new Promise((resolve) => {
    const entry = {
      routeKey, targetRef,
      resolve: (info: { pageRef: string; revision: number; targetRef: string }) => {
        window.clearTimeout(timer)
        resolve(info)
      }
    }
    const timer = window.setTimeout(() => {
      const idx = mountWaiters.indexOf(entry)
      if (idx >= 0) mountWaiters.splice(idx, 1)
      resolve(null)
    }, timeoutMs)
    mountWaiters.push(entry)
  })
}

function scrubSensitive(val: any, depth = 0): any {
  if (depth > 6) return undefined
  if (val === null || val === undefined) return val
  if (Array.isArray(val)) return val.slice(0, 100).map(item => scrubSensitive(item, depth + 1))
  if (typeof val === 'object') {
    const out: Record<string, any> = {}
    for (const [k, v] of Object.entries(val)) {
      const norm = k.toLowerCase().replace(/[_-]/g, '')
      if (['script','sql','rawdata','connectionstring','authorization'].includes(norm) || SENSITIVE_KEYS.has(norm) || norm.endsWith('password') || norm.endsWith('secret')) {
        out[k] = '***'
      } else {
        out[k] = scrubSensitive(v, depth + 1)
      }
    }
    return out
  }
  return val
}

function startCommandLoop(pageRef: string, epoch: number, attempt = 0) {
  const controller = new AbortController()
  streamAbort = controller
  void streamSse(`/api/ai/v2/pages/${encodeURIComponent(pageRef)}/commands`, {
    signal: controller.signal,
    onEvent: async (evt) => {
      if (evt.event !== 'page.command') return
      const cmd = evt.data || {}
      const commandId = String(cmd.commandId || '')
      if (!commandId || handledCommands.has(commandId)) return
      handledCommands.add(commandId)

      if (!activeAdapter || pageRef !== activePageRef.value) {
        return
      }
      if (cmd.tabId && cmd.tabId !== tabId) {
        await sendAck(pageRef, {
          commandId,
          status: 'denied',
          pageRef,
          message: '目标标签页不匹配'
        })
        return
      }

      const action = String(cmd.action || '')

      // 路由导航指令由主布局导航器执行，等待目标页挂载并注册新 pageRef 后再回执（P05-02）
      if (action === 'navigate') {
        const destRouteKey = String(cmd.args?.routeKey || '') as RouteKey
        const destTargetRef = cmd.args?.targetRef ? String(cmd.args.targetRef) : undefined
        if (!navigatorFn) {
          await sendAck(pageRef, { commandId, status: 'unsupported', pageRef, message: '页面导航器未就绪' })
          return
        }
        try {
          const mountPromise = waitForRouteMount(destRouteKey, destTargetRef, 4000)
          await navigatorFn(destRouteKey, destTargetRef)
          if (activeAdapter?.routeKey === destRouteKey && activePageRef.value && (!destTargetRef || activeAdapter.targetRef === destTargetRef)) {
            resolveMountWaiters(destRouteKey, activePageRef.value, activeAdapter.revision, activeAdapter.targetRef)
          }
          const mounted = await mountPromise
          if (!mounted || mounted.pageRef !== activePageRef.value) {
            await sendAck(pageRef, { commandId, status: 'timeout', pageRef, message: '目标页尚未完成挂载' })
            return
          }
          await sendAck(pageRef, {
            commandId,
            status: 'applied',
            pageRef: mounted?.pageRef || activePageRef.value,
            routeKey: destRouteKey,
            targetRef: mounted?.targetRef || destTargetRef || '',
            revision: mounted?.revision ?? (activeAdapter?.revision || 1)
          })
        } catch (err: any) {
          await sendAck(pageRef, {
            commandId,
            status: 'failed',
            pageRef,
            message: err?.message || '页面跳转失败'
          })
        }
        return
      }

      // 校验对象与修订号（防止对错对象或过期视图应用指令）
      if (cmd.targetRef && activeAdapter.targetRef && action !== 'get_context' && action !== 'show_result'
          && cmd.targetRef !== activeAdapter.targetRef) {
        await sendAck(pageRef, {
          commandId,
          status: 'stale',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision,
          message: '当前页面目标对象已切换'
        })
        return
      }
      if (cmd.revision !== undefined && cmd.revision !== activeAdapter.revision) {
        await sendAck(pageRef, {
          commandId,
          status: 'stale',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision,
          message: '页面修订号已更新，请重新读取最新上下文'
        })
        return
      }

      if (action === 'get_context') {
        const summary = scrubSensitive(activeAdapter.getContext ? activeAdapter.getContext() : {})
        await sendAck(pageRef, {
          commandId,
          status: 'applied',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision,
          summary
        })
        return
      }

      if (!activeAdapter.onCommand) {
        await sendAck(pageRef, {
          commandId,
          status: 'unsupported',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision
        })
        return
      }

      try {
        const result = scrubSensitive(await activeAdapter.onCommand(action, cmd.args || {}))
        await sendAck(pageRef, {
          commandId,
          status: 'applied',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision,
          ...result
        })
      } catch (err: any) {
        await sendAck(pageRef, {
          commandId,
          status: 'failed',
          pageRef,
          targetRef: activeAdapter.targetRef,
          revision: activeAdapter.revision,
          message: err?.message || '页面指令执行失败'
        })
      }
    }
  }).catch(() => {
    if (controller.signal.aborted || epoch !== registerEpoch || pageRef !== activePageRef.value) {
      return
    }
    // 超过 5 分钟心跳超时或网络抖动时自动重连，避免长驻页面静默离线
    const delay = Math.min(10000, 1000 * Math.pow(2, Math.min(attempt, 3)))
    reconnectTimer = window.setTimeout(() => {
      if (epoch === registerEpoch && pageRef === activePageRef.value) {
        startCommandLoop(pageRef, epoch, attempt + 1)
      }
    }, delay)
  })
}

async function sendAck(pageRef: string, body: Record<string, any>) {
  try {
    await http.post(`/ai/v2/pages/${encodeURIComponent(pageRef)}/acks`, body)
  } catch {
    console.warn('页面回执未被接收', body.commandId)
  }
}
