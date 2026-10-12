<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'

const route = useRoute()
const router = useRouter()
const onSources = computed(() => route.path.startsWith('/datasources'))
const onEditor = computed(() => route.name === 'endpoint' || route.name === 'endpoint-new')
const onApis = computed(() => !onSources.value)
</script>

<template>
  <div class="shell" :class="{ 'editor-shell': onEditor }">
    <header class="topbar">
      <div class="logo"><div class="mark">页</div>灵页 · 接口工厂</div>
      <div class="topbar-right">
        <label class="top-search">
          <span class="top-search-ico" aria-hidden="true">🔍</span>
          <input type="search" placeholder="搜索接口 / 应用" />
        </label>
        <button class="top-icon-btn" type="button" title="通知" aria-label="通知">🔔</button>
        <div class="user-chip" title="当前用户">
          <span class="user">张</span>
          <span class="user-name">张三</span>
        </div>
      </div>
    </header>
    <div class="body">
      <aside class="nav-aside">
        <button type="button" :class="{ on: onApis }" @click="router.push('/')">
          <span class="nav-ico" aria-hidden="true">⬡</span>接口管理
        </button>
        <button type="button" :class="{ on: onSources }" @click="router.push('/datasources')">
          <span class="nav-ico" aria-hidden="true">🗄</span>数据源管理
        </button>
        <button type="button" class="nav-disabled" disabled title="建设中">
          <span class="nav-ico" aria-hidden="true">▤</span>模板中心
        </button>
        <button type="button" class="nav-disabled" disabled title="建设中">
          <span class="nav-ico" aria-hidden="true">★</span>我的收藏
        </button>
        <button type="button" class="nav-disabled" disabled title="建设中">
          <span class="nav-ico" aria-hidden="true">☰</span>操作日志
        </button>
        <button type="button" class="nav-disabled" disabled title="建设中">
          <span class="nav-ico" aria-hidden="true">⚙</span>系统设置
        </button>
      </aside>
      <main>
        <router-view />
      </main>
    </div>
  </div>
</template>
