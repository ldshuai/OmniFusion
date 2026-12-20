import { shallowRef } from 'vue'

export interface Account {
  id: number
  username: string
  realName?: string
  roles: string[]
}

function storedAccount(): Account | null {
  if (!localStorage.getItem('dc_token')) return null
  try {
    const value = JSON.parse(localStorage.getItem('dc_user') || 'null')
    return value?.id && value.username ? value : null
  } catch {
    return null
  }
}

export const account = shallowRef<Account | null>(storedAccount())

export function useSharedWorkspace(id: number) {
  clearSession()
  account.value = { id, username: 'shared-workspace', realName: '共享工作区', roles: ['WORKSPACE'] }
}

export function setSession(token: string, user: Account) {
  localStorage.setItem('dc_user', JSON.stringify(user))
  localStorage.setItem('dc_token', token)
  account.value = user
}

export function clearSession() {
  localStorage.removeItem('dc_token')
  localStorage.removeItem('dc_user')
  sessionStorage.removeItem('omni_ai_active_conv')
  sessionStorage.removeItem('omni_tab_id')
  for (let i = sessionStorage.length - 1; i >= 0; i--) {
    const k = sessionStorage.key(i)
    if (k && k.startsWith('omni_ai_session_token:')) {
      sessionStorage.removeItem(k)
    }
  }
  account.value = null
}

window.addEventListener('storage', ({ key }) => {
  if (account.value?.roles.includes('WORKSPACE')) return
  if (key === 'dc_token' || key === 'dc_user' || key === null) account.value = storedAccount()
})

export function canReview(assignedId?: number | null) {
  const user = account.value
  return !!user && (user.id === assignedId || user.roles.some(role => ['ADMIN', 'AUDITOR', 'WORKSPACE'].includes(role)))
}
