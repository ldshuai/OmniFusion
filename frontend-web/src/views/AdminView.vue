<template>
  <div class="workspace-frame admin-workspace">
    <a-tabs class="dc-workspace-tabs">
      <a-tab-pane key="users" tab="用户管理">
        <div class="workspace-toolbar">
          <span class="toolbar-desc">平台账号与角色绑定，共 {{ users.length }} 个账号</span>
          <a-button type="primary" @click="modalOpen = true">新增用户</a-button>
        </div>
        <div class="admin-table-wrap">
          <a-table :dataSource="users" :columns="userCols" rowKey="id" :pagination="false">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'roles'">
                <div class="role-badge-list">
                  <span v-for="r in record.roles" :key="r" class="dc-badge tone-blue">{{ r }}</span>
                </div>
              </template>
              <template v-else-if="column.dataIndex === 'created_at'">
                <span class="mono-text muted-cell">{{ record.created_at }}</span>
              </template>
            </template>
          </a-table>
        </div>
      </a-tab-pane>
      <a-tab-pane key="roles" tab="角色列表">
        <div class="workspace-toolbar">
          <span class="toolbar-desc">RBAC 角色定义，共 {{ roles.length }} 项</span>
        </div>
        <div class="admin-table-wrap">
          <a-table :dataSource="roles" :columns="roleCols" rowKey="id" :pagination="false">
            <template #bodyCell="{ column, record }">
              <template v-if="column.dataIndex === 'code'">
                <span class="dc-code-chip">{{ record.code }}</span>
              </template>
            </template>
          </a-table>
        </div>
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

<style scoped>
.admin-workspace {
  min-height: calc(100vh - var(--header-height, 56px));
}

.toolbar-desc {
  font-size: 13px;
  color: var(--text-muted);
}

.admin-table-wrap {
  padding: 0;
}

.role-badge-list {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.muted-cell {
  font-size: 12px;
  color: var(--text-muted);
}
</style>
