import type { InjectionKey } from 'vue'

export interface PipelineCanvasActions {
  addAfter: (nodeId: string, branch?: string) => void
  insertOnEdge: (edgeId: string) => void
  duplicateNode: (nodeId: string) => void
  removeNode: (nodeId: string) => void
  inspectPreview: (nodeId: string) => void
}

export const PipelineCanvasActionsKey: InjectionKey<PipelineCanvasActions> = Symbol('PipelineCanvasActions')
