<template>
  <a-config-provider
    :theme="{
      algorithm: theme.darkAlgorithm,
      token: {
        colorPrimary: '#165DFF',
        colorInfo: '#6AA1FF',
        colorSuccess: '#4CC38A',
        colorWarning: '#E5A00D',
        colorError: '#E5484D',
        colorBgBase: '#131417',
        colorBgContainer: '#16171B',
        colorBgElevated: '#1C1E23',
        colorBgLayout: '#131417',
        colorTextBase: '#EDEDEF',
        colorTextSecondary: '#A1A1AA',
        colorTextTertiary: '#85858E',
        colorBorder: '#272932',
        colorBorderSecondary: '#20222A',
        borderRadius: 8,
        fontFamily: `'Inter', 'Noto Sans SC', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', sans-serif`
      }
    }"
  >
    <router-view />
  </a-config-provider>
</template>

<script setup lang="ts">
import { theme } from 'ant-design-vue'
</script>
