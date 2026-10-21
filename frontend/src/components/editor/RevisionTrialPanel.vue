<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import {
  Database, Play, RotateCcw, Copy, Loader2,
  CheckCircle2, XCircle, AlertTriangle, Info,
} from 'lucide-vue-next'
import * as api from '../../api/client'
import CodeEditor from '../CodeEditor.vue'
import { contractPayload } from '../../publishedContract'
import { validRevisionNumber, revisionVersion } from '../../revisionNumber'
import { scriptRequiresExternalCalls } from '../../scriptResponse'
import {
  trialCandidates,
  defaultSelectedRevision,
  formatRevisionTime,
} from '../../revisionState'
import type { RevisionDetail, RevisionSummary, RealScriptTest, ScriptTestResult } from '../../types'

const props = defineProps<{
  appId: string
  endpointId: string
  currentDraftRevisionId?: string | null
  revisions: RevisionSummary[]
  revisionsLoading?: boolean
  revisionsError?: string
  busy?: boolean
}>()

const emit = defineEmits<{
  (e: 'rollback', revisionId: string): void
  (e: 'rollback-publish', revisionId: string): void
  (e: 'refresh'): void
}>()

const candidates = computed(() => trialCandidates(props.revisions, props.currentDraftRevisionId))

const selectedId = ref<string>('')
const detail = ref<RevisionDetail | null>(null)
const detailLoading = ref(false)
const detailError = ref('')

const trialTab = ref<'body' | 'headers' | 'query'>('body')
const trialBody = ref('{}')
const trialHeadersText = ref('{}')
const trialQueryText = ref('{}')
const inputProblem = ref('')

const trialBusy = ref(false)
const trialResult = ref<ScriptTestResult | null>(null)
const trialResultText = ref('')
const trialError = ref('')
const trialOutcome = ref<'passed' | 'failed' | 'unknown' | null>(null)
const trialDurationMs = ref<number | null>(null)
const trialHttpStatus = ref<number | null>(null)
const allowExternalCalls = ref(false)

let sequence = 0

// Auto-select initial or default revision when candidates update
watch(
  [() => props.appId, () => props.endpointId, candidates],
  ([appId, endpointId, list], previous) => {
    if (previous && (appId !== previous[0] || endpointId !== previous[1])) {
      sequence++
      selectedId.value = ''
      detail.value = null
      clearTrial()
    }
    if (!list.length) {
      sequence++
      selectedId.value = ''
      detail.value = null
      detailLoading.value = false
      detailError.value = ''
      clearTrial()
      return
    }
    const current = list.find((c) => c.revisionId === selectedId.value)
    if (!current) {
      const def = defaultSelectedRevision(list)
      if (def) {
        void selectRevision(def.revisionId)
      }
    } else if (detail.value?.revisionId === current.revisionId) {
      detail.value = { ...detail.value, published: Boolean(current.published), currentDraft: current.revisionId === props.currentDraftRevisionId }
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => { sequence++ })

function clearTrial() {
  trialBusy.value = false
  trialResult.value = null
  trialResultText.value = ''
  trialError.value = ''
  trialOutcome.value = null
  trialDurationMs.value = null
  trialHttpStatus.value = null
  allowExternalCalls.value = false
  inputProblem.value = ''
}

async function selectRevision(id: string) {
  if (!id) return
  const token = ++sequence
  selectedId.value = id
  detail.value = null
  detailLoading.value = true
  detailError.value = ''
  clearTrial()

  try {
    const d = await api.getRevision(props.appId, props.endpointId, id)
    if (token !== sequence) return
    const summary = candidates.value.find((row) => row.revisionId === id)
    detail.value = { ...d, published: Boolean(summary?.published), currentDraft: id === props.currentDraftRevisionId }

    fillExample()
  } catch (e) {
    if (token !== sequence) return
    detail.value = null
    detailError.value = e instanceof Error ? e.message : '获取版本详情失败'
  } finally {
    if (token === sequence) {
      detailLoading.value = false
    }
  }
}

function fillExample() {
  if (!detail.value) return
  const payload = JSON.stringify(contractPayload({
    ...detail.value,
    contentType: detail.value.contentType ?? 'application/json',
    jsonExample: detail.value.jsonExample ?? '',
    params: detail.value.params ?? [],
  }), null, 2)
  const isGet = detail.value.method === 'GET'
  trialBody.value = isGet ? '{}' : payload
  trialHeadersText.value = '{}'
  trialQueryText.value = isGet ? payload : '{}'
  trialTab.value = isGet ? 'query' : 'body'
  inputProblem.value = ''
}

function parseJsonInputs(): {
  ok: boolean
  payload?: Record<string, unknown>
  headers?: Record<string, string>
  query?: Record<string, unknown>
} {
  inputProblem.value = ''
  let payload: Record<string, unknown> = {}
  let headers: Record<string, string> = {}
  let query: Record<string, unknown> = {}

  if (trialBody.value.trim()) {
    try {
      const parsed = JSON.parse(trialBody.value)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        inputProblem.value = '请求报文须为 JSON 对象'
        return { ok: false }
      }
      payload = parsed as Record<string, unknown>
    } catch {
      inputProblem.value = '请求报文 JSON 格式无效'
      return { ok: false }
    }
  }

  if (trialHeadersText.value.trim()) {
    try {
      const parsed = JSON.parse(trialHeadersText.value)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        inputProblem.value = '请求头须为 JSON 对象'
        return { ok: false }
      }
      for (const [k, v] of Object.entries(parsed)) {
        if (typeof v !== 'string') {
          inputProblem.value = `请求头 ${k} 的值必须是字符串`
          return { ok: false }
        }
      }
      headers = parsed as Record<string, string>
    } catch {
      inputProblem.value = '请求头 JSON 格式无效'
      return { ok: false }
    }
  }

  if (trialQueryText.value.trim()) {
    try {
      const parsed = JSON.parse(trialQueryText.value)
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        inputProblem.value = 'Query 参数须为 JSON 对象'
        return { ok: false }
      }
      query = parsed as Record<string, unknown>
    } catch {
      inputProblem.value = 'Query 参数 JSON 格式无效'
      return { ok: false }
    }
  }

  return { ok: true, payload, headers, query }
}

async function runTrial() {
  if (trialBusy.value || props.busy || detailLoading.value || !detail.value || !selectedId.value) return
  const parsed = parseJsonInputs()
  if (!parsed.ok) return

  const authorized = allowExternalCalls.value
  const token = ++sequence
  clearTrial()
  trialBusy.value = true

  try {
    const res = await api.testRevision(props.appId, props.endpointId, selectedId.value, {
      payload: parsed.payload,
      headers: parsed.headers,
      query: parsed.query,
      allowExternalCalls: scriptRequiresExternalCalls(detail.value.responseScript)
        ? authorized
        : undefined,
    }, detail.value.timeoutSec)
    if (token !== sequence) return
    trialResult.value = res

    if (res.unreachable) {
      trialOutcome.value = 'failed'
      trialError.value = res.reason
      trialHttpStatus.value = null
      trialDurationMs.value = null
      trialResultText.value = ''
    } else {
      const real = res as RealScriptTest
      trialOutcome.value = real.outcome
      trialDurationMs.value = typeof real.durationMs === 'number' && Number.isFinite(real.durationMs) ? real.durationMs : null
      trialHttpStatus.value = real.responsePreview?.status ?? null

      const responseBody = real.responsePreview?.body !== undefined
        ? real.responsePreview.body
        : (real.result?.rows ? { rows: real.result.rows } : (real.raw ?? (real.data !== undefined ? { data: real.data } : {})))

      trialResultText.value = typeof responseBody === 'object'
        ? JSON.stringify(responseBody, null, 2)
        : String(responseBody ?? '')

      if (real.outcome === 'failed' && real.message && !real.responsePreview) {
        trialError.value = real.message
      }
    }
  } catch (e) {
    if (token !== sequence) return
    trialOutcome.value = 'failed'
    trialError.value = e instanceof Error ? e.message : '试运行失败'
    trialResultText.value = ''
    trialHttpStatus.value = null
    trialDurationMs.value = null
  } finally {
    if (token === sequence) {
      trialBusy.value = false
    }
  }
}

function emitRollback() {
  if (!selectedId.value || selectedId.value === props.currentDraftRevisionId || props.busy || trialBusy.value) return
  emit('rollback', selectedId.value)
}

function emitRollbackPublish() {
  if (!selectedId.value || selectedId.value === props.currentDraftRevisionId || props.busy || trialBusy.value) return
  emit('rollback-publish', selectedId.value)
}

function panelRevisionLabel(r?: { revisionNumber?: unknown; revisionId?: string | null; currentDraft?: boolean; published?: boolean } | null): string {
  if (!r) return '—'
  const n = validRevisionNumber(r.revisionNumber)
  if (n !== null) return `v${n}`
  if (r.currentDraft && !r.published) return '草稿'
  return revisionVersion(r.revisionNumber, r.revisionId)
}

function panelDetailTitle(detail: { revisionNumber?: unknown; revisionId?: string | null; currentDraft?: boolean; published?: boolean }): string {
  const n = validRevisionNumber(detail.revisionNumber)
  if (n !== null) return `v${n} 版本配置`
  if (detail.currentDraft && !detail.published) return '草稿配置'
  return `${revisionVersion(detail.revisionNumber, detail.revisionId)} 版本配置`
}

function formatTransport(transport?: string | null): string {
  if (transport === 'http') return 'HTTP'
  if (transport === 'both') return 'HTTPS 和 HTTP'
  return 'HTTPS'
}
</script>

<template>
  <section class="aux-card revision-trial-card" aria-label="版本管理与测试">
    <!-- Header -->
    <div class="aux-card-header">
      <div class="aux-card-title">
        <Database :size="16" class="title-ico green" />
        <div>
          <h2>版本管理与测试</h2>
          <span class="card-desc">选择一个版本，查看配置并试运行。</span>
        </div>
      </div>
      <div class="header-badges">
        <span class="badge-tag log-notice">内部测试 · 不记调用日志</span>
      </div>
    </div>

    <!-- Main Two-Column Layout -->
    <div class="revision-trial-layout">
      <!-- Left Column: Version List (~20%) -->
      <aside class="version-list-col">
        <div class="version-list-head">
          <h3>版本列表</h3>
        </div>
        <div v-if="revisionsError" class="revision-list-error" role="alert">
          <p>{{ revisionsError }}</p>
          <button type="button" class="btn line btn-sm" :disabled="revisionsLoading" @click="emit('refresh')">重新加载版本</button>
        </div>
        <div v-if="revisionsLoading && !candidates.length" class="empty-revisions-hint">正在读取版本列表…</div>
        <div v-if="candidates.length" class="version-cards">
          <div
            v-for="r in candidates"
            :key="r.revisionId"
            class="version-card-item"
            :class="{ active: selectedId === r.revisionId }"
            @click="selectRevision(r.revisionId)"
            :title="`查看 ${panelRevisionLabel(r)} 配置并试运行`"
          >
            <div class="v-card-top">
              <span class="v-num">{{ panelRevisionLabel(r) }}</span>
              <span v-if="r.published" class="v-badge published">线上运行</span>
              <span v-else class="v-badge history">历史快照</span>
            </div>
            <div class="v-card-bottom">
              <span class="v-time">{{ formatRevisionTime(r.publishedAt || r.createdAt) }}</span>
            </div>
          </div>
        </div>
        <div v-else-if="!revisionsLoading && !revisionsError" class="empty-revisions-hint">
          <p>暂无可用快照或线上版本</p>
          <small>请在工作台测试当前草稿后发布</small>
        </div>
      </aside>

      <!-- Right Column: Detail & Trial (~80%) -->
      <div class="version-detail-col">
        <div v-if="detailLoading" class="loading-detail-state">
          <Loader2 class="spin" :size="20" />
          <span>正在读取版本详情…</span>
        </div>

        <div v-else-if="detailError" class="badbox detail-error-box">
          <AlertTriangle :size="16" />
          <span>{{ detailError }}</span>
        </div>

        <div v-else-if="!selectedId || !detail" class="empty-detail-state">
          <p>请在左侧选择一个版本进行查看与试运行</p>
        </div>

        <div v-else class="detail-content">
          <!-- Top Row: Title + Rollback Button -->
          <div class="detail-header-row">
            <div class="detail-title-group">
              <h3>{{ panelDetailTitle(detail) }}</h3>
              <span v-if="detail.published" class="v-badge published">线上运行</span>
              <span v-else class="v-badge history">历史快照</span>
            </div>
            <div class="revision-actions">
              <button
                type="button"
                class="btn line btn-sm btn-rollback-action"
                :disabled="busy || trialBusy || selectedId === currentDraftRevisionId"
                @click="emitRollback"
                title="将此版本复制为未测试的新草稿"
              >
                <RotateCcw :size="12" /> 恢复为草稿
              </button>
              <button
                type="button"
                class="btn primary btn-sm btn-rollback-publish-action"
                :disabled="busy || trialBusy || selectedId === currentDraftRevisionId"
                @click="emitRollbackPublish"
                title="将此历史版本直接发布并刷新接口缓存"
              >
                <RotateCcw :size="12" /> 直接回退发布
              </button>
            </div>
          </div>
          <p class="rollback-publish-hint">直接回退发布会生成新的线上版本，并在提交后刷新 Redis 缓存。</p>

          <!-- Config Summary Box (NO SQL DISPLAY) -->
          <div class="config-summary-box">
            <div class="summary-item">
              <span class="item-label">请求方法</span>
              <span class="method-tag mini" :class="detail.method.toLowerCase()">{{ detail.method }}</span>
            </div>
            <div class="summary-item">
              <span class="item-label">调用路径</span>
              <code class="path-mono">{{ detail.requestPath || detail.path }}</code>
            </div>
            <div class="summary-item">
              <span class="item-label">数据源</span>
              <div class="ds-val">
                <Database :size="12" class="ds-ico" />
                <span>{{ detail.datasourceName || '—' }}</span>
              </div>
            </div>
            <div class="summary-item">
              <span class="item-label">成功 HTTP 状态码</span>
              <span class="status-val">{{ detail.successHttpStatus ?? 200 }}</span>
            </div>
            <div class="summary-item">
              <span class="item-label">发布协议</span>
              <span class="status-val transport-val">{{ formatTransport(detail.transport) }}</span>
            </div>
          </div>

          <!-- Trial Section -->
          <div class="trial-section">
            <div class="trial-subhead">
              <div class="subhead-left">
                <h4>版本试运行</h4>
                <div class="trial-tabs">
                  <button
                    type="button"
                    class="trial-tab"
                    :class="{ active: trialTab === 'body' }"
                    @click="trialTab = 'body'"
                  >
                    请求体
                  </button>
                  <button
                    type="button"
                    class="trial-tab"
                    :class="{ active: trialTab === 'headers' }"
                    @click="trialTab = 'headers'"
                  >
                    请求头
                  </button>
                  <button
                    type="button"
                    class="trial-tab"
                    :class="{ active: trialTab === 'query' }"
                    @click="trialTab = 'query'"
                  >
                    Query参数
                  </button>
                </div>
              </div>
              <div class="subhead-right">
                <label v-if="scriptRequiresExternalCalls(detail.responseScript)" class="external-call-consent">
                  <input v-model="allowExternalCalls" type="checkbox" />
                  允许本次外部 HTTP 调用（外部操作不可回滚）
                </label>
                <button
                  type="button"
                  class="btn ghost btn-sm"
                  :disabled="trialBusy"
                  @click="fillExample"
                  title="填入根据所选版本配置生成的示例报文"
                >
                  <Copy :size="12" /> 填入示例
                </button>
                <button
                  type="button"
                  class="btn btn-sm btn-primary-run"
                  :disabled="trialBusy || busy"
                  @click="runTrial"
                  title="执行版本试运行，SQL 自动回滚（外部 HTTP 不可回滚）且不记调用日志"
                >
                  <Loader2 v-if="trialBusy" :size="13" class="spin" />
                  <Play v-else :size="13" />
                  <span>{{ trialBusy ? '试运行中…' : '试运行' }}</span>
                </button>
              </div>
            </div>

            <!-- Two Equal-Width Panes -->
            <div class="trial-panes">
              <!-- Left: Request Input Pane -->
              <div class="trial-pane input-pane">
                <div class="pane-title-bar">
                  <strong>
                    {{
                      trialTab === 'body'
                        ? '请求报文 (JSON)'
                        : trialTab === 'headers'
                        ? '请求头 (JSON)'
                        : 'Query参数 (JSON)'
                    }}
                  </strong>
                </div>
                <div class="pane-editor-container">
                  <CodeEditor
                    v-if="trialTab === 'body'"
                    v-model="trialBody"
                    language="json"
                    label="请求报文"
                    class="trial-editor"
                  />
                  <CodeEditor
                    v-else-if="trialTab === 'headers'"
                    v-model="trialHeadersText"
                    language="json"
                    label="请求头"
                    class="trial-editor"
                  />
                  <CodeEditor
                    v-else
                    v-model="trialQueryText"
                    language="json"
                    label="Query参数"
                    class="trial-editor"
                  />
                </div>
                <p v-if="inputProblem" class="badbox input-err-tip">{{ inputProblem }}</p>
              </div>

              <!-- Right: Result Output Pane -->
              <div class="trial-pane output-pane">
                <div class="pane-title-bar">
                  <strong>试运行结果</strong>
                  <div class="result-meta-group">
                    <span
                      v-if="trialOutcome === 'passed'"
                      class="trial-status-badge pass"
                    >
                      <CheckCircle2 :size="12" /> 试运行成功
                    </span>
                    <span
                      v-else-if="trialOutcome === 'failed'"
                      class="trial-status-badge fail"
                    >
                      <XCircle :size="12" /> 试运行未通过
                    </span>
                    <span
                      v-else-if="trialOutcome === 'unknown'"
                      class="trial-status-badge unknown"
                    >
                      <AlertTriangle :size="12" /> 执行状态未知
                    </span>

                    <span v-if="trialHttpStatus !== null" class="trial-meta-item">
                      HTTP {{ trialHttpStatus }}
                    </span>
                    <span v-if="trialDurationMs !== null" class="trial-meta-item">
                      {{ trialDurationMs }} ms
                    </span>
                  </div>
                </div>

                <div class="pane-editor-container dark-result-theme">
                  <div v-if="trialBusy" class="trial-empty-state">
                    <Loader2 class="spin" :size="20" />
                    <span>正在试运行并验证 SQL 自动回滚（外部 HTTP 不可回滚）…</span>
                  </div>
                  <CodeEditor
                    v-else-if="trialResultText"
                    :model-value="trialResultText"
                    readonly
                    language="json"
                    label="试运行结果"
                    class="trial-editor result-code-editor"
                  />
                  <div v-else-if="trialError" class="badbox trial-err-box">
                    <AlertTriangle :size="15" />
                    <span>{{ trialError }}</span>
                  </div>
                  <div v-else class="trial-empty-state">
                    <span>点击上方「试运行」查看快照回滚测试响应。</span>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Bottom Footer Notice -->
        <div class="trial-footer-notice">
          <span class="notice-left">
            <Info :size="13" class="info-icon" />
            试运行 SQL 自动回滚（外部 HTTP 不可回滚），不写入业务数据；不计入调用日志。
          </span>
          <span class="notice-right">
            测试历史版本不会影响当前草稿和线上版本。
          </span>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.revision-trial-card {
  margin-top: 20px;
}

.aux-card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 8px;
  border-bottom: 1px solid #f1f5f9;
}

.aux-card-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.aux-card-title h2 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 650;
  color: #1e3a5f;
}

.title-ico { color: #16a34a; }
.card-desc { display: block; font-size: 11.5px; color: #64748b; }

.header-badges .log-notice {
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  color: #166534;
  font-size: 11px;
  font-weight: 500;
  border-radius: 4px;
  padding: 2px 8px;
}

.revision-trial-layout {
  display: flex;
  min-height: 480px;
  background: #ffffff;
  border-radius: 0 0 8px 8px;
}

/* Left Column */
.version-list-col {
  width: 20%;
  min-width: 180px;
  max-width: 240px;
  box-sizing: border-box;
  border-right: 1px solid #e2e8f0;
  padding: 16px 12px;
  background: #fafbfd;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
}

.version-list-head h3 {
  font-size: 13px;
  font-weight: 600;
  color: #1e293b;
  margin: 0 0 12px 4px;
}

.version-cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.version-card-item {
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 8px 10px;
  background: #ffffff;
  cursor: pointer;
  transition: all 0.15s ease;
}

.version-card-item:hover {
  border-color: #93c5fd;
  background: #f8faff;
}

.version-card-item.active {
  border: 2px solid #2563eb;
  background: #f0f7ff;
  box-shadow: 0 1px 3px rgba(37, 99, 235, 0.12);
}

.v-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 4px;
}

.v-num {
  font-weight: 700;
  font-size: 14px;
  color: #0f172a;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
}

.v-badge {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 6px;
  border-radius: 4px;
  line-height: 1.4;
}

.v-badge.published {
  background: #dcfce7;
  color: #15803d;
  border: 1px solid #86efac;
}

.v-badge.history {
  background: #f1f5f9;
  color: #475569;
  border: 1px solid #cbd5e1;
}

.v-card-bottom {
  font-size: 11.5px;
  color: #64748b;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
}

.empty-revisions-hint {
  padding: 24px 8px;
  text-align: center;
  color: #94a3b8;
  font-size: 12px;
}

.empty-revisions-hint small {
  display: block;
  margin-top: 4px;
  color: #cbd5e1;
}

.revision-list-error { color: #dc2626; font-size: 12px; margin-bottom: 12px; overflow-wrap: anywhere; }
.revision-list-error p { margin: 0 0 8px; }

/* Right Column */
.version-detail-col {
  flex: 1;
  padding: 16px 20px;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.loading-detail-state,
.empty-detail-state {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: #64748b;
  font-size: 13px;
  min-height: 240px;
}

.detail-error-box {
  margin: 16px 0;
  display: flex;
  align-items: center;
  gap: 8px;
}

.detail-content {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.detail-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.revision-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.rollback-publish-hint {
  margin: -8px 0 0;
  color: #64748b;
  font-size: 12px;
}

.detail-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.detail-title-group h3 {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
  margin: 0;
}

.config-summary-box {
  display: flex;
  align-items: center;
  gap: 24px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 10px 16px;
  flex-wrap: wrap;
}

.summary-item {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.summary-item .item-label {
  color: #64748b;
  font-weight: 500;
}

.summary-item .path-mono {
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
  font-size: 12px;
  color: #0f172a;
}

.summary-item .ds-val {
  display: flex;
  align-items: center;
  gap: 4px;
  color: #0f172a;
  font-weight: 500;
}

.summary-item .status-val {
  font-weight: 600;
  color: #0f172a;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
}

/* Trial Section */
.trial-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.trial-subhead {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.subhead-left {
  display: flex;
  align-items: center;
  gap: 16px;
}

.subhead-left h4 {
  font-size: 14px;
  font-weight: 600;
  color: #1e293b;
  margin: 0;
}

.trial-tabs {
  display: inline-flex;
  gap: 4px;
}

.trial-tab {
  background: transparent;
  border: 0;
  border-bottom: 2px solid transparent;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 500;
  color: #64748b;
  cursor: pointer;
  transition: all 0.15s ease;
}

.trial-tab:hover {
  color: #0f172a;
}

.trial-tab.active {
  color: #2563eb;
  border-bottom-color: #2563eb;
  font-weight: 600;
}

.subhead-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.trial-panes {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
  min-height: 260px;
}

.trial-pane {
  display: flex;
  flex-direction: column;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  overflow: hidden;
  background: #ffffff;
}

.pane-title-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 12px;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  font-size: 12px;
  color: #334155;
  min-height: 36px;
  box-sizing: border-box;
}

.result-meta-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.trial-status-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 600;
}

.trial-status-badge.pass {
  color: #16a34a;
}

.trial-status-badge.fail {
  color: #dc2626;
}

.trial-status-badge.unknown {
  color: #d97706;
}

.trial-meta-item {
  color: #64748b;
  font-size: 11.5px;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
}

.pane-editor-container {
  flex: 1;
  min-height: 220px;
  height: 260px;
  display: flex;
  flex-direction: column;
}

.pane-editor-container :deep(.code-editor) {
  height: 100%;
  border: 0;
  border-radius: 0;
}

.dark-result-theme { background: #0f172a; }
.dark-result-theme :deep(.code-editor.json) { background: #0f172a; color: #dbeafe; }
.dark-result-theme :deep(.json .code-toolbar),
.dark-result-theme :deep(.json .code-find),
.dark-result-theme :deep(.json .code-status) { border-color: #ffffff18; }
.dark-result-theme :deep(.json .language-label),
.dark-result-theme :deep(.json .jump-control),
.dark-result-theme :deep(.json .code-gutter) { color: #94a3b8; }
.dark-result-theme :deep(.json .string) { color: #fbbf24; }
.dark-result-theme :deep(.json .keyword),
.dark-result-theme :deep(.json .number) { color: #93c5fd; }
.dark-result-theme :deep(.json .code-toolbar input),
.dark-result-theme :deep(.json .code-find input) { background: #1e293b; border-color: #475569; }
.dark-result-theme :deep(.json .code-toolbar button:hover),
.dark-result-theme :deep(.json .code-find button:hover) { background: #ffffff14; }

.trial-empty-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: #94a3b8;
  font-size: 12px;
  padding: 20px;
  text-align: center;
}

.trial-err-box {
  margin: 12px;
  display: flex;
  align-items: center;
  gap: 8px;
}

.input-err-tip {
  margin: 6px 8px;
  font-size: 11.5px;
}

/* Footer Notice */
.trial-footer-notice {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-top: 10px;
  border-top: 1px dashed #e2e8f0;
  font-size: 12px;
  color: #64748b;
}

.notice-left {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.notice-left .info-icon {
  color: #3b82f6;
}
</style>
