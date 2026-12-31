<template>
  <div v-if="items.length" class="ov-group">
    <component :is="sub ? 'h4' : 'h3'"
      >{{ label }}<span class="ov-meta">{{ items.length }}</span></component
    >
    <slot v-for="item in expanded ? items : items.slice(0, 3)" :item="item" />
    <button v-if="items.length > 3" :aria-expanded="expanded" @click="expanded = !expanded">
      {{ expanded ? '收起' : '展开全部' }}
    </button>
  </div>
</template>
<script setup lang="ts" generic="T">
import { ref } from 'vue'
defineProps<{ label: string; items: T[]; sub?: boolean }>()
defineSlots<{ default(props: { item: T }): any }>()
const expanded = ref(false)
</script>
