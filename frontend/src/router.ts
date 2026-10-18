import { createRouter, createWebHistory } from 'vue-router'
import AppsView from './views/AppsView.vue'
import AppApisView from './views/AppApisView.vue'
import EditorView from './views/EditorView.vue'
import DatasourcesView from './views/DatasourcesView.vue'
import CallLogsView from './views/CallLogsView.vue'
import SqlSpecificationView from './views/SqlSpecificationView.vue'
import ModelServicesView from './views/ModelServicesView.vue'
import CacheManagementView from './views/CacheManagementView.vue'

export default createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'apps', component: AppsView },
    { path: '/datasources', name: 'datasources', component: DatasourcesView },
    { path: '/call-logs', name: 'call-logs', component: CallLogsView },
    { path: '/sql-specification', name: 'sql-specification', component: SqlSpecificationView },
    { path: '/model-services', name: 'model-services', component: ModelServicesView },
    { path: '/cache-management', name: 'cache-management', component: CacheManagementView },
    { path: '/models', redirect: '/model-services' },
    { path: '/apps/:appId', name: 'app', component: AppApisView },
    { path: '/apps/:appId/sql-assets', redirect: to => `/apps/${to.params.appId}` },
    { path: '/apps/:appId/endpoints/new', name: 'endpoint-new', component: EditorView },
    { path: '/apps/:appId/endpoints/:endpointId', name: 'endpoint', component: EditorView },
  ],
})
