<template>
  <a-popover v-if="s.activeId && s.threadGrants.length > 0" trigger="click" placement="bottomRight">
    <template #content>
      <div class="grants-pop">
        <div class="grants-head">
          <strong>本会话已记住的精确授权（{{ s.threadGrants.length }}）</strong>
          <small>仅对完全相同的工具与参数生效，高危必问工具不支持记住</small>
        </div>
        <ul class="grants-list">
          <li v-for="g in s.threadGrants" :key="g.request_id" class="grants-item">
            <div class="grants-tool">
              <code>{{ shortTool(g.operation?.tool_name) }}</code>
            </div>
            <pre v-if="g.operation?.arguments" class="grants-args">{{ formatArgs(g.operation.arguments) }}</pre>
          </li>
        </ul>
        <div class="grants-foot">
          <a-button
            danger
            size="small"
            :loading="s.revokingGrants"
            @click="onRevoke"
          >
            撤销全部会话授权
          </a-button>
        </div>
      </div>
    </template>
    <button type="button" class="grants-pill" title="查看或撤销本会话已记住的操作授权">
      <SafetyCertificateOutlined />
      <span>已授权 {{ s.threadGrants.length }}</span>
    </button>
  </a-popover>
</template>

<script setup lang="ts">
import { message } from 'ant-design-vue'
import { SafetyCertificateOutlined } from '@ant-design/icons-vue'
import { aiV2State as s, revokeV2ApprovalGrants } from '../../stores/aiV2Store'

function shortTool(name?: string): string {
  if (!name) return 'unknown'
  return name.startsWith('omni_platform_') ? name.slice('omni_platform_'.length) : name
}

function formatArgs(args: unknown): string {
  try {
    const text = JSON.stringify(args, null, 2)
    return text.length > 260 ? text.slice(0, 260) + '…' : text
  } catch {
    return String(args)
  }
}

async function onRevoke() {
  try {
    const ok = await revokeV2ApprovalGrants()
    if (ok) message.success('已撤销本会话全部操作授权，下次执行将重新确认')
  } catch {
    message.error('撤销授权失败，请稍后重试')
  }
}
</script>

<style scoped>
.grants-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 9px;
  border-radius: 999px;
  border: 1px solid rgba(59, 130, 246, 0.35);
  background: var(--brand-soft, rgba(59, 130, 246, 0.14));
  color: var(--color-info, #60a5fa);
  font-size: 12px;
  white-space: nowrap;
}
.grants-pop {
  width: 320px;
  max-width: 82vw;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.grants-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.grants-head small {
  font-size: 12px;
  opacity: 0.72;
}
.grants-list {
  list-style: none;
  margin: 0;
  padding: 0;
  max-height: 220px;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.grants-item {
  padding: 6px 8px;
  border-radius: 6px;
  border: 1px solid rgba(148, 163, 184, 0.25);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.grants-tool code {
  font-size: 12px;
  font-weight: 600;
}
.grants-args {
  margin: 0;
  font-size: 11px;
  line-height: 1.4;
  white-space: pre-wrap;
  word-break: break-word;
  opacity: 0.82;
}
.grants-foot {
  display: flex;
  justify-content: flex-end;
  padding-top: 4px;
}
</style>
