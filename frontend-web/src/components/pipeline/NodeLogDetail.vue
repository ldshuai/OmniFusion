<template>
  <div v-if="error" class="log-failure">{{ error }}</div>
  <details v-if="error && log">
    <summary>查看完整日志</summary>
    <pre>{{ log }}</pre>
  </details>
  <pre v-else-if="!error">{{ log || '—' }}</pre>
</template>

<script setup lang="ts">
defineProps<{ error?: string; log?: string }>()
</script>

<style scoped>
.log-failure, pre { white-space: pre-wrap; overflow-wrap: anywhere; }
.log-failure { color: var(--color-destructive); }
summary { cursor: pointer; color: var(--color-info); padding-block: 8px; }
summary:focus-visible { outline: 2px solid var(--color-ring); }
pre {
  margin: 0;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--color-background);
  border: 1px solid var(--color-border);
  color: var(--text-secondary);
  font: 12px/1.55 var(--font-mono);
  max-height: 160px;
  overflow-y: auto;
}
</style>
