<template>
  <section class="activity" v-if="rows.length || error || active">
    <button class="summary" :aria-expanded="open" @click="open = !open">
      <LoadingOutlined v-if="active" /><RightOutlined v-else :rotate="open ? 90 : 0" />
      {{
        active
          ? (rows.length ? title(rows[rows.length - 1].tool) : '正在处理') + '…'
          : error
            ? '执行过程'
            : '已完成 ' + rows.length + ' 个步骤'
      }}
      <small v-if="turn?.duration">{{ (turn.duration / 1000).toFixed(1) }} 秒</small>
    </button>
    <div class="timeline" v-if="open">
      <button v-for="(item, i) in grouped" :key="i" @click="emit('inspect', item.step)">
        <CheckOutlined v-if="ok(item) && item.status !== 'running'" /><LoadingOutlined
          v-else-if="item.status === 'running' && active"
        /><ExclamationCircleOutlined v-else /> {{ title(item.tool) }} {{ item.count > 1 ? '× ' + item.count : '' }}
        <RightOutlined />
      </button>
    </div>
    <div class="notice" v-if="error && !active">
      {{ turn?.state === 'cancelled' ? '生成已停止' : '部分步骤未完成，请查看详情并核对已执行的操作。' }}
      <button @click="emit('inspect', failed || { data: { 状态: turn?.state } })">详情</button>
      <button @click="emit('retry')">只读重试</button>
    </div>
    <button class="result" v-for="(item, i) in results" :key="i" @click="emit('inspect', item)">
      <TableOutlined />{{ title(item.tool)
      }}<small>{{
        item.data?.categoryCount
          ? item.data.categoryCount + ' 类 · ' + item.data.totalCount + ' 个算子'
          : item.operationId
            ? '执行回执'
            : '查看结果'
      }}</small
      ><RightOutlined />
    </button>
  </section>
</template>
<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  RightOutlined,
  LoadingOutlined,
  CheckOutlined,
  ExclamationCircleOutlined,
  TableOutlined,
} from '@ant-design/icons-vue'
import { aiV2State as s } from '../../stores/aiV2Store'
import { steps, title } from './helpers'
const props = defineProps<{ turn?: any; active: boolean }>()
const emit = defineEmits(['inspect', 'retry'])
const open = ref(false)
watch(
  () => props.active,
  (v) => {
    if (!v) open.value = false
  },
)
const rows = computed(() => [...steps(props.turn), ...(props.active ? s.activities : [])])
const ok = (a: any) => ['ok', 'succeeded', 'accepted', 'success'].includes(a.status) || (props.active && a.status === 'running')
const failed = computed(() => rows.value.find((r) => !ok(r)))
const error = computed(() => !!failed.value || ['failed', 'cancelled', 'canceled'].includes(props.turn?.state))
const grouped = computed(() => {
  const v: any[] = []
  for (const x of rows.value) {
    const found = v.find((y) => !ok(y) && !ok(x) && y.tool === x.tool && y.data == null && x.data == null)
    if (found) found.count++
    else v.push({ ...x, step: x, count: 1 })
  }
  return v
})
const results = computed(() =>
  rows.value.filter(
    (x) => ok(x) && (x.tool === 'artifact' || x.operationId || (x.tool.startsWith('omni_platform_') && x.data && !x.data.summary)),
  ),
)
</script>
