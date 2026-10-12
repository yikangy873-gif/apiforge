<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import CodeEditor from '../CodeEditor.vue'
import { applyExampleImport, fillExampleValues } from '../../workflow'
import { removeRowDrafts } from '../../parameterDrafts'
import { parseExample, paramTypeLabel, paramImportPreview, parameterIssues } from '../../json/params'
import type { ParamRow, ParamType, HttpMethod } from '../../types'
const props = defineProps<{ params: ParamRow[]; binds: string[]; payload: string; jsonExample: string; method: HttpMethod }>()
const emit = defineEmits<{ 'update:params': [value: ParamRow[]]; 'update:payload': [value: string]; 'update:jsonExample': [value: string]; 'invalid-inputs': [value: string[]] }>()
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
const mode = ref<'form' | 'json'>('json')
const search = ref('')
const matches = (name: string) => name.toLowerCase().includes(search.value.trim().toLowerCase())
const advanced = ref<Record<number, boolean>>({})
const valueDrafts = ref<Record<string, string>>({})
const advancedDrafts = ref<Record<string, string>>({})
const advancedErrors = ref<Record<string, string>>({})
let emittedPayload = ''
watch(() => props.payload, value => { if (value !== emittedPayload) valueDrafts.value = {} })
function outputPayload(value: Record<string, unknown>) {
  emittedPayload = JSON.stringify(value, null, 2)
  emit('update:payload', emittedPayload)
}
function valueText(value: unknown): string { return value !== null && typeof value === 'object' ? JSON.stringify(value) : String(value ?? '') }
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
  } catch { advancedErrors.value[key] = `${props.params[index].name} 的${field === 'defaultValue' ? '默认值' : '示例值'}须为 JSON 值` }
  emit('invalid-inputs', Object.values(advancedErrors.value))
}
const importing = ref(false)
const importDraft = ref('')
const imported = computed(() => parseExample(importDraft.value))
const importPreview = computed(() => paramImportPreview(props.params, imported.value.params))
const rowIssues = computed(() => parameterIssues(props.params, props.method))
const importable = computed(() => applyExampleImport(props.params, props.payload, importDraft.value))
const body = computed<Record<string, unknown> | null>(() => {
  try { const v = JSON.parse(props.payload || '{}'); return v && typeof v === 'object' && !Array.isArray(v) ? v : null } catch { return null }
})
function patch(index: number, patch: Partial<ParamRow>) {
  const old = props.params[index]
  if (patch.type === 'array') advanced.value[index] = true
  if (patch.hasDefault === false) {
    delete advancedErrors.value[`${index}:defaultValue`]
    delete advancedDrafts.value[`${index}:defaultValue`]
    emit('invalid-inputs', Object.values(advancedErrors.value))
  }
  emit('update:params', props.params.map((p, i) => i === index ? { ...p, ...patch } : p))
  if (patch.name && patch.name !== old.name && body.value && Object.hasOwn(body.value, old.name) && !Object.hasOwn(body.value, patch.name)) {
    const next = { ...body.value, [patch.name]: body.value[old.name] }; delete next[old.name]
    outputPayload(next)
  }
}
function setValue(p: ParamRow, raw: string) {
  const next = { ...(body.value ?? {}) }
  valueDrafts.value[p.name] = raw
  if (p.type === 'integer' || p.type === 'number') next[p.name] = raw.trim() && Number.isFinite(Number(raw)) ? Number(raw) : raw
  else if (['array', 'json', 'jsonb'].includes(p.type)) { try { next[p.name] = JSON.parse(raw) } catch { next[p.name] = raw } }
  else if (p.type === 'boolean') next[p.name] = raw === 'true'
  else next[p.name] = raw
  outputPayload(next)
}
function state(p: ParamRow): string { return !body.value || !Object.hasOwn(body.value, p.name) ? 'omit' : body.value[p.name] === null ? 'null' : 'value' }
function setState(p: ParamRow, value: string) {
  delete valueDrafts.value[p.name]
  const next = { ...(body.value ?? {}) }
  if (value === 'omit') delete next[p.name]
  else if (value === 'null') next[p.name] = null
  else if (state(p) !== 'value') next[p.name] = p.type === 'boolean' ? false : p.type === 'number' || p.type === 'integer' ? 0 : p.type === 'array' ? [] : p.type === 'json' || p.type === 'jsonb' ? {} : ''
  outputPayload(next)
}
function removeParam(index: number) {
  const removed = props.params[index]
  delete valueDrafts.value[removed.name]
  advancedDrafts.value = removeRowDrafts(advancedDrafts.value, index)
  advancedErrors.value = removeRowDrafts(advancedErrors.value, index)
  advanced.value = removeRowDrafts(advanced.value, index)
  emit('invalid-inputs', Object.values(advancedErrors.value))
  emit('update:params', props.params.filter((_, i) => i !== index))
}
function add() {
  search.value = ''
  let n = 1; while (props.params.some(p => p.name === `param${n}`)) n++
  emit('update:params', [...props.params, { name: `param${n}`, sourceKey: `param${n}`, type: 'string', required: false, typeConfirmed: false }])
}
function applyImport() {
  if (!importable.value) return
  emit('update:params', importable.value.params)
  emit('update:payload', importable.value.payload)
  emit('update:jsonExample', importDraft.value)
  importing.value = false
}
</script>
<template>
  <section ref="panel" class="parameter-panel">
    <div class="panel-heading"><h2>请求参数 <small>{{ params.length }}</small></h2><div class="actions"><input class="param-search" v-model="search" type="search" aria-label="搜索参数" placeholder="搜索参数" /><button class="btn line btn-sm" @click="add">＋ 添加参数</button></div></div>
    <div class="table-scroll"><table class="param-table">
      <thead><tr><th>请求字段名</th><th>类型</th><th>必填</th><th>绑定</th><th></th></tr></thead>
      <tbody><template v-for="(p, i) in params" :key="i"><tr :data-param-row="p.name" :class="{ highlighted: focusedParam === p.name }" v-show="matches(p.name)">
        <td><input :aria-label="`参数 ${i + 1} 名称`" maxlength="63" :value="p.name" @input="patch(i, { name: ($event.target as HTMLInputElement).value })" /><small v-if="p.sourceKey !== p.name" class="sub">导入来源 {{ p.sourceKey }}</small></td>
        <td><select :aria-label="`${p.name} 类型`" :value="p.typeConfirmed === false ? '' : p.type" @change="patch(i, { type: ($event.target as HTMLSelectElement).value as ParamType, typeConfirmed: true })"><option value="" disabled>待确认</option><option v-for="t in (['integer', 'number', 'string', 'boolean', 'null', 'array', 'json', 'jsonb'] as const)" :key="t" :value="t">{{ paramTypeLabel(t) }}</option></select></td>
        <td><input type="checkbox" :aria-label="`${p.name} 必填`" :checked="p.required" @change="patch(i, { required: ($event.target as HTMLInputElement).checked })" /></td>
        <td><span :title="binds.includes(p.name) ? ':' + p.name : '未被 SQL 使用'" :class="binds.includes(p.name) ? 'bound' : 'sub'">{{ binds.includes(p.name) ? '已绑定' : '未使用' }}</span></td>
        <td class="row-actions"><button class="advanced-toggle" :aria-label="`${p.name} 高级设置`" @click="advanced[i] = !advanced[i]">高级</button><button class="row-remove" :aria-label="`移除参数 ${p.name}`" :disabled="binds.includes(p.name)" @click="removeParam(i)">×</button></td>
      </tr><tr v-if="rowIssues[i]?.length && matches(p.name)" class="parameter-errors"><td colspan="5"><button v-for="issue in rowIssues[i]" :key="issue" @click="focusParam(p.name)">{{ issue }}</button></td></tr><tr v-if="advanced[i] && matches(p.name)" class="advanced-row"><td colspan="5"><div class="advanced-grid">
        <label class="check-field"><input type="checkbox" :aria-label="`${p.name} 允许 null`" :checked="p.nullable ?? !p.required" @change="patch(i, { nullable: ($event.target as HTMLInputElement).checked })" />允许 null</label>
        <label class="check-field"><input type="checkbox" :aria-label="`${p.name} 使用默认值`" :checked="p.hasDefault ?? false" @change="patch(i, { hasDefault: ($event.target as HTMLInputElement).checked })" />缺字段时使用默认值</label>
        <label v-if="p.type === 'array'">元素类型<select :aria-label="`${p.name} 数组元素类型`" :value="p.itemType ?? ''" @change="patch(i, { itemType: ($event.target as HTMLSelectElement).value as ParamRow['itemType'] })"><option value="" disabled>选择类型</option><option v-for="t in (['integer','number','string','boolean'] as const)" :key="t" :value="t">{{ paramTypeLabel(t) }}</option></select></label>
        <label v-if="p.hasDefault">默认值（JSON）<input :aria-label="`${p.name} 默认值`" :value="advancedValue(i, 'defaultValue')" placeholder='例如 1、true、"文本"' @input="setAdvancedValue(i, 'defaultValue', ($event.target as HTMLInputElement).value)" /></label>
        <label>说明<input :aria-label="`${p.name} 说明`" :value="p.description ?? ''" @input="patch(i, { description: ($event.target as HTMLInputElement).value })" /></label>
        <label>示例值（JSON）<input :aria-label="`${p.name} 示例值`" :value="advancedValue(i, 'exampleValue')" @input="setAdvancedValue(i, 'exampleValue', ($event.target as HTMLInputElement).value)" /></label>
      </div><p v-if="advancedErrors[`${i}:defaultValue`] || advancedErrors[`${i}:exampleValue`]" class="badbox">{{ advancedErrors[`${i}:defaultValue`] || advancedErrors[`${i}:exampleValue`] }}</p></td></tr></template></tbody>
    </table></div>
    <p v-if="params.length && !params.some(p => matches(p.name))" class="empty-inline">没有匹配的参数</p>
    <p v-if="!params.length" class="empty-inline">SQL 中输入 :参数名 即会加入此表，也可导入 JSON。</p>
    <div class="parameter-summary">共 {{ params.length }} 个参数 · SQL 参数自动同步<span>点击「高级」配置默认值与可空</span></div>
    <div class="test-input-section">
      <div class="panel-heading"><h2>测试输入</h2><div class="actions"><div class="segmented"><button :class="{ active: mode === 'form' }" @click="mode = 'form'">表单</button><button :class="{ active: mode === 'json' }" @click="mode = 'json'">JSON</button></div><button class="btn ghost btn-sm" @click="importDraft = jsonExample; importing = true">导入 JSON</button><button class="btn ghost btn-sm" :disabled="!body || !params.some(p => p.exampleValue !== undefined && (p.exampleValue !== null || (p.nullable ?? !p.required)))" @click="body && outputPayload(fillExampleValues(body, params))">填入示例值</button></div></div>
      <CodeEditor v-if="mode === 'json'" :model-value="payload" label="本次测试 JSON" language="json" @update:model-value="emit('update:payload', $event)" />
      <div v-else class="test-form-scroll"><table class="param-table"><thead><tr><th>请求字段</th><th>本次测试值</th></tr></thead><tbody><tr v-for="p in params" :key="p.name"><td class="value-name">{{ p.name }}</td>        <td><div class="test-value"><select :aria-label="`${p.name} 值状态`" :value="state(p)" :disabled="!body" @change="setState(p, ($event.target as HTMLSelectElement).value)"><option value="omit">省略</option><option value="value">传值</option><option value="null">null</option></select>
          <select v-if="p.type === 'boolean' && state(p) === 'value'" :aria-label="`${p.name} 测试值`" :value="String(body?.[p.name])" @change="setValue(p, ($event.target as HTMLSelectElement).value)"><option value="true">true</option><option value="false">false</option></select>
          <input v-else :aria-label="`${p.name} 测试值`" :disabled="state(p) !== 'value' || !body" :value="state(p) === 'value' ? (valueDrafts[p.name] ?? valueText(body?.[p.name])) : ''" placeholder="测试值" @input="setValue(p, ($event.target as HTMLInputElement).value)" />
        </div></td>
</tr></tbody></table></div>
    </div>
    <p v-if="!body" class="badbox">测试 JSON 尚未完成，请在 JSON 模式修正。</p>
    <div v-if="importing" class="modal-shade" @click.self="importing = false"><section class="import-dialog" role="dialog" aria-modal="true" aria-label="导入 JSON 参数">
      <div class="panel-heading"><h2>导入 JSON 参数</h2><button class="row-remove" aria-label="关闭导入" @click="importing = false">×</button></div>
      <CodeEditor v-model="importDraft" label="待导入 JSON" language="json" placeholder='{"id": 1}' />
      <p v-if="imported.error" class="badbox">{{ imported.error }}</p>
      <template v-else-if="importDraft.trim()"><table class="import-preview"><thead><tr><th>字段</th><th>导入类型</th><th>处理</th></tr></thead><tbody><tr v-for="row in importPreview" :key="row.name"><td>{{ row.name }}</td><td>{{ paramTypeLabel(row.incoming.type) }}{{ row.incoming.itemType ? ' / ' + row.incoming.itemType : '' }}</td><td :class="row.status"><strong>{{ row.status === 'new' ? '新增' : row.status === 'conflict' ? '类型冲突' : '保留' }}</strong><small v-if="row.status === 'conflict' && row.existing">保留 {{ paramTypeLabel(row.existing.type) }}{{ row.existing.itemType ? ' / ' + row.existing.itemType : '' }}</small></td></tr></tbody></table><p class="sub">已有参数配置和测试值保留，新增字段才使用导入值。</p></template>
      <div class="actions"><button class="btn ghost" @click="importing = false">取消</button><button class="btn" :disabled="!importable" @click="applyImport">应用合并</button></div>
    </section></div>
  </section>
</template>
<style scoped>
.parameter-panel{min-width:0}.panel-heading{display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:12px}.panel-heading h2{font-size:15px;margin:0}.panel-heading small{font-size:12px;font-weight:400;color:#8491a6;margin-left:7px}.table-scroll{overflow:auto}.param-table{width:100%;border-collapse:collapse}.param-table th{color:#69758a;font-size:12px;text-align:left;background:#f7f9fc;font-weight:500}.param-table td,.param-table th{padding:9px 8px;border-bottom:1px solid #edf0f5}.param-table input:not([type=checkbox]),.param-table select{min-width:85px;width:100%;padding:7px 8px}.param-table td:first-child{min-width:135px}.test-value{display:flex;gap:5px;min-width:210px}.test-value select:first-child{width:72px;min-width:72px}.bound{font:12px ui-monospace,monospace;color:#386fe0}.row-remove{background:none;border:0;font-size:20px;color:#8391a5;cursor:pointer}.row-remove:disabled{opacity:.25;cursor:default}.empty-inline{padding:20px;color:#8590a1;text-align:center;font-size:13px}.segmented{display:flex;border:1px solid #dfe5ee;border-radius:6px;padding:2px}.segmented button{background:none;border:0;border-radius:4px;padding:5px 9px;color:#6b788c;cursor:pointer}.segmented .active{background:#eaf1ff;color:#2466d8}.modal-shade{position:fixed;inset:0;background:#14223766;z-index:100;display:grid;place-items:center}.import-dialog{background:white;padding:22px;border-radius:12px;width:min(700px,90vw);box-shadow:0 20px 80px #14223733}.import-dialog>.actions{justify-content:flex-end;margin-top:16px}.sub{display:block;font-size:11px}.parameter-panel :deep(.code-editor-shell){margin-top:12px}
.row-actions{white-space:nowrap}.advanced-toggle{border:0;background:none;color:#6885af;font-size:11px;cursor:pointer;padding:4px}.advanced-row{background:#f8faff}.advanced-grid{display:grid;grid-template-columns:repeat(3,minmax(160px,1fr));gap:14px;padding:5px}.advanced-grid label{display:flex;flex-direction:column;gap:6px;font-size:12px;color:#74849b}.advanced-grid .check-field{flex-direction:row;align-items:center}.advanced-grid input[type=checkbox]{width:auto;min-width:0}
.param-table tr.highlighted{background:#edf4ff;box-shadow:inset 3px 0 #3884ea}
.parameter-errors td{padding-top:0;background:#fffafa}.parameter-errors button{display:inline-block;background:none;border:0;text-align:left;color:#bd5360;font-size:11px;padding:3px 10px 3px 0;cursor:pointer}.import-preview{width:100%;border-collapse:collapse;margin:12px 0;font-size:12px}.import-preview td,.import-preview th{text-align:left;padding:8px;border-bottom:1px solid #edf0f5}.import-preview th{color:#8090a5;font-weight:500}.import-preview small{display:block;color:#8794a6;font-size:11px;margin-top:3px}.import-preview strong{font-weight:500}.import-preview .new{color:#1c865f}.import-preview .retained{color:#6481a5}.import-preview .conflict{color:#b97727}

.parameter-panel{height:100%;display:flex;flex-direction:column;gap:0}.panel-heading{min-height:32px;margin-bottom:8px;flex-wrap:wrap}.panel-heading h2{font-size:14px;color:#263c5a}.panel-heading small{background:#edf3fc;border-radius:12px;padding:2px 7px}.actions{display:flex;gap:6px;align-items:center;flex-wrap:wrap}.param-search{width:125px;min-width:0;font-size:12px;padding:5px 8px}.parameter-panel>.table-scroll{height:244px;flex:0 0 244px;border:1px solid #e6edf7;border-radius:6px;scrollbar-gutter:stable}.param-table th{position:sticky;top:0;z-index:1;background:#f3f7fc}.param-table td,.param-table th{padding:5px 7px;font-size:12px}.param-table input:not([type=checkbox]),.param-table select{padding:4px 6px;font-size:12px;min-width:64px;height:28px;border-color:transparent;background:transparent}.param-table input:hover,.param-table select:hover{border-color:#d8e4f5;background:white}.param-table input:focus,.param-table select:focus{border-color:#4386ed;background:white}.param-table td:first-child{width:42%;min-width:140px}.bound{font-size:11px;white-space:nowrap}.advanced-grid{grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}.parameter-summary{display:flex;justify-content:space-between;gap:8px;font-size:10px;color:#8191a9;padding:8px 0}.parameter-summary span{color:#6480a6}.test-input-section{border-top:1px solid #e7edf6;padding-top:10px;flex:1;min-height:0;display:flex;flex-direction:column}.test-input-section :deep(.code-editor){flex:1;--editor-height:230px;min-height:180px;resize:none}.test-form-scroll{flex:1;min-height:180px;max-height:260px;overflow:auto}.value-name{overflow-wrap:anywhere;color:#5b6f8c}.test-value{min-width:180px}.import-dialog{max-height:90vh;overflow:auto}.import-dialog :deep(.code-editor){height:244px}.parameter-panel>.badbox{flex-shrink:0}@media(max-width:600px){.param-search{width:100px}.parameter-summary span{display:none}.test-input-section .panel-heading{align-items:flex-start}.advanced-grid{grid-template-columns:1fr}}
</style>
