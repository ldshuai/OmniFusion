<template>
  <div class="login-shell">
    <!-- 左侧深石板工程视觉面板 -->
    <aside class="login-hero">
      <div class="hero-brand">
        <svg width="32" height="32" viewBox="0 0 28 28" fill="none" aria-hidden="true">
          <rect x="2" y="2" width="24" height="24" rx="6" fill="#0F4C81" stroke="#38BDF8" stroke-width="1.5" />
          <circle cx="14" cy="14" r="6.5" stroke="#BAE6FD" stroke-width="1.4" />
          <ellipse cx="14" cy="14" rx="3" ry="6.5" stroke="#38BDF8" stroke-width="1.2" />
          <path d="M7.5 14H20.5" stroke="#38BDF8" stroke-width="1.2" />
          <circle cx="19.5" cy="9.5" r="2" fill="#2DD4BF" />
        </svg>
        <span>多源数据融合与三维态势平台</span>
      </div>

      <div class="hero-main">
        <h1>集采治、动态本体融合与三维态势于一体的全栈智能工作台</h1>
        <p>贯通多源异构引接与 76 算子整编质检、动态本体建模与 OSDK/MCP 智能服务、图谱关联与 BI 大屏，以及 CesiumJS 三维时空态势感知与告警闭环。</p>

        <!-- 三大核心板块贯通架构简图 SVG -->
        <svg viewBox="0 0 460 120" class="pipeline-svg" role="img" aria-label="三大核心模块贯通架构示意">
          <defs>
            <linearGradient id="flowLine" x1="0%" y1="0%" x2="100%" y2="0%">
              <stop offset="0%" stop-color="#38BDF8" />
              <stop offset="100%" stop-color="#2DD4BF" />
            </linearGradient>
          </defs>
          <path d="M120 60 H170 M290 60 H340" stroke="url(#flowLine)" stroke-width="2" stroke-dasharray="4 4" />
          <rect x="8" y="32" width="112" height="56" rx="6" fill="#1E293B" stroke="#334155" />
          <text x="64" y="55" text-anchor="middle" fill="#F8FAFC" font-size="12" font-weight="600">数据采集与治理</text>
          <text x="64" y="73" text-anchor="middle" fill="#94A3B8" font-size="10">多源 / 流 / 爬虫 / 质检</text>

          <rect x="170" y="32" width="120" height="56" rx="6" fill="#0F4C81" stroke="#38BDF8" />
          <text x="230" y="55" text-anchor="middle" fill="#FFFFFF" font-size="12" font-weight="600">动态本体与融合</text>
          <text x="230" y="73" text-anchor="middle" fill="#BAE6FD" font-size="10">建模 / 图谱 / BI / MCP</text>

          <rect x="340" y="32" width="112" height="56" rx="6" fill="#1E293B" stroke="#0D9488" />
          <text x="396" y="55" text-anchor="middle" fill="#F8FAFC" font-size="12" font-weight="600">三维态势感知</text>
          <text x="396" y="73" text-anchor="middle" fill="#5EEAD4" font-size="10">3D 地球 / 轨迹 / 告警</text>
        </svg>

        <div class="capability-grid">
          <div class="cap-item"><strong>76 算子</strong><span>多源采治与国密安全</span></div>
          <div class="cap-item"><strong>本体 + MCP</strong><span>知识融合与图谱 BI</span></div>
          <div class="cap-item"><strong>3D GIS</strong><span>时空轨迹与电子围栏告警</span></div>
        </div>
      </div>

      <div class="hero-foot">OmniFusion 3D Platform v3.0 · PostGIS + DuckDB + Kafka + MinIO + CesiumJS</div>
    </aside>

    <!-- 右侧干净高对比度登录区 -->
    <main class="login-panel">
      <div class="login-box">
        <h2>登录控制台</h2>
        <p class="login-hint">输入您的平台账号进入数据融合与三维态势工作台</p>

        <a-form :model="form" layout="vertical" @finish="onLogin">
          <a-form-item label="用户名" name="username" :rules="[{ required: true, message: '请输入用户名' }]">
            <a-input
              v-model:value="form.username"
              size="large"
              autocomplete="username"
              placeholder="请输入用户名"
            />
          </a-form-item>
          <a-form-item label="密码" name="password" :rules="[{ required: true, message: '请输入密码' }]">
            <a-input-password
              v-model:value="form.password"
              size="large"
              autocomplete="current-password"
              placeholder="请输入密码"
            />
          </a-form-item>
          <a-button type="primary" html-type="submit" size="large" block :loading="loading" style="height: 44px; font-weight: 600">
            进入平台
          </a-button>
        </a-form>

        <div class="demo-cred">
          <span>默认演示管理员：</span>
          <code>admin</code> / <code>Admin@123</code>
        </div>
      </div>
    </main>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import http from '../api/http'

const router = useRouter()
const loading = ref(false)
const form = reactive({ username: 'admin', password: '' })

const onLogin = async () => {
  loading.value = true
  try {
    const res: any = await http.post('/auth/login', form)
    localStorage.setItem('dc_token', res.token)
    localStorage.setItem('dc_user', JSON.stringify(res.user))
    message.success('已登录平台')
    router.push('/')
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-shell {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 1.15fr 1fr;
}

@media (max-width: 900px) {
  .login-shell {
    grid-template-columns: 1fr;
  }
  .login-hero {
    display: none !important;
  }
}

.login-hero {
  background: #0f172a;
  color: #f8fafc;
  padding: 40px 56px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  border-right: 1px solid #1e293b;
}

.hero-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 16px;
  font-weight: 700;
}

.hero-main {
  max-width: 500px;
}

.hero-main h1 {
  font-size: 28px;
  line-height: 1.35;
  font-weight: 700;
  color: #ffffff;
  margin: 0 0 14px;
}

.hero-main p {
  font-size: 14px;
  line-height: 1.7;
  color: #94a3b8;
  margin: 0 0 28px;
}

.pipeline-svg {
  width: 100%;
  height: auto;
  margin-bottom: 24px;
}

.capability-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
}

.cap-item {
  background: rgba(30, 41, 59, 0.7);
  border: 1px solid #334155;
  border-radius: 8px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.cap-item strong {
  font-size: 18px;
  color: #38bdf8;
  font-variant-numeric: tabular-nums;
}

.cap-item span {
  font-size: 12px;
  color: #cbd5e1;
}

.hero-foot {
  font-size: 12px;
  color: #64748b;
  font-family: var(--font-mono);
}

.login-panel {
  background: var(--bg-surface);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px;
}

.login-box {
  width: 100%;
  max-width: 380px;
}

.login-box h2 {
  margin: 0 0 6px;
  font-size: 24px;
  font-weight: 700;
  color: var(--text-primary);
}

.login-hint {
  margin: 0 0 28px;
  font-size: 13px;
  color: var(--text-muted);
}

.demo-cred {
  margin-top: 20px;
  padding: 10px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  text-align: center;
}
</style>
