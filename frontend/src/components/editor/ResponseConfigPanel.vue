<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Sparkles, RotateCcw, Copy, Check, AlertCircle, CheckCircle2, Brackets, Sliders, Code2, Plus } from 'lucide-vue-next'
import CodeEditor from '../CodeEditor.vue'
import UiSelect from '../UiSelect.vue'
import { extractPlaceholderName, readResultCodes, responseTemplateError } from '../../open/call'

const shapeOptions = [
  { label: 'array · 对象数组（扁平 JSON 列表）', value: 'array' },
  { label: 'object · 单对象（仅提取首行记录）', value: 'object' },
  { label: 'rows · 行列表（包在 rows 字段中）', value: 'rows' },
]

const encodingOptions = [
  { label: '结构化模式（支持 JSON/JSONB 嵌套解析）', value: 'structured' },
  { label: '兼容模式（原生类型转换）', value: 'legacy' },
]

const props = withDefaults(
  defineProps<{
    responseEncoding?: 'legacy' | 'structured'
    responseShape?: 'rows' | 'array' | 'object'
    successCode?: string
    successMessage?: string
    failureCode?: string
    failureMessage?: string
    responseTemplate?: string
  }>(),
  {
    responseEncoding: 'legacy',
    responseShape: 'rows',
    successCode: '0000',
    successMessage: '成功',
    failureCode: '9999',
    failureMessage: '失败',
    responseTemplate: '',
  }
)

const emit = defineEmits<{
  'update:responseEncoding': [value: 'legacy' | 'structured']
  'update:responseShape': [value: 'rows' | 'array' | 'object']
  'update:successCode': [value: string]
  'update:successMessage': [value: string]
  'update:failureCode': [value: string]
  'update:failureMessage': [value: string]
  'update:responseTemplate': [value: string]
}>()

// Empty templates keep the existing raw response contract.
const standardTemplate = '{\n  "code": "0000",\n  "message": "成功",\n  "data": {{data}}\n}'
const modeOf = (template: string) => !template.trim() ? 'raw' : template === standardTemplate ? 'standard' : 'custom'
const envelopeMode = ref<'raw' | 'standard' | 'custom'>(modeOf(props.responseTemplate))

watch(() => props.responseTemplate, (val) => {
  envelopeMode.value = modeOf(val || '')
})

function switchMode(mode: 'raw' | 'standard' | 'custom') {
  envelopeMode.value = mode
  if (mode === 'raw') emit('update:responseTemplate', '')
  else if (mode === 'standard') emit('update:responseTemplate', standardTemplate)
  else if (!props.responseTemplate?.trim()) applyRestPreset()
}

const templateErr = computed(() => responseTemplateError(props.responseTemplate || ''))

function applyStandardPreset() {
  emit('update:responseTemplate', standardTemplate)
}

function applyRestPreset() {
  emit('update:responseTemplate', '{\n  "status": "success",\n  "result": {{data}}\n}')
}

function insertDataPlaceholder() {
  const current = props.responseTemplate || ''
  if (!current.includes('{{data}}')) {
    emit('update:responseTemplate', current + '\n{{data}}')
  }
}

// Structural example only; follows the same shape/template rules as ResponseRenderer.
const previewJson = computed(() => {
  const rows = [{ '<列名>': '<示例值>' }, { '<列名>': '<示例值>' }]
  let body: unknown = props.responseShape === 'object' ? rows[0]
    : props.responseShape === 'array' ? rows : { rows }
  const template = props.responseTemplate || ''
  if (template.trim()) {
    const name = extractPlaceholderName(template)
    if (!name || templateErr.value) return '// ' + (templateErr.value || '外壳占位符无效')
    try {
      body = JSON.parse(template.replace(`{{${name}}}`, () => JSON.stringify(body)))
      if (body && typeof body === 'object' && !Array.isArray(body)) {
        const output = body as Record<string, unknown>
        const codes = readResultCodes(props)
        if (Object.hasOwn(output, 'code')) output.code = codes.successCode
        if (Object.hasOwn(output, 'message')) output.message = codes.successMessage
      }
    } catch { return '// 响应外壳不是合法 JSON' }
  }
  return JSON.stringify(body, null, 2)
})

const copied = ref(false)
async function copyPreview() {
  try {
    await navigator.clipboard.writeText(previewJson.value)
    copied.value = true
    setTimeout(() => { copied.value = false }, 1500)
  } catch {
    // fallback
  }
}
</script>

<template>
  <div class="response-config-panel">
    <!-- Mode Switcher: Standard vs Custom -->
    <div class="envelope-mode-card">
      <div class="mode-header">
        <span class="mode-title">响应包装策略</span>
        <div class="mode-segmented">
          <button type="button" :class="{ active: envelopeMode === 'raw' }" @click="switchMode('raw')">不包装</button>
          <button
            type="button"
            :class="{ active: envelopeMode === 'standard' }"
            @click="switchMode('standard')"
          >
            <Brackets :size="12" /> 标准业务外壳
          </button>
          <button
            type="button"
            :class="{ active: envelopeMode === 'custom' }"
            @click="switchMode('custom')"
          >
            <Code2 :size="12" /> 自定义 JSON 外壳
          </button>
        </div>
      </div>
      <p class="mode-desc">
        <span v-if="envelopeMode === 'raw'">按返回外形直接返回结果，不添加业务状态码外壳。</span>
        <span v-else-if="envelopeMode === 'standard'">使用标准的 { code, message, data } 格式返回结果，自动映射业务状态码。</span>
        <span v-else>使用自定义 JSON 格式包装，通过 <code v-text="'{{data}}'"></code> 占位符指定 SQL 结果集注入点。</span>
      </p>
    </div>

    <!-- Section 1: Data Shape & Encoding -->
    <div class="config-card">
      <div class="card-title-row">
        <Sliders :size="13" class="section-ico" />
        <strong>结果集数据外形与编码</strong>
      </div>
      <div class="card-grid-2">
        <div class="form-group">
          <label>返回外形 (Shape)</label>
          <UiSelect
            :model-value="responseShape"
            :options="shapeOptions"
            size="md"
            style="width: 100%"
            @update:model-value="emit('update:responseShape', $event as any)"
          />
          <small class="field-hint">决定 SQL 执行结果注入到 data 占位符时的 JSON 结构</small>
        </div>

        <div class="form-group">
          <label>结果编码模式</label>
          <UiSelect
            :model-value="responseEncoding"
            :options="encodingOptions"
            size="md"
            style="width: 100%"
            @update:model-value="emit('update:responseEncoding', $event as any)"
          />
          <small class="field-hint">结构化模式会将 PostgreSQL 的 json/jsonb 列直接反序列化为对象</small>
        </div>
      </div>
    </div>

    <!-- Section 2: Standard Codes (Shown in Standard mode) -->
    <div v-if="envelopeMode === 'standard'" class="config-card">
      <div class="card-title-row">
        <CheckCircle2 :size="13" class="section-ico green" />
        <strong>业务状态码与提示语映射</strong>
      </div>

      <div class="status-codes-grid">
        <!-- Success State Block -->
        <div class="code-box success-box">
          <div class="box-title">
            <span class="status-dot green"></span>
            <span>成功响应</span>
          </div>
          <div class="box-inputs">
            <div class="input-item">
              <span>状态码 code</span>
              <input
                :value="successCode"
                placeholder="0000"
                @input="emit('update:successCode', ($event.target as HTMLInputElement).value)"
              />
            </div>
            <div class="input-item">
              <span>提示语 message</span>
              <input
                :value="successMessage"
                placeholder="成功"
                @input="emit('update:successMessage', ($event.target as HTMLInputElement).value)"
              />
            </div>
          </div>
        </div>

        <!-- Failure State Block -->
        <div class="code-box fail-box">
          <div class="box-title">
            <span class="status-dot red"></span>
            <span>异常响应</span>
          </div>
          <div class="box-inputs">
            <div class="input-item">
              <span>状态码 code</span>
              <input
                :value="failureCode"
                placeholder="9999"
                @input="emit('update:failureCode', ($event.target as HTMLInputElement).value)"
              />
            </div>
            <div class="input-item">
              <span>提示语 message</span>
              <input
                :value="failureMessage"
                placeholder="失败"
                @input="emit('update:failureMessage', ($event.target as HTMLInputElement).value)"
              />
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- Section 3: Custom Envelope Editor (Shown in Custom mode) -->
    <div v-else class="config-card custom-template-card">
      <div class="card-title-row template-head-row">
        <div class="title-left">
          <Code2 :size="13" class="section-ico blue" />
          <strong>自定义响应外壳模板</strong>
          <span class="placeholder-tip">使用 <code v-text="'{{data}}'"></code> 注入查询结果</span>
        </div>
        <div class="preset-group">
          <button type="button" class="btn ghost btn-xs" @click="insertDataPlaceholder" title="在当前位置插入占位符">
            <Plus :size="11" /> 插入占位符
          </button>
          <button type="button" class="btn ghost btn-xs" @click="applyStandardPreset" title="应用标准 JSON 模板">
            <Sparkles :size="11" /> 标准模板
          </button>
          <button type="button" class="btn ghost btn-xs" @click="applyRestPreset" title="应用 RESTful 风格模板">
            REST 风格
          </button>
          <button type="button" class="btn ghost btn-xs" @click="switchMode('standard')" title="重置为标准默认外壳">
            <RotateCcw :size="11" /> 恢复标准
          </button>
        </div>
      </div>

      <div class="template-editor-container">
        <CodeEditor
          :model-value="responseTemplate"
          label="自定义外壳模板"
          language="json"
          placeholder='{\n  "code": 0,\n  "data": {{data}},\n  "message": "success"\n}'
          @update:model-value="emit('update:responseTemplate', $event)"
        />
      </div>
      <p v-if="templateErr" class="badbox template-err-msg">
        <AlertCircle :size="12" /> {{ templateErr }}
      </p>
    </div>

    <!-- Section 4: Live Preview Simulation Card -->
    <div class="config-card preview-card">
      <div class="preview-header">
        <div class="preview-title-group">
          <CheckCircle2 :size="13" class="preview-ico" />
          <strong>响应结构示例</strong>
          <span class="preview-badge">未执行 SQL</span>
        </div>
        <button type="button" class="btn ghost btn-xs copy-btn" @click="copyPreview" title="复制预览 JSON">
          <Check v-if="copied" :size="12" />
          <Copy v-else :size="12" />
          <span>{{ copied ? '已复制' : '复制 JSON' }}</span>
        </button>
      </div>
      <p class="field-hint">这里只展示示例结构；实际数据、返回行数限制和执行状态请查看测试工作台。</p>
      <div class="preview-viewport">
        <pre class="preview-code">{{ previewJson }}</pre>
      </div>
    </div>
  </div>
</template>

<style scoped>
.response-config-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  height: 100%;
  overflow-y: auto;
  padding: 4px 2px 14px;
}

/* Envelope Mode Card */
.envelope-mode-card {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 8px 12px;
}

.mode-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.mode-title {
  font-size: 12px;
  font-weight: 600;
  color: #1e293b;
}

.mode-segmented {
  display: inline-flex;
  background: #e2e8f0;
  border-radius: 6px;
  padding: 2px;
  gap: 2px;
}

.mode-segmented button {
  border: 0;
  background: transparent;
  color: #64748b;
  font-size: 11.5px;
  padding: 3px 10px;
  border-radius: 4px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  transition: all 0.15s ease;
}

.mode-segmented button.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.mode-desc {
  margin: 4px 0 0;
  font-size: 11px;
  color: #64748b;
}

/* Config Card Base */
.config-card {
  background: #ffffff;
  border: 1px solid #e6ecf5;
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.card-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #1e293b;
}

.section-ico {
  color: #64748b;
}

.section-ico.green {
  color: #16a34a;
}

.section-ico.blue {
  color: #0052d9;
}

.card-grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.form-group {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.form-group label {
  font-size: 11.5px;
  font-weight: 500;
  color: #475569;
}

.form-group select {
  width: 100%;
  font-size: 12px;
  padding: 5px 8px;
  border: 1px solid #cbd5e1;
  border-radius: 5px;
  background: #ffffff;
  color: #1e293b;
  box-sizing: border-box;
}

.form-group select:focus {
  border-color: #0052d9;
  outline: none;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
}

.field-hint {
  font-size: 10.5px;
  color: #94a3b8;
  margin-top: 1px;
}

/* Status Codes Grid */
.status-codes-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.code-box {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.code-box.success-box {
  border-color: #bbf7d0;
  background: #fcfdfc;
}

.code-box.fail-box {
  border-color: #fecaca;
  background: #fffdfd;
}

.box-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  font-weight: 600;
  color: #334155;
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.status-dot.green {
  background: #16a34a;
}

.status-dot.red {
  background: #ef4444;
}

.box-inputs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.input-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.input-item span {
  font-size: 10.5px;
  color: #64748b;
}

.input-item input {
  width: 100%;
  font-size: 12px;
  padding: 4px 6px;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  background: #ffffff;
  color: #1e293b;
  box-sizing: border-box;
}

.input-item input:focus {
  border-color: #0052d9;
  outline: none;
}

/* Custom Template Card */
.template-head-row {
  justify-content: space-between;
}

.title-left {
  display: flex;
  align-items: center;
  gap: 6px;
}

.placeholder-tip {
  font-size: 11px;
  color: #64748b;
}

.placeholder-tip code {
  background: #e7f0ff;
  color: #0052d9;
  padding: 1px 4px;
  border-radius: 3px;
  font-family: ui-monospace, monospace;
}

.preset-group {
  display: flex;
  gap: 4px;
}

.btn-xs {
  font-size: 11px;
  padding: 2px 7px;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.template-editor-container {
  height: 140px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  overflow: hidden;
}

.template-editor-container :deep(.code-editor) {
  height: 100% !important;
}

.template-err-msg {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin: 0;
  font-size: 11px;
  padding: 4px 8px;
}

/* Live Preview Card */
.preview-card {
  background: #ffffff;
}

.preview-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 6px;
  border-bottom: 1px solid #f1f5f9;
}

.preview-title-group {
  display: flex;
  align-items: center;
  gap: 6px;
}

.preview-ico {
  color: #0052d9;
}

.preview-badge {
  font-size: 10.5px;
  font-weight: 600;
  background: #dcfce7;
  color: #16a34a;
  padding: 1px 6px;
  border-radius: 4px;
}

.copy-btn {
  font-size: 11px;
  color: #64748b;
}

.preview-viewport {
  background: #0f172a;
  border-radius: 6px;
  padding: 8px 12px;
  max-height: 180px;
  overflow-y: auto;
}

.preview-code {
  margin: 0;
  font-family: ui-monospace, 'SF Mono', Monaco, Consolas, monospace;
  font-size: 11px;
  line-height: 1.45;
  color: #38bdf8;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
