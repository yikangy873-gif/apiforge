<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Layers, Database, Search, Bell, ScrollText, FileCode, Cpu, DatabaseZap } from 'lucide-vue-next'

const route = useRoute()
const router = useRouter()
const onSources = computed(() => route.path === '/datasources' || route.path.startsWith('/datasources/'))
const onCallLogs = computed(() => route.path === '/call-logs' || route.path.startsWith('/call-logs/'))
const onSqlSpec = computed(() => route.path === '/sql-specification' || route.path.startsWith('/sql-specification/'))
const onModelServices = computed(() => route.path === '/model-services' || route.path.startsWith('/model-services/') || route.path === '/models' || route.path.startsWith('/models/'))
const onCacheManagement = computed(() => route.path === '/cache-management' || route.path.startsWith('/cache-management/'))
const onEditor = computed(() => route.name === 'endpoint' || route.name === 'endpoint-new')
const onApis = computed(() => !onSources.value && !onCallLogs.value && !onSqlSpec.value && !onModelServices.value && !onCacheManagement.value)
</script>

<template>
  <div class="shell" :class="{ 'editor-shell': onEditor }">
    <header class="topbar">
      <div class="logo"><div class="mark">页</div>灵页 · 接口工厂</div>
      <div class="topbar-right">
        <label class="top-search">
          <Search class="top-search-ico" :size="14" aria-hidden="true" />
          <input type="search" placeholder="搜索接口 / 应用" />
        </label>
        <button class="top-icon-btn" type="button" title="通知" aria-label="通知">
          <Bell :size="15" />
        </button>
        <div class="user-chip" title="当前用户">
          <span class="user">张</span>
          <span class="user-name">张三</span>
        </div>
      </div>
    </header>
    <div class="body">
      <aside class="nav-aside">
        <button type="button" :class="{ on: onApis }" @click="router.push('/')">
          <Layers class="nav-ico" :size="16" aria-hidden="true" />
          <span>接口管理</span>
        </button>
        <button type="button" :class="{ on: onCacheManagement }" @click="router.push('/cache-management')">
          <DatabaseZap class="nav-ico" :size="16" aria-hidden="true" />
          <span>缓存管理</span>
        </button>
        <button type="button" :class="{ on: onSources }" @click="router.push('/datasources')">
          <Database class="nav-ico" :size="16" aria-hidden="true" />
          <span>数据源管理</span>
        </button>
        <button type="button" :class="{ on: onCallLogs }" @click="router.push('/call-logs')">
          <ScrollText class="nav-ico" :size="16" aria-hidden="true" />
          <span>日志管理</span>
        </button>
        <button type="button" :class="{ on: onSqlSpec }" @click="router.push('/sql-specification')">
          <FileCode class="nav-ico" :size="16" aria-hidden="true" />
          <span>SQL 规范</span>
        </button>
        <button type="button" :class="{ on: onModelServices }" @click="router.push('/model-services')">
          <Cpu class="nav-ico" :size="16" aria-hidden="true" />
          <span>模型管理</span>
        </button>
      </aside>
      <main>
        <router-view />
      </main>
    </div>
  </div>
</template>
