<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  Plus, Trash2, Layers, Search, FolderKanban, FolderPlus,
  ArrowRight, AlertTriangle, X, Database
} from 'lucide-vue-next'
import * as api from '../api/client'
import type { App } from '../types'

const router = useRouter()
const apps = ref<App[]>([])
const loading = ref(true)
const open = ref(false)
const name = ref('')
const code = ref('')
const error = ref('')
const search = ref('')

// Deletion modal state
const appToDelete = ref<App | null>(null)
const deleting = ref(false)

async function reload() {
  loading.value = true
  try {
    apps.value = await api.listApps()
  } finally {
    loading.value = false
  }
}

onMounted(reload)

const filteredApps = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return apps.value
  return apps.value.filter(a =>
    a.name.toLowerCase().includes(q) || a.code.toLowerCase().includes(q)
  )
})

const totalEndpoints = computed(() => {
  return apps.value.reduce((acc, a) => acc + (a.endpointCount || 0), 0)
})

function reset() {
  name.value = ''
  code.value = ''
  error.value = ''
  open.value = true
}

async function create() {
  error.value = ''
  if (!name.value.trim()) {
    error.value = '请输入应用名称'
    return
  }
  if (!code.value.trim()) {
    error.value = '请输入应用标识（如 orders）'
    return
  }
  try {
    const app = await api.createApp({ name: name.value.trim(), code: code.value.trim() })
    open.value = false
    await router.push(`/apps/${app.id}`)
  } catch (err) {
    error.value = err instanceof Error ? err.message : '创建失败'
  }
}

function promptDelete(app: App) {
  appToDelete.value = app
}

async function confirmDelete() {
  if (!appToDelete.value || deleting.value) return
  deleting.value = true
  try {
    await api.deleteApp(appToDelete.value.id)
    appToDelete.value = null
    await reload()
  } catch (err) {
    error.value = err instanceof Error ? err.message : '删除失败'
  } finally {
    deleting.value = false
  }
}
</script>

<template>
  <div class="apps-page-container">
    <!-- Header banner -->
    <header class="page-hero">
      <div class="hero-left">
        <div class="hero-title-row">
          <div class="hero-badge-icon">
            <FolderKanban :size="20" />
          </div>
          <div>
            <h1>应用管理</h1>
            <p class="hero-sub">管理业务应用及接口命名空间，每个应用独立挂载多个 SQL 接口与数据源配置。</p>
          </div>
        </div>
      </div>

      <div class="hero-actions">
        <div class="search-input-box">
          <Search :size="14" class="search-ico" />
          <input
            v-model="search"
            type="search"
            placeholder="搜索应用名称或标识..."
          />
        </div>
        <button class="btn btn-primary-hero" @click="reset">
          <Plus :size="15" /> 新建应用
        </button>
      </div>
    </header>

    <!-- Stats row -->
    <div class="stats-overview-bar">
      <div class="stat-item">
        <span class="stat-label">业务应用数</span>
        <span class="stat-num">{{ apps.length }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">挂载接口总数</span>
        <span class="stat-num color-blue">{{ totalEndpoints }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">数据库引擎</span>
        <span class="stat-badge"><Database :size="11" /> PostgreSQL</span>
      </div>
    </div>

    <!-- Application Cards Grid -->
    <div v-if="loading" class="empty-loading">
      <p>正在加载应用列表…</p>
    </div>
    <div v-else-if="filteredApps.length" class="app-card-grid">
      <article
        v-for="app in filteredApps"
        :key="app.id"
        class="app-card"
        @click="router.push(`/apps/${app.id}`)"
      >
        <div class="app-card-top">
          <div class="app-avatar-box">
            <span>{{ app.name.slice(0, 2) }}</span>
          </div>
          <div class="app-meta">
            <h3 class="app-name" :title="app.name">{{ app.name }}</h3>
            <code class="app-code-chip">{{ app.code }}</code>
          </div>
          <button
            class="app-card-del-btn"
            title="删除应用"
            aria-label="删除应用"
            @click.stop="promptDelete(app)"
          >
            <Trash2 :size="14" />
          </button>
        </div>

        <div class="app-card-middle">
          <div class="endpoint-pill">
            <Layers :size="13" class="pill-ico" />
            <span>{{ app.endpointCount }} 个接口</span>
          </div>
        </div>

        <div class="app-card-footer">
          <span class="app-enter-hint">进入应用管理</span>
          <ArrowRight :size="14" class="enter-arrow" />
        </div>
      </article>
    </div>

    <!-- Empty state -->
    <div v-else class="page-empty-box">
      <div class="empty-icon-wrap">
        <FolderPlus :size="32" />
      </div>
      <h3>{{ search ? '未找到匹配的应用' : '尚未创建任何业务应用' }}</h3>
      <p>{{ search ? '请尝试更换关键词搜索，或清除搜索框。' : '先新建一个业务应用，随后即可在应用下创建 SQL 接口与配置数据源。' }}</p>
      <button v-if="!search" class="btn" @click="reset">
        <Plus :size="14" /> 立即新建应用
      </button>
      <button v-else class="btn ghost btn-sm" @click="search = ''">
        清除搜索条件
      </button>
    </div>

    <!-- Create App Modal Dialog -->
    <div v-if="open" class="modal-shade" @click.self="open = false">
      <section class="modal-dialog app-create-dialog" role="dialog" aria-modal="true" aria-label="新建应用">
        <div class="dialog-header">
          <div class="dialog-title-group">
            <FolderPlus :size="18" class="dialog-ico" />
            <div>
              <h3>新建业务应用</h3>
              <p class="dialog-desc">应用作为接口的命名空间与权限边界</p>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="open = false">
            <X :size="16" />
          </button>
        </div>

        <div class="dialog-body">
          <div class="form-field-group">
            <label class="form-label">
              <span>应用显示名称 <b class="req">*</b></span>
              <input
                v-model="name"
                autofocus
                placeholder="例如：订单中心、用户服务"
                @keydown.enter="create"
              />
            </label>
            <span class="field-help">用于在列表中识别此应用的中文可读名称</span>
          </div>

          <div class="form-field-group">
            <label class="form-label">
              <span>唯一标识代码 (Code) <b class="req">*</b></span>
              <input
                v-model="code"
                placeholder="例如：orders、user_service"
                @keydown.enter="create"
              />
            </label>
            <span class="field-help">英文小写、数字或下划线，作为路由与分组前缀</span>
          </div>

          <p v-if="error" class="badbox">{{ error }}</p>
        </div>

        <div class="dialog-footer">
          <button type="button" class="btn ghost btn-sm" @click="open = false">取消</button>
          <button type="button" class="btn btn-sm" @click="create">创建并进入</button>
        </div>
      </section>
    </div>

    <!-- Confirm Delete Modal Dialog -->
    <div v-if="appToDelete" class="modal-shade confirm-modal-shade" @click.self="appToDelete = null">
      <section class="modal-dialog confirm-dialog" role="dialog" aria-modal="true" aria-label="确认删除应用">
        <div class="confirm-dialog-header">
          <div class="confirm-icon-wrap danger">
            <AlertTriangle :size="20" />
          </div>
          <div class="confirm-title-box">
            <h3 class="confirm-title">确认删除应用</h3>
            <span class="confirm-sub">高危操作：此操作不可撤销</span>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="appToDelete = null">
            <X :size="16" />
          </button>
        </div>

        <div class="confirm-dialog-body">
          <p class="confirm-dialog-text">
            确定删除应用 <strong>「{{ appToDelete.name }}」</strong>（<code>{{ appToDelete.code }}</code>）？
          </p>
          <p v-if="appToDelete.endpointCount" class="del-warn-note">
            ⚠️ 注意：该应用下包含 <strong>{{ appToDelete.endpointCount }}</strong> 个已配置的接口，删除应用将一并彻底移除它们！
          </p>
        </div>

        <div class="confirm-dialog-footer">
          <button type="button" class="btn ghost btn-sm" :disabled="deleting" @click="appToDelete = null">
            取消
          </button>
          <button
            type="button"
            class="btn btn-sm danger"
            :disabled="deleting"
            @click="confirmDelete"
          >
            {{ deleting ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.apps-page-container {
  width: 100%;
  margin: 0;
}

/* Hero Section */
.page-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.hero-badge-icon {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #dbeafe;
  display: grid;
  place-items: center;
}

.hero-title-row h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: #0f172a;
}

.hero-sub {
  margin: 3px 0 0;
  font-size: 13px;
  color: #64748b;
}

.hero-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.search-input-box {
  position: relative;
  display: flex;
  align-items: center;
}

.search-input-box .search-ico {
  position: absolute;
  left: 10px;
  color: #94a3b8;
  pointer-events: none;
}

.search-input-box input {
  padding: 8px 12px 8px 30px;
  font-size: 13px;
  border: 1px solid #cbd5e1;
  border-radius: 8px;
  background: #ffffff;
  width: 220px;
  outline: none;
  transition: all 0.15s;
}

.search-input-box input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
  width: 260px;
}

.btn-primary-hero {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  background: #0052d9;
  color: #ffffff;
  border: none;
  border-radius: 8px;
  padding: 8px 16px;
  font-size: 13.5px;
  font-weight: 550;
  cursor: pointer;
  transition: background 0.15s;
}

.btn-primary-hero:hover {
  background: #0043b3;
}

/* Stats Overview Bar */
.stats-overview-bar {
  display: flex;
  align-items: center;
  gap: 20px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px 20px;
  margin-bottom: 20px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.stat-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-label {
  font-size: 12px;
  color: #64748b;
}

.stat-num {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
}

.stat-num.color-blue {
  color: #0052d9;
}

.stat-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  font-weight: 600;
  color: #0369a1;
  background: #e0f2fe;
  padding: 2px 8px;
  border-radius: 4px;
}

.stat-divider {
  width: 1px;
  height: 20px;
  background: #e2e8f0;
}

/* App Card Grid */
.app-card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 16px;
  width: 100%;
}

@media (max-width: 640px) {
  .app-card-grid {
    grid-template-columns: 1fr;
  }
}

.app-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  padding: 18px 20px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 14px;
  transition: all 0.2s cubic-bezier(0.16, 1, 0.3, 1);
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
  position: relative;
}

.app-card:hover {
  transform: translateY(-2px);
  border-color: #bfdbfe;
  box-shadow: 0 8px 20px rgba(0, 82, 217, 0.08);
}

.app-card-top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.app-avatar-box {
  width: 42px;
  height: 42px;
  border-radius: 10px;
  background: linear-gradient(135deg, #1467e8 0%, #0043b3 100%);
  color: #ffffff;
  display: grid;
  place-items: center;
  font-size: 14px;
  font-weight: 700;
  flex-shrink: 0;
  box-shadow: 0 2px 6px rgba(20, 103, 232, 0.25);
}

.app-meta {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.app-name {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: #0f172a;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.app-code-chip {
  align-self: flex-start;
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 11px;
  color: #475569;
  background: #f1f5f9;
  padding: 1px 6px;
  border-radius: 4px;
}

.app-card-del-btn {
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 6px;
  border-radius: 6px;
  display: grid;
  place-items: center;
  transition: all 0.15s;
}

.app-card-del-btn:hover {
  background: #fee2e2;
  color: #dc2626;
}

.app-card-middle {
  display: flex;
  align-items: center;
  gap: 8px;
}

.endpoint-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: #0052d9;
  background: #eff6ff;
  border: 1px solid #dbeafe;
  padding: 3px 9px;
  border-radius: 6px;
  font-weight: 550;
}

.app-card-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-top: 1px solid #f1f5f9;
  padding-top: 12px;
  color: #64748b;
  font-size: 12.5px;
  transition: color 0.15s;
}

.app-card:hover .app-card-footer {
  color: #0052d9;
}

.enter-arrow {
  transition: transform 0.2s ease;
}

.app-card:hover .enter-arrow {
  transform: translateX(3px);
}

/* Empty state */
.page-empty-box {
  background: #ffffff;
  border: 1px dashed #cbd5e1;
  border-radius: 12px;
  padding: 48px 20px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.empty-icon-wrap {
  width: 60px;
  height: 60px;
  border-radius: 14px;
  background: #f1f5f9;
  color: #64748b;
  display: grid;
  place-items: center;
}

.page-empty-box h3 {
  margin: 0;
  font-size: 16px;
  color: #1e293b;
}

.page-empty-box p {
  margin: 0;
  font-size: 13px;
  color: #64748b;
  max-width: 420px;
  line-height: 1.6;
}

.empty-loading {
  text-align: center;
  padding: 40px;
  color: #64748b;
  font-size: 13px;
}

/* Create Modal */
.app-create-dialog {
  width: min(480px, 94vw);
}

.form-field-group {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.form-label {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 550;
  color: #1e293b;
}

.req {
  color: #dc2626;
}

.form-label input {
  padding: 8px 10px;
  font-size: 13px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
}

.form-label input:focus {
  border-color: #0052d9;
  outline: none;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

.field-help {
  font-size: 11.5px;
  color: #94a3b8;
}

.del-warn-note {
  margin-top: 8px;
  font-size: 12px;
  color: #b45309;
  background: #fffbeb;
  border: 1px solid #fef3c7;
  padding: 8px 10px;
  border-radius: 6px;
  line-height: 1.5;
}
</style>
