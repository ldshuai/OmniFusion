import { createApp } from 'vue'
import Antd from 'ant-design-vue'
import 'ant-design-vue/dist/reset.css'
import './style.css'
import App from './App.vue'
import router from './router'
import http from './api/http'
import { useSharedWorkspace } from './api/session'

async function start() {
  try {
    const principal = await http.get<never, { userId: number; roles: string[] }>('/auth/me')
    if (principal?.roles.includes('WORKSPACE')) useSharedWorkspace(principal.userId)
  } catch {
    // 普通部署允许访客直接进入页面，在账户菜单中登录。
  }
  createApp(App).use(Antd).use(router).mount('#app')
}

void start()
