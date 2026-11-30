<template>
  <a-config-provider
    :theme="{
      algorithm: theme.darkAlgorithm,
      token: {
        colorPrimary: '#165DFF',
        colorInfo: '#689FFF',
        colorSuccess: '#4ADE80',
        colorWarning: '#FBBF24',
        colorError: '#F87171',
        colorBgBase: '#0A1022',
        colorBgContainer: '#0C1830',
        colorBgElevated: '#111F3A',
        colorBgLayout: '#0A1022',
        colorTextBase: '#E9EFF8',
        colorTextSecondary: '#C8D6E5',
        colorTextTertiary: '#8EA3C2',
        colorBorder: '#263F66',
        colorBorderSecondary: '#1C3152',
        borderRadius: 8,
        fontFamily: `'Inter', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', sans-serif`
      }
    }"
  >
    <router-view />
  </a-config-provider>
</template>

<script setup lang="ts">
import { theme } from 'ant-design-vue'
</script>
