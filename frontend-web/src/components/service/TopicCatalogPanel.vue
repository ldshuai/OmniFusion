<template>
  <section aria-label="专题资料目录">
    <div class="workspace-toolbar catalog-toolbar">
      <a-select v-model:value="selected" aria-label="选择专题" placeholder="选择专题"
        :options="topics" :disabled="!topics.length" style="width: 150px" />
      <a-select v-model:value="entryType" aria-label="条目类型" style="width: 145px">
        <a-select-option value="">全部条目类型</a-select-option>
        <a-select-option v-for="type in types" :key="type" :value="type">{{ type }}</a-select-option>
      </a-select>
      <a-input-search v-model:value="draft" placeholder="搜索资料名称" allow-clear
        style="max-width: 290px" @search="search" />
      <a-button :disabled="!selected" :loading="loading" @click="load">刷新</a-button>
      <span v-if="!loading && !error" class="catalog-total">共 {{ total }} 条记录</span>
    </div>
    <a-alert v-if="error" type="error" message="目录加载失败，可点击刷新重试。" show-icon />
    <a-table :columns="columns" :data-source="rows" :loading="loading" row-key="entry_id"
      :scroll="{ x: 790 }" size="middle" :pagination="{ current: page, pageSize: size, total, showSizeChanger: true,
        pageSizeOptions: ['10', '20', '50'], hideOnSinglePage: false }" @change="changePage">
      <template #emptyText>{{ topics.length ? '当前条件下没有目录条目' : '暂无已登记的专题目录' }}</template>
      <template #bodyCell="{ column, record }">
        <template v-if="column.dataIndex === 'recorded_at'">{{ catalogTime(record.recorded_at) }}</template>
      </template>
    </a-table>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import http from '../../api/http'
import { catalogTime } from './catalogDisplay'

const props = defineProps<{ products: any[] }>()
const topics = computed(() => props.products.flatMap(p => {
  let config = p.delivery_cfg?.type === 'jsonb' ? p.delivery_cfg.value : p.delivery_cfg
  if (typeof config === 'string') {
    try { config = JSON.parse(config) } catch { return [] }
  }
  if (!config?.directoryTopic || !p.serviceIds?.includes(config.directoryServiceId)) return []
  return [{ label: config.directoryTopic, value: config.directoryServiceId }]
}).sort((a, b) => a.label.localeCompare(b.label, 'zh-CN')))

const types = ['填报模板', '填报任务', '填报审核', '整编流程', '整编运行']
const columns = [
  { title: '条目编号', dataIndex: 'entry_id', width: 110 },
  { title: '条目类型', dataIndex: 'entry_type', width: 110 },
  { title: '资料名称', dataIndex: 'title' },
  { title: '处理状态', dataIndex: 'status', width: 110 },
  { title: '记录时间', dataIndex: 'recorded_at', width: 190 }
]
const selected = ref<number>()
const entryType = ref('')
const draft = ref('')
const keyword = ref('')
const page = ref(1)
const size = ref(10)
const total = ref(0)
const rows = ref<any[]>([])
const loading = ref(false)
const error = ref(false)
let request = 0

async function load() {
  const current = ++request
  error.value = false
  loading.value = !!selected.value
  rows.value = []
  if (!selected.value) {
    total.value = 0
    return
  }
  try {
    const params = { page: String(page.value), pageSize: String(size.value), entry_type: entryType.value, title: keyword.value }
    const data: any = await http.post(`/service/apis/${selected.value}/debug`, { params, applyMasking: true })
    if (current !== request) return
    total.value = Number(data.total)
    const lastPage = Math.max(1, Math.ceil(total.value / size.value))
    if (page.value > lastPage) {
      page.value = lastPage
      return load()
    }
    rows.value = data.records
  } catch {
    if (current === request) {
      error.value = true
      total.value = 0
    }
  } finally {
    if (current === request) loading.value = false
  }
}

function search(value: string) {
  keyword.value = value.trim()
  page.value = 1
  load()
}

function changePage(pagination: { current: number; pageSize: number }) {
  page.value = size.value === pagination.pageSize ? pagination.current : 1
  size.value = pagination.pageSize
  load()
}

watch(topics, options => {
  if (!options.some(t => t.value === selected.value)) selected.value = options[0]?.value
}, { immediate: true })
watch([selected, entryType], () => {
  page.value = 1
  load()
}, { immediate: true })
</script>

<style scoped>
.catalog-toolbar { display: flex; align-items: center; justify-content: flex-start; flex-wrap: wrap; gap: 10px; }
.catalog-total { margin-left: auto; color: var(--text-secondary); font-variant-numeric: tabular-nums; }
</style>
