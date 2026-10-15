import { createRouter, createWebHistory } from 'vue-router'
import AppsView from './views/AppsView.vue'
import AppApisView from './views/AppApisView.vue'
import SqlAssetsView from './views/SqlAssetsView.vue'
import EditorView from './views/EditorView.vue'
import DatasourcesView from './views/DatasourcesView.vue'
import CallLogsView from './views/CallLogsView.vue'

export default createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'apps', component: AppsView },
    { path: '/datasources', name: 'datasources', component: DatasourcesView },
    { path: '/call-logs', name: 'call-logs', component: CallLogsView },
    { path: '/apps/:appId', name: 'app', component: AppApisView },
    { path: '/apps/:appId/sql-assets', name: 'sql-assets', component: SqlAssetsView },
    { path: '/apps/:appId/endpoints/new', name: 'endpoint-new', component: EditorView },
    { path: '/apps/:appId/endpoints/:endpointId', name: 'endpoint', component: EditorView },
  ],
})
