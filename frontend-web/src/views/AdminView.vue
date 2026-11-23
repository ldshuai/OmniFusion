<template>
  <div class="page-card">
    <a-tabs>
      <a-tab-pane key="users" tab="用户管理">
        <div style="margin-bottom: 16px">
          <a-button type="primary" @click="modalOpen = true">新增用户</a-button>
        </div>
        <a-table :dataSource="users" :columns="userCols" rowKey="id" :pagination="false">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'roles'">
              <a-tag v-for="r in record.roles" :key="r" color="blue">{{ r }}</a-tag>
            </template>
          </template>
        </a-table>
      </a-tab-pane>
      <a-tab-pane key="roles" tab="角色列表">
        <a-table :dataSource="roles" :columns="roleCols" rowKey="id" :pagination="false" />
      </a-tab-pane>
    </a-tabs>

    <a-modal v-model:open="modalOpen" title="新增用户" @ok="createUser">
      <a-form :model="form" layout="vertical">
        <a-form-item label="用户名" required><a-input v-model:value="form.username" /></a-form-item>
        <a-form-item label="姓名"><a-input v-model:value="form.realName" /></a-form-item>
        <a-form-item label="初始密码" required><a-input-password v-model:value="form.password" /></a-form-item>
        <a-form-item label="分配角色">
          <a-select v-model:value="form.roleCode">
            <a-select-option v-for="r in roles" :key="r.code" :value="r.code">{{ r.name }} ({{ r.code }})</a-select-option>
          </a-select>
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const users = ref<any[]>([])
const roles = ref<any[]>([])
const modalOpen = ref(false)
const form = reactive({ username: '', realName: '', password: '', roleCode: 'OPERATOR' })

const userCols = [
  { title: 'ID', dataIndex: 'id', width: 70 },
  { title: '用户名', dataIndex: 'username' },
  { title: '姓名', dataIndex: 'real_name' },
  { title: '角色', key: 'roles' },
  { title: '创建时间', dataIndex: 'created_at' }
]
const roleCols = [
  { title: 'ID', dataIndex: 'id', width: 70 },
  { title: '角色编码', dataIndex: 'code' },
  { title: '角色名称', dataIndex: 'name' },
  { title: '说明', dataIndex: 'description' }
]

const load = async () => {
  users.value = (await http.get('/admin/users')) as any
  roles.value = (await http.get('/admin/roles')) as any
}

const createUser = async () => {
  await http.post('/admin/users', form)
  message.success('用户创建成功')
  modalOpen.value = false
  Object.assign(form, { username: '', realName: '', password: '', roleCode: 'OPERATOR' })
  load()
}

onMounted(load)
</script>
