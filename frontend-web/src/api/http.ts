import axios from 'axios'
import { message } from 'ant-design-vue'
import { clearSession } from './session'

declare module 'axios' {
  interface AxiosRequestConfig {
    silent?: boolean
  }
}

const http = axios.create({
  baseURL: '/api',
  timeout: 30000
})

http.interceptors.request.use((config) => {
  const token = localStorage.getItem('dc_token')
  if (token) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (resp) => {
    const body = resp.data
    if (body && typeof body.code === 'number' && body.code !== 0) {
      if (!resp.config.silent) message.error(body.message || '请求失败')
      return Promise.reject(new Error(body.message || '请求失败'))
    }
    return body?.data !== undefined ? body.data : body
  },
  (err) => {
    const token = localStorage.getItem('dc_token')
    if (err.response?.status === 401 && token && err.config?.headers?.Authorization === `Bearer ${token}` && err.config.url !== '/auth/login') {
      clearSession()
      message.info('会话已过期，已切换为访客。')
    } else if (err.response?.status !== 401 || err.config?.url === '/auth/login') {
      if (!err.config?.silent) message.error(err.response?.data?.message || err.message || '网络异常')
    }
    return Promise.reject(err)
  }
)

export default http
