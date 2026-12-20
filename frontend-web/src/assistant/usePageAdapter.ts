import { onMounted, onUnmounted, watch, type WatchSource } from 'vue'
import {
  notifyPageRevision,
  registerPageAdapter,
  unregisterPageAdapter,
  type PageAdapter,
  type RouteKey
} from './PageRegistry'

/**
 * 业务页面双向交互适配器挂载 Hook（P05）。
 * 自动完成挂载登记、修订号同步、目标切换重登记与离开清理。
 */
export function usePageAdapter(options: {
  routeKey: RouteKey | (() => RouteKey)
  targetRef: () => string
  revision: () => number
  capabilities: string[]
  getContext: () => Record<string, any>
  onCommand?: (action: string, args: Record<string, any>) => Promise<Record<string, any>>
  watchSources?: WatchSource[]
}) {
  const resolveRouteKey = () =>
    typeof options.routeKey === 'function' ? options.routeKey() : options.routeKey

  const mountAdapter = () => {
    const adapter: PageAdapter = {
      routeKey: resolveRouteKey(),
      targetRef: options.targetRef(),
      revision: options.revision(),
      priority: 'view',
      capabilities: options.capabilities,
      getContext: options.getContext,
      onCommand: options.onCommand
    }
    void registerPageAdapter(adapter)
  }

  onMounted(() => {
    mountAdapter()
  })

  watch(options.revision, (rev) => {
    void notifyPageRevision(rev, options.targetRef())
  })

  if (options.watchSources && options.watchSources.length > 0) {
    watch(options.watchSources, () => {
      mountAdapter()
    })
  }

  onUnmounted(() => {
    void unregisterPageAdapter(resolveRouteKey())
  })
}
