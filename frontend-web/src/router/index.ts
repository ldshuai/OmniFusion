import { createRouter, createWebHistory } from 'vue-router'
import MainLayout from '../layouts/MainLayout.vue'
import { account } from '../api/session'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('../views/LoginView.vue'),
      meta: { title: '登录' }
    },
    {
      path: '/',
      component: MainLayout,
      redirect: '/datasources',
      children: [
        {
          path: 'assistant',
          name: 'assistant',
          component: () => import('../views/AiChatView.vue'),
          meta: { title: '数据治理助手', subtitle: '统一问答 · 工具过程 · 任务计划 · 原生记忆', requiresAuth: true }
        },
        {
          path: 'datasources',
          name: 'datasources',
          component: () => import('../views/DataSourceView.vue'),
          meta: { title: '数据源管理', subtitle: '关系型库 · 数仓检索 · Kafka/MQ/WS 实时通道' }
        },
        {
          path: 'files',
          name: 'files',
          component: () => import('../views/FileManageView.vue'),
          meta: { title: '非结构化文件', subtitle: 'MinIO 对象存储 · 文档与多媒体资产托管' }
        },
        {
          path: 'pipelines',
          name: 'pipelines',
          component: () => import('../views/PipelineHubView.vue'),
          meta: { title: '数据采集整编', subtitle: '离线 ETL · 实时流接入 · 网络爬虫统一编排' }
        },
        {
          path: 'pipelines/:mode/:id',
          name: 'pipeline-canvas',
          component: () => import('../views/PipelineCanvasView.vue'),
          meta: { title: '可视化编排画布', menuKey: 'pipelines', subtitle: 'Vue Flow 极简画布 · 自动排版 · 逐节点试跑' }
        },
        {
          path: 'etl',
          redirect: { path: '/pipelines', query: { mode: 'etl' } }
        },
        {
          path: 'realtime',
          redirect: { path: '/pipelines', query: { mode: 'realtime' } }
        },
        {
          path: 'spider',
          redirect: { path: '/pipelines', query: { mode: 'spider' } }
        },
        {
          path: 'form',
          name: 'form',
          component: () => import('../views/FormWorkbenchView.vue'),
          meta: { title: '数据填报采集', subtitle: '模板设计 · 在线/离线填报 · 审核入库 · 批量导入' }
        },
        {
          path: 'quality',
          name: 'quality',
          component: () => import('../views/QualityDashboardView.vue'),
          meta: { title: '数据质量管理', subtitle: '质量监控驾驶舱 · 规则引擎 · 异常在线回写整改' }
        },
        {
          path: 'portal',
          name: 'portal',
          component: () => import('../views/DataPortalView.vue'),
          meta: { title: '数据门户', subtitle: '数据产品门户 · 多维标签检索与在线消费 · 个人工作台' }
        },
        {
          path: 'service-dev',
          name: 'service-dev',
          component: () => import('../views/DataServiceDevView.vue'),
          meta: { title: '数据服务开发', subtitle: '数据资源管理 · 接口封装开发 · 产品与标签发布 · 运行监控与治理' }
        },
        {
          path: 'automate',
          name: 'automate',
          component: () => import('../views/AutomateView.vue'),
          meta: { title: '自动化规则', subtitle: '事件监听、定时扫描、模拟触发与运行日志' }
        },
        {
          path: 'bi/dashboard',
          name: 'bi-dashboard',
          component: () => import('../views/BiDashboardView.vue'),
          meta: { title: '数据可视化 BI', subtitle: '多源数据集目录管理、指标聚合与看板' }
        },
        {
          path: 'gis/situation',
          name: 'gis-situation',
          component: () => import('../views/Situation3DView.vue'),
          meta: { title: '三维情势主工作台', subtitle: 'CesiumJS 2D/3D 态势地球、轨迹回放与专题' }
        },
        {
          path: 'gis/alerts',
          name: 'gis-alerts',
          component: () => import('../views/GisAlertModelView.vue'),
          meta: { title: '时空告警管控台', subtitle: '时空告警编排、等级统计与地图回溯' }
        },
        {
          path: 'admin',
          name: 'admin',
          component: () => import('../views/AdminView.vue'),
          meta: { title: '系统与权限管理', subtitle: 'RBAC 角色权限分配与平台操作账号管理', requiresAuth: true }
        }
      ]
    }
  ]
})

const SYSTEM_TITLE = 'OmniFusion 数据采集与治理平台'

router.beforeEach((to) => {
  if (to.meta?.requiresAuth && !account.value) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  return true
})

router.afterEach((to) => {
  const pageTitle = to.meta?.title as string | undefined
  document.title = pageTitle ? `${pageTitle} - ${SYSTEM_TITLE}` : SYSTEM_TITLE
})

export default router
