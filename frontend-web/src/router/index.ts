import { createRouter, createWebHistory } from 'vue-router'
import MainLayout from '../layouts/MainLayout.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('../views/LoginView.vue')
    },
    {
      path: '/',
      component: MainLayout,
      redirect: '/datasources',
      children: [
        {
          path: 'datasources',
          name: 'datasources',
          component: () => import('../views/DataSourceView.vue'),
          meta: { title: '多源数据源管理', subtitle: '统一纳管关系型数据库、数仓与检索引擎，支持连接测试、查询过滤与字段统计' }
        },
        {
          path: 'files',
          name: 'files',
          component: () => import('../views/FileManageView.vue'),
          meta: { title: '非结构化文件管理', subtitle: '基于 MinIO 集中管理音视频、文档、CSV、Excel 与 JSON 文件并支持在线预览' }
        },
        {
          path: 'etl',
          name: 'etl',
          component: () => import('../views/EtlWorkbenchView.vue'),
          meta: { title: '数据整编工作台', subtitle: '拖拽编排 8 大类 76 个算子，支持参数检查、预运行预览与 Quartz 定时调度' }
        },
        {
          path: 'realtime',
          name: 'realtime',
          component: () => import('../views/RealtimeWorkbenchView.vue'),
          meta: { title: '实时数据接入', subtitle: '接入 Kafka / RabbitMQ / WebSocket 实时流，支持 JSON 扁平化与动态表自适应加列' }
        },
        {
          path: 'spider',
          name: 'spider',
          component: () => import('../views/SpiderWorkbenchView.vue'),
          meta: { title: '网络爬虫采集', subtitle: '零代码可视化编排分页循环与条件流转，支持 CSS / XPath / JsonPath / 正则提取' }
        },
        {
          path: 'form',
          name: 'form',
          component: () => import('../views/FormWorkbenchView.vue'),
          meta: { title: '数据填报采集', subtitle: '双模式表单设计、Excel/HTML 离线填报、审核流转与批量导入异常处理' }
        },
        {
          path: 'portal',
          name: 'portal',
          component: () => import('../views/DataPortalView.vue'),
          meta: { title: '数据服务与门户', subtitle: '资源 Profiling、Open-API 动态网关封装、四类数据产品与多维标签门户检索' }
        },
        {
          path: 'quality',
          name: 'quality',
          component: () => import('../views/QualityDashboardView.vue'),
          meta: { title: '数据质量管理', subtitle: '跨表多规则定时质检、评分趋势大盘、阈值预警与错误数据在线编辑回写' }
        },
        // ==================== 第二部分：数据融合展现模块 ====================
        {
          path: 'ontology/model',
          name: 'ont-model',
          component: () => import('../views/OntologyModelView.vue'),
          meta: { title: '动态本体建模', subtitle: '独立数据空间、可视化拖拽设计对象/关系/镜像、公共属性跨对象统计与一键布局' }
        },
        {
          path: 'ontology/mapping',
          name: 'ont-mapping',
          component: () => import('../views/OntologyMappingView.vue'),
          meta: { title: '动态本体映射', subtitle: '可视化拖拽映射多源表至对象/关系、DuckDB 过滤打标、知识融合与 Quartz 调度' }
        },
        {
          path: 'ontology/manage',
          name: 'ont-manage',
          component: () => import('../views/OntologyManageView.vue'),
          meta: { title: '动态本体管理', subtitle: '本体总览、对象/关系档案、条件图标、Python AST 函数、动作类型与状态模型' }
        },
        {
          path: 'ontology/osdk-mcp',
          name: 'osdk-mcp',
          component: () => import('../views/OsdkMcpView.vue'),
          meta: { title: 'OSDK 与 MCP 工具', subtitle: '强类型 Python OSDK 生成下载/动态客户端 + 标准 MCP 自动工具发布与审计' }
        },
        {
          path: 'ontology/automate',
          name: 'automate',
          component: () => import('../views/AutomateView.vue'),
          meta: { title: '实时监控与感知', subtitle: 'Spring Event 实时监听、8 类触发条件、多层嵌套过滤与 before/after 动作透传' }
        },
        {
          path: 'graph/analysis',
          name: 'graph-analysis',
          component: () => import('../views/GraphAnalysisView.vue'),
          meta: { title: '对象关联分析', subtitle: '交互式图谱画布、6 种布局/6 种扩线、时间轴滑窗播放、5 大图算法与 Undo/Redo' }
        },
        {
          path: 'graph/explore',
          name: 'object-explore',
          component: () => import('../views/ObjectExploreView.vue'),
          meta: { title: '对象探索分析', subtitle: '全本体自由文本搜索、ECharts 图表联动动态筛选、表图切换与可编辑全息档案' }
        },
        {
          path: 'bi/dashboard',
          name: 'bi-dashboard',
          component: () => import('../views/BiDashboardView.vue'),
          meta: { title: '数据可视化 BI', subtitle: '多源数据集目录管理、8 种指标聚合、16 种图表(水波/瀑布/仪表盘)与自由拖拽联动大屏' }
        },
        // ==================== 第三部分：三维信息呈现分模块 ====================
        {
          path: 'gis/situation',
          name: 'gis-situation',
          component: () => import('../views/Situation3DView.vue'),
          meta: { title: '三维情势主工作台', subtitle: 'CesiumJS 2D/3D 态势地球、动态本体自动上图、时空轨迹回放、标绘测量与自定义专题' }
        },
        {
          path: 'gis/alerts',
          name: 'gis-alerts',
          component: () => import('../views/GisAlertModelView.vue'),
          meta: { title: '时空告警管控台', subtitle: 'AntV X6 拖拽式时空告警编排（聚集/驶入驶出/区域）、等级统计排名与地图回溯' }
        },
        {
          path: 'admin',
          name: 'admin',
          component: () => import('../views/AdminView.vue'),
          meta: { title: '系统与权限管理', subtitle: 'RBAC 角色权限分配与平台操作账号管理' }
        }
      ]
    }
  ]
})

const SYSTEM_TITLE = '多源数据融合与三维态势平台'

router.beforeEach((to, _from, next) => {
  const token = localStorage.getItem('dc_token')
  if (to.path !== '/login' && !token) {
    next('/login')
  } else {
    next()
  }
})

router.afterEach((to) => {
  const pageTitle = to.meta?.title as string | undefined
  document.title = pageTitle ? `${pageTitle} - ${SYSTEM_TITLE}` : SYSTEM_TITLE
})

export default router
