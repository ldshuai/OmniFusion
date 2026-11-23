<template>
  <a-layout style="min-height: 100vh">
    <!-- 左侧深石板工程控制栏 -->
    <a-layout-sider
      v-model:collapsed="collapsed"
      collapsible
      width="236"
      class="dc-sider"
    >
      <div class="brand-header">
        <svg width="26" height="26" viewBox="0 0 28 28" fill="none" aria-hidden="true" style="flex-shrink: 0">
          <rect x="2" y="2" width="24" height="24" rx="6" fill="#0F4C81" stroke="#38BDF8" stroke-width="1.5" />
          <circle cx="14" cy="14" r="6.5" stroke="#BAE6FD" stroke-width="1.4" />
          <ellipse cx="14" cy="14" rx="3" ry="6.5" stroke="#38BDF8" stroke-width="1.2" />
          <path d="M7.5 14H20.5" stroke="#38BDF8" stroke-width="1.2" />
          <circle cx="19.5" cy="9.5" r="2" fill="#2DD4BF" />
        </svg>
        <div v-if="!collapsed" class="brand-text">
          <div class="brand-title">数据融合与三维态势</div>
          <div class="brand-sub">OmniFusion 3D · v3.0</div>
        </div>
      </div>

      <a-menu
        :selectedKeys="[route.name as string]"
        v-model:openKeys="openKeys"
        mode="inline"
        theme="dark"
        class="dc-sider-menu"
        @click="onMenuClick"
      >
        <a-sub-menu key="sub-p1">
          <template #icon><DatabaseOutlined /></template>
          <template #title>数据采集与治理</template>
          <a-menu-item key="datasources">多源数据源管理</a-menu-item>
          <a-menu-item key="files">非结构化文件管理</a-menu-item>
          <a-menu-item key="etl">数据整编工作台</a-menu-item>
          <a-menu-item key="realtime">实时数据接入</a-menu-item>
          <a-menu-item key="spider">网络爬虫采集</a-menu-item>
          <a-menu-item key="form">数据填报采集</a-menu-item>
          <a-menu-item key="portal">数据服务与门户</a-menu-item>
          <a-menu-item key="quality">数据质量管理</a-menu-item>
        </a-sub-menu>

        <a-sub-menu key="sub-ont">
          <template #icon><ApartmentOutlined /></template>
          <template #title>动态本体与融合</template>
          <a-menu-item key="ont-model">动态本体建模</a-menu-item>
          <a-menu-item key="ont-mapping">动态本体映射</a-menu-item>
          <a-menu-item key="ont-manage">动态本体管理</a-menu-item>
          <a-menu-item key="osdk-mcp">OSDK 与 MCP 工具</a-menu-item>
          <a-menu-item key="automate">实时监控与感知</a-menu-item>
        </a-sub-menu>

        <a-sub-menu key="sub-ana">
          <template #icon><AppstoreOutlined /></template>
          <template #title>智能分析与展现</template>
          <a-menu-item key="graph-analysis">对象关联分析</a-menu-item>
          <a-menu-item key="object-explore">对象探索分析</a-menu-item>
          <a-menu-item key="bi-dashboard">数据可视化 BI</a-menu-item>
        </a-sub-menu>

        <a-sub-menu key="sub-gis3d">
          <template #icon><GlobalOutlined /></template>
          <template #title>三维信息呈现</template>
          <a-menu-item key="gis-situation">三维情势主工作台</a-menu-item>
          <a-menu-item key="gis-alerts">时空告警管控台</a-menu-item>
        </a-sub-menu>

        <a-menu-item key="admin">
          <SettingOutlined />
          <span>系统与权限管理</span>
        </a-menu-item>
      </a-menu>
    </a-layout-sider>

    <a-layout style="background: var(--bg-canvas)">
      <!-- 顶部上下文栏 -->
      <a-layout-header class="dc-topbar">
        <div class="topbar-left">
          <h1 class="topbar-title">{{ route.meta.title || '工作台' }}</h1>
          <span v-if="route.meta.subtitle" class="topbar-subtitle">{{ route.meta.subtitle }}</span>
        </div>

        <div class="topbar-right">
          <div class="ws-pill" :title="wsConnected ? '实时推送通道已连接' : '实时推送通道重连中'">
            <span class="ws-dot" :class="{ online: wsConnected }" />
            <span>{{ wsConnected ? '实时通道在线' : '离线' }}</span>
          </div>

          <a-badge :count="unreadCount" :offset="[-4, 4]">
            <a-button type="text" aria-label="打开消息与预警中心" @click="openMessages">
              <template #icon><BellOutlined style="font-size: 17px; color: #334155" /></template>
            </a-button>
          </a-badge>

          <a-dropdown>
            <button type="button" class="user-trigger">
              <a-avatar :size="26" style="background: #0f4c81; font-size: 12px">
                {{ user?.username?.charAt(0)?.toUpperCase() || 'A' }}
              </a-avatar>
              <span class="user-name">{{ user?.realName || user?.username || '管理员' }}</span>
            </button>
            <template #overlay>
              <a-menu>
                <a-menu-item disabled>角色：{{ (user?.roles || ['ADMIN']).join(', ') }}</a-menu-item>
                <a-menu-divider />
                <a-menu-item @click="logout">退出登录</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
        </div>
      </a-layout-header>

      <a-layout-content style="padding: 18px 20px; overflow: auto">
        <router-view />
      </a-layout-content>
    </a-layout>

    <!-- 消息与预警抽屉 -->
    <a-drawer v-model:open="msgOpen" title="消息与预警中心" width="440">
      <template #extra>
        <a-button size="small" @click="markAllRead">全部标为已读</a-button>
      </template>
      <a-list :data-source="messages" :locale="{ emptyText: '暂无预警或通知消息' }">
        <template #renderItem="{ item }">
          <a-list-item style="padding: 12px 0">
            <a-list-item-meta :description="item.content">
              <template #title>
                <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                  <a-badge :status="item.is_read ? 'default' : 'processing'" />
                  <a-tag :color="item.level === 'ERROR' ? 'red' : item.level === 'WARN' ? 'orange' : 'blue'" style="margin: 0">
                    {{ item.category }}
                  </a-tag>
                  <span style="font-weight: 600; color: #0f172a">{{ item.title }}</span>
                </div>
              </template>
            </a-list-item-meta>
          </a-list-item>
        </template>
      </a-list>
    </a-drawer>
  </a-layout>
</template>

<script setup lang="ts">
import { ref, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { notification } from 'ant-design-vue'
import {
  DatabaseOutlined, FolderOpenOutlined, ApartmentOutlined, ThunderboltOutlined,
  GlobalOutlined, FormOutlined, AppstoreOutlined, SafetyCertificateOutlined,
  SettingOutlined, BellOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'

const route = useRoute()
const router = useRouter()
const collapsed = ref(false)
const openKeys = ref<string[]>(['sub-p1', 'sub-ont', 'sub-ana', 'sub-gis3d'])
const msgOpen = ref(false)
const unreadCount = ref(0)
const wsConnected = ref(false)
const messages = ref<any[]>([])
const user = ref<any>(JSON.parse(localStorage.getItem('dc_user') || '{}'))
let ws: WebSocket | null = null

const onMenuClick = ({ key }: { key: string }) => {
  router.push({ name: key })
}

const loadMessages = async () => {
  try {
    const res: any = await http.get('/messages')
    messages.value = res.items || []
    unreadCount.value = res.unreadCount || 0
  } catch {
    // ignore
  }
}

const openMessages = async () => {
  msgOpen.value = true
  await loadMessages()
}

const markAllRead = async () => {
  await http.post('/messages/read-all')
  await loadMessages()
}

const logout = () => {
  localStorage.removeItem('dc_token')
  localStorage.removeItem('dc_user')
  router.push('/login')
}

onMounted(() => {
  loadMessages()
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
  ws = new WebSocket(`${protocol}//${location.host}/ws/messages`)
  ws.onopen = () => { wsConnected.value = true }
  ws.onclose = () => { wsConnected.value = false }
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
      }
    } catch {
      // ignore
    }
  }
})

onUnmounted(() => {
  ws?.close()
})
</script>

<style scoped>
.brand-header {
  height: 60px;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 0 18px;
  border-bottom: 1px solid var(--rail-border);
  overflow: hidden;
}

.brand-title {
  font-size: 14px;
  font-weight: 700;
  color: #f8fafc;
  line-height: 1.25;
  white-space: nowrap;
}

.brand-sub {
  font-size: 11px;
  color: #94a3b8;
  line-height: 1.2;
  white-space: nowrap;
}

.dc-topbar {
  background: var(--bg-surface);
  padding: 0 24px;
  height: 60px;
  line-height: normal;
  border-bottom: 1px solid var(--border-hairline);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.topbar-left {
  display: flex;
  align-items: baseline;
  gap: 14px;
  min-width: 0;
}

.topbar-title {
  margin: 0;
  font-size: 17px;
  font-weight: 700;
  color: var(--text-primary);
  white-space: nowrap;
}

.topbar-subtitle {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-shrink: 0;
}

.ws-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  padding: 3px 10px;
  border-radius: 999px;
}

.ws-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #94a3b8;
}

.ws-dot.online {
  background: var(--status-ok);
}

.user-trigger {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  background: transparent;
  border: 1px solid transparent;
  border-radius: 6px;
  padding: 4px 8px;
  cursor: pointer;
  color: var(--text-primary);
}

.user-trigger:hover {
  background: var(--bg-subtle);
  border-color: var(--border-hairline);
}

.user-name {
  font-size: 13px;
  font-weight: 500;
}
</style>
