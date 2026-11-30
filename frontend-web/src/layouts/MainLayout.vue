<template>
  <div class="app-shell">
    <header class="app-header">
      <div class="header-brand">
        <span class="brand-logo">
          <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor"
            stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <circle cx="12" cy="11.5" r="8.2" />
            <circle cx="12" cy="11.5" r="4" opacity="0.65" />
            <path d="M12 11.5 18.2 7.8" />
            <circle cx="18.2" cy="7.8" r="1.25" fill="currentColor" stroke="none" />
            <path d="M5.2 19.2c2.1-1.1 3.9-1.1 6 0s3.9 1.1 7.6 0" opacity="0.9" />
          </svg>
        </span>
        <h1 title="某知识图谱基础平台软件">某知识图谱基础平台软件</h1>
      </div>

      <div class="header-actions">
        <a-badge :count="unreadCount" :offset="[-4, 4]">
          <a-button type="text" class="message-button" title="消息与预警中心" aria-label="打开消息与预警中心" @click="openMessages">
            <template #icon><BellOutlined style="font-size: 16px" /></template>
          </a-button>
        </a-badge>

        <span v-if="user?.roles.includes('WORKSPACE')" class="user-name">共享工作区</span>
        <a-dropdown v-else placement="bottomRight" :trigger="['click']">
          <button type="button" class="user-trigger" aria-label="账户菜单" aria-haspopup="menu" title="账户菜单">
            <a-avatar :size="26" class="user-avatar">
              {{ user?.username?.charAt(0)?.toUpperCase() || '访' }}
            </a-avatar>
            <span class="user-name">{{ user?.realName || user?.username || '访客' }}</span>
          </button>
          <template #overlay>
            <a-menu>
              <a-menu-item v-if="user" disabled>角色：{{ user.roles.join(', ') }}</a-menu-item>
              <a-menu-divider v-if="user" />
              <a-menu-item v-if="user" @click="logout">退出登录</a-menu-item>
              <a-menu-item v-else @click="signInOpen = true">登录账户</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>
      </div>
    </header>

    <a-layout class="app-workspace">
      <a-layout-sider v-model:collapsed="collapsed" collapsible width="224" class="dc-sider">
        <a-menu
          :selectedKeys="[selectedMenuKey]"
          mode="inline"
          theme="dark"
          class="dc-sider-menu"
          @click="onMenuClick"
        >
          <a-menu-item key="datasources">
            <template #icon><DatabaseOutlined /></template>
            <span>数据源管理</span>
          </a-menu-item>

          <a-menu-item key="files">
            <template #icon><FolderOpenOutlined /></template>
            <span>非结构化文件</span>
          </a-menu-item>

          <a-menu-item key="pipelines">
            <template #icon><ApartmentOutlined /></template>
            <span>数据采集整编</span>
          </a-menu-item>

          <a-menu-item key="form">
            <template #icon><FormOutlined /></template>
            <span>数据填报采集</span>
          </a-menu-item>

          <a-menu-item key="quality">
            <template #icon><SafetyCertificateOutlined /></template>
            <span>数据质量管理</span>
          </a-menu-item>

          <a-menu-item key="service-dev">
            <template #icon><ApiOutlined /></template>
            <span>数据服务开发</span>
          </a-menu-item>

          <a-menu-item key="portal">
            <template #icon><AppstoreOutlined /></template>
            <span>数据门户</span>
          </a-menu-item>

          <a-menu-divider />

          <a-menu-item key="admin">
            <template #icon><SettingOutlined /></template>
            <span>系统与权限管理</span>
          </a-menu-item>
        </a-menu>
      </a-layout-sider>

      <a-layout-content class="dc-main-content">
        <router-view :key="user?.id ?? 'guest'" />
      </a-layout-content>
    </a-layout>

    <AccountSignIn v-if="signInOpen" @close="signInOpen = false" />

    <!-- 消息与预警抽屉 -->
    <a-drawer v-model:open="msgOpen" title="消息与预警中心" width="440">
      <template #extra>
        <a-button size="small" @click="markAllRead">全部标为已读</a-button>
      </template>
      <a-list :data-source="messages" :locale="{ emptyText: '暂无预警或通知消息' }">
        <template #renderItem="{ item }">
          <a-list-item style="padding: 12px 0; border-color: var(--color-border)">
            <a-list-item-meta :description="item.content">
              <template #title>
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <a-badge :status="item.is_read ? 'default' : 'processing'" />
                  <a-tag :color="item.level === 'ERROR' ? 'red' : item.level === 'WARN' ? 'orange' : 'blue'" style="margin: 0">
                    {{ item.category }}
                  </a-tag>
                  <span style="font-weight: 600; color: var(--text-primary)">{{ item.title }}</span>
                </div>
              </template>
            </a-list-item-meta>
          </a-list-item>
        </template>
      </a-list>
    </a-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { notification } from 'ant-design-vue'
import {
  DatabaseOutlined, FolderOpenOutlined, ApartmentOutlined, FormOutlined,
  SafetyCertificateOutlined, AppstoreOutlined, ApiOutlined,
  SettingOutlined, BellOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { account as user, clearSession } from '../api/session'
import AccountSignIn from '../components/AccountSignIn.vue'

const route = useRoute()
const router = useRouter()
const selectedMenuKey = computed(() => String((route.meta as any)?.menuKey || route.name || ''))
const collapsed = ref(false)
const msgOpen = ref(false)
const unreadCount = ref(0)
const messages = ref<any[]>([])
const signInOpen = ref(false)

const onMenuClick = ({ key }: { key: string }) => {
  router.push({ name: key })
}

const loadMessages = async () => {
  const recipient = user.value
  if (!recipient) return
  try {
    const res: any = await http.get('/messages')
    if (recipient !== user.value) return
    messages.value = res.items || []
    unreadCount.value = res.unreadCount || 0
  } catch {
    // ignore
  }
}

const openMessages = async () => {
  if (!user.value) {
    signInOpen.value = true
    return
  }
  msgOpen.value = true
  await loadMessages()
}

const markAllRead = async () => {
  await http.post('/messages/read-all')
  await loadMessages()
}

const logout = () => {
  clearSession()
  router.replace('/datasources')
}

watch(user, (current, _, onCleanup) => {
  msgOpen.value = false
  messages.value = []
  unreadCount.value = 0
  if (!current) return
  loadMessages()
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
  const uid = current.id
  const ws = new WebSocket(`${protocol}//${location.host}/ws/messages?userId=${uid}`)
  ws.onmessage = (evt) => {
    try {
      const data = JSON.parse(evt.data)
      if (data.type === 'MESSAGE') {
        unreadCount.value += 1
        notification.open({
          message: data.title,
          description: data.content,
          placement: 'topRight'
        })
      } else if (data.type === 'FORM_IMPORT_PROGRESS') {
        window.dispatchEvent(new CustomEvent('dc:form-import-progress', { detail: data }))
      }
    } catch {
      // ignore
    }
  }
  onCleanup(() => {
    ws.onmessage = null
    ws.close()
  })
}, { immediate: true })
</script>

<style scoped>
.app-shell {
  --header-height: 60px;
  height: 100vh;
  height: 100dvh;
  display: flex;
  flex-direction: column;
}

.app-header {
  position: relative;
  z-index: 50;
  box-sizing: border-box;
  flex: 0 0 var(--header-height);
  height: var(--header-height);
  display: flex;
  align-items: center;
  padding: 0 12px;
  background: linear-gradient(135deg, #0b1633, #122350 55%, #0a1230);
  backdrop-filter: blur(6px);
  border-bottom: 1px solid rgb(104 159 255 / 0.18);
  box-shadow: 0 1px 8px rgb(10 16 34 / 0.35);
  font-family: 'Noto Sans SC', 'Noto Sans CJK SC', 'Microsoft YaHei', system-ui, sans-serif;
  color: #edf2ff;
}

.header-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.brand-logo {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  flex: 0 0 34px;
  border-radius: 8px;
  background: linear-gradient(120deg, #689fff, #306fff);
  color: #fff;
  box-shadow: 0 2px 8px rgb(48 111 255 / 0.45);
}

.app-header h1 {
  margin: 0;
  min-width: 0;
  font-size: 20px;
  font-weight: 600;
  letter-spacing: 0.5px;
  color: #edf2ff;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.app-workspace { min-height: 0; }
.dc-sider :deep(.ant-layout-sider-children) {
  display: flex;
  flex-direction: column;
}
.dc-sider-menu {
  min-height: 0;
  overflow-y: auto;
}
.header-actions {
  margin-inline-start: auto;
  padding-inline-start: 10px;
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: 10px;
}

.header-actions .message-button {
  width: 44px;
  height: 44px;
  color: #c8d6e5;
}
.message-button:hover {
  color: #ffffff !important;
  background: rgba(104, 159, 255, 0.14) !important;
}

.user-trigger {
  min-width: 44px;
  min-height: 44px;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  background: rgba(255, 255, 255, 0.04);
  border: 1px solid rgba(104, 159, 255, 0.2);
  border-radius: 999px;
  padding: 3px 12px 3px 4px;
  cursor: pointer;
  color: #e9eff8;
  transition: border-color 0.16s ease, background 0.16s ease;
}

.user-trigger:hover {
  background: rgba(104, 159, 255, 0.14);
  border-color: var(--color-secondary);
}

.user-avatar {
  background: var(--gradient-primary);
  font-size: 12px;
  font-weight: 600;
}

.user-name {
  max-width: 12em;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  font-size: 12.5px;
  font-weight: 500;
}

@media (max-width: 540px) {
  .user-name { display: none; }
  .user-trigger { padding: 0; justify-content: center; }
}

.dc-main-content {
  padding: 0;
  overflow: auto;
  min-height: 0;
  background: var(--color-surface-1);
}
</style>
