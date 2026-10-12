import { createRouter, createWebHistory } from 'vue-router'
import AppsView from './views/AppsView.vue'
import AppApisView from './views/AppApisView.vue'
import EditorView from './views/EditorView.vue'
import DatasourcesView from './views/DatasourcesView.vue'

export default createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/', name: 'apps', component: AppsView },
    { path: '/datasources', name: 'datasources', component: DatasourcesView },
    { path: '/apps/:appId', name: 'app', component: AppApisView },
    { path: '/apps/:appId/endpoints/new', name: 'endpoint-new', component: EditorView },
    { path: '/apps/:appId/endpoints/:endpointId', name: 'endpoint', component: EditorView },
  ],
})
