<template>
  <div class="login-page">
    <div class="login-frame">
      <section class="login-context" aria-label="平台概览">
        <div class="brand-lockup">
          <span class="brand-mark" aria-hidden="true">
            <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor"
              stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <circle cx="12" cy="11.5" r="8.2" />
              <circle cx="12" cy="11.5" r="3.9" opacity="0.65" />
              <path d="M12 11.5 18.2 7.8" />
              <circle cx="18.2" cy="7.8" r="1.3" fill="currentColor" stroke="none" />
              <path d="M5.2 19.2c2.1-1.1 3.9-1.1 6 0s3.9 1.1 7.6 0" opacity="0.9" />
            </svg>
          </span>
          <span class="brand-name">OmniFusion 数据采集与治理平台</span>
        </div>

        <h1 class="context-heading">统一数据治理与智能协作工作台</h1>
        <p class="context-copy">
          接入多源数据库、文件、实时流与在线填报，在同一个平台内完成编排整编、质量核查、服务发布与对话式辅助治理。
        </p>

        <dl class="capability-list">
          <div>
            <dt>单一登录身份</dt>
            <dd>业务操作与 AI 助手沿用同一平台账号与权限校验，无需二次登录。</dd>
          </div>
          <div>
            <dt>可溯源执行</dt>
            <dd>所有创建、运行与整改均绑定真实任务实例与审计回执。</dd>
          </div>
          <div>
            <dt>跨页连续会话</dt>
            <dd>从统一问答页直达业务画布或表单，侧栏实时保留当前对话上下文。</dd>
          </div>
        </dl>
      </section>

      <section class="login-card" aria-label="账号登录">
        <div class="card-head">
          <h2>登录工作台</h2>
          <p>请输入 OmniFusion 平台账号与密码</p>
        </div>

        <a-alert
          v-if="errorText"
          type="error"
          show-icon
          :message="errorText"
          class="login-alert"
        />

        <a-form :model="form" layout="vertical" class="login-form" @finish="handleSubmit">
          <a-form-item
            label="用户名"
            name="username"
            :rules="[{ required: true, message: '请输入用户名' }]"
          >
            <a-input
              v-model:value="form.username"
              size="large"
              autocomplete="username"
              placeholder="输入登录名"
              autofocus
            />
          </a-form-item>

          <a-form-item
            label="密码"
            name="password"
            :rules="[{ required: true, message: '请输入密码' }]"
          >
            <a-input-password
              v-model:value="form.password"
              size="large"
              autocomplete="current-password"
              placeholder="输入密码"
            />
          </a-form-item>

          <a-button
            type="primary"
            html-type="submit"
            size="large"
            block
            :loading="busy"
            class="login-submit"
          >
            登录
          </a-button>
        </a-form>

        <p class="login-footnote">
          若当前环境启用了共享工作区模式，可直接
          <button type="button" class="inline-link" @click="enterWorkspace">进入平台首页</button>
        </p>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import http from '../api/http'
import { setSession } from '../api/session'

const router = useRouter()
const route = useRoute()
const form = reactive({ username: '', password: '' })
const busy = ref(false)
const errorText = ref('')

async function handleSubmit() {
  if (busy.value) return
  busy.value = true
  errorText.value = ''
  try {
    const res: any = await http.post('/auth/login', {
      username: form.username.trim(),
      password: form.password
    })
    setSession(res.token, res.user)
    const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')
      ? route.query.redirect
      : '/assistant'
    await router.replace(redirect)
  } catch (err: any) {
    errorText.value = err?.response?.data?.message || '用户名或密码不正确，请重试。'
  } finally {
    busy.value = false
  }
}

function enterWorkspace() {
  router.replace('/datasources')
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: var(--color-background);
}

.login-frame {
  width: min(960px, 100%);
  display: grid;
  grid-template-columns: minmax(0, 1.18fr) minmax(320px, 400px);
  gap: 0;
  border: 1px solid var(--color-border-strong);
  border-radius: 14px;
  overflow: hidden;
  background: var(--color-surface-1);
  box-shadow: 0 24px 64px rgba(0, 0, 0, 0.45);
}

.login-context {
  padding: 48px 40px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  background: var(--color-surface-0);
  border-right: 1px solid var(--color-border);
}

.brand-lockup {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 28px;
}

.brand-mark {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  background: var(--color-primary);
  color: #ffffff;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.16);
}

.brand-name {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-secondary);
}

.context-heading {
  margin: 0 0 12px;
  font-size: 26px;
  font-weight: 600;
  line-height: 1.3;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.context-copy {
  margin: 0 0 32px;
  max-width: 44ch;
  font-size: 14px;
  line-height: 1.65;
  color: var(--text-secondary);
}

.capability-list {
  margin: 0;
  display: grid;
  gap: 16px;
}

.capability-list > div {
  padding-left: 14px;
  border-left: 2px solid var(--color-border-strong);
}

.capability-list dt {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 4px;
}

.capability-list dd {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--text-muted);
}

.login-card {
  padding: 48px 36px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  background: var(--color-surface-1);
}

.card-head {
  margin-bottom: 24px;
}

.card-head h2 {
  margin: 0 0 6px;
  font-size: 20px;
  font-weight: 600;
  color: var(--text-primary);
}

.card-head p {
  margin: 0;
  font-size: 13px;
  color: var(--text-muted);
}

.login-alert {
  margin-bottom: 16px;
}

.login-submit {
  margin-top: 8px;
  height: 40px;
  font-weight: 500;
}

.login-footnote {
  margin: 20px 0 0;
  font-size: 12.5px;
  color: var(--text-muted);
  text-align: center;
}

.inline-link {
  border: none;
  background: none;
  padding: 0;
  color: var(--color-secondary);
  cursor: pointer;
  font-size: 12.5px;
  text-decoration: underline;
  text-underline-offset: 3px;
  transition: color 150ms var(--ease-out);
}

.inline-link:hover {
  color: #93c0ff;
}

@media (max-width: 820px) {
  .login-page {
    padding: 16px;
    align-items: start;
  }
  .login-frame {
    grid-template-columns: 1fr;
  }
  .login-card {
    order: -1;
    padding: 28px 24px;
    border-bottom: 1px solid var(--color-border);
  }
  .login-context {
    border-right: none;
    padding: 24px;
  }
  .brand-lockup {
    margin-bottom: 16px;
  }
  .context-heading {
    font-size: 20px;
    margin-bottom: 8px;
  }
  .context-copy {
    margin-bottom: 20px;
    font-size: 13px;
  }
  .capability-list {
    gap: 12px;
  }
}
</style>
