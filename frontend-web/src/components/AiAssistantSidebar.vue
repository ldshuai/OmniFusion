<template>
  <aside
    v-if="aiStore.sidebarOpen"
    class="omni-ai-rail"
    aria-label="数据治理助手"
    data-testid="ai-assistant-sidebar"
  >
    <Workspace compact />
  </aside>
</template>
<script setup lang="ts">
import { defineAsyncComponent } from 'vue'
import { aiStore } from '../stores/aiAssistant'
const Workspace = defineAsyncComponent(() => import('../assistant/chat/Workspace.vue'))
</script>
<style scoped>
.omni-ai-rail {
  width: var(--dock-width);
  min-height: 0;
  flex: 1;
  border-radius: 14px;
  overflow: hidden;
  border: 1px solid #dfe6f0;
}
</style>
