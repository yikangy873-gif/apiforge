<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import {
  Database, Plus, ArrowLeft, Search, Save, History, Play,
  RotateCcw, Link2, Trash2, AlertTriangle, X, CheckCircle2
} from 'lucide-vue-next'
import * as api from '../api/client'
import type { App, Datasource, SqlAsset, SqlAssetInput, SqlAssetReference, RealScriptTest } from '../types'
import CodeEditor from '../components/CodeEditor.vue'
import FlowParams from '../components/editor/FlowParams.vue'
import ResultPanel from '../components/editor/ResultPanel.vue'
import UiSelect from '../components/UiSelect.vue'

const route = useRoute()
const router = useRouter()
const app = ref<App | null>(null)
const assets = ref<SqlAsset[]>([])
const sources = ref<Datasource[]>([])
const selected = ref<SqlAsset | null>(null)
const form = ref<SqlAssetInput>(blank())
const saved = ref('')
const error = ref('')
const notice = ref('')
const busy = ref(false)
const references = ref<SqlAssetReference[]>([])
const revision = ref(0)
const revisionOptions = computed(() => {
  return (selected.value?.revisions || []).map(r => ({
    label: `v${r.revision} · ${r.createdAt.slice(0, 16).replace('T', ' ')}`,
    value: r.revision,
    desc: `快照 v${r.revision}`
  }))
})
const payload = ref('{}')
const result = ref<RealScriptTest | null>(null)
let generation = 0
const resultStamp = ref('')
const paramsProblem = ref('')
const search = ref('')

// Confirmation dialog state
const confirmMessage = ref('')
let confirmResolve: ((accepted: boolean) => void) | null = null

function confirmAction(message: string): Promise<boolean> {
  confirmResolve?.(false)
  confirmMessage.value = message
  return new Promise(resolve => { confirmResolve = resolve })
}

function answerConfirm(accepted: boolean) {
  confirmMessage.value = ''
  const resolve = confirmResolve
  confirmResolve = null
  resolve?.(accepted)
}

const filteredAssets = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return assets.value
  return assets.value.filter(a => (a.name + ' ' + a.code).toLowerCase().includes(q))
})

const dirty = computed(() => JSON.stringify(form.value) !== saved.value || !!paramsProblem.value)
const preview = computed(() => selected.value?.revisions.find(r => r.revision === revision.value))
const testStamp = computed(() => JSON.stringify([selected.value?.id, revision.value, payload.value]))
const expired = computed(() => !!result.value && resultStamp.value !== testStamp.value)

function blank(): SqlAssetInput {
  return { code: '', name: '', datasourceId: '', sql: '', params: [] }
}

function message(e: unknown) {
  return e instanceof Error ? e.message : '请求失败'
}

async function load() {
  const token = ++generation
  busy.value = true
  try {
    const id = String(route.params.appId)
    const [a, list, ds] = await Promise.all([
      api.getApp(id),
      api.listSqlAssets(id),
      api.listDatasources()
    ])
    if (token !== generation) return
    app.value = a
    assets.value = list
    sources.value = ds
    reset()
  } catch (e) {
    if (token === generation) error.value = message(e)
  } finally {
    if (token === generation) busy.value = false
  }
}

function reset() {
  paramsProblem.value = ''
  selected.value = null
  form.value = blank()
  saved.value = JSON.stringify(form.value)
  references.value = []
  revision.value = 0
  result.value = null
  error.value = ''
  notice.value = ''
}

async function create() {
  if (busy.value) return
  if (dirty.value && !await confirmAction('放弃当前未保存的 SQL 草稿修改？')) return
  ++generation
  reset()
}

async function select(asset: SqlAsset) {
  if (busy.value) return
  if (dirty.value && !await confirmAction('放弃当前未保存的 SQL 草稿修改？')) return
  const token = ++generation
  fill(asset)
  references.value = []
  try {
    const refs = await api.sqlAssetReferences(asset.appId, asset.id)
    if (token === generation) references.value = refs
  } catch (e) {
    if (token === generation) error.value = message(e)
  }
}

function fill(asset: SqlAsset) {
  paramsProblem.value = ''
  selected.value = asset
  const latest = asset.revisions.find(r => r.revision === asset.latestRevision)!
  form.value = {
    code: asset.code,
    name: asset.name,
    datasourceId: latest.datasourceId,
    sql: latest.sql,
    params: JSON.parse(JSON.stringify(latest.params)),
    rowVersion: asset.rowVersion
  }
  saved.value = JSON.stringify(form.value)
  revision.value = asset.latestRevision
  error.value = ''
  notice.value = ''
  result.value = null
}

async function save() {
  if (!app.value || busy.value) return
  if (paramsProblem.value) {
    error.value = paramsProblem.value
    return
  }
  const token = ++generation
  const appId = app.value.id
  const assetId = selected.value?.id
  const input = JSON.parse(JSON.stringify(form.value)) as SqlAssetInput
  busy.value = true
  error.value = ''
  try {
    const asset = assetId
      ? await api.updateSqlAsset(appId, assetId, input)
      : await api.createSqlAsset(appId, input)
    if (token !== generation) return
    fill(asset)
    const list = await api.listSqlAssets(appId)
    if (token !== generation) return
    assets.value = list
    notice.value = `已成功保存为 v${asset.latestRevision}。现有引用该 SQL 的接口仍引用原版本。`
  } catch (e) {
    if (token === generation) error.value = message(e)
  } finally {
    if (token === generation) busy.value = false
  }
}

async function test() {
  if (!selected.value || busy.value) return
  error.value = ''
  let value: unknown
  try {
    value = JSON.parse(payload.value)
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error()
  } catch {
    error.value = '测试参数须为有效的 JSON 对象'
    return
  }
  const token = ++generation
  const asset = selected.value
  const version = revision.value
  const stamp = testStamp.value
  busy.value = true
  try {
    const answer = await api.testSqlAsset(asset.appId, asset.id, version, value)
    if (token !== generation) return
    result.value = answer
    resultStamp.value = stamp
  } catch (e) {
    if (token === generation) error.value = message(e)
  } finally {
    if (token === generation) busy.value = false
  }
}

async function remove() {
  if (!selected.value || busy.value) return
  if (!await confirmAction(`确定彻底删除 SQL「${selected.value.name}」及其全部版本？已引用的 SQL 无法删除。`)) return
  const token = ++generation
  const asset = selected.value
  busy.value = true
  try {
    await api.deleteSqlAsset(asset.appId, asset.id)
    if (token === generation) await load()
  } catch (e) {
    if (token === generation) error.value = message(e)
  } finally {
    if (token === generation) busy.value = false
  }
}

function restore() {
  if (!preview.value || busy.value) return
  form.value = {
    ...form.value,
    sql: preview.value.sql,
    datasourceId: preview.value.datasourceId,
    params: JSON.parse(JSON.stringify(preview.value.params))
  }
  notice.value = '历史版本已复制到当前编辑区，点击上方「保存新版本」即可生成新版本。'
}

onMounted(load)
watch(() => route.params.appId, load)
onBeforeRouteLeave(() => !busy.value && (!dirty.value || confirmAction('SQL 草稿尚未保存，确定离开？')))
</script>

<template>
  <div class="sql-assets-page">
    <!-- Breadcrumb Nav -->
    <nav class="crumb-nav-bar">
      <button class="crumb-link-btn" @click="router.push(`/apps/${route.params.appId}`)">
        <ArrowLeft :size="13" /> {{ app?.name || '应用' }}
      </button>
      <span class="crumb-divider">/</span>
      <span class="crumb-active-title">SQL 资产库</span>
    </nav>

    <!-- Page Header -->
    <header class="page-hero">
      <div class="hero-left">
        <div class="hero-title-row">
          <div class="hero-badge-icon">
            <Database :size="20" />
          </div>
          <div>
            <h1>SQL 资产库</h1>
            <p class="hero-sub">在应用内管理可复用的 SQL 脚本片段，以固定版本快照形式接入工作流，保障逻辑幂等与可追溯。</p>
          </div>
        </div>
      </div>

      <button class="btn btn-primary" :disabled="busy" @click="create">
        <Plus :size="15" /> 新建 SQL 资产
      </button>
    </header>

    <!-- Global Notice & Error -->
    <div v-if="notice" class="okbox">
      <CheckCircle2 :size="15" /> {{ notice }}
    </div>
    <div v-if="error" class="badbox">
      <AlertTriangle :size="15" /> {{ error }}
    </div>

    <!-- Main Two-Column Layout -->
    <div class="asset-layout">
      <!-- Left Sidebar: Assets List -->
      <aside class="asset-sidebar">
        <div class="asset-search-wrap">
          <Search :size="13" class="search-ico" />
          <input
            v-model="search"
            type="search"
            placeholder="搜索 SQL 名称或标识..."
          />
        </div>

        <div v-if="!assets.length" class="sidebar-empty-hint">
          尚未保存任何 SQL。保存第一条后即可被接口工作流引用。
        </div>

        <div class="asset-list-scroll">
          <button
            v-for="asset in filteredAssets"
            :key="asset.id"
            :class="['asset-sidebar-item', { active: selected?.id === asset.id }]"
            :disabled="busy"
            @click="select(asset)"
          >
            <div class="item-title-row">
              <strong>{{ asset.name }}</strong>
              <span class="version-chip">v{{ asset.latestRevision }}</span>
            </div>
            <code class="item-code">{{ asset.code }}</code>
          </button>
        </div>
      </aside>

      <!-- Right Main: Editor & History Panel -->
      <main class="asset-main-content">
        <fieldset :disabled="busy" class="editor-fieldset">
          <!-- Editor Card -->
          <section class="asset-card">
            <div class="card-header-bar">
              <div class="card-title-group">
                <h2>{{ selected ? '编辑并创建新版本' : '新建 SQL 资产' }}</h2>
                <span v-if="dirty" class="dirty-badge">● 未保存修改</span>
              </div>
              <button
                class="btn btn-primary btn-sm"
                :disabled="busy || !dirty"
                @click="save"
              >
                <Save :size="13" />
                <span>{{ busy ? '处理中…' : '保存新版本' }}</span>
              </button>
            </div>

            <!-- Form Metadata Fields -->
            <div class="asset-meta-grid">
              <label class="form-label">
                <span>SQL 资产名称 <b class="req">*</b></span>
                <input v-model="form.name" placeholder="例如：查询客户最新详情" />
              </label>

              <label class="form-label">
                <span>稳定标识代码 (Code) <b class="req">*</b></span>
                <input
                  v-model="form.code"
                  :disabled="!!selected"
                  placeholder="例如：customer_by_id"
                />
              </label>

              <label class="form-label">
                <span>绑定数据源 <b class="req">*</b></span>
                <select v-model="form.datasourceId">
                  <option value="">选择数据源</option>
                  <option v-for="source in sources" :key="source.id" :value="source.id">
                    {{ source.name }} (PostgreSQL)
                  </option>
                </select>
              </label>
            </div>

            <!-- Code Editor for SQL -->
            <div class="editor-wrap">
              <span class="editor-wrap-title">SQL 脚本定义</span>
              <CodeEditor v-model="form.sql" label="SQL 库编辑器" />
            </div>

            <!-- Flow Params Binding Panel -->
            <div class="params-wrap">
              <FlowParams
                :key="selected?.id ?? 'new'"
                v-model="form.params"
                @invalid="paramsProblem = $event"
              />
            </div>
          </section>

          <!-- Version & Isolation Testing Card (if selected) -->
          <section v-if="selected" class="asset-card">
            <div class="card-header-bar">
              <div class="card-title-group">
                <History :size="16" class="header-ico" />
                <h2>历史快照与试运行</h2>
              </div>
              <div class="version-switch-box">
                <UiSelect
                  v-model="revision"
                  :options="revisionOptions"
                  size="sm"
                  style="min-width: 170px"
                  @change="result = null"
                />
                <button
                  class="btn ghost btn-sm"
                  :disabled="busy"
                  title="将该历史版本复制为当前编辑区草稿"
                  @click="restore"
                >
                  <RotateCcw :size="12" /> 复制为编辑草稿
                </button>
              </div>
            </div>

            <div class="version-preview-block">
              <div class="preview-label">快照 SQL 原文 (v{{ revision }})：</div>
              <pre class="sql-snapshot-code">{{ preview?.sql || '（空）' }}</pre>
            </div>

            <div class="test-input-box">
              <label class="form-label">
                <span>测试参数 JSON 输入</span>
                <textarea
                  v-model="payload"
                  rows="3"
                  spellcheck="false"
                  placeholder='{"id": 101}'
                  class="payload-textarea"
                />
              </label>
              <div class="test-action-bar">
                <span class="test-safety-hint">🛡️ 执行已保存快照 v{{ revision }}，所有事务写入自动回滚，安全无害。</span>
                <button class="btn line btn-sm" :disabled="busy" @click="test">
                  <Play :size="12" /> 执行版本测试
                </button>
              </div>
            </div>

            <ResultPanel
              :value="result"
              :expired="expired"
              :unsaved-test="false"
              :historical="false"
              :testing="busy"
            />
          </section>

          <!-- References Relation Card (if selected) -->
          <section v-if="selected" class="asset-card">
            <div class="card-header-bar">
              <div class="card-title-group">
                <Link2 :size="16" class="header-ico" />
                <h2>接口引用关系</h2>
              </div>
            </div>

            <div v-if="!references.length" class="ref-empty-box">
              暂无任何工作流接口引用该 SQL 资产。
            </div>
            <div v-else class="references-list">
              <div v-for="(r, i) in references" :key="i" class="ref-item-row">
                <RouterLink
                  :to="`/apps/${app?.id}/endpoints/${r.endpointId}`"
                  class="ref-endpoint-link"
                >
                  {{ r.endpointName || r.name || r.endpointId }}
                </RouterLink>
                <span class="ref-step-chip">步骤：{{ r.stepName }}</span>
                <span class="ref-kind-chip" :class="r.kind">
                  {{ r.kind === 'published' ? '已发布' : r.kind === 'history' ? '历史版本' : '草稿态' }}
                </span>
              </div>
            </div>

            <div class="delete-bar">
              <button
                class="delete-asset-btn"
                :disabled="busy || references.length > 0"
                :title="references.length > 0 ? '已被接口引用，无法删除' : '删除 SQL 资产'"
                @click="remove"
              >
                <Trash2 :size="13" /> 删除此 SQL 资产及其全部版本
              </button>
              <span v-if="references.length > 0" class="del-blocked-hint">
                ⚠️ 已被 {{ references.length }} 个接口引用，需先解除引用后才可删除。
              </span>
            </div>
          </section>
        </fieldset>
      </main>
    </div>

    <!-- Confirm Modal Dialog -->
    <div v-if="confirmMessage" class="modal-shade confirm-modal-shade" @click.self="answerConfirm(false)">
      <section class="modal-dialog confirm-dialog" role="dialog" aria-modal="true" aria-label="确认操作">
        <div class="confirm-dialog-header">
          <div class="confirm-icon-wrap danger">
            <AlertTriangle :size="20" />
          </div>
          <div class="confirm-title-box">
            <h3 class="confirm-title">确认操作</h3>
            <span class="confirm-sub">请确认您的操作以保证数据安全</span>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="answerConfirm(false)">
            <X :size="16" />
          </button>
        </div>

        <div class="confirm-dialog-body">
          <p class="confirm-dialog-text">{{ confirmMessage }}</p>
        </div>

        <div class="confirm-dialog-footer">
          <button type="button" class="btn ghost btn-sm" @click="answerConfirm(false)">取消</button>
          <button type="button" class="btn btn-sm danger" autofocus @click="answerConfirm(true)">
            确认执行
          </button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.sql-assets-page {
  width: 100%;
  margin: 0;
}

/* Breadcrumb Nav */
.crumb-nav-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
  font-size: 13px;
  color: #64748b;
}

.crumb-link-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: none;
  background: transparent;
  color: #0052d9;
  cursor: pointer;
  padding: 0;
  font-size: 13px;
  font-weight: 500;
}

.crumb-link-btn:hover {
  text-decoration: underline;
}

.crumb-divider {
  color: #cbd5e1;
}

.crumb-active-title {
  color: #1e293b;
  font-weight: 600;
}

/* Page Hero */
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

/* Main Layout */
.asset-layout {
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

/* Sidebar */
.asset-sidebar {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
}

.asset-search-wrap {
  position: relative;
  display: flex;
  align-items: center;
  margin-bottom: 10px;
}

.asset-search-wrap .search-ico {
  position: absolute;
  left: 9px;
  color: #94a3b8;
  pointer-events: none;
}

.asset-search-wrap input {
  padding: 6px 10px 6px 28px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  width: 100%;
  outline: none;
}

.asset-search-wrap input:focus {
  border-color: #0052d9;
}

.sidebar-empty-hint {
  padding: 24px 10px;
  text-align: center;
  font-size: 12px;
  color: #94a3b8;
  line-height: 1.6;
}

.asset-list-scroll {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-height: calc(100vh - 240px);
  overflow-y: auto;
}

.asset-sidebar-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: transparent;
  cursor: pointer;
  text-align: left;
  transition: all 0.15s;
}

.asset-sidebar-item:hover {
  background: #f8fafc;
}

.asset-sidebar-item.active {
  background: #eff6ff;
  border-color: #bfdbfe;
}

.item-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.item-title-row strong {
  font-size: 13px;
  color: #1e293b;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.version-chip {
  font-size: 10.5px;
  font-weight: 600;
  color: #0052d9;
  background: #dbeafe;
  padding: 1px 6px;
  border-radius: 4px;
}

.item-code {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 11px;
  color: #64748b;
}

/* Main Content Area */
.asset-main-content {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.editor-fieldset {
  display: flex;
  flex-direction: column;
  gap: 16px;
  border: none;
  padding: 0;
  margin: 0;
  min-width: 0;
}

.asset-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  padding: 18px 20px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.card-header-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  border-bottom: 1px solid #f1f5f9;
  padding-bottom: 12px;
}

.card-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.card-title-group h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: #0f172a;
}

.header-ico {
  color: #0052d9;
}

.dirty-badge {
  font-size: 11px;
  color: #d97706;
  background: #fffbeb;
  border: 1px solid #fef3c7;
  padding: 1px 6px;
  border-radius: 4px;
  font-weight: 500;
}

/* Metadata Grid */
.asset-meta-grid {
  display: grid;
  grid-template-columns: 1.5fr 1.5fr 1.5fr;
  gap: 12px;
}

.form-label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  font-weight: 500;
  color: #334155;
}

.req {
  color: #dc2626;
}

.form-label input,
.form-label select {
  padding: 7px 10px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
}

.editor-wrap-title {
  display: block;
  font-size: 12px;
  font-weight: 600;
  color: #334155;
  margin-bottom: 6px;
}

/* Version Box */
.version-switch-box {
  display: flex;
  align-items: center;
  gap: 8px;
}

.version-select {
  padding: 4px 8px;
  font-size: 12px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
}

.version-preview-block {
  background: #f8fafc;
  border: 1px solid #eef2f7;
  border-radius: 8px;
  padding: 10px 14px;
}

.preview-label {
  font-size: 11px;
  font-weight: 600;
  color: #64748b;
  margin-bottom: 6px;
}

.sql-snapshot-code {
  margin: 0;
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  color: #334155;
  white-space: pre-wrap;
  line-height: 1.5;
}

.test-input-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.payload-textarea {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  padding: 8px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  width: 100%;
}

.test-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.test-safety-hint {
  font-size: 12px;
  color: #64748b;
}

/* References */
.ref-empty-box {
  font-size: 12.5px;
  color: #94a3b8;
  padding: 10px 0;
}

.references-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.ref-item-row {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
  padding: 6px 10px;
  background: #f8fafc;
  border-radius: 6px;
}

.ref-endpoint-link {
  color: #0052d9;
  font-weight: 550;
  text-decoration: none;
}

.ref-endpoint-link:hover {
  text-decoration: underline;
}

.ref-step-chip {
  color: #64748b;
  font-size: 11.5px;
}

.ref-kind-chip {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 4px;
}

.ref-kind-chip.published {
  background: #dcfce7;
  color: #15803d;
}

.ref-kind-chip.history {
  background: #f1f5f9;
  color: #64748b;
}

.delete-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-top: 10px;
  border-top: 1px solid #f1f5f9;
}

.delete-asset-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 1px solid #fecaca;
  background: #fff;
  color: #dc2626;
  padding: 6px 12px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}

.delete-asset-btn:hover:not(:disabled) {
  background: #fef2f2;
}

.delete-asset-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.del-blocked-hint {
  font-size: 12px;
  color: #b45309;
}

@media (max-width: 860px) {
  .asset-layout {
    grid-template-columns: 1fr;
  }
  .asset-meta-grid {
    grid-template-columns: 1fr;
  }
}
</style>
