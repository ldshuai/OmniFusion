<template>
  <div class="memory-body">
    <div class="memory-content">
      <div class="memory-row">
        <h2>使用长期记忆</h2>
        <button class="memory-switch" role="switch" aria-label="使用长期记忆"
          :aria-checked="!s.withoutMemory" @click="s.withoutMemory = !s.withoutMemory" />
      </div>
      <p class="memory-note">关闭后，后续提问将不使用长期记忆。已有记忆和聊天记录会保留。</p>
      <div v-if="!memory" class="memory-status"><a-spin size="small" /> 正在加载记忆…</div>
      <div v-else-if="!memory.supported" class="memory-status">
        {{ memory.message || '记忆服务暂不可用' }}
        <button class="subtle" @click="load"><ReloadOutlined />重试</button>
      </div>
      <template v-else>
        <div class="memory-row memory-heading">
          <h2>记忆事实 <small>{{ memory.facts.length }}</small></h2>
          <button class="subtle danger" :disabled="busy || !memory.facts.length || !!editing || !!confirming"
            @click="confirming = { all: true }"><DeleteOutlined />清空记忆</button>
        </div>
        <div v-if="confirming?.all" class="memory-confirm" role="alert">
          清空治理助手的全部长期记忆？未展示的摘要也会删除，此操作不可撤销。
          <div class="memory-actions">
            <button class="subtle" :disabled="busy" @click="confirming = null">取消</button>
            <button class="subtle danger" :disabled="busy" @click="clear">确认清空</button>
          </div>
        </div>
        <label class="search">
          <SearchOutlined />
          <input v-model="query" type="search" aria-label="搜索记忆" placeholder="搜索记忆" :disabled="!!editing || !!confirming" />
        </label>
        <div v-if="!matches.length" class="memory-status">
          {{ memory.facts.length ? '没有匹配的记忆' : '暂无长期记忆' }}
          <button v-if="memory.facts.length" class="subtle" @click="query = ''">清除搜索</button>
        </div>
        <article v-for="fact in matches" :key="fact.id" class="memory-fact">
          <template v-if="editing === fact.id">
            <textarea v-model="text" aria-label="编辑记忆" rows="4"
              :disabled="busy" @keydown.esc="editing = ''" />
            <div class="memory-actions">
              <button class="subtle" :disabled="busy" @click="editing = ''">取消</button>
              <button class="subtle save" :disabled="busy || !text.trim()" @click="save(fact.id)">保存</button>
            </div>
          </template>
          <template v-else>
            <p>{{ fact.content }}</p>
            <div v-if="confirming?.id === fact.id" class="memory-actions memory-confirm" role="alert">
              <small>删除这条记忆？</small>
              <button class="subtle" :disabled="busy" @click="confirming = null">取消</button>
              <button class="subtle danger" :disabled="busy" @click="remove(fact.id)">确认删除</button>
            </div>
            <div v-else class="memory-actions">
              <small>{{ [fact.category, fact.updated_at].filter(Boolean).join(' · ') }}</small>
              <button class="subtle" :disabled="busy || !!editing || !!confirming" @click="editing = fact.id; text = fact.content">
                <EditOutlined />编辑
              </button>
              <button class="subtle danger" :disabled="busy || !!editing || !!confirming"
                @click="confirming = { id: fact.id }"><DeleteOutlined />删除</button>
            </div>
          </template>
        </article>
      </template>
    </div>
  </div>
</template>
<script setup lang="ts">
import { ref, computed } from 'vue'
import { DeleteOutlined, EditOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons-vue'
import { getMemory, patchMemoryFact, clearMemory, type MemorySnapshot } from '../../api/aiV2'
import { aiV2State as s } from '../../stores/aiV2Store'
import http from '../../api/http'

const query = ref(''), editing = ref(''), text = ref(''), busy = ref(false)
const confirming = ref<{ all?: boolean; id?: string } | null>(null)
const memory = ref<MemorySnapshot>()
const matches = computed(() => memory.value?.facts.filter(f => f.content?.includes(query.value.trim())) || [])
async function load() {
  memory.value = undefined
  try {
    memory.value = await getMemory()
  } catch {
    memory.value = { supported: false, enabled: false, agentName: '', facts: [], message: '记忆服务暂不可用' }
  }
}
load()

async function update(action: () => Promise<MemorySnapshot>) {
  if (busy.value) return
  busy.value = true
  try {
    memory.value = await action()
    confirming.value = null
    editing.value = ''
  } catch {
    // The HTTP interceptor displays the error. Keep the current draft for retry.
  } finally {
    busy.value = false
  }
}
function save(id: string) {
  return update(() => patchMemoryFact(id, text.value))
}
function clear() {
  return update(clearMemory)
}
function remove(id: string) {
  return update(() => http.delete<unknown, MemorySnapshot>('/ai/v2/memory/facts/' + encodeURIComponent(id)))
}
</script>
