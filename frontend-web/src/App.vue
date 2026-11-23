<template>
  <a-config-provider
    :theme="{
      token: {
        colorPrimary: '#0F4C81',
        colorSuccess: '#0D9488',
        colorWarning: '#D97706',
        colorError: '#DC2626',
        colorTextBase: '#0F172A',
        colorBorder: '#E2E8F0',
        borderRadius: 6,
        fontFamily: `'Inter', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei', sans-serif`
      }
    }"
  >
    <router-view />
  </a-config-provider>
</template>
