<template><div class="prose" v-html="html" @click="handle" /></template>
<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from 'vue'
import { marked } from 'marked'
import DOMPurify from 'dompurify'
import hljs from 'highlight.js/lib/common'
import 'highlight.js/styles/github-dark.css'
import { copy } from './helpers'
const props = defineProps<{ text: string }>()
const emit = defineEmits(['inspect'])
const displayed = ref(props.text)
let redraw = 0
watch(
  () => props.text,
  () => {
    if (!redraw)
      redraw = window.setTimeout(() => {
        displayed.value = props.text
        redraw = 0
      }, 75)
  },
)
onUnmounted(() => clearTimeout(redraw))
const html = computed(() => {
  const doc = new DOMParser().parseFromString(
    DOMPurify.sanitize(marked.parse(displayed.value, { async: false, breaks: true }) as string, {
      FORBID_TAGS: ['img', 'svg', 'math', 'input', 'button', 'form', 'audio', 'video', 'style', 'iframe'],
      FORBID_ATTR: ['style', 'id', 'name', 'class'],
      ALLOW_DATA_ATTR: false,
    }),
    'text/html',
  )
  doc.querySelectorAll('a').forEach((a) => {
    a.rel = 'noreferrer noopener'
    a.target = '_blank'
  })
  doc.querySelectorAll('pre code').forEach((code) => {
    const pre = code.parentElement!
    const text = code.textContent || ''
    if (text.length < 16000)
      code.innerHTML = hljs.highlightAuto(text, [
        'sql',
        'json',
        'python',
        'javascript',
        'bash',
        'java',
        'xml',
      ]).value
    const row = doc.createElement('div')
    row.className = 'codebar'
    for (const label of ['复制代码', '打开编辑器', ...(text.split('\n').length > 12 ? ['展开'] : [])]) {
      const b = doc.createElement('button')
      b.textContent = label
      row.append(b)
      if (label === '展开') pre.classList.add('short')
    }
    pre.before(row)
  })
  doc.querySelectorAll('table').forEach((table) => {
    const box = doc.createElement('div')
    box.className = 'scrolltable'
    table.before(box)
    box.append(table)
  })
  return doc.body.innerHTML
})
function handle(e: MouseEvent) {
  const el = e.target as HTMLElement
  if (!el.closest('.codebar')) return
  const pre = el.parentElement?.nextElementSibling
  if (!pre) return
  if (el.textContent === '复制代码') copy(pre.textContent || '')
  else if (el.textContent === '打开编辑器') emit('inspect', { code: pre.textContent })
  else if (el.tagName === 'BUTTON') el.textContent = pre.classList.toggle('short') ? '展开' : '收起'
}
</script>
