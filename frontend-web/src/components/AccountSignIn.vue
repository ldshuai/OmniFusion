<template>
  <a-modal open title="登录账户" :footer="null" :width="360" @cancel="emit('close')">
    <a-form :model="form" layout="vertical" @finish="submit">
      <a-form-item label="用户名" name="username" :rules="[{ required: true, message: '请输入用户名' }]">
        <a-input v-model:value="form.username" autocomplete="username" />
      </a-form-item>
      <a-form-item label="密码" name="password" :rules="[{ required: true, message: '请输入密码' }]">
        <a-input-password v-model:value="form.password" autocomplete="current-password" />
      </a-form-item>
      <a-button block type="primary" html-type="submit" :loading="busy">登录</a-button>
    </a-form>
  </a-modal>
</template>

<script setup lang="ts">
import { onUnmounted, reactive, ref } from 'vue'
import http from '../api/http'
import { setSession } from '../api/session'

const emit = defineEmits<{ close: [] }>()
const form = reactive({ username: '', password: '' })
const busy = ref(false)
let closed = false
onUnmounted(() => { closed = true })

async function submit() {
  if (busy.value) return
  busy.value = true
  try {
    const res: any = await http.post('/auth/login', form)
    if (!closed) {
      setSession(res.token, res.user)
      emit('close')
    }
  } catch {
    // The HTTP client displays the server's error and the form remains editable.
  } finally {
    busy.value = false
  }
}
</script>
