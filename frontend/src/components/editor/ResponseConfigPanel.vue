<script setup lang="ts">
import { computed } from 'vue'
import { RotateCcw, Code2 } from 'lucide-vue-next'
import CodeEditor from '../CodeEditor.vue'

const props = withDefaults(
  defineProps<{
    responseEncoding?: 'legacy' | 'structured'
    responseShape?: 'rows' | 'array' | 'object'
    responseTemplate?: string
    responseScript?: string
  }>(),
  {
    responseEncoding: 'structured',
    responseShape: 'array',
    responseTemplate: '',
    responseScript: '',
  }
)

const emit = defineEmits<{
  'update:responseEncoding': [value: 'legacy' | 'structured']
  'update:responseShape': [value: 'rows' | 'array' | 'object']
  'update:responseTemplate': [value: string]
  'update:responseScript': [value: string]
}>()

const hasScript = computed(() => Boolean(props.responseScript && props.responseScript.trim()))

function updateScript(newScript: string) {
  emit('update:responseTemplate', '')
  emit('update:responseShape', 'array')
  emit('update:responseEncoding', 'structured')
  emit('update:responseScript', newScript)
}

function handleInsertTemplate() {
  updateScript('return [data: rows]')
}

function handleClearScript() {
  updateScript('')
}

defineExpose({
  updateScript,
  handleInsertTemplate,
  handleClearScript
})
</script>

<template>
  <div class="response-config-panel">
    <!-- Groovy Transformation Section -->
    <div class="config-card groovy-config-card">
      <div class="card-title-row">
        <div class="title-with-badge">
          <Code2 :size="14" class="title-ico" />
          <h4 class="card-title">Groovy 转换脚本</h4>
          <span class="badge-tag pass">受限子集</span>
        </div>
        <div class="card-actions">
          <button
            type="button"
            class="btn ghost btn-xs"
            @click="handleInsertTemplate"
            title="填入初始模板 return [data: rows]"
          >
            <RotateCcw :size="11" /> 填入初始模板
          </button>
          <button
            type="button"
            class="btn ghost btn-xs text-danger"
            @click="handleClearScript"
            title="清空转换脚本"
          >
            清空脚本
          </button>
        </div>
      </div>
      <p class="field-hint-desc">
        rows 是 SQL 查询结果数组，脚本 return 完整对象或数组；支持 def/return/if、Map/List 字面量、groupBy/collect/findAll/unique。
      </p>
      <div class="template-editor-container">
        <CodeEditor
          :model-value="responseScript"
          label="Groovy 响应转换脚本"
          language="groovy"
          placeholder="return [data: rows]"
          @update:model-value="updateScript"
        />
      </div>

      <div class="groovy-preview-box">
        <div class="preview-mini-title">转换执行说明</div>
        <div class="preview-mini-content">
          <span>• 输入变量：<code>rows</code>（SQL 查询所得的对象数组）</span>
          <span v-if="!hasScript">• 未配置脚本时：直接返回查询结果；配置后以脚本 <code>return</code> 为完整响应</span>
          <span v-else>• 脚本输出：<code>return</code> 的完整对象或数组将直接作为 HTTP 响应体</span>
          <span>• 响应编码：自动使用 <code>structured</code> 结构化模式</span>
          <span>• 实际结果：静态配置不执行脚本，真实响应请在「测试工作台」执行验证</span>
        </div>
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

.config-card {
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.card-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.title-with-badge {
  display: flex;
  align-items: center;
  gap: 6px;
}

.title-ico {
  color: #0052d9;
}

.card-title {
  margin: 0;
  font-size: 12.5px;
  font-weight: 700;
  color: #1e293b;
}

.badge-tag {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 4px;
}

.badge-tag.pass {
  background: #ecfdf5;
  color: #059669;
  border: 1px solid #a7f3d0;
}

.card-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.btn-xs {
  font-size: 11px;
  padding: 2px 7px;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.text-danger {
  color: #dc2626 !important;
}

.field-hint-desc {
  margin: 0;
  font-size: 11.5px;
  color: #475569;
  line-height: 1.45;
}

.template-editor-container {
  height: 240px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  overflow: hidden;
}

.template-editor-container :deep(.code-editor) {
  height: 100% !important;
}

.groovy-preview-box {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.preview-mini-title {
  font-size: 11px;
  font-weight: 600;
  color: #334155;
}

.preview-mini-content {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 11px;
  color: #64748b;
}

.preview-mini-content code {
  font-family: ui-monospace, 'SF Mono', Monaco, monospace;
  background: #e2e8f0;
  color: #0f172a;
  padding: 1px 4px;
  border-radius: 3px;
}
</style>
