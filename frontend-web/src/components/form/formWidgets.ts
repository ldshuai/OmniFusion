export interface WidgetMeta {
  widget: string
  label: string
  group: 'basic' | 'advanced'
  color: string
  defaultPlaceholder: string
  defaultSpan?: 'auto' | 'full'
  defaultOptions?: string[]
  desc: string
}

export interface FormFieldSchema {
  key: string
  label: string
  widget: string
  required?: boolean
  span?: 'auto' | 'full'
  placeholder?: string
  min?: number
  max?: number
  pattern?: string
  options?: string[]
}

export interface FormLogicRule {
  expr: string
  message: string
}

export const FORM_WIDGETS: WidgetMeta[] = [
  {
    widget: 'INPUT',
    label: '单行文本',
    group: 'basic',
    color: '#60a5fa',
    defaultPlaceholder: '请输入文本内容',
    desc: '常规短文本、名称、编码等'
  },
  {
    widget: 'NUMBER',
    label: '数字输入',
    group: 'basic',
    color: '#34d399',
    defaultPlaceholder: '请输入数值',
    desc: '支持上下限范围数值校验'
  },
  {
    widget: 'SELECT',
    label: '下拉选择',
    group: 'basic',
    color: '#a78bfa',
    defaultPlaceholder: '请选择一项',
    defaultOptions: ['选项一', '选项二', '选项三'],
    desc: '单选下拉列表，导出 Excel 带下拉校验'
  },
  {
    widget: 'CHECKBOX',
    label: '多项选择',
    group: 'basic',
    color: '#c084fc',
    defaultPlaceholder: '可勾选多项',
    defaultOptions: ['选项一', '选项二', '选项三'],
    desc: '支持同时勾选多个值'
  },
  {
    widget: 'DATE',
    label: '日期选择',
    group: 'basic',
    color: '#fbbf24',
    defaultPlaceholder: 'YYYY-MM-DD',
    desc: '标准日期格式，支持跨字段日期比较'
  },
  {
    widget: 'FILE',
    label: '文件上传',
    group: 'basic',
    color: '#38bdf8',
    defaultPlaceholder: '点击或拖拽上传附件',
    desc: '上传凭证、图片或说明文档'
  },
  {
    widget: 'RICHTEXT',
    label: '富文本',
    group: 'advanced',
    color: '#f472b6',
    defaultPlaceholder: '请输入详细说明或巡检备注...',
    defaultSpan: 'full',
    desc: '多行说明、长文本备注'
  },
  {
    widget: 'SUB_TABLE',
    label: '嵌套表格',
    group: 'advanced',
    color: '#fb923c',
    defaultPlaceholder: '动态增删明细行记录',
    defaultSpan: 'full',
    desc: '一对多结构化明细数据录入'
  },
  {
    widget: 'GEO_POINT',
    label: '经纬度',
    group: 'advanced',
    color: '#2dd4bf',
    defaultPlaceholder: '116.4074, 39.9042',
    desc: '地理空间点位坐标（经度,纬度）'
  }
]

export const BASIC_WIDGETS = FORM_WIDGETS.filter((w) => w.group === 'basic')
export const ADVANCED_WIDGETS = FORM_WIDGETS.filter((w) => w.group === 'advanced')

const WIDGET_MAP = new Map<string, WidgetMeta>(FORM_WIDGETS.map((w) => [w.widget, w]))

export function getWidgetMeta(widget?: string): WidgetMeta {
  return (
    WIDGET_MAP.get((widget || 'INPUT').toUpperCase()) || {
      widget: widget || 'INPUT',
      label: widget || '文本',
      group: 'basic',
      color: '#60a5fa',
      defaultPlaceholder: '请输入内容',
      desc: ''
    }
  )
}
