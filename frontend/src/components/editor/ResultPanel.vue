<script setup lang="ts">
import { computed, ref } from 'vue'
import { cellText } from '../../open/call'
import { statementStatusLabel } from '../../testResult'
import type { ScriptTestResult } from '../../types'
const props = defineProps<{ value: ScriptTestResult | null; expired: boolean; unsavedTest: boolean; historical: boolean; testing: boolean }>()
const emit = defineEmits<{ 'focus-parameter': [name: string] }>()
const tab = ref<'rows' | 'columns' | 'response' | 'execution' | 'raw'>('rows')
const real = computed(() => props.value && !props.value.unreachable ? props.value : null)
const text = (v: unknown) => JSON.stringify(v, null, 2)
</script>
<template>
  <section class="result-panel">
    <div class="result-heading"><h2>测试结果</h2><div class="actions">
      <span v-if="testing" class="result-state">执行中…</span>
      <span v-else-if="expired && value" class="result-state stale">已过期 · 配置或测试输入已修改</span>
      <span v-else-if="historical" class="result-state">历史记录 · 测试输入未保存</span>
      <span v-else-if="real" :class="['result-state', real.outcome]">{{ real.outcome === 'passed' ? '通过' : real.outcome === 'failed' ? '失败' : '结果未知' }}</span>
      <span v-if="real?.rolledBack" class="sub">已回滚</span><span v-if="unsavedTest && value" class="sub">未保存配置测试</span>
    </div></div>
    <p v-if="!value" class="empty-result">运行 SQL 后查看真实数据、字段类型和响应预览。</p>
    <p v-else-if="value.unreachable" class="badbox">{{ value.reason }}</p>
    <template v-else-if="real">
      <p v-if="real.message" :class="real.outcome === 'failed' ? 'badbox' : 'result-message'">{{ real.message }} <button v-if="real.field" class="field-link" @click="emit('focus-parameter', real.field)">定位参数 {{ real.field }}</button></p>
      <div class="result-tabs"><button v-for="item in ([['rows','数据'],['columns','字段'],['response','响应预览'],['execution','执行记录'],['raw','测试 JSON']] as const)" :key="item[0]" :class="{ active: tab === item[0] }" @click="tab = item[0]">{{ item[1] }}</button><span v-if="real.result" class="result-count">{{ real.result.rowCount }} 行 · 第 {{ real.result.statementIndex ?? '—' }} 句</span></div>
      <template v-if="tab === 'rows'">
        <div v-if="real.result?.columns.length" class="result-scroll"><table><thead><tr><th v-for="col in real.result.columns" :key="col.name">{{ col.name }} <small>{{ col.dbType || '未知' }}</small></th></tr></thead><tbody><tr v-for="(row,i) in real.result.rows" :key="i"><td v-for="col in real.result.columns" :key="col.name">{{ cellText(row[col.name]) }}</td></tr></tbody></table><p v-if="!real.result.rows.length" class="empty-result">本次结果为 0 行。</p></div>
        <p v-else class="empty-result">{{ real.result ? '本次执行没有结果列。' : '此记录未保存数据预览，请重新测试。' }}</p>
        <p v-if="real.result?.previewTruncated" class="result-message">仅展示前 {{ real.result.rows.length }} 行，完整结果共 {{ real.result.rowCount }} 行。</p>
      </template>
      <template v-else-if="tab === 'columns'"><div v-if="real.result?.columns.length" class="result-scroll"><table><thead><tr><th>字段</th><th>数据库类型</th><th>JSON 类型</th><th>可空</th></tr></thead><tbody><tr v-for="col in real.result.columns" :key="col.name"><td>{{ col.name }}</td><td>{{ col.dbType || '未知' }}</td><td>{{ col.jsonType || '未知' }}</td><td>{{ col.nullable == null ? '未知' : col.nullable ? '是' : '否' }}</td></tr></tbody></table></div><p v-else class="empty-result">尚无真实字段元数据。</p></template>
      <template v-else-if="tab === 'response'"><p v-if="!real.responsePreview" class="empty-result">此记录没有响应预览，请重新测试。</p><template v-else><p class="result-message">HTTP {{ real.responsePreview.status }}</p><p v-if="real.responsePreview.omitted" class="result-message">响应超过预览大小限制，正文已省略。</p><pre v-else class="result-json">{{ text(real.responsePreview.body) }}</pre></template></template>
      <template v-else-if="tab === 'execution'"><p class="result-message">事务：{{ real.transactionStatus ?? '未知' }} · 已提交：{{ real.committed ? '是' : '否' }}</p><div class="result-scroll"><table><thead><tr><th>语句</th><th>状态</th><th>影响行数</th><th>说明</th></tr></thead><tbody><tr v-for="row in real.statements" :key="row.index"><td>{{ row.index }}</td><td>{{ statementStatusLabel(row.status) }}</td><td>{{ row.affectedRows ?? '—' }}</td><td>{{ row.message || '—' }}</td></tr></tbody></table></div></template>
      <pre v-else class="result-json">{{ text(real.raw ?? real) }}</pre>
    </template>
  </section>
</template>
<style scoped>
.result-heading{display:flex;align-items:center;justify-content:space-between;gap:10px}.result-heading h2{margin:0;font-size:15px}.result-state{font-size:12px;border-radius:5px;padding:4px 8px;background:#eef3fb;color:#507095}.result-state.passed{color:#18815a;background:#e9f7ef}.result-state.failed{color:#bf3b44;background:#fff0f1}.result-state.stale,.result-state.unknown{color:#a66d16;background:#fff6e4}.sub{color:#8390a2;font-size:12px}.result-tabs{display:flex;gap:20px;align-items:center;border-bottom:1px solid #e8edf4;margin-top:14px}.result-tabs button{border:0;background:none;padding:8px 0 10px;color:#6f7d92;cursor:pointer;border-bottom:2px solid transparent;font-size:13px}.result-tabs .active{color:#276bdd;border-color:#276bdd}.result-count{margin-left:auto;font-size:12px;color:#8290a5}.result-scroll{overflow:auto;max-height:340px}.result-scroll table{width:100%;border-collapse:collapse;font-size:12px;text-align:left}.result-scroll th,.result-scroll td{padding:10px 12px;border-bottom:1px solid #eef1f6;white-space:nowrap}.result-scroll th{background:#f7f9fc;font-weight:500;color:#53647d}.result-scroll th small{display:block;color:#8d9bb0;font-weight:400}.empty-result{padding:26px 10px;text-align:center;font-size:13px;color:#8190a5}.result-json{max-height:390px;overflow:auto;background:#f7f9fc;padding:16px;font:12px/1.7 ui-monospace,monospace;border-radius:6px}.result-message{font-size:12px;color:#78879c;margin:10px 0}
.field-link{background:none;border:0;color:#3879cf;cursor:pointer;font-size:12px}
</style>
