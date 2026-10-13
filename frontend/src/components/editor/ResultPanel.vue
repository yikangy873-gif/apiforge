<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  Table,
  Columns,
  Code2,
  Activity,
  FileJson,
  CheckCircle2,
  XCircle,
  AlertTriangle,
  Clock,
  RotateCcw,
  AlertCircle,
  Copy,
  Check,
} from 'lucide-vue-next'
import CodeEditor from '../CodeEditor.vue'
import { cellText } from '../../open/call'
import { statementStatusLabel, transactionStatusLabel } from '../../testResult'
import type { ScriptTestResult } from '../../types'

const props = defineProps<{
  value: ScriptTestResult | null
  expired: boolean
  unsavedTest: boolean
  historical: boolean
  testing: boolean
}>()
const emit = defineEmits<{ 'focus-parameter': [name: string]; 'configure-limits': [] }>()
const tab = ref<'response' | 'rows' | 'columns' | 'execution' | 'raw'>('response')
const real = computed(() => (props.value && !props.value.unreachable ? props.value : null))
const text = (v: unknown) => JSON.stringify(v, null, 2)

const responseText = ref('')
const rawText = ref('')

function syncTexts() {
  if (real.value?.responsePreview && !real.value.responsePreview.omitted) {
    responseText.value = text(real.value.responsePreview.body)
  } else if (real.value?.result?.rows) {
    responseText.value = text({ code: 0, data: real.value.result.rows, message: 'success' })
  } else {
    responseText.value = text(real.value ?? {})
  }
  rawText.value = text(real.value?.raw ?? real.value ?? {})
}

watch(
  () => real.value,
  () => {
    syncTexts()
  },
  { immediate: true },
)

const copyNotice = ref('')
async function copyJson(str: string) {
  try {
    await navigator.clipboard.writeText(str)
    copyNotice.value = '已复制'
    setTimeout(() => {
      copyNotice.value = ''
    }, 1500)
  } catch {
    // fallback
  }
}

watch(
  () => props.value,
  (newVal) => {
    if (newVal && !newVal.unreachable) {
      tab.value = 'response'
    }
  },
)
</script>

<template>
  <section class="result-panel">
    <!-- Top toolbar with Tabs & Actions: directly aligns with payload-toolbar on the left -->
    <div class="result-toolbar">
      <div class="tab-buttons">
        <button type="button" :class="{ active: tab === 'response' }" @click="tab = 'response'">
          <Code2 :size="13" /> 响应报文 (JSON)
        </button>
        <button type="button" :class="{ active: tab === 'rows' }" @click="tab = 'rows'">
          <Table :size="13" /> 数据
        </button>
        <button type="button" :class="{ active: tab === 'columns' }" @click="tab = 'columns'">
          <Columns :size="13" /> 字段
        </button>
        <button type="button" :class="{ active: tab === 'execution' }" @click="tab = 'execution'">
          <Activity :size="13" /> 执行记录
        </button>
        <button type="button" :class="{ active: tab === 'raw' }" @click="tab = 'raw'">
          <FileJson :size="13" /> 原始报文
        </button>
      </div>

      <div class="toolbar-actions">
        <span
          v-if="tab === 'response' && real"
          class="http-status-pill"
          :class="{ ok: (real.responsePreview?.status ?? 200) < 400, err: (real.responsePreview?.status ?? 200) >= 400 }"
        >
          HTTP {{ real.responsePreview?.status ?? 200 }}
        </span>
        <button
          v-if="(tab === 'response' || tab === 'raw') && real"
          type="button"
          class="btn-copy-json"
          :title="tab === 'raw' ? '复制原始报文' : '复制返回的 JSON 报文'"
          @click="copyJson(tab === 'raw' ? rawText : responseText)"
        >
          <Check v-if="copyNotice" :size="12" class="copy-ok-ico" />
          <Copy v-else :size="12" />
          <span>{{ copyNotice || '复制 JSON' }}</span>
        </button>
        <div v-if="real?.result && tab === 'rows'" class="result-stats">
          <span>{{ real.result.rowCount }} 行</span>
          <span v-if="real.result.statementIndex !== undefined">第 {{ real.result.statementIndex }} 句</span>
        </div>
      </div>
    </div>

    <!-- Empty and Error states -->
    <div v-if="!value" class="empty-result">
      <div class="empty-icon"><Activity :size="24" /></div>
      <p>暂无测试结果。点击顶部「测试运行」执行当前 SQL，查看真实数据、字段元数据与响应预览。</p>
    </div>
    <div v-else-if="value.unreachable" class="badbox error-box">
      <AlertCircle :size="16" />
      <span>{{ value.reason }}</span>
    </div>

    <!-- Result Data View -->
    <template v-else-if="real">
      <div v-if="real.message && real.outcome === 'failed'" class="result-alert badbox">
        <span>{{ real.message }}</span>
        <button v-if="real.limitExceeded === 'maxReturnRows'" type="button" class="field-link" @click="emit('configure-limits')">调整返回行数上限</button>
        <button v-if="real.field" type="button" class="field-link" @click="emit('focus-parameter', real.field)">
          定位参数 :{{ real.field }}
        </button>
      </div>

      <!-- Tab: Response Preview -->
      <template v-if="tab === 'response'">
        <div v-if="!real.responsePreview && !real.result" class="empty-hint">此记录没有响应预览，请重新测试。</div>
        <div v-else-if="!real.responsePreview?.omitted" class="response-editor-wrap">
          <CodeEditor
            v-model="responseText"
            language="json"
            label="响应报文"
            class="result-editor"
          />
        </div>
        <div v-else class="empty-hint">响应体过大，已自动省略正文展示。</div>
      </template>

      <!-- Tab: Rows Data -->
      <template v-else-if="tab === 'rows'">
        <div v-if="real.result?.columns.length" class="result-scroll">
          <table class="data-table">
            <thead>
              <tr>
                <th v-for="col in real.result.columns" :key="col.name">
                  <div class="col-header">
                    <span>{{ col.name }}</span>
                    <small>{{ col.dbType || '未知' }}</small>
                  </div>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in real.result.rows" :key="i">
                <td v-for="col in real.result.columns" :key="col.name">
                  {{ cellText(row[col.name]) }}
                </td>
              </tr>
            </tbody>
          </table>
          <p v-if="!real.result.rows.length" class="empty-hint">本次执行返回 0 行数据。</p>
        </div>
        <p v-else class="empty-hint">{{ real.result ? '本次执行没有结果列。' : '此记录未保存数据预览，请重新测试。' }}</p>
        <p v-if="real.result?.previewTruncated" class="result-message truncate-note">
          已截取前 {{ real.result.rows.length }} 行预览，完整结果集共 {{ real.result.rowCount }} 行。
        </p>
      </template>

      <!-- Tab: Column Metas -->
      <template v-else-if="tab === 'columns'">
        <div v-if="real.result?.columns.length" class="result-scroll">
          <table class="data-table">
            <thead>
              <tr>
                <th>字段名称</th>
                <th>数据库原生类型</th>
                <th>JSON 序列化类型</th>
                <th>可空</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="col in real.result.columns" :key="col.name">
                <td><strong>{{ col.name }}</strong></td>
                <td><code>{{ col.dbType || '未知' }}</code></td>
                <td><code>{{ col.jsonType || '未知' }}</code></td>
                <td>{{ col.nullable == null ? '未知' : col.nullable ? '是' : '否' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="empty-hint">尚无真实字段元数据。</p>
      </template>

      <!-- Tab: Execution Statements Trace -->
      <template v-else-if="tab === 'execution'">
        <div class="execution-meta-bar">
          <div class="meta-item">
            <span class="meta-label">事务状态</span>
            <span class="meta-badge" :class="real.transactionStatus === 'committed' ? 'ok' : 'rollback'">
              <RotateCcw v-if="real.transactionStatus === 'rolled_back'" :size="11" />
              <CheckCircle2 v-else-if="real.transactionStatus === 'committed'" :size="11" />
              {{ transactionStatusLabel(real.transactionStatus) }}
            </span>
          </div>
          <div class="meta-divider"></div>
          <div class="meta-item">
            <span class="meta-label">数据库提交</span>
            <span class="meta-badge" :class="real.committed ? 'ok' : 'neutral'">
              {{ real.committed ? '已提交' : '否（测试自动回滚）' }}
            </span>
          </div>
          <div v-if="real.statements?.length" class="meta-divider"></div>
          <div v-if="real.statements?.length" class="meta-item">
            <span class="meta-label">执行语句</span>
            <span class="meta-val">{{ real.statements.length }} 句</span>
          </div>
        </div>
        <div class="result-scroll">
          <table class="data-table">
            <thead>
              <tr>
                <th style="width: 90px">语句序号</th>
                <th style="width: 110px">执行状态</th>
                <th style="width: 100px">影响行数</th>
                <th>说明</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in real.statements" :key="row.index">
                <td class="stmt-idx">第 {{ row.index }} 句</td>
                <td>
                  <span class="status-pill" :class="row.status">
                    <CheckCircle2 v-if="row.status === 'success'" :size="11" />
                    <XCircle v-else-if="row.status === 'failed'" :size="11" />
                    {{ statementStatusLabel(row.status) }}
                  </span>
                </td>
                <td>{{ row.affectedRows != null && row.affectedRows >= 0 ? row.affectedRows : '—' }}</td>
                <td class="stmt-msg">{{ row.message || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Tab: Raw JSON -->
      <template v-else>
        <div class="response-editor-wrap">
          <CodeEditor
            v-model="rawText"
            language="json"
            label="原始报文"
            class="result-editor"
          />
        </div>
      </template>
    </template>
  </section>
</template>

<style scoped>
.result-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.result-toolbar {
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

.tab-buttons {
  display: flex;
  gap: 2px;
  align-items: center;
}

.tab-buttons button {
  border: 0;
  background: transparent;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  color: #64748b;
  font-size: 11.5px;
  cursor: pointer;
  border-radius: 4px;
  transition: all 0.15s;
  white-space: nowrap;
  line-height: 1.4;
}

.tab-buttons button:hover {
  color: #1e293b;
  background: #f1f5f9;
}

.tab-buttons button.active {
  color: #0052d9;
  background: #eff6ff;
  font-weight: 600;
}

.toolbar-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.result-stats {
  font-size: 11px;
  color: #94a3b8;
  display: flex;
  gap: 8px;
}

.result-alert {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 6px;
  font-size: 11.5px;
  margin-bottom: 8px;
}

.field-link {
  background: transparent;
  border: 1px solid #bfdbfe;
  color: #1d4ed8;
  border-radius: 4px;
  padding: 1px 6px;
  font-size: 11px;
  cursor: pointer;
}

.field-link:hover {
  background: #eff6ff;
}

.result-scroll {
  flex: 1;
  overflow: auto;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
}

.data-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}

.data-table th {
  position: sticky;
  top: 0;
  z-index: 2;
  background: #f8fafc;
  color: #475569;
  font-weight: 600;
  padding: 7px 10px;
  border-bottom: 1px solid #e2e8f0;
  text-align: left;
  white-space: nowrap;
}

.col-header {
  display: flex;
  flex-direction: column;
}

.col-header small {
  font-size: 10px;
  color: #94a3b8;
  font-weight: 400;
}

.data-table td {
  padding: 6px 10px;
  border-bottom: 1px solid #f1f5f9;
  white-space: nowrap;
  font-family: ui-monospace, SFMono-Regular, monospace;
  font-size: 11.5px;
}

.data-table tr:hover td {
  background: #f8fafc;
}

.empty-result {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 24px;
  color: #94a3b8;
  font-size: 12px;
  text-align: center;
}

.empty-icon {
  margin-bottom: 8px;
  opacity: 0.6;
}

.empty-hint {
  padding: 16px;
  text-align: center;
  color: #94a3b8;
  font-size: 12px;
}

.result-json {
  flex: 1;
  margin: 0;
  overflow: auto;
  background: #1e293b;
  color: #f1f5f9;
  padding: 12px;
  border-radius: 6px;
  font: 11.5px/1.6 ui-monospace, monospace;
}

.response-editor-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
}

.response-editor-wrap :deep(.code-editor) {
  flex: 1;
  height: 100% !important;
  min-height: 160px;
}

.http-status-pill {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 7px;
  border-radius: 4px;
  font-family: ui-monospace, monospace;
}

.http-status-pill.ok {
  background: #dcfce7;
  color: #15803d;
  border: 1px solid #bbf7d0;
}

.http-status-pill.err {
  background: #fee2e2;
  color: #b91c1c;
  border: 1px solid #fecaca;
}

.btn-copy-json {
  border: 1px solid #e2e8f0;
  background: #ffffff;
  color: #475569;
  border-radius: 5px;
  padding: 2.5px 8px;
  font-size: 11px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  transition: all 0.15s;
  line-height: 1.4;
}

.btn-copy-json:hover {
  border-color: #cbd5e1;
  color: #0052d9;
  background: #f8fafc;
}

.btn-copy-json:active {
  background: #eef2f7;
}

.copy-ok-ico {
  color: #16a34a;
}

/* Execution Trace Metadata Bar */
.execution-meta-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 6px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  margin-bottom: 8px;
  font-size: 12px;
}

.meta-item {
  display: flex;
  align-items: center;
  gap: 6px;
}

.meta-label {
  color: #64748b;
  font-size: 11.5px;
}

.meta-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 550;
  padding: 1.5px 7px;
  border-radius: 4px;
}

.meta-badge.rollback {
  background: #fef3c7;
  color: #b45309;
  border: 1px solid #fde68a;
}

.meta-badge.ok {
  background: #dcfce7;
  color: #15803d;
  border: 1px solid #bbf7d0;
}

.meta-badge.neutral {
  background: #f1f5f9;
  color: #475569;
  border: 1px solid #e2e8f0;
}

.meta-divider {
  width: 1px;
  height: 14px;
  background: #cbd5e1;
}

.meta-val {
  font-weight: 600;
  color: #1e293b;
  font-size: 11.5px;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  font-weight: 550;
  padding: 1.5px 6px;
  border-radius: 4px;
}

.status-pill.success {
  background: #dcfce7;
  color: #15803d;
}

.status-pill.failed {
  background: #fee2e2;
  color: #b91c1c;
}

.stmt-idx {
  font-weight: 500;
  color: #334155;
}

.stmt-msg {
  color: #64748b;
}
</style>
