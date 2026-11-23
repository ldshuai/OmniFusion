<template>
  <div class="page-card" style="padding: 48px 24px; text-align: center">
    <a-result
      status="info"
      :title="`${route.meta.title}（规划于切片 ${route.meta.slice} 实现）`"
      :sub-title="String(route.meta.desc || '')"
    >
      <template #extra>
        <a-button type="primary" @click="router.push('/datasources')">返回数据源管理（S1 已就绪）</a-button>
      </template>
    </a-result>
  </div>
</template>

<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
const route = useRoute()
const router = useRouter()
</script>
