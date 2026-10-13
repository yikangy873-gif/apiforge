<script setup lang="ts">
import { computed, ref, nextTick } from 'vue'
import { Plus, Search, Trash2, SlidersHorizontal, FileJson, X, AlertCircle, RefreshCw, Code2 } from 'lucide-vue-next'
import CodeEditor from '../CodeEditor.vue'
import UiSelect, { type SelectOption } from '../UiSelect.vue'
import { applyExampleImport } from '../../workflow'
import { removeRowDrafts } from '../../parameterDrafts'
import { parseExample, paramTypeLabel, paramImportPreview, parameterIssues, mergeParams, validateCandidateNames, applyCandidateCustomNames, candidateKey } from '../../json/params'
import type { ParamRow, ParamType, HttpMethod } from '../../types'

const props = defineProps<{
  params: ParamRow[]
  binds: string[]
  method: HttpMethod
  jsonExample?: string
  hasUnsyncedBinds?: boolean
}>()

const emit = defineEmits<{
  'update:params': [value: ParamRow[]]
  'invalid-inputs': [value: string[]]
  'update:jsonExample': [value: string]
  'sync-sql-params': []
}>()

const panel = ref<HTMLElement | null>(null)
const focusedParam = ref('')

async function focusParam(name: string) {
  search.value = ''
  focusedParam.value = name
  await nextTick()
  const row = Array.from(panel.value?.querySelectorAll<HTMLElement>('[data-param-row]') ?? []).find(el => el.dataset.paramRow === name)
  row?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  row?.querySelector<HTMLElement>('input,select')?.focus({ preventScroll: true })
  setTimeout(() => { if (focusedParam.value === name) focusedParam.value = '' }, 1800)
}
defineExpose({ focusParam })

const search = ref('')
const matches = (name: string) => name.toLowerCase().includes(search.value.trim().toLowerCase())
const advanced = ref<Record<number, boolean>>({})
const advancedDrafts = ref<Record<string, string>>({})
const advancedErrors = ref<Record<string, string>>({})

function advancedValue(index: number, field: 'defaultValue' | 'exampleValue'): string {
  return advancedDrafts.value[`${index}:${field}`] ?? JSON.stringify(props.params[index][field]) ?? ''
}

function setAdvancedValue(index: number, field: 'defaultValue' | 'exampleValue', raw: string) {
  const key = `${index}:${field}`
  advancedDrafts.value[key] = raw
  try {
    const value = raw.trim() ? JSON.parse(raw) : undefined
    patch(index, { [field]: value })
    delete advancedErrors.value[key]
  } catch {
    advancedErrors.value[key] = `${props.params[index].name} 的${field === 'defaultValue' ? '默认值' : '示例值'}须为 JSON 值`
  }
  emit('invalid-inputs', Object.values(advancedErrors.value))
}

const importing = ref(false)
const importDraft = ref('')
const importMode = ref<'replace' | 'merge'>('replace')
const expandNested = ref(true)
const customNames = ref<Record<string, string>>({})

function setCandidateName(param: ParamRow, index: number, value: string) {
  const key = candidateKey(param, index)
  customNames.value = { ...customNames.value, [key]: value }
}

const imported = computed(() => parseExample(importDraft.value))
const rawCandidates = computed(() => {
  return expandNested.value ? imported.value.expandedParams : imported.value.params
})
const candidates = computed(() => {
  return applyCandidateCustomNames(rawCandidates.value, customNames.value)
})
const nameValidation = computed(() => validateCandidateNames(candidates.value))
const importPreview = computed(() => {
  return paramImportPreview(props.params, candidates.value, nameValidation.value.duplicateNames)
})
const rowIssues = computed(() => parameterIssues(props.params, props.method))
const importable = computed(() => {
  if (!importDraft.value.trim() || imported.value.error || !nameValidation.value.valid) return false
  return candidates.value.length > 0
})

function formatImportJson() {
  try {
    const obj = JSON.parse(importDraft.value)
    importDraft.value = JSON.stringify(obj, null, 2)
  } catch {}
}

const paramTypeOptions: SelectOption[] = [
  { label: '文本', value: 'string', badge: 'str', desc: 'string 字符串' },
  { label: '整数', value: 'integer', badge: 'int', desc: 'integer 整型数字' },
  { label: '小数', value: 'number', badge: 'num', desc: 'number 浮点/小数' },
  { label: '布尔', value: 'boolean', badge: 'bool', desc: 'boolean (true/false)' },
  { label: '数组', value: 'array', badge: 'arr', desc: 'array 列表数组' },
  { label: 'JSON', value: 'json', badge: 'json', desc: 'json 结构化对象' },
  { label: 'JSONB', value: 'jsonb', badge: 'jsonb', desc: 'jsonb 高效二进制' },
]

const arrayItemTypeOptions: SelectOption[] = [
  { label: '整数', value: 'integer', badge: 'int', desc: 'integer 整型数字' },
  { label: '小数', value: 'number', badge: 'num', desc: 'number 浮点/小数' },
  { label: '文本', value: 'string', badge: 'str', desc: 'string 字符串' },
  { label: '布尔', value: 'boolean', badge: 'bool', desc: 'boolean (true/false)' },
]

function patch(index: number, patchData: Partial<ParamRow>) {
  const old = props.params[index]
  if (patchData.type === 'array') advanced.value[index] = true
  const updated = { ...old, ...patchData }
  const nextList = [...props.params]
  nextList[index] = updated
  emit('update:params', nextList)
}

function removeParam(index: number) {
  advancedDrafts.value = removeRowDrafts(advancedDrafts.value, index)
  advancedErrors.value = removeRowDrafts(advancedErrors.value, index)
  advanced.value = removeRowDrafts(advanced.value, index)
  emit('invalid-inputs', Object.values(advancedErrors.value))
  emit('update:params', props.params.filter((_, i) => i !== index))
}

function add() {
  search.value = ''
  let n = 1
  while (props.params.some(p => p.name === `param${n}`)) n++
  emit('update:params', [
    ...props.params,
    { name: `param${n}`, sourceKey: `param${n}`, type: 'string', required: false, typeConfirmed: false }
  ])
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
  if (importMode.value === 'replace') {
    if (imported.value.error || !toApply.length) return
    emit('update:params', toApply)
  } else {
    emit('update:params', mergeParams(props.params, toApply))
  }
  emit('update:jsonExample', importDraft.value)
  customNames.value = {}
  importing.value = false
}

</script>

<template>
  <section ref="panel" class="parameter-panel">
    <!-- Panel Toolbar: Search & Add -->
    <div class="panel-toolbar">
      <div class="search-wrap">
        <Search :size="13" class="search-ico" />
        <input v-model="search" class="search-input" placeholder="搜索请求参数..." />
      </div>
      <div class="toolbar-actions">
        <button
          v-if="binds.length"
          type="button"
          class="btn line btn-sm btn-sync-sql"
          :class="{ 'has-diff': hasUnsyncedBinds }"
          title="从 SQL 脚本中提取并更新绑定参数"
          @click="$emit('sync-sql-params')"
        >
          <RefreshCw :size="12" /> 从 SQL 更新
        </button>
        <button type="button" class="btn ghost btn-sm" @click="openImport" title="从示例 JSON 中提取并格式化参数定义">
          <FileJson :size="12" /> 导入 JSON
        </button>
        <button type="button" class="btn line btn-sm" @click="add" title="添加新参数定义">
          <Plus :size="12" /> 添加参数
        </button>
      </div>
    </div>

    <!-- Parameter Contract Table -->
    <div class="table-scroll">
      <table class="param-table">
        <thead>
          <tr>
            <th style="width: 25%">SQL 参数名</th>
            <th style="width: 28%">请求取值路径</th>
            <th style="width: 23%">类型</th>
            <th style="width: 10%">必填</th>
            <th style="width: 14%; text-align: right">操作</th>
          </tr>
        </thead>
        <tbody>
          <template v-for="(p, i) in params" :key="p.name">
            <tr
              v-show="matches(p.name)"
              :class="{ 'is-focused': focusedParam === p.name, 'is-unconfirmed': p.typeConfirmed === false }"
              :data-param-row="p.name"
            >
              <td class="param-name-cell">
                <input
                  :value="p.name"
                  :aria-label="`SQL 参数名 ${p.name}`"
                  placeholder="SQL 参数名"
                  @input="patch(i, { name: ($event.target as HTMLInputElement).value, sourceKey: ($event.target as HTMLInputElement).value })"
                />
                <span
                  class="bind-tag"
                  :class="{ bound: binds.includes(p.name), unbound: !binds.includes(p.name) }"
                  :title="binds.includes(p.name) ? '已与 SQL :'+p.name+' 绑定' : '未在 SQL 中作为绑定参数使用'"
                >
                  :{{ p.name }}
                </span>
              </td>
              <td class="param-path-cell">
                <div class="path-input-wrap">
                  <input
                    :value="p.requestPath ?? ''"
                    :disabled="method === 'GET'"
                    :title="method === 'GET' ? 'GET 请求不支持嵌套路径，仅支持顶层查询参数' : ''"
                    :aria-label="`${p.name} 请求取值路径`"
                    placeholder="默认读取同名顶层字段"
                    @input="patch(i, { requestPath: ($event.target as HTMLInputElement).value.trim() || null })"
                  />
                  <span
                    v-if="p.requestPath"
                    class="path-binding-pill"
                    :title="`运行时从 Body 的 ${p.requestPath} 读取值并绑定到 SQL :${p.name}`"
                  >
                    :{{ p.name }} ← {{ p.requestPath }}
                  </span>
                </div>
              </td>
              <td class="param-type-cell">
                <UiSelect
                  :model-value="p.type"
                  :options="paramTypeOptions"
                  size="xs"
                  align="left"
                  :class="['param-type-select', { 'is-unconfirmed-type': p.typeConfirmed === false }]"
                  @update:model-value="patch(i, { type: $event as ParamType, typeConfirmed: true })"
                >
                  <template #trigger-label="{ option }">
                    <span class="type-trigger-label">
                      <span v-if="p.typeConfirmed === false" class="unconfirmed-pill" title="待确认类型">待确认</span>
                      <span class="trigger-name">{{ option?.label || paramTypeLabel(p.type) }}</span>
                    </span>
                  </template>
                </UiSelect>
              </td>
              <td>
                <input
                  type="checkbox"
                  :aria-label="`${p.name} 必填`"
                  :checked="p.required"
                  @change="patch(i, { required: ($event.target as HTMLInputElement).checked })"
                />
              </td>
              <td class="row-actions">
                <button
                  type="button"
                  class="advanced-toggle"
                  :class="{ active: advanced[i] }"
                  :title="`${p.name} 高级配置 (默认值/示例/说明)`"
                  @click="advanced[i] = !advanced[i]"
                >
                  <SlidersHorizontal :size="12" />
                </button>
                <button
                  type="button"
                  class="row-remove"
                  :title="binds.includes(p.name) ? '该参数已绑定 SQL，不可直接删除' : `移除参数 ${p.name}`"
                  :disabled="binds.includes(p.name)"
                  @click="removeParam(i)"
                >
                  <Trash2 :size="13" />
                </button>
              </td>
            </tr>

            <!-- Validation Issues Row -->
            <tr v-if="rowIssues[i]?.length && matches(p.name)" class="parameter-errors">
              <td colspan="5">
                <button v-for="issue in rowIssues[i]" :key="issue" @click="focusParam(p.name)">
                  <AlertCircle :size="11" /> {{ issue }}
                </button>
              </td>
            </tr>

            <!-- Advanced Config Row -->
            <tr v-if="advanced[i] && matches(p.name)" class="advanced-row">
              <td colspan="5">
                <div class="advanced-grid">
                  <label class="check-field">
                    <input
                      type="checkbox"
                      :aria-label="`${p.name} 允许 null`"
                      :checked="p.nullable ?? !p.required"
                      @change="patch(i, { nullable: ($event.target as HTMLInputElement).checked })"
                    />
                    允许 null
                  </label>
                  <label class="check-field">
                    <input
                      type="checkbox"
                      :aria-label="`${p.name} 使用默认值`"
                      :checked="p.hasDefault ?? false"
                      @change="patch(i, { hasDefault: ($event.target as HTMLInputElement).checked })"
                    />
                    缺字段时使用默认值
                  </label>
                  <label v-if="p.type === 'array'">
                    元素类型
                    <UiSelect
                      :model-value="p.itemType ?? ''"
                      :options="arrayItemTypeOptions"
                      placeholder="选择类型"
                      size="xs"
                      align="left"
                      style="width: 100%"
                      @update:model-value="patch(i, { itemType: ($event || undefined) as ParamRow['itemType'] })"
                    />
                  </label>
                  <label v-if="p.hasDefault">
                    默认值 (JSON)
                    <input
                      :aria-label="`${p.name} 默认值`"
                      :value="advancedValue(i, 'defaultValue')"
                      placeholder='例如 1、true、"文本"'
                      @input="setAdvancedValue(i, 'defaultValue', ($event.target as HTMLInputElement).value)"
                    />
                  </label>
                  <label>
                    说明备注
                    <input
                      :aria-label="`${p.name} 说明`"
                      :value="p.description ?? ''"
                      placeholder="参数说明或业务含义"
                      @input="patch(i, { description: ($event.target as HTMLInputElement).value })"
                    />
                  </label>
                  <label>
                    示例值 (JSON)
                    <input
                      :aria-label="`${p.name} 示例值`"
                      :value="advancedValue(i, 'exampleValue')"
                      placeholder='例如 "sample"'
                      @input="setAdvancedValue(i, 'exampleValue', ($event.target as HTMLInputElement).value)"
                    />
                  </label>
                </div>
                <p v-if="advancedErrors[`${i}:defaultValue`] || advancedErrors[`${i}:exampleValue`]" class="badbox">
                  {{ advancedErrors[`${i}:defaultValue`] || advancedErrors[`${i}:exampleValue`] }}
                </p>
              </td>
            </tr>
          </template>
        </tbody>
      </table>
    </div>

    <p v-if="params.length && !params.some(p => matches(p.name))" class="empty-inline">没有匹配的参数</p>
    <p v-if="!params.length" class="empty-inline">在 SQL 中输入 :参数名 即可自动提取绑定，也可点击上方“导入 JSON”。</p>

    <div class="parameter-summary">
      <span>共 {{ params.length }} 个参数定义</span>
      <span>:绑定参数自动由 SQL 驱动</span>
    </div>

    <!-- JSON Import Modal Dialog -->
    <div v-if="importing" class="modal-shade" @click.self="closeImport">
      <section class="import-dialog" role="dialog" aria-modal="true" aria-label="从 JSON 导入参数定义">
        <div class="dialog-header">
          <div class="dialog-title-group">
            <FileJson :size="16" class="dialog-ico" />
            <div>
              <h3>从 JSON 导入参数定义</h3>
              <p class="dialog-desc">粘贴 JSON 样本，系统将自动分析键名与类型并合并至参数列表</p>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="closeImport">
            <X :size="16" />
          </button>
        </div>

        <div class="dialog-body">
          <div class="import-mode-bar">
            <span class="mode-label">生成方式：</span>
            <div class="mode-options">
              <label class="mode-radio" :class="{ active: importMode === 'replace' }">
                <input type="radio" v-model="importMode" value="replace" />
                <span>覆盖格式化（按 JSON 重新生成）</span>
              </label>
              <label class="mode-radio" :class="{ active: importMode === 'merge' }">
                <input type="radio" v-model="importMode" value="merge" />
                <span>合并追加（保留现有参数）</span>
              </label>
            </div>
            <button type="button" class="btn line btn-xs btn-format-json" @click="formatImportJson" title="美化并格式化 JSON 排版">
              <Code2 :size="12" /> 格式化 JSON
            </button>
          </div>

          <div class="import-mode-bar">
            <span class="mode-label">对象字段处理：</span>
            <div class="mode-options">
              <label class="mode-radio" :class="{ active: expandNested }">
                <input type="radio" :value="true" v-model="expandNested" />
                <span>展开对象字段映射（推荐，如 data.state）</span>
              </label>
              <label class="mode-radio" :class="{ active: !expandNested }">
                <input type="radio" :value="false" v-model="expandNested" />
                <span>对象整体作为 JSONB</span>
              </label>
            </div>
          </div>

          <CodeEditor v-model="importDraft" label="待导入 JSON 报文" language="json" placeholder='{\n  "data": {\n    "state": "normal"\n  },\n  "page": 1\n}' />
          <p v-if="imported.error" class="badbox">{{ imported.error }}</p>
          <div v-if="!imported.error && !nameValidation.valid" class="badbox">
            <p v-for="err in nameValidation.errors" :key="err">{{ err }}</p>
          </div>
          <template v-if="importDraft.trim() && !imported.error">
            <table class="import-preview">
              <thead>
                <tr><th>字段 / 取值路径</th><th>SQL 参数名</th><th>导入类型</th><th>处理方式</th></tr>
              </thead>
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
                    <strong v-else>{{ importMode === 'replace' ? '全新生成' : (row.status === 'new' ? '新增' : row.status === 'conflict' ? '类型冲突' : '保留') }}</strong>
                    <small v-if="importMode === 'merge' && row.status === 'conflict' && row.existing">
                      保留现有 {{ paramTypeLabel(row.existing.type) }}{{ row.existing.itemType ? ' / ' + row.existing.itemType : '' }}
                    </small>
                    <small v-if="row.status === 'path_update'">
                      设置路径 {{ row.incoming.requestPath }}
                    </small>
                  </td>
                </tr>
              </tbody>
            </table>
            <p class="sub-hint">
              {{ importMode === 'replace' ? '将使用 JSON 字段格式化生成新的请求参数列表。\n' : '已有同名参数配置保留，仅新增未定义的字段或应用路径映射。\n' }}
            </p>
          </template>
        </div>

        <div class="dialog-footer">
          <button type="button" class="btn ghost" @click="closeImport">取消</button>
          <button
            type="button"
            class="btn"
            :disabled="!importable"
            @click="applyImport"
          >
            {{ importMode === 'replace' ? '确定格式化生成' : '应用合并' }}
          </button>
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.parameter-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  gap: 8px;
}

.panel-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-shrink: 0;
}

.search-wrap {
  position: relative;
  flex: 1;
  max-width: 240px;
}

.search-ico {
  position: absolute;
  left: 8px;
  top: 50%;
  transform: translateY(-50%);
  color: #94a3b8;
  pointer-events: none;
}

.search-input {
  width: 100%;
  padding: 4px 8px 4px 26px;
  font-size: 11.5px;
  border: 1px solid #cbd5e1;
  border-radius: 5px;
  background: #ffffff;
  color: #1e293b;
  box-sizing: border-box;
}

.search-input:focus {
  border-color: #0052d9;
  outline: none;
}

.toolbar-actions {
  display: flex;
  gap: 6px;
}

.btn-sm {
  padding: 4px 8px;
  font-size: 11.5px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.table-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  border: 1px solid #e6ebf2;
  border-radius: 6px;
  background: #ffffff;
}

.param-table {
  width: 100%;
  border-collapse: collapse;
}

.param-table th {
  position: sticky;
  top: 0;
  z-index: 2;
  color: #64748b;
  font-size: 11.5px;
  text-align: left;
  background: #f8fafc;
  font-weight: 600;
  padding: 6px 8px;
  border-bottom: 1px solid #e2e8f0;
}

.param-table td {
  padding: 4px 8px;
  border-bottom: 1px solid #f1f5f9;
  font-size: 12px;
}

.param-name-cell {
  display: flex;
  align-items: center;
  gap: 5px;
}

.param-name-cell input {
  flex: 1;
  min-width: 60px;
  padding: 3px 6px;
  border: 1px solid transparent;
  background: transparent;
  font-size: 12px;
  border-radius: 4px;
}

.param-name-cell input:hover,
.param-name-cell input:focus {
  border-color: #cbd5e1;
  background: #ffffff;
}

.bind-tag {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 4px;
  white-space: nowrap;
  font-family: ui-monospace, monospace;
}

.bind-tag.bound {
  background: #e7f0ff;
  color: #0052d9;
}

.bind-tag.unbound {
  background: #f1f5f9;
  color: #94a3b8;
}

.param-path-cell {
  position: relative;
}

.path-input-wrap {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.path-input-wrap input {
  width: 100%;
  padding: 3px 6px;
  border: 1px solid transparent;
  background: transparent;
  font-size: 11.5px;
  border-radius: 4px;
  font-family: ui-monospace, monospace;
}

.path-input-wrap input:hover,
.path-input-wrap input:focus {
  border-color: #cbd5e1;
  background: #ffffff;
}

.path-input-wrap input:disabled {
  opacity: 0.5;
  cursor: not-allowed;
  background: #f8fafc;
}

.path-binding-pill {
  font-size: 9.5px;
  color: #0284c7;
  background: #f0f9ff;
  border: 1px solid #bae6fd;
  border-radius: 3px;
  padding: 0 4px;
  display: inline-block;
  white-space: nowrap;
  font-family: ui-monospace, monospace;
}

.bad-text {
  color: #dc2626;
}

.info-text {
  color: #0284c7;
}

.param-table select {
  padding: 3px 6px;
  font-size: 11.5px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
}

.param-table select:hover,
.param-table select:focus {
  border-color: #cbd5e1;
  background: #ffffff;
}

.row-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 2px;
  white-space: nowrap;
}

.advanced-toggle,
.row-remove {
  border: 0;
  background: transparent;
  padding: 3px;
  border-radius: 4px;
  cursor: pointer;
  color: #64748b;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.advanced-toggle:hover,
.advanced-toggle.active {
  background: #e7f0ff;
  color: #0052d9;
}

.row-remove:hover:not(:disabled) {
  background: #fee2e2;
  color: #dc2626;
}

.row-remove:disabled {
  opacity: 0.3;
  cursor: not-allowed;
}

.advanced-row td {
  background: #f8fafc;
  padding: 8px 10px;
  border-bottom: 1px solid #e2e8f0;
}

.advanced-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 8px;
}

.advanced-grid label {
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 11px;
  color: #64748b;
}

.advanced-grid label.check-field {
  flex-direction: row;
  align-items: center;
  gap: 6px;
  margin-top: 14px;
  color: #334155;
}

.advanced-grid input,
.advanced-grid select {
  padding: 3px 6px;
  font-size: 11.5px;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  background: #ffffff;
}

.parameter-errors td {
  background: #fff1f2;
  padding: 4px 8px;
}

.parameter-errors button {
  border: 0;
  background: transparent;
  color: #e11d48;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  padding: 0;
}

.parameter-summary {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 11px;
  color: #94a3b8;
  padding: 2px 4px;
  flex-shrink: 0;
}

.is-focused td {
  background: #eff6ff !important;
}

.is-unconfirmed td {
  border-left: 2px solid #f59e0b;
}

.empty-inline {
  text-align: center;
  color: #94a3b8;
  font-size: 12px;
  padding: 20px 0;
  margin: 0;
}


.param-type-cell {
  padding: 3px 6px;
}

.param-type-select {
  width: 100%;
  max-width: 130px;
}

:deep(.param-type-select .ui-select-trigger) {
  height: 26px;
  padding: 0 6px 0 6px;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #f8fafc;
  font-size: 11.5px;
  color: #334155;
  transition: all 0.15s ease;
}

:deep(.param-type-select .ui-select-trigger:hover) {
  border-color: #cbd5e1;
  background: #ffffff;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
}

:deep(.param-type-select.is-open .ui-select-trigger) {
  border-color: #0052d9;
  background: #ffffff;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

:deep(.param-type-select.is-unconfirmed-type .ui-select-trigger) {
  border-color: #f59e0b;
  background: #fffbeb;
}

:deep(.param-type-select.is-unconfirmed-type .ui-select-trigger:hover) {
  border-color: #d97706;
  background: #fef3c7;
}

.type-trigger-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.unconfirmed-pill {
  font-size: 9.5px;
  font-weight: 600;
  color: #b45309;
  background: #fef3c7;
  border: 1px solid #fde68a;
  padding: 0 3px;
  border-radius: 3px;
  letter-spacing: -0.02em;
  white-space: nowrap;
}

.trigger-name {
  font-weight: 550;
  color: #1e293b;
}

/* Modal Dialog Styles */
.modal-shade {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
  z-index: 1000;
  display: grid;
  place-items: center;
}

.import-dialog {
  background: #ffffff;
  border-radius: 8px;
  width: 90%;
  max-width: 560px;
  max-height: 85vh;
  display: flex;
  flex-direction: column;
  box-shadow: 0 10px 25px rgba(0, 0, 0, 0.15);
  overflow: hidden;
}

.dialog-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid #e2e8f0;
}

.dialog-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.dialog-ico {
  color: #0052d9;
}

.dialog-title-group h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: #0f172a;
}

.dialog-desc {
  margin: 0;
  font-size: 11.5px;
  color: #64748b;
}

.dialog-close-btn {
  border: 0;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 4px;
  display: grid;
  place-items: center;
}

.dialog-close-btn:hover {
  color: #0f172a;
}

.dialog-body {
  padding: 14px 16px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.import-preview {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
  margin-top: 6px;
}

.import-preview th,
.import-preview td {
  padding: 4px 8px;
  border: 1px solid #e2e8f0;
  text-align: left;
}

.import-preview th {
  background: #f8fafc;
  color: #64748b;
}

.import-preview td.new {
  color: #16a34a;
}

.import-preview td.conflict {
  color: #d97706;
}

.import-preview td.preserve {
  color: #64748b;
}

.sub-hint {
  font-size: 11px;
  color: #94a3b8;
  margin: 0;
}

.dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 10px 16px;
  border-top: 1px solid #e2e8f0;
  background: #f8fafc;
}

.btn-sync-sql {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.btn-sync-sql.has-diff {
  border-color: #2563eb !important;
  color: #1d4ed8 !important;
  background-color: #eff6ff !important;
}

.import-mode-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  margin-bottom: 10px;
  flex-wrap: wrap;
}

.import-mode-bar .mode-label {
  font-size: 12px;
  font-weight: 600;
  color: #475569;
}

.import-mode-bar .mode-options {
  display: flex;
  align-items: center;
  gap: 12px;
}

.mode-radio {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: #64748b;
  cursor: pointer;
}

.mode-radio.active {
  color: #0f172a;
  font-weight: 500;
}

.btn-format-json {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.name-edit-wrap {
  display: flex;
  align-items: center;
  gap: 2px;
}

.candidate-name-input {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  font-weight: 600;
  padding: 2px 5px;
  border: 1px solid #d1d5db;
  border-radius: 4px;
  width: 100%;
  max-width: 130px;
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
  font-size: 12px;
}

</style>
