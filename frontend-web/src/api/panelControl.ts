import http from './http'

const legacy = { guardedStop: false, planCancel: false, stream: false }
export type Capabilities = typeof legacy & { inboxVersion?: number; followUp?: boolean; followUpIdleStart?: boolean }

export async function getPanelCapabilities(): Promise<Capabilities> {
  const data = await http
    .get<any, any>('/ai/v2/panel-capabilities', { silent: true, headers: { 'Cache-Control': 'no-cache' } })
    .catch((error) => {
      if (error.response?.status === 404) return { guardedStop: false }
      throw error
    })
  if (
    !data ||
    typeof data !== 'object' ||
    Array.isArray(data) ||
    !['guardedStop', 'planCancel', 'instanceStop', 'panelItemsVersion'].some((key) => key in data) ||
    ['guardedStop', 'planCancel'].some((key) => key in data && typeof data[key] !== 'boolean') ||
    ('instanceStop' in data &&
      (!Array.isArray(data.instanceStop) || data.instanceStop.some((x: unknown) => typeof x !== 'string'))) ||
    ('panelItemsVersion' in data && (!Number.isInteger(data.panelItemsVersion) || data.panelItemsVersion < 0))
  ) {
    throw new Error('无法识别面板能力')
  }
  return {
    ...(data.inboxVersion === 1 ? {
      inboxVersion: 1,
      followUp: data.followUp === true,
      followUpIdleStart: data.followUpIdleStart === true,
    } : {}),
    guardedStop: data.guardedStop === true,
    planCancel: data.planCancel === true,
    stream: data.instanceStop?.includes('stream') === true,
  }
}

export type Command =
  | {
      action: 'run'
      id: string
      body: {
        conversationId: string
        expectedPlanId: string | null
        expectedPlanRevision: number | null
      }
    }
  | {
      action: 'plan'
      id: string
      body: {
        revision: number
        expectedRunId: string | null
        expectedRunConversationId: string | null
      }
    }
  | { action: 'instance'; id: string; body: { executionId: string; operationId: string; stepId: string } }

export type ControlResult =
  | {
      runId: string | null
      state: string | null
      planId: string | null
      planState: string | null
      revision: number | null
      upstreamState: 'not_required' | 'pending' | 'acknowledged' | 'failed'
    }
  | {
      requestId: string
      executionId: string
      stopState: string
      message: string
    }

export function executeControl(command: Command, requestId: string) {
  const id = encodeURIComponent(command.id)
  const path = {
    run: 'runs/' + id + '/stop',
    plan: 'plans/' + id + '/cancel',
    instance: 'instances/' + id + '/stop',
  }
  return http.post<any, ControlResult>(
    '/ai/v2/' + path[command.action],
    { ...command.body, requestId },
    { silent: true },
  )
}

export function readControl(requestId: string) {
  return http.get<any, ControlResult & { action: string; status: string; updatedAt: string }>(
    '/ai/v2/control-requests/' + encodeURIComponent(requestId),
    { silent: true },
  )
}
