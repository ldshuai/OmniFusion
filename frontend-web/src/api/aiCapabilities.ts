export interface AiCapabilities {
  enabled: boolean
  features: {
    etlCatalog: boolean
    opsDiagnosis: boolean
    qualityGovernance: boolean
    dataQuery: boolean
    etlDraft: boolean
  }
}

export const DEFAULT_AI_CAPABILITIES: AiCapabilities = {
  enabled: false,
  features: {
    etlCatalog: false,
    opsDiagnosis: false,
    qualityGovernance: false,
    dataQuery: false,
    etlDraft: false
  }
}

/**
 * 同源探测 AI 助手能力开关（不携带也不接收任何服务密钥）。
 * 异常或离线时静默降级为关闭状态，不影响原业务页面。
 */
export async function fetchAiCapabilities(): Promise<AiCapabilities> {
  try {
    const resp = await fetch('/api/ai/capabilities', {
      method: 'GET',
      credentials: 'same-origin',
      headers: { Accept: 'application/json' }
    })
    if (!resp.ok) {
      return DEFAULT_AI_CAPABILITIES
    }
    const body = await resp.json()
    const data = body?.data
    if (!data || typeof data.enabled !== 'boolean') {
      return DEFAULT_AI_CAPABILITIES
    }
    return {
      enabled: data.enabled,
      features: {
        etlCatalog: Boolean(data.features?.etlCatalog),
        opsDiagnosis: Boolean(data.features?.opsDiagnosis),
        qualityGovernance: Boolean(data.features?.qualityGovernance),
        dataQuery: Boolean(data.features?.dataQuery),
        etlDraft: Boolean(data.features?.etlDraft)
      }
    }
  } catch {
    return DEFAULT_AI_CAPABILITIES
  }
}
