<template>
  <aside v-if="aiStore.sidebarOpen" class="omni-ai-rail" aria-label="数据治理助手"
         data-testid="ai-assistant-sidebar" @keydown.esc.stop="closeAiSidebar">
    <header>
      <strong>数据治理助手</strong>
      <a-button size="small" :disabled="running" @click="createNewV2Conversation()">新建会话</a-button>
      <router-link to="/assistant">完整会话</router-link>
      <a-button type="text" aria-label="关闭侧栏" @click="closeAiSidebar">×</a-button>
    </header>
    <section ref="history" role="log">
      <p v-if="!state.messages.length">可以直接询问当前页面的数据或操作。</p>
      <article v-for="msg in state.messages" :key="msg.id" :class="msg.role">
        <strong>{{ msg.role === 'user' ? '我' : '数据治理助手' }}</strong>
        <div>{{ msg.body || (running ? '正在处理…' : '暂无回复') }}</div>
      </article>
      <details v-if="state.activities.length">
        <summary>工具调用（{{ state.activities.length }}）</summary>
        <div v-for="act in state.activities" :key="act.id">{{ act.tool }} · {{ act.status }}</div>
      </details>
    </section>
    <p v-if="state.connectionNotice" role="status">{{ state.connectionNotice }}</p>
    <textarea v-model="state.draftText" rows="3" placeholder="描述你要查询的数据或操作"
              :disabled="running || sending" @keydown.enter.exact="submit" />
    <footer>
      <span>Shift + Enter 换行</span>
      <a-button v-if="running" @click="stopV2Run">停止</a-button>
      <a-button v-else type="primary" :disabled="sending || !state.draftText.trim()" @click="submit()">发送</a-button>
    </footer>
  </aside>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { aiStore, closeAiSidebar } from '../stores/aiAssistant'
import { aiV2State as state, createNewV2Conversation, sendV2Message, stopV2Run } from '../stores/aiV2Store'

const history = ref<HTMLElement>()
const sending = ref(false)
const running = computed(() => state.runState === 'running')
watch(() => [history.value, state.messages.length, state.messages.at(-1)?.body], () => {
  if (history.value) history.value.scrollTop = history.value.scrollHeight
}, { flush: 'post' })

async function submit(event?: KeyboardEvent) {
  if (event?.isComposing) return
  event?.preventDefault()
  if (sending.value || running.value || !state.draftText.trim()) return
  sending.value = true
  try {
    await sendV2Message()
  } catch {
    state.connectionNotice = '发送失败，请检查服务状态和会话记录。'
  } finally {
    sending.value = false
  }
}
</script>

<style scoped>
.omni-ai-rail {
  display: flex; flex: 1 1 auto; flex-direction: column; gap: 12px;
  min-height: 0; width: var(--dock-width); padding: 14px; box-sizing: border-box;
  border: 1px solid var(--color-border-strong); border-radius: 10px;
  background: var(--color-surface-1); color: var(--color-foreground);
}
header, footer { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
strong, footer span { margin-right: auto; }
section { flex: 1; min-height: 0; overflow: auto; overflow-wrap: anywhere; }
article { white-space: pre-wrap; line-height: 1.7; padding: 12px; margin-bottom: 12px; border-radius: 8px; }
.user { background: var(--color-surface-2); }
footer span, details, p { font-size: 13px; color: #a9bedb; }
textarea { background: var(--color-surface-2); color: inherit; border: 1px solid var(--color-border); border-radius: 8px; padding: 10px; resize: vertical; }
</style>
