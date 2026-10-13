<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Code2, FileJson, Sparkles, X } from 'lucide-vue-next'
import { formatJson } from '../../editorText'
import CodeEditor from '../CodeEditor.vue'
import { applyExampleImport, fillExampleValues, fillExampleResult } from '../../workflow'
import { parseExample, paramTypeLabel, paramImportPreview, mergeParams, validateCandidateNames, applyCandidateCustomNames, candidateKey } from '../../json/params'
import type { ParamRow, HttpMethod } from '../../types'

import { readPathValue, setPathValue, deletePathValue, validateFormPathWrite } from '../../json/requestPath'

const props = defineProps<{
  payload: string
  params: ParamRow[]
  jsonExample?: string
  method: HttpMethod
}>()

const emit = defineEmits<{
  'update:payload': [value: string]
  'update:params': [value: ParamRow[]]
  'update:jsonExample': [value: string]
}>()

const mode = ref<'form' | 'json'>('json')
const valueDrafts = ref<Record<string, string>>({})
const structureConflict = ref('')
let emittedPayload = ''

watch(() => props.payload, value => {
  if (value !== emittedPayload) valueDrafts.value = {}
})

function outputPayload(value: Record<string, unknown>) {
  emittedPayload = JSON.stringify(value, null, 2)
  emit('update:payload', emittedPayload)
}

function valueText(value: unknown): string {
  return value !== null && typeof value === 'object' ? JSON.stringify(value) : String(value ?? '')
}

const body = computed<Record<string, unknown> | null>(() => {
  try {
    const v = JSON.parse(props.payload || '{}')
    return v && typeof v === 'object' && !Array.isArray(v) ? v : null
  } catch {
    return null
  }
})

function state(p: ParamRow): string {
  if (!body.value) return 'omit'
  const lookup = readPathValue(body.value, p.requestPath, p.name)
  if (lookup.structureError) return 'omit'
  if (!lookup.present) return 'omit'
  return lookup.value === null ? 'null' : 'value'
}

function valueOf(p: ParamRow): unknown {
  if (!body.value) return undefined
  const lookup = readPathValue(body.value, p.requestPath, p.name)
  return lookup.present ? lookup.value : undefined
}

function setState(p: ParamRow, value: string) {
  delete valueDrafts.value[p.name]
  structureConflict.value = ''
  const current = body.value ?? {}

  if (value === 'omit') {
    const conflict = validateFormPathWrite(p, true, undefined, current, props.params)
    if (conflict) {
      structureConflict.value = conflict
      return
    }
    const next = JSON.parse(JSON.stringify(current))
    const res = deletePathValue(next, p.requestPath, p.name)
    if (!res.ok && res.error) structureConflict.value = res.error
    outputPayload(next)
  } else if (value === 'null') {
    const conflict = validateFormPathWrite(p, false, null, current, props.params)
    if (conflict) {
      structureConflict.value = conflict
      return
    }
    const next = JSON.parse(JSON.stringify(current))
    const res = setPathValue(next, p.requestPath, p.name, null)
    if (!res.ok && res.error) structureConflict.value = res.error
    outputPayload(next)
  } else if (state(p) !== 'value') {
    const defaultVal = p.type === 'boolean' ? false : p.type === 'number' || p.type === 'integer' ? 0 : p.type === 'array' ? [] : p.type === 'json' || p.type === 'jsonb' ? {} : ''
    const conflict = validateFormPathWrite(p, false, defaultVal, current, props.params)
    if (conflict) {
      structureConflict.value = conflict
      return
    }
    const next = JSON.parse(JSON.stringify(current))
    const res = setPathValue(next, p.requestPath, p.name, defaultVal)
    if (!res.ok && res.error) structureConflict.value = res.error
    outputPayload(next)
  }
}

function setValue(p: ParamRow, raw: string) {
  valueDrafts.value[p.name] = raw
  structureConflict.value = ''
  const current = body.value ?? {}
  let targetVal: unknown = raw
  let isOmit = false

  if (p.type === 'number' || p.type === 'integer') {
    if (!raw.trim()) {
      isOmit = true
    } else {
      const n = Number(raw)
      targetVal = Number.isNaN(n) ? raw : n
    }
  } else if (p.type === 'boolean') {
    targetVal = raw === 'true'
  } else if (p.type === 'array' || p.type === 'json' || p.type === 'jsonb') {
    try { targetVal = JSON.parse(raw) } catch { targetVal = raw }
  }

  const conflict = validateFormPathWrite(p, isOmit, targetVal, current, props.params)
  if (conflict) {
    structureConflict.value = conflict
    return
  }

  const next = JSON.parse(JSON.stringify(current))
  if (isOmit) {
    deletePathValue(next, p.requestPath, p.name)
    outputPayload(next)
    return
  }
  const res = setPathValue(next, p.requestPath, p.name, targetVal)
  if (!res.ok && res.error) {
    structureConflict.value = res.error
  }
  outputPayload(next)
}

// JSON Import Modal State
const importing = ref(false)
const importDraft = ref('')
const expandNested = ref(true)
const customNames = ref<Record<string, string>>({})

function setCandidateName(param: ParamRow, index: number, value: string) {
  const key = candidateKey(param, index)
  customNames.value = { ...customNames.value, [key]: value }
}

const imported = computed(() => parseExample(importDraft.value))
const rawCandidates = computed(() => expandNested.value ? imported.value.expandedParams : imported.value.params)
const candidates = computed(() => applyCandidateCustomNames(rawCandidates.value, customNames.value))
const nameValidation = computed(() => validateCandidateNames(candidates.value))
const importPreview = computed(() => paramImportPreview(props.params, candidates.value, nameValidation.value.duplicateNames))
const importable = computed(() => {
  if (!importDraft.value.trim() || imported.value.error || !nameValidation.value.valid) return false
  return candidates.value.length > 0
})

function formatPayloadJson() {
  const { formatted, error } = formatJson(props.payload)
  if (!error) {
    emit('update:payload', formatted)
  }
}

function openImport() {
  importDraft.value = props.jsonExample || ''
  customNames.value = {}
  importing.value = true
}

function closeImport() {
  customNames.value = {}
  importing.value = false
}

function applyImport() {
  if (!importable.value) return
  const toApply = candidates.value.map(p => ({ ...p, typeConfirmed: p.type !== 'null' }))
  emit('update:params', mergeParams(props.params, toApply))
  const importedPayload = applyExampleImport(
    props.params,
    props.payload,
    importDraft.value,
    { expandNested: expandNested.value, customParams: toApply },
  )
  if (importedPayload) {
    emit('update:payload', importedPayload.payload)
  }
  emit('update:jsonExample', importDraft.value)
  customNames.value = {}
  importing.value = false
}

function fillExamples() {
  if (body.value) {
    structureConflict.value = ''
    const { payload: nextPayload, conflicts } = fillExampleResult(body.value, props.params)
    if (conflicts.length) {
      structureConflict.value = conflicts.join('；')
    }
    outputPayload(nextPayload)
  }
}

</script>

<template>
  <section class="test-payload-panel">
    <!-- Top toolbar for test input -->
    <div class="payload-toolbar">
      <div class="toolbar-left">
        <strong>请求参数值</strong>
        <div class="segmented">
          <button type="button" :class="{ active: mode === 'json' }" @click="mode = 'json'">JSON</button>
          <button type="button" :class="{ active: mode === 'form' }" @click="mode = 'form'">表单</button>
        </div>
      </div>
      <div class="actions">
        <button type="button" class="btn ghost btn-xs" @click="openImport" title="从 JSON 格式自动导入并合并参数">
          <FileJson :size="12" /> 导入 JSON
        </button>
        <button
          v-if="mode === 'json'"
          type="button"
          class="btn ghost btn-xs"
          title="格式化当前 JSON 报文"
          @click="formatPayloadJson"
        >
          <Code2 :size="12" /> 格式化
        </button>
        <button
          type="button"
          class="btn ghost btn-xs"
          :disabled="!body || !params.some(p => p.exampleValue !== undefined && (p.exampleValue !== null || (p.nullable ?? !p.required)))"
          @click="fillExamples"
          title="填充参数配置中定义的示例值"
        >
          <Sparkles :size="12" /> 填入示例
        </button>
      </div>
    </div>

    <!-- Body Area -->
    <div class="payload-editor-wrap">
      <CodeEditor
        v-if="mode === 'json'"
        :model-value="payload"
        label="本次测试 JSON"
        language="json"
        @update:model-value="emit('update:payload', $event)"
      />
      <div v-else class="test-form-scroll">
        <table class="form-table">
          <thead>
            <tr>
              <th style="width: 40%">参数名</th>
              <th style="width: 60%">测试值</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in params" :key="p.name">
              <td class="value-name">
                <span class="param-binding-name">:{{ p.name }}</span>
                <span v-if="p.requestPath" class="path-tag" :title="`取值路径: ${p.requestPath}`">← {{ p.requestPath }}</span>
              </td>
              <td>
                <div class="test-value">
                  <select :aria-label="`${p.name} 值状态`" :value="state(p)" :disabled="!body" @change="setState(p, ($event.target as HTMLSelectElement).value)">
                    <option value="omit">省略</option>
                    <option value="value">传值</option>
                    <option value="null">null</option>
                  </select>
                  <select v-if="p.type === 'boolean' && state(p) === 'value'" :aria-label="`${p.name} 测试值`" :value="String(valueOf(p))" @change="setValue(p, ($event.target as HTMLSelectElement).value)">
                    <option value="true">true</option>
                    <option value="false">false</option>
                  </select>
                  <input
                    v-else
                    :aria-label="`${p.name} 测试值`"
                    :disabled="state(p) !== 'value' || !body"
                    :value="state(p) === 'value' ? (valueDrafts[p.name] ?? valueText(valueOf(p))) : ''"
                    placeholder="测试值"
                    @input="setValue(p, ($event.target as HTMLInputElement).value)"
                  />
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
    <p v-if="structureConflict" class="badbox payload-error">{{ structureConflict }}</p>
    <p v-if="!body" class="badbox payload-error">测试 JSON 语法尚未完成，请在 JSON 模式修正。</p>

    <!-- JSON Import Dialog -->
    <div v-if="importing" class="modal-shade" @click.self="closeImport">
      <section class="import-dialog" role="dialog" aria-modal="true" aria-label="导入 JSON 参数">
        <div class="dialog-head">
          <h3>导入 JSON 生成参数</h3>
          <button type="button" class="close-btn" @click="closeImport"><X :size="16" /></button>
        </div>
        <div class="import-mode-bar">
          <span class="mode-label">对象字段处理：</span>
          <div class="mode-options">
            <label class="mode-radio" :class="{ active: expandNested }">
              <input type="radio" :value="true" v-model="expandNested" />
              <span>展开字段路径（如 data.state）</span>
            </label>
            <label class="mode-radio" :class="{ active: !expandNested }">
              <input type="radio" :value="false" v-model="expandNested" />
              <span>对象整体作为 JSONB</span>
            </label>
          </div>
        </div>
        <CodeEditor v-model="importDraft" label="待导入 JSON" language="json" placeholder='{"id": 1, "name": "sample"}' />
        <p v-if="imported.error" class="badbox">{{ imported.error }}</p>
        <div v-if="!imported.error && !nameValidation.valid" class="badbox">
          <p v-for="err in nameValidation.errors" :key="err">{{ err }}</p>
        </div>
        <template v-if="importDraft.trim() && !imported.error">
          <table class="import-preview">
            <thead><tr><th>字段 / 取值路径</th><th>SQL 参数名</th><th>导入类型</th><th>处理</th></tr></thead>
            <tbody>
              <tr v-for="(row, idx) in importPreview" :key="(row.incoming.requestPath || row.name) + idx">
                <td><code>{{ row.incoming.requestPath || row.name }}</code></td>
                <td class="candidate-name-cell">
                  <div class="name-edit-wrap">
                    <span class="bind-prefix">:</span>
                    <input
                      class="candidate-name-input"
                      :value="row.incoming.name"
                      :aria-label="`修改 ${row.incoming.requestPath || row.name} 的 SQL 参数名`"
                      @input="setCandidateName(row.incoming, idx, ($event.target as HTMLInputElement).value)"
                    />
                  </div>
                </td>
                <td>{{ paramTypeLabel(row.incoming.type) }}{{ row.incoming.itemType ? ' / ' + row.incoming.itemType : '' }}</td>
                <td :class="row.status">
                  <strong v-if="row.status === 'duplicate_leaf'" class="bad-text">参数名冲突</strong>
                  <strong v-else-if="row.status === 'path_update'" class="info-text">更新路径</strong>
                  <strong v-else>{{ row.status === 'new' ? '新增' : row.status === 'conflict' ? '类型冲突' : '保留' }}</strong>
                  <small v-if="row.status === 'conflict' && row.existing">保留 {{ paramTypeLabel(row.existing.type) }}{{ row.existing.itemType ? ' / ' + row.existing.itemType : '' }}</small>
                </td>
              </tr>
            </tbody>
          </table>
          <p class="sub">已有参数配置和测试值保留，新增字段才使用导入值。</p>
        </template>
        <div class="dialog-foot">
          <button type="button" class="btn ghost" @click="closeImport">取消</button>
          <button type="button" class="btn" :disabled="!importable" @click="applyImport">应用合并</button>
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.test-payload-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.payload-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 32px;
  padding-bottom: 6px;
  border-bottom: 1px solid #eef2f7;
  margin-bottom: 6px;
  box-sizing: border-box;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.toolbar-left strong {
  font-size: 12px;
  color: #334155;
}

.segmented {
  display: inline-flex;
  border: 1px solid #e2e8f0;
  border-radius: 5px;
  padding: 1px;
}

.segmented button {
  border: 0;
  background: transparent;
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 4px;
  color: #64748b;
  cursor: pointer;
}

.segmented button.active {
  background: #e7f0ff;
  color: #0052d9;
  font-weight: 600;
}

.actions {
  display: flex;
  gap: 4px;
}

.btn-xs {
  padding: 3px 6px;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.payload-editor-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
}

.payload-editor-wrap :deep(.code-editor) {
  flex: 1;
  height: 100% !important;
  min-height: 100px;
}

.test-form-scroll {
  flex: 1;
  overflow: auto;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
}

.form-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
}

.form-table th {
  position: sticky;
  top: 0;
  background: #f8fafc;
  color: #64748b;
  padding: 5px 8px;
  text-align: left;
  border-bottom: 1px solid #e2e8f0;
}

.form-table td {
  padding: 4px 8px;
  border-bottom: 1px solid #f1f5f9;
}

.value-name {
  color: #334155;
  font-family: ui-monospace, SFMono-Regular, monospace;
}

.test-value {
  display: flex;
  gap: 4px;
}

.test-value select:first-child {
  width: 64px;
}

.test-value input,
.test-value select {
  padding: 3px 6px;
  font-size: 11px;
}

.payload-error {
  margin-top: 4px;
  font-size: 11px;
}

.modal-shade {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.48);
  backdrop-filter: blur(2px);
  z-index: 1000;
  display: grid;
  place-items: center;
  padding: 16px;
}

.import-dialog {
  background: #ffffff;
  padding: 18px;
  border-radius: 10px;
  width: min(600px, 94vw);
  box-shadow: 0 20px 60px rgba(0, 0, 0, 0.15);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.dialog-head h3 {
  margin: 0;
  font-size: 14px;
  color: #1e3a5f;
}

.close-btn {
  border: 0;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 2px;
}

.dialog-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 6px;
}

.import-preview {
  width: 100%;
  border-collapse: collapse;
  margin: 6px 0;
  font-size: 11px;
}

.import-preview th,
.import-preview td {
  padding: 4px 6px;
  border-bottom: 1px solid #e2e8f0;
  text-align: left;
}

.import-preview .new { color: #16a34a; }
.import-preview .conflict { color: #d97706; }
.import-preview .retained { color: #64748b; }

.param-binding-name {
  font-weight: 500;
  color: #1e293b;
}

.path-tag {
  font-size: 10px;
  color: #0284c7;
  background: #f0f9ff;
  border: 1px solid #bae6fd;
  border-radius: 3px;
  padding: 1px 4px;
  margin-left: 4px;
  white-space: nowrap;
}

.bad-text {
  color: #dc2626;
}

.info-text {
  color: #0284c7;
}

.import-mode-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  margin-bottom: 4px;
  flex-wrap: wrap;
}

.import-mode-bar .mode-label {
  font-size: 11.5px;
  font-weight: 600;
  color: #475569;
}

.import-mode-bar .mode-options {
  display: flex;
  align-items: center;
  gap: 10px;
}

.mode-radio {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: #64748b;
  cursor: pointer;
}

.mode-radio.active {
  color: #0f172a;
  font-weight: 500;
}

.name-edit-wrap {
  display: flex;
  align-items: center;
  gap: 2px;
}

.candidate-name-input {
  font-family: var(--font-mono, monospace);
  font-size: 11px;
  font-weight: 600;
  padding: 2px 4px;
  border: 1px solid #d1d5db;
  border-radius: 4px;
  width: 100%;
  max-width: 120px;
  background: #ffffff;
  color: #0f172a;
  box-sizing: border-box;
}

.candidate-name-input:focus {
  outline: none;
  border-color: #2563eb;
  box-shadow: 0 0 0 1px #2563eb;
}

.bind-prefix {
  font-family: var(--font-mono, monospace);
  font-weight: 700;
  color: #64748b;
  font-size: 11px;
}
</style>
