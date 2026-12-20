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
  background:
    radial-gradient(circle at 18% 22%, rgba(22, 93, 255, 0.16), transparent 44%),
    radial-gradient(circle at 82% 78%, rgba(56, 189, 248, 0.08), transparent 40%),
    linear-gradient(160deg, #0b1226 0%, #0d1a3a 52%, #0a1022 100%);
}

.login-frame {
  width: min(980px, 100%);
  display: grid;
  grid-template-columns: minmax(0, 1.2fr) minmax(320px, 400px);
  gap: 0;
  border: 1px solid #263f66;
  border-radius: 14px;
  overflow: hidden;
  background: rgba(12, 24, 48, 0.88);
  box-shadow: 0 28px 80px rgba(2, 6, 18, 0.56);
}

.login-context {
  padding: 44px 40px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  background: linear-gradient(155deg, rgba(17, 31, 58, 0.72), rgba(10, 16, 34, 0.92));
  border-right: 1px solid #263f66;
}

.brand-lockup {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 28px;
}

.brand-mark {
  width: 38px;
  height: 38px;
  border-radius: 9px;
  display: grid;
  place-items: center;
  background: linear-gradient(120deg, #689fff, #306fff);
  color: #ffffff;
}

.brand-name {
  font-size: 14px;
  font-weight: 600;
  color: #c8d6e5;
}

.context-heading {
  margin: 0 0 14px;
  font-size: 28px;
  font-weight: 700;
  line-height: 1.3;
  color: #edf2ff;
  letter-spacing: -0.01em;
}

.context-copy {
  margin: 0 0 32px;
  max-width: 44ch;
  font-size: 14px;
  line-height: 1.7;
  color: #9cb0cc;
}

.capability-list {
  margin: 0;
  display: grid;
  gap: 16px;
}

.capability-list > div {
  padding-left: 14px;
  border-left: 2px solid #306fff;
}

.capability-list dt {
  font-size: 13px;
  font-weight: 600;
  color: #e9eff8;
  margin-bottom: 3px;
}

.capability-list dd {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: #8ea3c2;
}

.login-card {
  padding: 44px 36px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  background: #0c1830;
}

.card-head {
  margin-bottom: 24px;
}

.card-head h2 {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 700;
  color: #edf2ff;
}

.card-head p {
  margin: 0;
  font-size: 13px;
  color: #8ea3c2;
}

.login-alert {
  margin-bottom: 16px;
}

.login-submit {
  margin-top: 8px;
  height: 42px;
  font-weight: 600;
}

.login-footnote {
  margin: 20px 0 0;
  font-size: 12.5px;
  color: #8ea3c2;
  text-align: center;
}

.inline-link {
  border: none;
  background: none;
  padding: 0;
  color: #7fb0ff;
  cursor: pointer;
  font-size: 12.5px;
  text-decoration: underline;
  text-underline-offset: 3px;
}

.inline-link:hover {
  color: #bcd6ff;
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
    padding: 28px 22px;
    border-bottom: 1px solid #263f66;
  }
  .login-context {
    border-right: none;
    padding: 22px;
  }
  .brand-lockup {
    margin-bottom: 16px;
  }
  .context-heading {
    font-size: 20px;
    margin-bottom: 8px;
  }
  .context-copy {
    margin-bottom: 18px;
    font-size: 13px;
  }
  .capability-list {
    gap: 12px;
  }
}
</style>
