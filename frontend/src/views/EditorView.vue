<script setup lang="ts">
import { reactive, computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter, type RouteLocationNormalized } from 'vue-router'
import {
  Play, Save, CheckCircle2, XCircle, AlertTriangle, AlertCircle, RefreshCw, ChevronDown, ChevronUp,
  Sliders, Database, FileCode, Trash2, Copy, RotateCcw, FileText, Send,
  History, Terminal, ArrowLeft, Maximize2, Minimize2, Loader2, BookOpen,
  Code2, X, ChevronRight, Rocket, Clock, Check, ScrollText, ArrowRight, Sparkles
} from 'lucide-vue-next'
import * as api from '../api/client'
import { ApiError } from '../api/client'
import type { InfraTransportInfo, EndpointTransport } from '../types'
import CodeEditor from '../components/CodeEditor.vue'
import TableContextPanel from '../components/editor/TableContextPanel.vue'
import ParameterPanel from '../components/editor/ParameterPanel.vue'
import TestPayloadPanel from '../components/editor/TestPayloadPanel.vue'
import ResponseConfigPanel from '../components/editor/ResponseConfigPanel.vue'
import RevisionTrialPanel from '../components/editor/RevisionTrialPanel.vue'
import WorkflowPanel from '../components/editor/WorkflowPanel.vue'
import ResponseMappingPanel from '../components/editor/ResponseMappingPanel.vue'
import JsonConfigEditor from '../components/editor/JsonConfigEditor.vue'
import SqlAgentDrawer from '../components/editor/SqlAgentDrawer.vue'
import { getSqlAgentStatus, type SqlAgentStatus, type SqlAgentValidateResult } from '../api/sqlAgent'
import { flowErrors, requestInputStamp } from '../flowConfig'
import ResultPanel from '../components/editor/ResultPanel.vue'
import { GroovyExecutionChoice } from '../groovyExecution'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT, scriptRequiresExternalCalls } from '../scriptResponse'
import UiSelect, { type SelectOption } from '../components/UiSelect.vue'
import { paramNameError, validatePayload, paramTypeLabel, paramContractErrors, queryPayloadErrors } from '../json/params'
import { readPathValue } from '../json/requestPath'
import { scriptParams } from '../sql/analyze'
import { statementStartLine, formatSql, formatGroovy } from '../editorText'
import { endpointStamp, executionStamp } from '../stamp'
import { publishedSnapshot, editorPrimaryAction, savedRevisionIsLive, PublishCoordinator, configOf, reconcileDraftBaseline } from '../publishedState'
import { contractPayload, publishedRequestPath, requestCurl, requestExample, responseStructureExample, usableResponsePreview, samplePathConflicts, type PublishedContract } from '../publishedContract'
import { reconcileSqlParams, resultIsCurrent, savedTestIsCurrent, saveThenTest, testRequest } from '../workflow'
import { captureTestInput, computeCurrentTestInputStamp, computeTestInputStamp, restoreTestInput } from '../testInput'
import { DEFAULT_RESULT_CODES, cellText, copyText, formatCallAddress,
  callAddressOrigin, responseTemplateError, isSuccessHttpStatus } from '../open/call'
import { COMMON_SUCCESS_HTTP_STATUSES, effectiveRequestPath, endpointRouteErrors, customRequestPathError, successHttpStatusError } from '../endpointRoute'
import {
  validRevisionNumber,
  revisionVersion,
  draftPipelineLabel,
  draftTestedLabel,
  draftRollbackNotice,
  draftDocPillLabel,
} from '../revisionNumber'
import {
  REVISION_HISTORY_DESC,
  ROLLBACK_CONFIRM_PROMPT,
  ROLLBACK_PUBLISH_CONFIRM_PROMPT,
  LEGACY_HISTORY_NOTICE,
  isDraftRevision,
  canRollbackRevision,
  reconcileAuthoritativeRevisions,
  isDangerConfirmMessage,
  confirmButtonText,
} from '../revisionState'
import type { App, Datasource, Endpoint, EndpointInput, ParamRow, ResponseShape, RevisionSummary, ScriptTestResult, SqlAnalysis, SqlAsset } from '../types'

const route = useRoute()
const router = useRouter()
const app = ref<App | null>(null)
const sources = ref<Datasource[]>([])
const endpoint = ref<Endpoint | null>(null)
const loading = ref(true)
const loadError = ref('')
const section = ref<'work' | 'publish' | 'versions' | 'docs'>('work')
const form = ref<EndpointInput>(blank())
const executionChoice = reactive(new GroovyExecutionChoice())
const onlyGroovy = computed(() => executionChoice.onlyGroovy)
function chooseExecution(groovy: boolean) {
  if (busy.value || form.value.mode === 'workflow') return
  if (autoSyncTimer) clearTimeout(autoSyncTimer)
  if (analyzeTimer) clearTimeout(analyzeTimer)
  analyzeSequence++
  analysisBusy.value = false
  analysis.value = null
  analysisError.value = ''
  closeSqlAgent()
  tablesOpen.value = false
  executionChoice.switch(form.value, groovy, endpoint.value ? (configOf(endpoint.value).responseScript ?? '') : undefined)
  rightCardTab.value = 'params'
  allowExternalCalls.value = false
  result.value = null
  resultStamp.value = ''
  errors.value = []
}
const savedStamp = ref(endpointStamp(form.value))
const savedExecutionStamp = ref(executionStamp(form.value))
const testBody = ref('{}')
const testHeaders = ref<Record<string,string>>({})
const testQuery = ref<Record<string,unknown>>({})
const savedTestInputStamp = ref(computeCurrentTestInputStamp(testBody.value, testHeaders.value, testQuery.value))
const testInputDirty = computed(() => computeCurrentTestInputStamp(testBody.value, testHeaders.value, testQuery.value) !== savedTestInputStamp.value)
const queryProblem = ref('')
const flowProblems = ref<string[]>([])
const mappingProblem = ref('')
const headerProblem = ref('')
const assets = ref<SqlAsset[]>([])
const assetError = ref('')
const promoteIndex = ref<number|null>(null), promoteCode = ref(''), promoteName = ref('')

// Console expansion state
const consoleExpanded = ref(true)
const consoleHeightMode = ref<'normal' | 'large'>('normal')

function choosePromotion(index: number) {
  promoteIndex.value = index
  promoteCode.value = form.value.workflow?.steps[index]?.name ?? ''
  promoteName.value = promoteCode.value
}

async function promoteStep() {
  const index = promoteIndex.value
  const step = index === null ? null : form.value.workflow?.steps[index]
  if (index === null || !step || !app.value || busy.value) return
  const token = session
  busy.value = 'save'
  errors.value = []
  try {
    const asset = await api.createSqlAsset(app.value.id, {
      code: promoteCode.value,
      name: promoteName.value,
      datasourceId: form.value.datasourceId ?? '',
      sql: step.sql ?? '',
      params: step.params ?? []
    })
    if (token !== session) return
    form.value.workflow!.steps[index] = { ...step, sqlAssetCode: asset.code, sqlRevision: asset.latestRevision }
    promoteIndex.value = null
    await refreshAssets()
    notice.value = 'SQL 已存入库，接口草稿已改为固定版本引用，请保存并重新测试。'
  } catch (e) {
    if (token !== session) errors.value = [capture(e)]
  } finally {
    if (token !== session) busy.value = ''
  }
}

async function refreshAssets() {
  const token = session
  try {
    const list = await api.listSqlAssets(String(route.params.appId))
    if (token === session) { assets.value = list; assetError.value = '' }
  } catch (e) {
    if (token === session) assetError.value = capture(e)
  }
}

const errors = ref<string[]>([])
const testErrors = ref<string[]>([])
const notice = ref('')
let noticeTimer: any = null
watch(notice, (val) => {
  if (val) {
    clearTimeout(noticeTimer)
    noticeTimer = setTimeout(() => { notice.value = '' }, 2500)
  }
})
const conflict = ref(false)
const conflictType = ref<'save' | 'publish'>('save')
const publishSyncWarning = ref('')
const publishUnconfirmed = ref(false)
const unconfirmedTargetRevisionId = ref('')
const unconfirmedTargetRevisionNumber = ref<number | null>(null)
const refreshStateBusy = ref(false)
const busy = ref<'' | 'save' | 'test' | 'save-test' | 'publish' | 'rollback' | 'delete'>('')
const result = ref<ScriptTestResult | null>(null)
const resultStamp = ref('')
const resultPayload = ref('')
const resultDraft = ref(false)
const resultHistorical = ref(false)
const paramDraftErrors = ref<string[]>([])
const panelGeneration = ref(0)
const lastRequestId = ref('')
const analysis = ref<SqlAnalysis | null>(null)
const analysisBusy = ref(false)
const analysisError = ref('')
const limitsOpen = ref(false)
const configOpen = ref(true)
const sqlHelpOpen = ref(false)
const tablesOpen = ref(false)
const docMode = ref<'draft' | 'published'>('draft')
const rightCardTab = ref<'params' | 'response'>('params')
const testModalOpen = ref(false)
const testModalFullscreen = ref(false)
const allowExternalCalls = ref(false)
const errorModalOpen = ref(false)

const nameInputRef = ref<HTMLInputElement | null>(null)
const pathInputRef = ref<HTMLInputElement | null>(null)
const dsSelectRef = ref<InstanceType<typeof UiSelect> | null>(null)

const sqlAgentOpen = ref(false)
const sqlAgentStatus = ref<SqlAgentStatus | null>(null)
const sqlAgentButtonRef = ref<HTMLButtonElement | null>(null)
const suppressSqlAutoSync = ref(false)
let sqlAgentStatusSeq = 0
let statusAbortController: AbortController | null = null

const autoSyncSql = ref(false)
const isUpdatingParams = ref(false)

const sqlBinds = computed(() => scriptParams(form.value.sql))
const hasUnsyncedSqlBinds = computed(() => {
  if (onlyGroovy.value || form.value.mode === 'workflow') return false
  const paramNames = form.value.params.map(p => p.name)
  if (sqlBinds.value.length !== paramNames.length) return true
  return sqlBinds.value.some(b => !paramNames.includes(b)) || paramNames.some(p => !sqlBinds.value.includes(p))
})

function syncSqlToParams() {
  if (onlyGroovy.value) return
  if (form.value.mode === 'workflow') return
  isUpdatingParams.value = true
  const binds = scriptParams(form.value.sql)
  const existingMap = new Map(form.value.params.map(p => [p.name, p]))
  const nextParams: ParamRow[] = binds.map(name => {
    const existing = existingMap.get(name)
    if (existing) {
      return { ...existing, sourceKey: name, typeConfirmed: true }
    }
    return {
      name,
      sourceKey: name,
      type: 'string',
      required: true,
      typeConfirmed: true
    }
  })
  form.value.params = nextParams
  notice.value = `已从 SQL 更新请求参数（共 ${nextParams.length} 项）`
  setTimeout(() => { isUpdatingParams.value = false }, 400)
}

function hasError(keyword: string): boolean {
  return errors.value.some(e => e.includes(keyword))
}

function isLocatable(msg: string): boolean {
  return (
    msg.includes('接口名称') ||
    msg.includes('调用路径') ||
    msg.includes('SQL') ||
    msg.includes('数据源') ||
    msg.includes('参数') ||
    msg.includes('秒数') ||
    msg.includes('行数') ||
    msg.includes('响应模板')
  )
}

function locateError(msg: string) {
  if (msg.includes('接口名称')) {
    configOpen.value = true
    setTimeout(() => nameInputRef.value?.focus(), 50)
  } else if (msg.includes('调用路径')) {
    configOpen.value = true
    setTimeout(() => pathInputRef.value?.focus(), 50)
  } else if (msg.includes('数据源')) {
    configOpen.value = true
  } else if (msg.includes('SQL')) {
    go('work')
    setTimeout(() => editor.value?.focus?.(), 50)
  } else if (msg.includes('参数')) {
    go('work')
    const match = msg.match(/参数\s+([^\s]+)\s+的类型/)
    if (match?.[1]) {
      focusParamInEditor(match[1])
    } else {
      rightCardTab.value = 'params'
    }
  } else if (msg.includes('秒数') || msg.includes('行数')) {
    if (form.value.mode === 'workflow') {
      go('work')
    } else {
      limitsOpen.value = true
    }
  } else if (msg.includes('响应模板')) {
    go('work')
    rightCardTab.value = 'response'
  }
}

function jumpToFix(msg: string) {
  errorModalOpen.value = false
  locateError(msg)
}

function reloadConflictAndClose() {
  errorModalOpen.value = false
  reloadConflict()
}

function errorActionLabel(msg: string): string {
  if (msg.includes('接口名称')) return '去填写'
  if (msg.includes('调用路径')) return '去修改'
  if (msg.includes('SQL')) return '去编写'
  if (msg.includes('数据源')) return '去选择'
  if (msg.includes('参数')) return '去配置'
  if (msg.includes('秒数') || msg.includes('行数')) return '去设置'
  if (msg.includes('响应模板')) return '去调整'
  return '去处理'
}

watch(() => form.value.name, (val) => {
  if (val?.trim() && hasError('接口名称')) {
    errors.value = errors.value.filter(e => !e.includes('接口名称'))
  }
})
watch(() => form.value.path, (val) => {
  if (val?.startsWith('/') && hasError('调用路径')) {
    errors.value = errors.value.filter(e => !e.includes('调用路径'))
  }
})
watch(() => form.value.sql, (val) => {
  if (val?.trim() && hasError('SQL')) {
    errors.value = errors.value.filter(e => !e.includes('SQL'))
  }
})
watch(() => form.value.datasourceId, (val) => {
  if (val && hasError('数据源')) {
    errors.value = errors.value.filter(e => !e.includes('数据源'))
  }
})

function changeDatasource(value: string | null) {
  if (value === form.value.datasourceId) return
  if (sqlAgentOpen.value) {
    closeSqlAgent()
  }
  form.value.selectedTables = []
  form.value.datasourceId = value
  form.value.agentContext = null
}

function openTestModalAndRun() {
  testModalOpen.value = true
  primaryTest()
}

function closeTestWorkbench() {
  testModalOpen.value = false
  testModalFullscreen.value = false
  allowExternalCalls.value = false
}

function focusParamInEditor(name: string) {
  rightCardTab.value = 'params'
  parameterPanel.value?.focusParam(name)
}

function focusParamAndCloseModal(name: string) {
  closeTestWorkbench()
  focusParamInEditor(name)
}

function handleKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    if (confirmMessage.value) {
      answerConfirm(false)
      return
    }
    if (errorModalOpen.value) {
      errorModalOpen.value = false
      return
    }
    if (testModalOpen.value) {
      closeTestWorkbench()
      return
    }
    if (limitsOpen.value) limitsOpen.value = false
    if (sqlHelpOpen.value) sqlHelpOpen.value = false
  }
}
onMounted(() => window.addEventListener('keydown', handleKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', handleKeydown))
const editor = ref<InstanceType<typeof CodeEditor> | null>(null)
const parameterPanel = ref<InstanceType<typeof ParameterPanel> | null>(null)
const confirmMessage = ref('')
let confirmResolve: ((accepted: boolean) => void) | null = null

const confirmIsDanger = computed(() => {
  return isDangerConfirmMessage(confirmMessage.value)
})

const confirmOkText = computed(() => {
  return confirmButtonText(confirmMessage.value)
})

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

function diagnosticParameter(d: SqlAnalysis['diagnostics'][number]): string | undefined {
  if (d.field && form.value.params.some(p => p.name === d.field)) return d.field
  return form.value.params.find(p => /^[A-Za-z_][A-Za-z0-9_]*$/.test(p.name) && new RegExp(`(^|[^A-Za-z0-9_])${p.name}([^A-Za-z0-9_]|$)`).test(d.message))?.name
}

function locateDiagnostic(d: SqlAnalysis['diagnostics'][number]) {
  const param = diagnosticParameter(d)
  if (param) focusParamInEditor(param)
  else if (d.range) editor.value?.jumpToLine(d.range.startLine)
  else if (d.statementIndex) editor.value?.jumpToLine(statementStartLine(form.value.sql, d.statementIndex))
}

const publishedAddress = ref('')
const publishedUrl = computed(() => publishedAddress.value.replace(/^(GET|POST|PUT|PATCH|DELETE)\s+/i, ''))
const publishedContract = ref<PublishedContract | null>(null)
const revisions = ref<RevisionSummary[]>([])
const revisionsBusy = ref(false)
const versionsError = ref('')
let revisionsSequence = 0
const copyHint = ref('')
let session = 0
let testSequence = 0
let analyzeSequence = 0
let analyzeTimer: ReturnType<typeof setTimeout> | undefined
let skipLoadPath = ''

const stamp = computed(() => endpointStamp(form.value))

async function openSqlAgent() {
  if (onlyGroovy.value || busy.value) return
  sqlAgentOpen.value = true
  const thisSeq = ++sqlAgentStatusSeq
  if (statusAbortController) {
    statusAbortController.abort()
  }
  const controller = new AbortController()
  statusAbortController = controller
  sqlAgentStatus.value = null

  try {
    const res = await getSqlAgentStatus({ signal: controller.signal })
    if (thisSeq === sqlAgentStatusSeq && sqlAgentOpen.value) {
      sqlAgentStatus.value = res
    }
  } catch (err: unknown) {
    if (thisSeq === sqlAgentStatusSeq && sqlAgentOpen.value) {
      const apiErr = err instanceof ApiError ? err : null
      sqlAgentStatus.value = {
        enabled: false,
        message: (err instanceof Error ? err.message : String(err)) || '获取状态失败',
        errorCode: apiErr?.code || null,
        requestId: apiErr?.requestId || null
      }
    }
  } finally {
    if (statusAbortController === controller) {
      statusAbortController = null
    }
  }
}

function closeSqlAgent() {
  sqlAgentOpen.value = false
  sqlAgentStatusSeq++
  if (statusAbortController) {
    statusAbortController.abort()
    statusAbortController = null
  }
  sqlAgentButtonRef.value?.focus()
}

function handleSqlAgentGoToTest() {
  closeSqlAgent()
  testModalOpen.value = true
}

function handleApplySqlAgent(patch: SqlAgentValidateResult['configPatch']) {
  if (onlyGroovy.value || busy.value) return
  if (autoSyncTimer) {
    clearTimeout(autoSyncTimer)
    autoSyncTimer = undefined
  }
  suppressSqlAutoSync.value = true

  const preApply = {
    sql: form.value.sql,
    params: (form.value.params || []).map(p => ({ ...p })),
    jsonExample: form.value.jsonExample || '',
    responseShape: form.value.responseShape || 'rows',
    responseTemplate: form.value.responseTemplate || '',
    responseEncoding: form.value.responseEncoding || 'legacy',
    responseScript: form.value.responseScript || '',
  }

  let appliedSql = patch.sql
  try {
    const formattedSqlResult = formatSql(patch.sql)
    if (formattedSqlResult.formatted) {
      appliedSql = formattedSqlResult.formatted
    }
  } catch {
    // 格式化失败回退原文，不能阻断应用
  }

  form.value.sql = appliedSql
  form.value.params = patch.params.map(p => ({ ...p }))
  form.value.jsonExample = patch.jsonExample || ''
  form.value.responseShape = patch.responseShape || 'rows'
  if (patch.responseScript && patch.responseScript.trim().length > 0) {
    let appliedScript = patch.responseScript
    try {
      const formattedScriptResult = formatGroovy(patch.responseScript)
      if (formattedScriptResult.formatted) {
        appliedScript = formattedScriptResult.formatted
      }
    } catch {
      // 格式化失败回退原文，不能阻断应用
    }
    form.value.responseScript = appliedScript
    form.value.responseEncoding = patch.responseEncoding || 'structured'
    form.value.responseTemplate = ''
  } else {
    // 旧平面提案缺 responseScript 则清空原 script 避免旧转换与新 SQL 不匹配，encoding 沿用
    form.value.responseScript = ''
    form.value.responseTemplate = patch.responseTemplate || ''
    if (patch.responseEncoding) {
      form.value.responseEncoding = patch.responseEncoding
    }
  }

  panelGeneration.value++

  notice.value = '已应用 SQL Agent 提案（未保存）。'

  nextTick(() => {
    suppressSqlAutoSync.value = false
  })
}
const dirty = computed(() => stamp.value !== savedStamp.value || (form.value.mode === 'workflow' && (flowProblems.value.length > 0 || !mappingProblem.value)))
const binds = computed(() => scriptParams(form.value.sql))
const currentPayloadStamp = computed(() => requestInputStamp(testBody.value, form.value.mode === 'workflow' ? testHeaders.value : undefined, form.value.mode === 'workflow' && form.value.method === 'POST' ? testQuery.value : undefined))
const expired = computed(() => !result.value && (resultHistorical.value ? dirty.value || endpoint.value?.testedRevisionId !== endpoint.value?.revisionId : dirty.value || !headerProblem.value || (form.value.method === 'POST' && !queryProblem.value) || resultStamp.value !== stamp.value || resultPayload.value !== currentPayloadStamp.value))
const testedSaved = computed(() => !dirty.value && !expired.value && savedTestIsCurrent(endpoint.value))
const alreadyLive = computed(() => !dirty.value && savedRevisionIsLive(endpoint.value))
const ALREADY_LIVE_TITLE = '当前版本已是线上版本，无需重复发布'
const sqlChanged = computed(() => executionStamp(form.value) !== savedExecutionStamp.value)
const connected = computed(() => sources.value.filter(s => s.status === 'connected' || s.id === form.value.datasourceId))

const pathModeOptions: SelectOption[] = [
  { label: '默认前缀', value: 'prefixed' },
  { label: '自定义完整路径', value: 'custom' },
]

const transportOptions: SelectOption[] = [
  { label: 'HTTPS（默认）', value: 'https' },
  { label: 'HTTP', value: 'http' },
  { label: 'HTTPS 和 HTTP', value: 'both' },
]

const transportInfo = ref<InfraTransportInfo | null>(null)

const transportWarning = computed<string | null>(() => {
  if (!transportInfo.value) return null
  const chosen = form.value.transport || 'https'
  const httpsEnabled = transportInfo.value.https?.enabled
  const httpEnabled = transportInfo.value.http?.enabled
  if (chosen === 'https') {
    if (!httpsEnabled) {
      return '对外 HTTPS 端口未启用，外部调用方暂无法通过 HTTPS 访问；本机调用不受影响'
    }
    return null
  }
  if (chosen === 'http') {
    if (!httpEnabled) {
      return '对外 HTTP 端口未启用，外部调用方暂无法通过 HTTP 访问；本机调用不受影响'
    }
    return null
  }
  if (chosen === 'both') {
    if (!httpsEnabled && !httpEnabled) {
      return '对外 HTTPS 与 HTTP 端口均未启用，外部调用方暂无法访问；本机调用不受影响'
    }
    if (!httpsEnabled) {
      return '对外 HTTPS 端口未启用，外部调用方暂无法通过 HTTPS 访问；本机调用不受影响'
    }
    if (!httpEnabled) {
      return '对外 HTTP 端口未启用，外部调用方暂无法通过 HTTP 访问；本机调用不受影响'
    }
    return null
  }
  return null
})

function formatTransport(transport?: string | null): string {
  if (transport === 'http') return 'HTTP'
  if (transport === 'both') return 'HTTPS 和 HTTP'
  return 'HTTPS'
}

function formatUrlOnly(addr: string): string {
  return addr.replace(/^(GET|POST|PUT|PATCH|DELETE)\s+/i, '')
}

const datasourceOptions = computed(() => [
  { label: '未选数据源', value: null, desc: '未绑定数据源' },
  ...connected.value.map(s => ({
    label: s.name + (s.status !== 'connected' ? ' (需重测)' : ''),
    value: s.id,
    badge: 'PG',
    desc: s.status !== 'connected' ? '需重测连接' : (s.database || 'PostgreSQL')
  }))
])

const diagnostics = computed(() => (analysis.value?.diagnostics ?? []).filter(d => d.range).map(d => ({
  startLine: d.range!.startLine, endLine: d.range!.endLine, message: d.message,
  severity: d.severity === 'error' ? 'error' as const : 'warning' as const,
})))

const analyzeLabel = computed(() => {
  if (!form.value.sql.trim()) return '输入 SQL，使用 :参数名 绑定请求字段'
  if (analysisBusy.value) return '检查中…'
  if (analysisError.value) return analysisError.value
  if (!analysis.value) return '待检查 · 点击校验'
  if (analysis.value.status === 'valid') return `检查通过 · ${analysis.value.statements.length} 句 · ${sqlBinds.value.length} 参数`
  if (analysis.value.status === 'invalid') return 'SQL 需要修正'
  return '待检查'
})
const primaryAction = computed(() => editorPrimaryAction(!!endpoint.value, dirty.value, testedSaved.value))
const primaryLabel = computed(() => busy.value === 'publish' ? '发布中…' : busy.value === 'save-test' ? '保存并测试中…' : busy.value === 'test' ? '测试中…' : primaryAction.value === 'publish' ? '发布' : primaryAction.value === 'test' ? '重新测试' : '保存并测试')
const draftContract = computed<PublishedContract>(() => ({
  ...form.value,
  revisionId: endpoint.value?.revisionId ?? '',
  revisionNumber: endpoint.value?.revisionNumber,
  contentType: 'application/json',
}))
const docContract = computed(() => docMode.value === 'published' ? publishedContract.value : draftContract.value)
const draftRequestPath = computed(() => form.value.path ? effectiveRequestPath(app.value?.code ?? '', form.value) : '')
const pathProblem = computed(() => form.value.pathMode === 'custom' ? customRequestPathError(form.value.path) : null)
const statusProblem = computed(() => successHttpStatusError(form.value.successHttpStatus))
const docRequestPath = computed(() => {
  if (!docContract.value?.path) return ''
  if (docMode.value === 'published') return publishedRequestPath(app.value?.code ?? '', docContract.value, publishedAddress.value)
  return effectiveRequestPath(app.value?.code ?? '', docContract.value)
})

const docVersionPill = computed(() => {
  if (!docContract.value) return ''
  return draftDocPillLabel({
    docMode: docMode.value,
    docContract: docContract.value,
    dirty: dirty.value,
    endpointHasRevisionId: Boolean(endpoint.value?.revisionId),
  })
})

const docRequest = computed(() => {
  if (!docContract.value) return ''
  return requestExample({ ...docContract.value, requestPath: docRequestPath.value })
})
const docCurl = computed(() => {
  if (!docContract.value) return ''
  const origin = callAddressOrigin(publishedAddress.value) ?? (typeof window === 'undefined' ? '' : window.location.origin)
  return requestCurl({ ...docContract.value, requestPath: docRequestPath.value }, origin)
})

const docRealResponse = computed(() => {
  if (docMode.value === 'draft' && (dirty.value || expired.value)) return null
  return usableResponsePreview(result.value, { historical: resultHistorical.value, draft: resultDraft.value, revisionId: docContract.value?.revisionId })
})

const publishedAddresses = computed<string[]>(() => {
  if (!publishedContract.value) return []
  const rawUrls = endpoint.value?.callUrls
  if (Array.isArray(rawUrls) && rawUrls.length > 1) {
    return rawUrls.map(u => formatCallAddress(u, app.value?.code ?? '', publishedContract.value!.path, publishedContract.value!.method, publishedContract.value!.pathMode))
  }
  return publishedAddress.value ? [publishedAddress.value] : []
})

const publishedRequest = computed(() => publishedContract.value ? requestExample({ ...publishedContract.value, requestPath: publishedRequestPath(app.value?.code ?? '', publishedContract.value, publishedAddress.value) }) : '')

function runPrimaryAction() {
  if (publishUnconfirmed.value) {
    notice.value = '发布结果暂未确认，请先点击「重新查询状态」核对线上版本，请勿重复发布。'
    return
  }
  if (primaryAction.value === 'publish' && alreadyLive.value) {
    notice.value = ALREADY_LIVE_TITLE + '。'
    return
  }
  return primaryAction.value === 'publish' ? publish() : primaryTest()
}
function showPublishedDocs() { docMode.value = 'published'; section.value = 'docs' }

function blank(): EndpointInput {
  return { mode:'script', name: '', path: '', pathMode: 'prefixed', successHttpStatus: 200, transport: 'https', method: 'POST', datasourceId: null, jsonExample: '', params: [], sql: '', timeoutSec: 5, maxReturnRows: 1000, maxAffectedRows: 1, responseEncoding: 'structured', responseShape: 'array', responseTemplate: '', responseScript: DEFAULT_GROOVY_RESPONSE_SCRIPT, ...DEFAULT_RESULT_CODES }
}

function snapshot(): EndpointInput { return JSON.parse(JSON.stringify(form.value)) }

function capture(error: unknown): string {
  if (error instanceof ApiError && error.requestId) lastRequestId.value = error.requestId
  return error instanceof Error ? error.message : '请求失败'
}

function setPublished(ep: Endpoint, resetInput = false) {
  const previousRevision = publishedContract.value?.revisionId
  const contract = publishedSnapshot(ep)
  publishedContract.value = contract
  if (contract) {
    const firstAddr = ep.callUrls?.[0] ?? ep.callUrl ?? null
    publishedAddress.value = formatCallAddress(firstAddr, app.value?.code ?? '', contract.path, contract.method, contract.pathMode)
  } else {
    publishedAddress.value = ''
  }
}

function fill(ep: Endpoint) {
  coordinator.resetSession()
  panelGeneration.value++
  flowProblems.value = []
  mappingProblem.value = ''
  headerProblem.value = ''
  queryProblem.value = ''
  endpoint.value = ep
  const saved = configOf(ep)
  savedStamp.value = endpointStamp(saved)
  savedExecutionStamp.value = executionStamp(saved)
  form.value = saved
  executionChoice.load(saved)
  rightCardTab.value = 'params'
  const restored = restoreTestInput(ep)
  testBody.value = restored.testBody
  testHeaders.value = restored.testHeaders
  testQuery.value = restored.testQuery
  savedTestInputStamp.value = computeCurrentTestInputStamp(testBody.value, testHeaders.value, testQuery.value)
  result.value = ep.lastTest
  resultHistorical.value = !ep.lastTest
  allowExternalCalls.value = false
  resultStamp.value = ep.testedRevisionId === ep.revisionId ? savedStamp.value : ''
  resultPayload.value = currentPayloadStamp.value
  resultDraft.value = false
  errors.value = []
  testErrors.value = []
  paramDraftErrors.value = []
  conflict.value = false
  conflictType.value = 'save'
  refreshStateBusy.value = false
  publishSyncWarning.value = ''
  publishUnconfirmed.value = false
  unconfirmedTargetRevisionId.value = ''
  unconfirmedTargetRevisionNumber.value = null
  setPublished(ep, true)
}

async function load() {
  const token = ++session
  if (sqlAgentOpen.value) {
    closeSqlAgent()
  }
  revisionsSequence++
  revisionsBusy.value = false
  testSequence++
  coordinator.resetSession()
  refreshStateBusy.value = false
  queryProblem.value = ''
  headerProblem.value = ''
  mappingProblem.value = ''
  flowProblems.value = []
  promoteIndex.value = null
  busy.value = ''
  loading.value = true
  loadError.value = ''
  notice.value = ''
  result.value = null
  publishSyncWarning.value = ''
  publishUnconfirmed.value = false
  unconfirmedTargetRevisionId.value = ''
  unconfirmedTargetRevisionNumber.value = null
  try {
    const appId = String(route.params.appId)
    const [a, s] = await Promise.all([api.getApp(appId), api.listDatasources()])
    if (token !== session) return
    app.value = a
    sources.value = s
    void refreshAssets()
    void api.fetchTransportInfo().then(t => {
      if (token === session) transportInfo.value = t
    })
    if (route.name === 'endpoint-new') {
      panelGeneration.value++
      endpoint.value = null
      form.value = blank()
      executionChoice.load()
      rightCardTab.value = 'params'
      savedStamp.value = endpointStamp(form.value)
      savedExecutionStamp.value = executionStamp(form.value)
      testBody.value = '{}'
      testHeaders.value = {}
      testQuery.value = {}
      allowExternalCalls.value = false
      savedTestInputStamp.value = computeCurrentTestInputStamp('{}', {}, {})
      errors.value = []
      testErrors.value = []
      conflict.value = false
      publishedAddress.value = ''
      publishedContract.value = null
    } else {
      const ep = await api.getEndpoint(appId, String(route.params.endpointId))
      if (token !== session) return
      fill(ep)
    }
    revisions.value = []
    section.value = 'work'
  } catch (e) {
    if (token === session) loadError.value = capture(e)
  } finally {
    if (token === session) loading.value = false
  }
}

watch(() => route.fullPath, () => {
  if (route.path === skipLoadPath) { skipLoadPath = ''; return }
  void load()
})

let autoSyncTimer: ReturnType<typeof setTimeout> | undefined
watch(() => form.value.sql, () => {
  if (onlyGroovy.value || form.value.mode === 'workflow' || !autoSyncSql.value || suppressSqlAutoSync.value) return
  if (autoSyncTimer) clearTimeout(autoSyncTimer)
  autoSyncTimer = setTimeout(() => {
    syncSqlToParams()
  }, 400)
})

async function runSqlCheck() {
  const sql = form.value.sql
  const method = form.value.method
  if (onlyGroovy.value || form.value.mode === 'workflow' || !sql.trim() || analysisBusy.value) return
  const token = ++analyzeSequence
  if (analyzeTimer) clearTimeout(analyzeTimer)
  analysisBusy.value = true
  analysisError.value = ''
  try {
    const answer = await api.analyzeSql(sql, method, form.value.params)
    if (token === analyzeSequence) {
      analysis.value = answer
      if (answer.status === 'valid') {
        notice.value = `SQL 静态检查通过（共 ${answer.statements.length} 句）`
      }
    }
  } catch {
    if (token === analyzeSequence) {
      analysisError.value = '静态检查不可用；保存和测试仍由服务端校验'
    }
  } finally {
    if (token === analyzeSequence) {
      analysisBusy.value = false
    }
  }
}

watch(() => [form.value.sql, form.value.method, JSON.stringify(form.value.params)] as const, () => {
  if (analysis.value || analysisError.value) {
    analysis.value = null
    analysisError.value = ''
  }
})

function configErrors(input: EndpointInput, forSave: boolean): string[] {
  const list = input.mode === 'workflow'
    ? [...flowErrors(input.workflow), ...flowProblems.value, ...[mappingProblem.value, headerProblem.value, input.method === 'POST' ? queryProblem.value : ''].filter(Boolean)]
    : [...paramNameError(input.params), ...paramContractErrors(input.params, input.method), ...paramDraftErrors.value]
  list.push(...endpointRouteErrors(input))
  if (input.mode === 'workflow') {
    for (const step of input.workflow?.steps ?? []) {
      for (const p of step.params ?? []) {
        if (p.requestPath && p.requestPath.trim()) {
          list.push(`流程步骤「${step.name}」参数 ${p.name} 不支持配置请求取值路径`)
        }
      }
    }
    for (const p of input.params) {
      if (p.requestPath && p.requestPath.trim()) {
        list.push(`流程模式不支持配置请求取值路径：参数 ${p.name}`)
      }
    }
  } else if (input.jsonExample?.trim()) {
    try {
      const parsed = JSON.parse(input.jsonExample)
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        for (const p of input.params) {
          if (!p.requestPath) continue
          const lookup = readPathValue(parsed, p.requestPath, p.name)
          if (lookup.structureError) {
            list.push(`参数 ${p.name} 的请求路径 ${p.requestPath} 与配置的报文示例结构冲突，请修正报文示例`)
          }
        }
      }
    } catch {}
  }
  if (forSave && !input.name.trim()) list.push('填写接口名称')
  if (forSave && !input.path.startsWith('/')) list.push('调用路径须以 / 开头')
  const pureGroovy = input.mode !== 'workflow' && !input.sql.trim() && !!input.responseScript?.trim()
  if (input.mode !== 'workflow' && !onlyGroovy.value && !input.sql.trim()) list.push('填写 SQL')
  if (input.mode !== 'workflow' && onlyGroovy.value && !input.responseScript?.trim()) list.push('填写 Groovy 脚本')
  if (!pureGroovy && !input.datasourceId) list.push('选择数据源')
  for (const p of input.mode === 'workflow' ? [] : input.params) {
    if (p.typeConfirmed === false) list.push(`确认参数 ${p.name} 的类型`)
  }
  for (const [key, label] of [['timeoutSec','超时秒数'],['maxReturnRows','每句最多返回行数'],['maxAffectedRows','每句最多写入行数']] as const) {
    if (!Number.isInteger(input[key]) || input[key] < 1) list.push(`${label}须为正整数`)
  }
  const templateError = responseTemplateError(input.responseTemplate ?? '')
  if (input.mode !== 'workflow' && templateError) list.push(templateError)
  return list
}

function payloadFor(input: EndpointInput): unknown | undefined {
  if (input.mode === 'workflow') {
    try {
      const value = JSON.parse(testBody.value || '{}')
      if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error()
      testErrors.value = []
      return value
    } catch {
      testErrors.value = ['测试请求须为 JSON 对象']
      return undefined
    }
  }
  const list = validatePayload(testBody.value, input.params, input.method)
  testErrors.value = list
  if (list.length) return undefined
  return JSON.parse(testBody.value.trim() || '{}')
}

async function persist(input: EndpointInput, token: number): Promise<Endpoint | null> {
  errors.value = configErrors(input, true)
  if (errors.value.length || !app.value || conflict.value) {
    if (errors.value.length) errorModalOpen.value = true
    return null
  }
  const appId = app.value.id
  const existingId = endpoint.value?.id
  const existingRowVersion = existingId ? api.validRowVersion(endpoint.value?.rowVersion) : undefined
  if (existingId && existingRowVersion === undefined) {
    errors.value = ['当前接口缺少有效版本信息，请先复制本地输入后重新加载最新配置再保存。']
    errorModalOpen.value = true
    return null
  }
  const sentStamp = endpointStamp(input)
  const sentTestInputStamp = input.testInput ? computeTestInputStamp(input.testInput) : null
  try {
    const ep = existingId
      ? await api.updateEndpoint(appId, existingId, { ...input, rowVersion: existingRowVersion! })
      : await api.createEndpoint(appId, input)
    if (token !== session) return null
    endpoint.value = ep
    const saved = configOf(ep)
    savedStamp.value = endpointStamp(saved)
    savedExecutionStamp.value = executionStamp(saved)
    if (stamp.value === sentStamp) form.value = saved
    if (sentTestInputStamp !== null) {
      savedTestInputStamp.value = sentTestInputStamp
    }
    setPublished(ep)
    conflict.value = false
    notice.value = (dirty.value || testInputDirty.value) ? '已保存发送时的配置，后续修改仍未保存。' : '草稿已保存'
    if (section.value === 'versions') {
      await loadRevisions()
    }
    if (!existingId) {
      skipLoadPath = `/apps/${appId}/endpoints/${ep.id}`
      await router.replace(skipLoadPath)
    }
    return token === session ? ep : null
  } catch (e) {
    if (token !== session) return null
    errors.value = [capture(e)]
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true
      conflictType.value = 'save'
      const serverVersion = api.readServerRowVersion(e.data)
      errors.value = [`服务端配置已更新${serverVersion !== null ? `（版本 ${serverVersion}）` : ''}。本地输入已保留，可先复制内容，再重新加载。`]
    }
    errorModalOpen.value = true
    return null
  }
}

async function save() {
  if (busy.value || refreshStateBusy.value) return
  const capturedTest = captureTestInput(testBody.value, testHeaders.value, testQuery.value)
  if (!capturedTest.ok) {
    errors.value = [capturedTest.error]
    errorModalOpen.value = true
    return
  }
  const token = session
  busy.value = 'save'
  notice.value = ''
  let savedEp: Endpoint | null = null
  try {
    const inputWithTest: EndpointInput = {
      ...snapshot(),
      testInput: capturedTest.testInput,
    }
    savedEp = await persist(inputWithTest, token)
  } finally {
    if (token === session) busy.value = ''
  }

  if (savedEp && token === session) {
    const confirmed = await confirmAction('是否开始测试？')
    if (confirmed) {
      testModalOpen.value = true
      void runTest()
    }
  }
}

async function execute(
  ep: Endpoint,
  input: EndpointInput,
  payload: unknown,
  token: number,
  overrideHeaders?: Record<string, string>,
  overrideQuery?: Record<string, unknown>
) {
  if (!app.value || token !== session) return
  const seq = ++testSequence
  const sentStamp = endpointStamp(input)
  const sentRevision = ep.revisionId ?? null
  const draft = sentStamp !== savedStamp.value
  const headersSource = overrideHeaders ?? testHeaders.value
  const querySource = overrideQuery ?? testQuery.value
  const sentHeaders = input.mode === 'workflow' ? JSON.parse(JSON.stringify(headersSource)) : undefined
  const sentQuery = input.mode === 'workflow' && input.method === 'POST' ? JSON.parse(JSON.stringify(querySource)) : undefined
  const payloadText = requestInputStamp(payload, sentHeaders, sentQuery)
  const response = await api.testScript(app.value.id, ep.id, {
    ...testRequest(input, payload, allowExternalCalls.value),
    headers: sentHeaders,
    query: sentQuery,
    draft,
    revisionId: sentRevision ?? undefined
  })
  if (token !== session || seq !== testSequence || endpoint.value?.id !== ep.id) return
  resultHistorical.value = false
  result.value = response
  resultStamp.value = sentStamp
  resultPayload.value = payloadText
  resultDraft.value = draft
  testModalOpen.value = true

  if (!response.unreachable) {
    if (response.requestId) lastRequestId.value = response.requestId
    if (!draft && resultIsCurrent(sentStamp, stamp.value, savedStamp.value, sentRevision, endpoint.value.revisionId ?? null)) {
      try {
        const fresh = await api.getEndpoint(app.value.id, ep.id)
        if (token === session && seq === testSequence && endpoint.value?.id === ep.id) {
          const draftReconcile = reconcileDraftBaseline(
            endpoint.value,
            fresh,
            savedStamp.value,
            savedExecutionStamp.value,
          )
          savedStamp.value = draftReconcile.newSavedStamp
          savedExecutionStamp.value = draftReconcile.newSavedExecutionStamp
          if (draftReconcile.hasExternalDraftChange) {
            conflict.value = true
            conflictType.value = 'publish'
            errors.value = [draftReconcile.conflictMessage!]
            errorModalOpen.value = true
          } else if (fresh.revisionId === sentRevision) {
            endpoint.value = fresh
          }
          setPublished(fresh)
        }
      } catch (e) {
        if (token === session) notice.value = `测试结果已返回，修订状态刷新失败：${capture(e)}`
      }
    }
  }
}

async function runTest() {
  testModalOpen.value = true
  if (busy.value || refreshStateBusy.value) return
  const input = snapshot()
  testErrors.value = configErrors(input, false)
  if (!endpoint.value) testErrors.value.push('新接口先点「保存并测试」取得修订。')
  if (testErrors.value.length) return
  const payload = payloadFor(input)
  if (payload === undefined) return
  const token = session
  busy.value = 'test'
  notice.value = ''
  try { await execute(endpoint.value!, input, payload, token) }
  catch (e) { if (token === session) testErrors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}

function primaryTest() {
  if (!endpoint.value || dirty.value || testInputDirty.value) {
    const input = snapshot()
    errors.value = configErrors(input, true)
    if (errors.value.length) {
      errorModalOpen.value = true
      return
    }
  }
  testModalOpen.value = true
  return endpoint.value && !dirty.value && !testInputDirty.value ? runTest() : saveAndRun()
}

async function saveAndRun() {
  const input = snapshot()
  errors.value = configErrors(input, true)
  if (errors.value.length) {
    errorModalOpen.value = true
    return
  }
  testModalOpen.value = true
  if (busy.value || refreshStateBusy.value) return
  const capturedTest = captureTestInput(testBody.value, testHeaders.value, testQuery.value)
  if (!capturedTest.ok) {
    testErrors.value = [capturedTest.error]
    return
  }
  const payload = payloadFor(input)
  if (payload === undefined) return
  const inputWithTest: EndpointInput = {
    ...input,
    testInput: capturedTest.testInput,
  }
  const capturedHeaders = JSON.parse(JSON.stringify(capturedTest.testInput.headers))
  const capturedQuery = JSON.parse(JSON.stringify(capturedTest.testInput.query))
  const token = session
  busy.value = 'save-test'
  notice.value = ''
  try {
    await saveThenTest(
      inputWithTest,
      payload,
      sent => persist(sent, token),
      (ep, _sent, body) => execute(ep, configOf(ep), body, token, capturedHeaders, capturedQuery)
    )
  } catch (e) {
    if (token === session) testErrors.value = [capture(e)]
  } finally {
    if (token === session) busy.value = ''
  }
}

async function reloadConflict() {
  if (!endpoint.value || !app.value || busy.value || refreshStateBusy.value) return
  if ((dirty.value || testInputDirty.value) && !await confirmAction('重新加载会替换本地未保存内容，确认继续？')) return
  const token = session
  try {
    const fresh = await api.getEndpoint(app.value.id, endpoint.value.id)
    if (token === session) fill(fresh)
  } catch (e) {
    errors.value = [capture(e)]
  }
}

const coordinator = new PublishCoordinator({
  getApp: () => app.value,
  getEndpoint: () => endpoint.value,
  setEndpoint: (ep) => { endpoint.value = ep },
  getForm: () => form.value,
  getSavedStamp: () => savedStamp.value,
  setSavedStamp: (s) => { savedStamp.value = s },
  getSavedExecutionStamp: () => savedExecutionStamp.value,
  setSavedExecutionStamp: (s) => { savedExecutionStamp.value = s },
  isDirty: () => dirty.value,
  isTestedSaved: () => testedSaved.value,
  getSession: () => session,
  setBusy: (b) => { busy.value = b },
  getBusy: () => busy.value,
  setRefreshBusy: (b) => { refreshStateBusy.value = b },
  getRefreshBusy: () => refreshStateBusy.value,
  setPublishedContract: (c) => { publishedContract.value = c },
  setPublishedAddress: (a) => { publishedAddress.value = a },
  setNotice: (n) => { notice.value = n },
  setErrors: (errs) => { errors.value = errs },
  setErrorModalOpen: (open) => { errorModalOpen.value = open },
  setConflict: (c, type) => {
    conflict.value = c
    if (type) conflictType.value = type
  },
  setPublishSyncWarning: (w) => { publishSyncWarning.value = w },
  setPublishUnconfirmed: (u, targetRev, targetRevNum) => {
    publishUnconfirmed.value = u
    unconfirmedTargetRevisionId.value = targetRev || ''
    unconfirmedTargetRevisionNumber.value = targetRevNum ?? null
  },
  setLastRequestId: (id) => { lastRequestId.value = id },
  syncPublished: (ep) => setPublished(ep),
  api: {
    publishEndpoint: (appId, id, rev) => api.publishEndpoint(appId, id, rev),
    getEndpoint: (appId, id) => api.getEndpoint(appId, id),
  },
})

async function publish() {
  if (busy.value || refreshStateBusy.value || publishUnconfirmed.value || dirty.value || alreadyLive.value || !endpoint.value || !app.value) return
  errors.value = configErrors(snapshot(), true)
  if (errors.value.length) {
    errorModalOpen.value = true
    return
  }
  section.value = 'publish'
  const ok = await coordinator.publish()
  if (ok) {
    await loadRevisions()
  }
}

async function refreshOnlineState() {
  if (!endpoint.value || !app.value || busy.value || refreshStateBusy.value) return
  await coordinator.refreshOnlineState()
}

async function copy(value: string) {
  copyHint.value = await copyText(value) ? '已复制' : '复制失败'
  setTimeout(() => { copyHint.value = '' }, 1800)
}

function goToEndpointCallLogs() {
  if (!app.value || !endpoint.value) return
  void router.push({
    path: '/call-logs',
    query: {
      appId: app.value.id,
      endpointId: endpoint.value.id,
    },
  })
}

async function loadRevisions() {
  if (!endpoint.value || !app.value) return
  const token = session
  const sequence = ++revisionsSequence
  revisionsBusy.value = true
  versionsError.value = ''
  try {
    const rows = await api.listRevisions(app.value.id, endpoint.value.id)
    if (token === session && sequence === revisionsSequence) revisions.value = reconcileAuthoritativeRevisions(rows)
  } catch (e) {
    if (token === session && sequence === revisionsSequence) versionsError.value = capture(e)
  } finally {
    if (token === session && sequence === revisionsSequence) revisionsBusy.value = false
  }
}

async function rollback(id: string) {
  if (!endpoint.value || !app.value || busy.value || refreshStateBusy.value || conflict.value) return
  if (endpoint.value.revisionId && id === endpoint.value.revisionId) return
  const frozenRowVersion = api.validRowVersion(endpoint.value.rowVersion)
  if (frozenRowVersion === undefined) {
    errors.value = ['当前接口缺少有效版本信息，请先复制本地输入后重新加载最新配置再恢复历史版本。']
    errorModalOpen.value = true
    return
  }
  const frozenToken = session
  const frozenAppId = app.value.id
  const frozenEndpointId = endpoint.value.id
  const frozenRevisionId = endpoint.value.revisionId
  if (!await confirmAction(ROLLBACK_CONFIRM_PROMPT)) return
  if (
    frozenToken !== session ||
    !app.value ||
    !endpoint.value ||
    app.value.id !== frozenAppId ||
    endpoint.value.id !== frozenEndpointId ||
    api.validRowVersion(endpoint.value.rowVersion) !== frozenRowVersion ||
    endpoint.value.revisionId !== frozenRevisionId ||
    busy.value ||
    refreshStateBusy.value ||
    conflict.value
  ) {
    return
  }
  busy.value = 'rollback'
  try {
    const rolled = await api.rollbackEndpoint(frozenAppId, frozenEndpointId, {
      revisionId: id,
      rowVersion: frozenRowVersion,
    })
    if (
      frozenToken !== session ||
      !app.value ||
      !endpoint.value ||
      app.value.id !== frozenAppId ||
      endpoint.value.id !== frozenEndpointId
    ) {
      return
    }
    const rolledVersion = api.validRowVersion(rolled?.rowVersion)
    const rolledSameResource = Boolean(
      rolled &&
      rolled.id === frozenEndpointId &&
      (!rolled.appId || rolled.appId === frozenAppId) &&
      rolledVersion !== undefined
    )
    if (!rolledSameResource) {
      errors.value = ['恢复结果返回了无效或非当前接口的版本数据，已取消应用以保护当前配置。']
      errorModalOpen.value = true
      return
    }
    let ep: Endpoint = rolled
    try {
      const fresh = await api.getEndpoint(frozenAppId, frozenEndpointId)
      if (
        frozenToken === session &&
        app.value?.id === frozenAppId &&
        endpoint.value?.id === frozenEndpointId
      ) {
        const freshVersion = api.validRowVersion(fresh?.rowVersion)
        const freshSameResource = Boolean(
          fresh &&
          fresh.id === frozenEndpointId &&
          (!fresh.appId || fresh.appId === frozenAppId)
        )
        if (freshSameResource && freshVersion !== undefined && freshVersion >= rolledVersion!) {
          ep = fresh
        }
      }
    } catch {
      // 使用完整 rolled 结果保底
    }
    if (
      frozenToken !== session ||
      app.value?.id !== frozenAppId ||
      endpoint.value?.id !== frozenEndpointId
    ) {
      return
    }
    fill(ep)
    notice.value = draftRollbackNotice({
      revisionNumber: ep.revisionNumber,
      rolledBackFromRevisionNumber: rolled.rolledBackFromRevisionNumber,
    })
    await loadRevisions()
  } catch (e) {
    if (
      frozenToken !== session ||
      app.value?.id !== frozenAppId ||
      endpoint.value?.id !== frozenEndpointId
    ) {
      return
    }
    errors.value = [capture(e)]
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true
      conflictType.value = 'save'
      const serverVersion = api.readServerRowVersion(e.data)
      errors.value = [`服务端配置已更新${serverVersion !== null ? `（版本 ${serverVersion}）` : ''}。本地输入已保留，可先复制内容，再重新加载。`]
    }
    errorModalOpen.value = true
  } finally {
    if (frozenToken === session && busy.value === 'rollback') busy.value = ''
  }
}

async function rollbackAndPublish(id: string) {
  if (!endpoint.value || !app.value || busy.value || refreshStateBusy.value || conflict.value) return
  if (endpoint.value.revisionId && id === endpoint.value.revisionId) return
  const frozenRowVersion = api.validRowVersion(endpoint.value.rowVersion)
  if (frozenRowVersion === undefined) {
    errors.value = ['当前接口缺少有效版本信息，请先重新加载最新配置再直接回退发布。']
    errorModalOpen.value = true
    return
  }
  const frozenToken = session
  const frozenAppId = app.value.id
  const frozenEndpointId = endpoint.value.id
  const frozenRevisionId = endpoint.value.revisionId
  if (!await confirmAction(ROLLBACK_PUBLISH_CONFIRM_PROMPT)) return
  if (
    frozenToken !== session ||
    !app.value ||
    !endpoint.value ||
    app.value.id !== frozenAppId ||
    endpoint.value.id !== frozenEndpointId ||
    api.validRowVersion(endpoint.value.rowVersion) !== frozenRowVersion ||
    endpoint.value.revisionId !== frozenRevisionId ||
    busy.value ||
    refreshStateBusy.value ||
    conflict.value
  ) return

  busy.value = 'rollback'
  try {
    const rolled = await api.rollbackAndPublishEndpoint(frozenAppId, frozenEndpointId, {
      revisionId: id,
      rowVersion: frozenRowVersion,
    })
    if (frozenToken !== session || !app.value || !endpoint.value || app.value.id !== frozenAppId || endpoint.value.id !== frozenEndpointId) return
    const rolledVersion = api.validRowVersion(rolled?.rowVersion)
    const validResult = Boolean(
      rolled && rolled.id === frozenEndpointId && (!rolled.appId || rolled.appId === frozenAppId) &&
      rolledVersion !== undefined && rolled.published === true
    )
    if (!validResult) {
      errors.value = ['直接回退发布结果无效，已取消应用以保护当前配置。']
      errorModalOpen.value = true
      return
    }
    fill(rolled)
    notice.value = rolled.cacheReady === false
      ? '历史版本已发布，但缓存刷新失败，请到缓存管理页面重试。'
      : `已回退并发布 v${rolled.publishedRevisionNumber ?? rolled.revisionNumber ?? '—'}，接口缓存已刷新。`
    await loadRevisions()
    await refreshOnlineState()
  } catch (e) {
    if (frozenToken !== session || app.value?.id !== frozenAppId || endpoint.value?.id !== frozenEndpointId) return
    errors.value = [capture(e)]
    if (e instanceof ApiError && e.status === 409) {
      conflict.value = true
      conflictType.value = 'save'
      const serverVersion = api.readServerRowVersion(e.data)
      errors.value = [`服务端配置已更新${serverVersion !== null ? `（版本 ${serverVersion}）` : ''}。请重新加载后再直接回退发布。`]
    }
    errorModalOpen.value = true
  } finally {
    if (frozenToken === session && busy.value === 'rollback') busy.value = ''
  }
}

async function remove() {
  if (!endpoint.value || !app.value || busy.value || refreshStateBusy.value) return

  // 1. 冻结删除目标快照与当前会话 token
  const frozenSession = session
  const frozenAppId = app.value.id
  const frozenEndpointId = endpoint.value.id
  const frozenName = endpoint.value.name || form.value.name || '未命名接口'
  const frozenMethod = endpoint.value.method || form.value.method || 'GET'
  const frozenPath = endpoint.value.path || form.value.path || ''

  const promptText = `确定删除接口「${frozenName}」（${frozenMethod} ${frozenPath}）？此操作不可撤销，历史版本配置将被移除；历史调用日志将保留。`
  const confirmed = await confirmAction(promptText)
  if (!confirmed) return

  // 2. 确认后校验仍处于同一页面会话、未处于忙碌状态且删除目标未被切换
  if (
    frozenSession !== session ||
    busy.value ||
    refreshStateBusy.value ||
    !endpoint.value ||
    endpoint.value.id !== frozenEndpointId ||
    !app.value ||
    app.value.id !== frozenAppId
  ) {
    return
  }

  busy.value = 'delete'
  try {
    await api.deleteEndpoint(frozenAppId, frozenEndpointId)
    if (frozenSession === session) {
      savedStamp.value = stamp.value
      await router.push(`/apps/${frozenAppId}`)
    }
  } catch (e) {
    if (frozenSession === session) {
      errors.value = [capture(e)]
      errorModalOpen.value = true
    }
  } finally {
    if (frozenSession === session && busy.value === 'delete') {
      busy.value = ''
    }
  }
}

function go(sectionName: typeof section.value) {
  if (sectionName === 'versions') {
    section.value = 'publish'
    void loadRevisions()
    setTimeout(() => {
      document.querySelector('.revision-trial-card')?.scrollIntoView({ behavior: 'smooth' })
    }, 50)
    return
  }
  section.value = sectionName
  if (sectionName === 'publish') void loadRevisions()
}

function goToPublish() {
  closeTestWorkbench()
  go('publish')
}

function beforeUnload(e: BeforeUnloadEvent) {
  if (dirty.value || testInputDirty.value) { e.preventDefault(); e.returnValue = '' }
}

async function confirmNavigationGuard(to: RouteLocationNormalized) {
  if (to.path === skipLoadPath) return true
  if (!(dirty.value || testInputDirty.value)) return true
  return confirmAction('有未保存修改，确定离开？')
}

onBeforeRouteLeave(confirmNavigationGuard)
onBeforeRouteUpdate(confirmNavigationGuard)
onMounted(() => { window.addEventListener('beforeunload', beforeUnload); void load() })
onBeforeUnmount(() => {
  confirmResolve?.(false)
  session++
  testSequence++
  analyzeSequence++
  if (analyzeTimer) clearTimeout(analyzeTimer)
  window.removeEventListener('beforeunload', beforeUnload)
})

defineExpose({
  app,
  endpoint,
  form,
  testBody,
  result,
  errors,
  errorModalOpen,
  conflict,
  conflictType,
  confirmMessage,
  answerConfirm,
  save,
  saveAndRun,
  runTest,
  rollback,
  rollbackAndPublish,
  remove,
  busy,
  dirty,
  load,
  refreshOnlineState,
  publish,
})
</script>

<template>
  <p v-if="loading" class="sub loading-hint">加载中…</p>
  <p v-else-if="loadError" class="badbox error-hint">{{ loadError }}</p>
  <div v-else-if="app" class="workbench-viewport">
    <!-- Top Integrated Sticky Toolbar -->
    <header class="workbench-top-toolbar">
      <div class="toolbar-left">
        <RouterLink :to="`/apps/${app.id}`" class="back-link" title="返回应用">
          <ArrowLeft :size="14" />
          <span class="app-crumb-name">{{ app.name }}</span>
        </RouterLink>
        <span class="crumb-sep">/</span>
        <div class="endpoint-ident">
          <input
            v-model="form.name"
            class="endpoint-name-input"
            :class="{ 'has-error': hasError('接口名称') }"
            :style="{ width: Math.min(180, Math.max(96, ((form.name || '').length * 14 + 20))) + 'px' }"
            maxlength="50"
            placeholder="未命名接口"
            title="接口名称（点击直接修改）"
          />
          <span class="method-tag" :class="form.method.toLowerCase()">{{ form.method }}</span>
          <code v-if="form.path" class="endpoint-path-badge" :title="form.path">{{ form.path }}</code>
          <span :class="['status-chip', dirty ? 'dirty' : endpoint?.published ? 'published' : 'draft']">
            {{ dirty ? '未保存' : endpoint?.published ? '已发布' : '草稿' }}
          </span>
        </div>
      </div>

      <nav class="toolbar-nav" aria-label="页面导航">
        <!-- 核心生命周期流程指引（胶囊背景） -->
        <div class="step-guide-group">
          <button
            type="button"
            class="step-item"
            :class="{ active: section === 'work' }"
            @click="go('work')"
            title="第 1 步：接口开发与测试"
          >
            <span class="step-num">1</span>
            <FileCode :size="12" class="step-icon" />
            <span class="step-label">{{ form.mode === 'workflow' ? '流程编排' : '工作台' }}</span>
          </button>

          <span class="step-divider" aria-hidden="true">
            <ChevronRight :size="11" />
          </span>

          <button
            type="button"
            class="step-item"
            :class="{ active: section === 'publish' }"
            @click="go('publish')"
            title="第 2 步：发布版本与试运行"
          >
            <span class="step-num">2</span>
            <Send :size="12" class="step-icon" />
            <span class="step-label">发布与版本</span>
          </button>
        </div>

        <!-- 独立功能页面（独立色彩主题展示） -->
        <div class="standalone-nav-group">
          <button
            type="button"
            class="standalone-nav-item doc-btn"
            :class="{ active: section === 'docs' }"
            @click="go('docs')"
            title="接口文档与契约规范"
          >
            <FileText :size="13" class="nav-btn-icon" />
            <span>接口文档</span>
          </button>
          <button
            type="button"
            class="standalone-nav-item version-btn"
            :class="{ active: section === 'publish' }"
            @click="go('versions')"
            title="版本管理与测试"
          >
            <History :size="13" class="nav-btn-icon" />
            <span>版本记录</span>
          </button>
        </div>
      </nav>

      <div class="toolbar-right">
        <!-- Datasource Selector -->
        <UiSelect
          :model-value="form.datasourceId"
          @update:model-value="changeDatasource"
          :options="datasourceOptions"
          size="sm"
          align="right"
          :show-trigger-badge="false"
          placeholder="未选数据源"
          class="toolbar-ds-select"
          title="切换数据源"
        >
          <template #prefix>
            <Database :size="13" class="ds-ico" />
          </template>
        </UiSelect>

        <!-- Toggle Basic Settings Drawer -->
        <button
          type="button"
          class="btn ghost btn-sm"
          :class="{ active: configOpen }"
          @click="configOpen = !configOpen"
          title="接口属性配置（路径、请求方法、数据源等）"
        >
          <Sliders :size="13" />
          <span>配置</span>
        </button>

        <!-- Save Draft Button -->
        <button
          type="button"
          class="btn line btn-sm"
          :disabled="!!busy || conflict || refreshStateBusy"
          @click="save"
          title="保存当前草稿"
        >
          <Loader2 v-if="busy === 'save'" :size="13" class="spin" />
          <Save v-else :size="13" />
          <span>{{ busy === 'save' ? '保存中…' : '保存' }}</span>
        </button>

        <!-- Re-test when in published/ready state -->
        <button
          v-if="primaryAction === 'publish'"
          type="button"
          class="btn line btn-sm"
          :disabled="!!busy || refreshStateBusy"
          @click="runTest"
        >
          重新测试
        </button>
        <button
          type="button"
          class="btn btn-sm btn-primary-run"
          :disabled="primaryAction !== 'publish' || alreadyLive || !!busy || conflict || publishUnconfirmed || refreshStateBusy"
          @click="publish"
          :title="alreadyLive ? ALREADY_LIVE_TITLE : primaryAction === 'publish' ? '发布当前已测试通过的草稿版本' : '请先测试通过后再发布'"
        >
          <Loader2 v-if="busy === 'publish'" :size="13" class="spin" />
          <Play v-else :size="13" />
          <span>{{ busy === 'publish' ? '发布中…' : '发布' }}</span>
        </button>
      </div>
    </header>

    <!-- Collapsible Quick Config Panel -->
    <section v-show="configOpen || !endpoint" class="quick-config-drawer">
      <div class="config-drawer-content">
        <!-- Row 1: Core Inputs (4 columns) -->
        <div class="config-row-main">
          <label class="config-field" :class="{ 'has-error': hasError('接口名称') }">
            <span class="field-title">接口名称</span>
            <input ref="nameInputRef" v-model="form.name" maxlength="50" placeholder="例如：查询员工" />
          </label>
          <label class="config-field method-field">
            <span class="field-title">请求方法</span>
            <UiSelect
              v-model="form.method"
              :options="[
                { label: 'POST', value: 'POST', badge: 'POST', desc: '提交/变更' },
                { label: 'GET', value: 'GET', badge: 'GET', desc: '查询/读取' },
                { label: 'PUT', value: 'PUT', badge: 'PUT', desc: '更新/替换' },
                { label: 'DELETE', value: 'DELETE', badge: 'DELETE', desc: '删除资源' }
              ]"
              size="sm"
              align="left"
              style="width: 100%"
            />
          </label>
          <div class="config-field path-field" :class="{ 'has-error': hasError('调用路径') || !!pathProblem }">
            <span class="field-title">调用路径</span>
            <div class="route-path-controls">
              <UiSelect
                v-model="form.pathMode"
                :options="pathModeOptions"
                size="sm"
                align="left"
                class="path-mode-select"
              />
              <input ref="pathInputRef" v-model="form.path" aria-label="调用路径" :placeholder="form.pathMode === 'custom' ? '/staff/query' : '/staff/by-id'" />
            </div>
          </div>
          <label class="config-field status-field" :class="{ 'has-error': !!statusProblem }">
            <span class="field-title">成功 HTTP 状态码</span>
            <input v-model.number="form.successHttpStatus" aria-label="成功 HTTP 状态码" type="number" min="200" max="299" step="1" list="success-http-statuses" />
            <datalist id="success-http-statuses">
              <option v-for="status in COMMON_SUCCESS_HTTP_STATUSES" :key="status" :value="status" />
            </datalist>
          </label>
          <label class="config-field transport-field">
            <span class="field-title">发布协议</span>
            <UiSelect
              v-model="form.transport"
              aria-label="发布协议"
              :options="transportOptions"
              size="sm"
              align="left"
              style="width: 100%"
            />
          </label>
          <label class="config-field ds-field" :class="{ 'has-error': hasError('数据源') }">
            <span class="field-title">{{ onlyGroovy ? '数据源（JDBC 时必选）' : '数据源' }}</span>
            <UiSelect
              ref="dsSelectRef"
              :model-value="form.datasourceId"
              @update:model-value="changeDatasource"
              :options="datasourceOptions"
              placeholder="选择数据源"
              size="sm"
              align="left"
              style="width: 100%"
            >
              <template #prefix>
                <Database :size="13" class="ds-ico" />
              </template>
            </UiSelect>
          </label>
        </div>
        <div class="route-config-preview" aria-live="polite">
          <span>完整请求地址：<code>{{ form.method }} {{ draftRequestPath || '（请填写调用路径）' }}</code></span>
          <span v-if="pathProblem" class="route-config-error">{{ pathProblem }}</span>
          <span v-if="statusProblem" class="route-config-error">{{ statusProblem }}</span>
          <span v-if="transportWarning" class="route-config-warning">{{ transportWarning }}</span>
        </div>

        <!-- Row 2: Mode and Actions Subbar -->
        <div class="config-row-sub">
          <div class="sub-left">
            <div class="mode-info">
              <span class="mode-label">当前模式：</span>
              <span class="mode-badge" :class="form.mode">
                {{ form.mode === 'workflow' ? '流程模式' : '脚本模式' }}
              </span>
            </div>
          </div>

          <div class="sub-right">
            <button v-if="endpoint" type="button" class="drawer-collapse-btn" title="收起配置面板" @click="configOpen = false">
              <span>收起配置</span>
              <ChevronUp :size="12" />
            </button>
          </div>
        </div>
      </div>
    </section>


        <!-- Floating Toast Notification -->
    <transition name="toast">
      <div v-if="notice" class="toast-notice" role="status">
        <CheckCircle2 :size="14" class="toast-ico" />
        <span>{{ notice }}</span>
      </div>
    </transition>

    <!-- Section 1: Main Editing Workbench -->
    <div v-if="section === 'work' && form.mode !== 'workflow'" class="execution-choice" role="group" aria-label="执行方式">
      <span class="execution-label">执行方式</span>
      <div class="execution-btn-group">
        <button class="btn btn-sm" :class="onlyGroovy ? 'line' : ''" :aria-pressed="!onlyGroovy" :disabled="!!busy" @click="chooseExecution(false)">SQL + Groovy</button>
        <button class="btn btn-sm" :class="onlyGroovy ? '' : 'line'" :aria-pressed="onlyGroovy" :disabled="!!busy" @click="chooseExecution(true)">仅 Groovy</button>
      </div>
      <span class="execution-divider" aria-hidden="true"></span>
      <span class="execution-hint">{{ onlyGroovy ? '直接处理请求、调用接口或在脚本内访问数据库；JDBC 使用上方绑定的 default 数据源。' : '先执行 SQL，再用 Groovy 处理查询结果。' }}</span>
    </div>
    <main v-show="section === 'work'" class="workbench-main">
      <fieldset class="workflow-fields" :disabled="!!busy && form.mode === 'workflow'">
        <!-- Workflow Mode View -->
        <div v-if="form.mode === 'workflow' && form.workflow" class="workflow-mode-wrap">
          <p v-if="assetError" class="badbox">SQL 库加载失败：{{ assetError }} <button @click="refreshAssets">重试</button></p>
          <WorkflowPanel :key="panelGeneration" v-model="form.workflow" :assets="assets" :method="form.method" @invalid="flowProblems=$event" @promote="choosePromotion" />
          <div v-if="promoteIndex !== null" class="promotion">
            <strong>将步骤存入 SQL 库</strong>
            <label>稳定标识<input v-model="promoteCode" /></label>
            <label>名称<input v-model="promoteName" /></label>
            <button class="btn line" @click="promoteStep">创建并引用固定版本</button>
            <button class="btn ghost" @click="promoteIndex=null">取消</button>
          </div>
          <div class="limits-row">
            <label>总超时（秒）<input v-model.number="form.timeoutSec" type="number" min="1" /></label>
            <label>单句最多返回行数<input v-model.number="form.maxReturnRows" type="number" min="1" /></label>
            <label>流程累计写入上限<input v-model.number="form.maxAffectedRows" type="number" min="1" /></label>
            <label>响应编码<select v-model="form.responseEncoding"><option value="legacy">兼容模式</option><option value="structured">结构化数组 / JSON</option></select></label>
          </div>
        </div>

        <!-- Script Mode: Two-Pane Workbench -->
        <div v-else class="workbench-panes">
          <!-- Left Pane: SQL Workspace -->
          <section v-if="!onlyGroovy" class="pane-card sql-workspace" :class="{ 'has-error': hasError('SQL') }">
            <div class="pane-header">
              <div class="pane-title-group">
                <h3>SQL 脚本</h3>
                <span class="db-dialect">PostgreSQL · {{ form.method === 'GET' ? '只读' : '事务执行' }}</span>
                <button
                  type="button"
                  class="analysis-pill-btn"
                  :class="[
                    {
                      invalid: analysis?.status === 'invalid',
                      valid: analysis?.status === 'valid',
                      busy: analysisBusy,
                      untested: !analysis
                    }
                  ]"
                  :disabled="analysisBusy || !form.sql.trim()"
                  title="点击执行 SQL 静态检查"
                  @click="runSqlCheck"
                >
                  <Loader2 v-if="analysisBusy" :size="11" class="spin" />
                  <span>{{ analyzeLabel }}</span>
                </button>
              </div>
              <div class="pane-header-actions">
                <button type="button" class="btn line btn-sm" :class="{ 'table-context-active': tablesOpen }" :aria-expanded="tablesOpen" aria-controls="sql-table-context" @click="tablesOpen = !tablesOpen">
                  <Database :size="12" /> 数据表
                </button>
                <button
                  ref="sqlAgentButtonRef"
                  type="button"
                  class="btn line btn-sm btn-sql-agent"
                  :class="{ 'sql-agent-active': sqlAgentOpen }"
                  :aria-expanded="sqlAgentOpen"
                  aria-controls="sql-agent-drawer"
                  title="打开 SQL Agent 辅助生成"
                  @click="openSqlAgent"
                >
                  <Sparkles :size="12" /> SQL Agent
                </button>
                <button
                  type="button"
                  class="btn line btn-sm btn-check-sql"
                  :disabled="analysisBusy || !form.sql.trim()"
                  title="执行 SQL 静态语法与参数检查"
                  @click="runSqlCheck"
                >
                  <Loader2 v-if="analysisBusy" :size="12" class="spin" />
                  <CheckCircle2 v-else :size="12" />
                  <span>{{ analysisBusy ? '检查中…' : '检查 SQL' }}</span>
                </button>
                <button
                  type="button"
                  class="btn line btn-sm btn-update-params"
                  :class="{ 'is-highlight': hasUnsyncedSqlBinds }"
                  title="从当前 SQL 语句中提取参数并更新右侧请求参数"
                  @click="syncSqlToParams"
                >
                  <RefreshCw :size="12" :class="{ spin: isUpdatingParams }" />
                  <span>更新参数</span>
                  <span v-if="sqlBinds.length" class="param-count-badge">{{ sqlBinds.length }}</span>
                </button>
                <label class="auto-sync-toggle" title="编辑 SQL 时是否自动实时同步参数至右侧（默认关闭）">
                  <input type="checkbox" v-model="autoSyncSql" />
                  <span>自动同步</span>
                </label>
                <button type="button" class="btn ghost btn-sm" @click="sqlHelpOpen = true" title="查看 PostgreSQL SQL 规范规则">
                  <BookOpen :size="12" /> SQL 规范
                </button>
                <button type="button" class="btn ghost btn-sm" @click="limitsOpen = true" title="配置超时、返回行数、写入限制">
                  <Sliders :size="12" /> 执行限制 · 返回 ≤ {{ form.maxReturnRows }} 行
                </button>
              </div>
            </div>

            <!-- SQL Code Editor -->
            <div class="sql-editor-container">
              <TableContextPanel v-if="tablesOpen && section === 'work' && !sqlAgentOpen" id="sql-table-context" :key="`${route.params.endpointId ?? 'new'}:${form.datasourceId ?? ''}`" :datasource-id="form.datasourceId" :datasource-schema="sources.find(source => source.id === form.datasourceId)?.schema" :sql="form.sql" :model-value="form.selectedTables ?? []" @update:model-value="form.selectedTables = $event" />
              <CodeEditor ref="editor" v-model="form.sql" label="SQL 编辑器" :diagnostics="diagnostics" @parameter-click="focusParamInEditor($event)" placeholder="SELECT staff_id, staff_name FROM staff WHERE staff_id = :staffId;" class="primary-sql-editor" />
            </div>

            <!-- Analysis diagnostics footer -->
            <ul v-if="analysis?.diagnostics.length" class="diagnostics">
              <li v-for="(d,i) in analysis.diagnostics" :key="i">
                <button type="button" :disabled="!d.range && !d.statementIndex && !diagnosticParameter(d)" @click="locateDiagnostic(d)">
                  {{ d.range ? `第 ${d.range.startLine} 行 · ` : '' }}{{ d.message }}
                </button>
              </li>
            </ul>
            <details v-if="analysis?.statements.length" class="statement-summary">
              <summary>
                <ChevronRight :size="12" class="summary-arrow" />
                <span>语句概览 ({{ analysis.statements.length }} 句)</span>
              </summary>
              <div class="statement-items">
                <div v-for="s in analysis.statements" :key="s.index" class="statement-item">
                  <span class="stmt-tag">第 {{ s.index }} 句</span>
                  <span :class="['stmt-kind', s.kind]">{{ s.kind === 'read' ? '读取' : s.kind === 'write' ? '写入' : '不支持' }}</span>
                  <span v-if="s.predictedColumns?.length" class="stmt-cols">预测列名：<code>{{ s.predictedColumns.join('、') }}</code></span>
                </div>
              </div>
            </details>
          </section>

          <section v-else class="pane-card groovy-workspace">
            <ResponseConfigPanel :key="`main_groovy_${panelGeneration}`" execution-only :method="form.method"
              v-model:response-encoding="form.responseEncoding" v-model:response-shape="form.responseShape"
              v-model:response-template="form.responseTemplate" v-model:response-script="form.responseScript" />
            <button class="btn ghost btn-sm" @click="limitsOpen = true"><Sliders :size="12" />执行限制</button>
          </section>
          <!-- Right Pane: Parameter & Response Configuration -->
          <section class="pane-card parameter-card">
            <div class="card-tabs-header">
              <div class="tab-buttons">
                <button
                  type="button"
                  class="card-tab-btn"
                  :class="{ active: rightCardTab === 'params' }"
                  @click="rightCardTab = 'params'"
                >
                  请求参数 ({{ form.params.length }})
                </button>
                <button
                  type="button"
                  class="card-tab-btn"
                  v-if="!onlyGroovy"
                  :class="{ active: rightCardTab === 'response' }"
                  @click="rightCardTab = 'response'"
                >
                  <Code2 :size="12" /> 返回脚本
                  <span
                    v-if="form.responseScript && form.responseScript.trim()"
                    class="dot-indicator"
                    title="已配置 Groovy 转换脚本"
                  ></span>
                </button>
                <button
                  type="button"
                  class="card-tab-btn test-workbench-trigger-btn"
                  :class="{
                    'is-pass': result && !result.unreachable && result.outcome === 'passed',
                    'is-fail': result && !result.unreachable && result.outcome === 'failed',
                    'is-running': busy === 'test' || busy === 'save-test'
                  }"
                  @click="testModalOpen = true"
                  title="打开测试工作台弹窗进行测试与验证"
                >
                  <Loader2 v-if="busy === 'test' || busy === 'save-test'" :size="12" class="spin" />
                  <Terminal v-else :size="12" />
                  <span>测试工作台</span>
                  <span v-if="result && !result.unreachable && result.outcome === 'passed'" class="badge-mini pass">
                    通过<template v-if="result.result"> · {{ result.result.rowCount }}行</template>
                  </span>
                  <span v-else-if="result && !result.unreachable && result.outcome === 'failed'" class="badge-mini fail">
                    未通过
                  </span>
                </button>
              </div>
            </div>

            <div class="card-tab-content">
              <ParameterPanel
                v-show="rightCardTab === 'params'"
                ref="parameterPanel"
                :key="panelGeneration"
                v-model:params="form.params"
                v-model:json-example="form.jsonExample"
                :binds="onlyGroovy ? [] : sqlBinds"
                :script-only="onlyGroovy"
                :has-unsynced-binds="hasUnsyncedSqlBinds"
                :method="form.method"
                @sync-sql-params="syncSqlToParams"
                @invalid-inputs="paramDraftErrors = $event"
              />
              <ResponseConfigPanel
                v-if="!onlyGroovy"
                v-show="rightCardTab === 'response'"
                :key="`resp_${panelGeneration}_${endpoint?.id || 'new'}`"
                v-model:response-encoding="form.responseEncoding"
                v-model:response-shape="form.responseShape"
                v-model:response-template="form.responseTemplate"
                v-model:response-script="form.responseScript"
              />
            </div>
          </section>
        </div>
</fieldset>
    </main>

    <!-- Section 2: Publish and Invocation -->
    <main v-show="section === 'publish'" class="aux-page-main">
      <!-- Card 1: Publish Management -->
      <section class="aux-card">
        <div class="aux-card-header">
          <div class="aux-card-title">
            <Rocket :size="16" class="title-ico blue" />
            <div>
              <h2>发布版本管理</h2>
              <span class="card-desc">将经过测试验证的接口草稿正式发布为线上版本</span>
            </div>
          </div>
          <div class="aux-card-actions">
            <button
              class="btn btn-sm"
              :disabled="!!busy || dirty || !endpoint || !testedSaved || alreadyLive || conflict || publishUnconfirmed || refreshStateBusy"
              @click="publish"
              :title="alreadyLive ? ALREADY_LIVE_TITLE : '发布当前已测试通过的草稿版本'"
            >
              <Rocket :size="13" /> 发布当前草稿
            </button>
          </div>
        </div>

        <!-- Revision Pipeline Status -->
        <div class="revision-pipeline">
          <div class="pipeline-step">
            <span class="step-label">当前草稿</span>
            <code :title="endpoint?.revisionId || undefined">{{ draftPipelineLabel({ revisionId: endpoint?.revisionId, revisionNumber: endpoint?.revisionNumber, dirty }) }}</code>
          </div>
          <span class="pipeline-arrow">➔</span>
          <div class="pipeline-step">
            <span class="step-label">最近测试</span>
            <code :title="endpoint?.testedRevisionId || undefined" :class="{ 'is-stale': endpoint?.testedRevisionId !== endpoint?.revisionId }">
              {{ draftTestedLabel({ revisionId: endpoint?.revisionId, testedRevisionId: endpoint?.testedRevisionId, testedRevisionNumber: endpoint?.testedRevisionNumber, fallback: '尚未测试' }) }}
            </code>
          </div>
          <span class="pipeline-arrow">➔</span>
          <div class="pipeline-step">
            <span class="step-label">线上运行</span>
            <code :title="(publishedContract?.revisionId || endpoint?.publishedRevisionId) || undefined" class="published-badge">
              {{ revisionVersion(publishedContract?.revisionNumber ?? endpoint?.publishedRevisionNumber, publishedContract?.revisionId ?? endpoint?.publishedRevisionId, '未发布') }}
            </code>
          </div>
        </div>

        <div v-if="publishSyncWarning" class="status-alert-banner warning publish-sync-banner">
          <AlertTriangle :size="14" />
          <div class="banner-content">
            <span>{{ publishSyncWarning }}</span>
            <button
              type="button"
              class="btn line btn-xs"
              :disabled="refreshStateBusy"
              @click="refreshOnlineState"
            >
              <RotateCcw :size="11" :class="{ spin: refreshStateBusy }" />
              <span>{{ refreshStateBusy ? '查询中…' : '重新查询状态' }}</span>
            </button>
          </div>
        </div>

        <div v-if="publishUnconfirmed" class="status-alert-banner warning publish-sync-banner">
          <AlertTriangle :size="14" />
          <div class="banner-content">
            <span>{{ unconfirmedTargetRevisionId ? `发布请求未收到明确回执（目标修订：${validRevisionNumber(unconfirmedTargetRevisionNumber) !== null ? 'v' + unconfirmedTargetRevisionNumber : '草稿'}），线上运行结果暂未确认。请勿重复点击发布，可通过查询状态核实。` : '发布请求未收到明确回执，线上运行结果暂未确认。请勿重复点击发布，可通过查询状态核实。' }}</span>
            <button
              type="button"
              class="btn line btn-xs"
              :disabled="refreshStateBusy"
              @click="refreshOnlineState"
            >
              <RotateCcw :size="11" :class="{ spin: refreshStateBusy }" />
              <span>{{ refreshStateBusy ? '查询中…' : '重新查询状态' }}</span>
            </button>
          </div>
        </div>

        <div v-if="endpoint?.draftDiffersFromPublished || dirty" class="status-alert-banner warning">
          <AlertTriangle :size="14" />
          <span>当前草稿已产生修改，线上接口继续运行已发布的稳定版本。请在「工作台」重新测试后发布。</span>
        </div>

        <!-- Calling Address Bar -->
        <div class="publish-address-section">
          <span class="field-title">线上调用地址 (URL)</span>
          <div v-if="publishedAddresses.length > 1" class="endpoint-urls-list">
            <div v-for="(addr, idx) in publishedAddresses" :key="idx" class="endpoint-url-bar">
              <span class="method-tag" :class="publishedContract?.method.toLowerCase()">{{ publishedContract?.method }}</span>
              <span class="endpoint-url-text">{{ formatUrlOnly(addr) }}</span>
              <button class="btn ghost btn-xs" @click="copy(formatUrlOnly(addr))" title="复制接口调用地址（不含请求方法）">
                <Copy :size="12" /> 复制地址
              </button>
              <button v-if="idx === 0 && publishedContract" class="btn ghost btn-xs" @click="showPublishedDocs" title="查看线上接口文档">
                <FileText :size="12" /> 查看文档
              </button>
            </div>
          </div>
          <div v-else-if="publishedAddress" class="endpoint-url-bar">
            <span class="method-tag" :class="publishedContract?.method.toLowerCase()">{{ publishedContract?.method }}</span>
            <span class="endpoint-url-text">{{ publishedUrl }}</span>
            <button class="btn ghost btn-xs" @click="copy(publishedUrl)" title="复制接口调用地址（不含请求方法）">
              <Copy :size="12" /> 复制地址
            </button>
            <button v-if="publishedContract" class="btn ghost btn-xs" @click="showPublishedDocs" title="查看线上接口文档">
              <FileText :size="12" /> 查看文档
            </button>
          </div>
          <p v-if="publishedContract" class="route-snapshot-meta">{{ publishedContract.pathMode === 'custom' ? '自定义完整路径' : '默认前缀' }} · 成功 HTTP {{ publishedContract.successHttpStatus ?? 200 }} · 协议 {{ formatTransport(publishedContract.transport) }}</p>
          <div v-else class="empty-url-hint">
            <span>接口尚未发布，发布后将生成公网可调用的 API 地址。</span>
          </div>
        </div>
      </section>

      <!-- Card 2: Version Management & Internal Trial Run (No SQL Preview) -->
      <RevisionTrialPanel
        v-if="endpoint"
        :key="`${app.id}:${endpoint.id}`"
        :app-id="app.id"
        :endpoint-id="endpoint.id"
        :current-draft-revision-id="endpoint.revisionId"
        :revisions="revisions"
        :revisions-loading="revisionsBusy"
        :revisions-error="versionsError"
        :busy="!!busy"
        @rollback="rollback"
        @rollback-publish="rollbackAndPublish"
        @refresh="loadRevisions"
      />

      <div class="publish-log-shortcut">
        <button class="btn line btn-sm" type="button" @click="goToEndpointCallLogs" title="查看当前接口的正式调用记录">
          <ScrollText :size="13" /> 查看本接口调用日志 <ArrowRight :size="13" />
        </button>
      </div>
    </main>

    <!-- Section 4: Interface Documentation -->
    <main v-show="section === 'docs'" class="aux-page-main">
      <section class="aux-card docs-container-card">
        <div class="aux-card-header">
          <div class="aux-card-title">
            <FileText :size="16" class="title-ico blue" />
            <div>
              <h2>接口文档与契约规范</h2>
              <span class="card-desc">自动根据接口 SQL、参数及返回配置生成的标准化接口说明文档</span>
            </div>
          </div>
          <div class="doc-switch-group">
            <div class="segmented">
              <button :class="{ active: docMode === 'draft' }" @click="docMode = 'draft'">当前草稿 (开发态)</button>
              <button :class="{ active: docMode === 'published' }" @click="docMode = 'published'">已发布版本 (线上态)</button>
            </div>
          </div>
        </div>

        <template v-if="docContract">
          <!-- Endpoint Meta Overview -->
          <div class="doc-overview-bar">
            <div class="doc-title-row">
              <span class="method-tag large" :class="docContract.method.toLowerCase()">{{ docContract.method }}</span>
              <code class="doc-path">{{ docRequestPath || '（未设置调用路径）' }}</code>
              <span class="doc-name">{{ docMode === 'published' ? '已发布接口' : form.name || '未命名接口' }}</span>
            </div>
            <div class="doc-sub-pills">
              <span class="doc-pill" :title="docContract.revisionId || undefined">
                {{ docVersionPill }}
              </span>
              <span class="doc-pill">PostgreSQL</span>
              <span class="doc-pill">{{ docContract.responseShape ?? 'rows' }} 外形</span>
              <span class="doc-pill">{{ docContract.responseEncoding ?? 'legacy' }} 编码</span>
              <span class="doc-pill">{{ docContract.pathMode === 'custom' ? '自定义完整路径' : '默认前缀' }}</span>
              <span class="doc-pill">成功 HTTP {{ docContract.successHttpStatus ?? 200 }}</span>
              <span class="doc-pill">协议 {{ formatTransport(docContract.transport) }}</span>
            </div>
          </div>

          <!-- Section: Parameters Contract -->
          <div class="doc-section">
            <div class="doc-section-head">
              <h3>请求参数契约 (Request Parameters)</h3>
              <span class="doc-count">共 {{ docContract.params.length }} 个字段</span>
            </div>
            <div class="table-scroll">
              <table class="aux-table doc-param-table">
                <thead>
                  <tr>
                    <th style="width: 20%">SQL 参数名</th>
                    <th style="width: 20%">请求取值路径</th>
                    <th style="width: 15%">数据类型</th>
                    <th style="width: 10%">必填</th>
                    <th style="width: 10%">允许 null</th>
                    <th style="width: 12%">默认值</th>
                    <th style="width: 13%">业务说明</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="p in docContract.params" :key="p.name">
                    <td>
                      <strong class="param-name">:{{ p.name }}</strong>
                    </td>
                    <td>
                      <code v-if="p.requestPath" class="path-val">{{ p.requestPath }}</code>
                      <span v-else class="text-muted">（顶层）{{ p.name }}</span>
                    </td>
                    <td>
                      <span class="type-badge">{{ p.typeConfirmed === false ? '待确认' : paramTypeLabel(p.type) }}</span>
                      <small v-if="p.itemType" class="item-type-badge">{{ p.itemType }}</small>
                    </td>
                    <td>
                      <span :class="['flag-badge', p.required ? 'required' : 'optional']">
                        {{ p.required ? '必填' : '可选' }}
                      </span>
                    </td>
                    <td>
                      <span class="text-muted">{{ (p.nullable ?? !p.required) ? '是' : '否' }}</span>
                    </td>
                    <td>
                      <code v-if="p.hasDefault" class="default-val">{{ JSON.stringify(p.defaultValue) }}</code>
                      <span v-else class="text-muted">—</span>
                    </td>
                    <td>
                      <span :class="{ 'text-muted': !p.description }">{{ p.description || '—' }}</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <!-- Section: Request Sample -->
          <div class="doc-section">
            <div class="doc-section-head">
              <h3>请求报文示例 (Request Body Sample)</h3>
              <button class="btn ghost btn-xs" @click="copy(docRequest)" title="复制请求示例">
                <Copy :size="12" /> 复制报文
              </button>
            </div>
            <div class="code-viewport">
              <pre class="formatted-json">{{ docRequest }}</pre>
            </div>
            <div class="doc-section-head">
              <h3>cURL 调用示例</h3>
              <button class="btn ghost btn-xs" @click="copy(docCurl)" title="复制 cURL"><Copy :size="12" /> 复制 cURL</button>
            </div>
            <div class="code-viewport"><pre class="formatted-json">{{ docCurl }}</pre></div>
          </div>

          <!-- Section: Response Specification & Sample -->
          <div class="doc-section">
            <div class="doc-section-head">
              <h3>响应规范与报文预览 (Response Specification)</h3>
              <div class="res-codes-summary">
                <span class="code-pill pass">成功码: {{ docContract.successCode }} ({{ docContract.successMessage }})</span>
                <span class="code-pill fail">失败码: {{ docContract.failureCode }} ({{ docContract.failureMessage }})</span>
              </div>
            </div>
            <div class="code-viewport">
              <template v-if="docRealResponse">
                <div class="real-response-tag">真实测试响应 · HTTP {{ docRealResponse.status }}</div>
                <pre class="formatted-json">{{ JSON.stringify(docRealResponse.body, null, 2) }}</pre>
              </template>
              <pre v-else class="formatted-json">{{ responseStructureExample(docContract) }}</pre>
            </div>
            <details v-if="docContract.responseTemplate" class="template-source-details">
              <summary>查看自定义响应外壳原文模板</summary>
              <pre class="formatted-json">{{ docContract.responseTemplate }}</pre>
            </details>
          </div>
        </template>
        <p v-else class="empty-inline">没有可用的契约信息，请先编写 SQL 并在工作台中完成保存。</p>
      </section>
    </main>
<!-- Test Workbench Modal Dialog -->
    <div v-if="testModalOpen" class="modal-shade test-workbench-shade" @click.self="closeTestWorkbench">
      <section
        class="modal-dialog test-workbench-dialog"
        :class="{ 'is-fullscreen': testModalFullscreen }"
        role="dialog"
        aria-modal="true"
        aria-label="测试工作台"
      >
        <div class="dialog-header workbench-modal-header">
          <div class="dialog-title-group">
            <Terminal :size="16" class="dialog-ico" />
            <div class="modal-title-wrap">
              <h3>测试工作台</h3>
              <div class="console-status-pill">
                <span v-if="busy === 'test' || busy === 'save-test'" class="status-running">
                  <Loader2 :size="11" class="spin" /> 执行中…
                </span>
                <span v-else-if="result && !result.unreachable && result.outcome === 'passed'" class="status-pass">
                  <CheckCircle2 :size="11" /> 测试通过
                  <small v-if="result.result"> · {{ result.result.rowCount }} 行</small>
                </span>
                <span v-else-if="result && !result.unreachable && result.outcome === 'failed'" class="status-fail">
                  <XCircle :size="11" /> 执行未通过
                </span>
                <span v-else-if="expired && result" class="status-stale">
                  <AlertTriangle :size="11" /> 结果已过期
                </span>
                <span v-else class="status-idle">
                  尚未运行测试
                </span>
              </div>
              <span class="rollback-badge">试运行 SQL 自动回滚（外部 HTTP 不可回滚），不写入业务库</span>
              <label v-if="scriptRequiresExternalCalls(form.responseScript)" class="external-call-consent">
                <input v-model="allowExternalCalls" type="checkbox" />
                允许本次外部 HTTP 调用（外部操作不可回滚）
              </label>
            </div>
          </div>

          <!-- Right: Actions & Window Controls -->
          <div class="modal-header-actions">
            <span v-if="dirty" class="console-dirty-hint">配置有未保存修改</span>
            <span v-else-if="testInputDirty" class="console-dirty-hint">测试输入未保存</span>
            <button
              type="button"
              class="btn btn-sm btn-primary-run"
              :disabled="!!busy || conflict"
              @click="primaryTest"
              :title="endpoint && !dirty && !testInputDirty ? '执行测试' : '保存配置并执行测试'"
            >
              <Loader2 v-if="busy === 'test' || busy === 'save-test'" :size="12" class="spin" />
              <Play v-else :size="12" />
              <span>{{ busy === 'test' || busy === 'save-test' ? '执行中…' : (endpoint && !dirty && !testInputDirty ? '测试运行' : '保存并测试') }}</span>
            </button>
            <button
              v-if="result && !result.unreachable && result.outcome === 'passed' && !expired"
              type="button"
              class="btn btn-sm btn-publish-nav"
              title="测试已通过，前往「发布与调用」页面发布线上版本"
              @click="goToPublish"
            >
              <Rocket :size="12" />
              <span>前往发布</span>
            </button>
            <button
              type="button"
              class="dialog-tool-btn"
              :title="testModalFullscreen ? '退出全屏' : '全屏展示'"
              @click="testModalFullscreen = !testModalFullscreen"
            >
              <Minimize2 v-if="testModalFullscreen" :size="14" />
              <Maximize2 v-else :size="14" />
            </button>
            <button
              type="button"
              class="dialog-close-btn"
              aria-label="关闭"
              title="关闭 (Esc)"
              @click="closeTestWorkbench"
            >
              <X :size="16" />
            </button>
          </div>
        </div>

        <div class="dialog-body workbench-modal-body">
          <div class="workbench-layout">
            <!-- Left: Test Input Payload -->
            <section class="workbench-pane workbench-input-pane">
              <TestPayloadPanel
                v-model:payload="testBody"
                v-model:params="form.params"
                v-model:json-example="form.jsonExample"
                :method="form.method"
              />
            </section>

            <!-- Right: Test Execution & Result -->
            <section class="workbench-pane workbench-result-pane">
              <div v-if="testErrors.length" class="test-err-box" role="alert">
                <AlertCircle :size="14" class="test-err-icon" />
                <div class="test-err-list">
                  <div v-for="e in testErrors" :key="e" class="test-err-item">{{ e }}</div>
                </div>
              </div>
              <div v-if="result && !result.unreachable && result.workflowSteps?.length" class="flow-trace">
                <h4>逐步骤执行</h4>
                <details v-for="step in result.workflowSteps" :key="step.name">
                  <summary>{{ step.name }} · {{ step.status }} · {{ step.durationMs??0 }} ms · 写入 {{ step.affectedRows??0 }} 行</summary>
                  <p v-if="step.error" class="badbox">{{ step.error }}</p>
                  <pre class="json-output">{{ JSON.stringify(step.data, null, 2) }}</pre>
                </details>
              </div>
              <ResultPanel
                @focus-parameter="focusParamAndCloseModal($event)"
                @configure-limits="closeTestWorkbench(); limitsOpen = true"
                :value="result"
                :expired="expired"
                :unsaved-test="resultDraft"
                :historical="resultHistorical"
                :testing="busy === 'test' || busy === 'save-test'"
              />
            </section>
          </div>
        </div>
      </section>
    </div>

    <!-- Execution Limits Modal Dialog -->
    <div v-if="limitsOpen" class="modal-shade" @click.self="limitsOpen = false">
      <section class="modal-dialog limits-dialog" role="dialog" aria-modal="true" aria-label="执行限制配置">
        <div class="dialog-header">
          <div class="dialog-title-group">
            <Sliders :size="16" class="dialog-ico" />
            <div>
              <h3>SQL 执行限制配置</h3>
              <p class="dialog-desc">控制单次调用的超时时间与防爆行数保护</p>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="limitsOpen = false">
            <X :size="16" />
          </button>
        </div>

        <div class="dialog-body">
          <div class="form-grid-3">
            <label class="form-field">
              <span>超时时间（秒）</span>
              <input v-model.number="form.timeoutSec" type="number" min="1" />
            </label>
            <label class="form-field">
              <span>每句最多返回行数</span>
              <input v-model.number="form.maxReturnRows" type="number" min="1" />
            </label>
            <label class="form-field">
              <span>每句最多写入行数</span>
              <input v-model.number="form.maxAffectedRows" type="number" min="1" />
            </label>
          </div>
          <p class="sub">多行查询可使用 rows 或 array；返回外形不会自动分页。超出上限时整次查询失败，不会截取前几行。试运行测试自动回滚 SQL 事务（外部 HTTP 不可回滚）；正式调用如超出返回/写入行数上限将自动中止并回滚。</p>
        </div>

        <div class="dialog-footer">
          <span></span>
          <button type="button" class="btn" @click="limitsOpen = false">完成</button>
        </div>
      </section>
    </div>

    <!-- SQL Help Rules Modal Dialog -->
    <div v-if="sqlHelpOpen" class="modal-shade" @click.self="sqlHelpOpen = false">
      <section class="modal-dialog help-dialog" role="dialog" aria-modal="true" aria-label="SQL 规则规范">
        <div class="dialog-header">
          <div class="dialog-title-group">
            <BookOpen :size="16" class="dialog-ico" />
            <div>
              <h3>PostgreSQL SQL 规范规则</h3>
              <p class="dialog-desc">灵页平台 SQL 执行与参数绑定规范</p>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="sqlHelpOpen = false">
            <X :size="16" />
          </button>
        </div>

        <div class="dialog-body">
          <ul class="rule-list">
            <li><strong>参数绑定</strong>：使用 <code>:参数名</code> 绑定请求字段，支持显式类型转换（如 <code>:id::int</code>、<code>:amount::numeric</code>）。</li>
            <li><strong>列名与条件</strong>：<code>SELECT</code> 和 <code>RETURNING</code> 须明确指定列名且不重复；<code>INSERT</code> 必须声明列名；<code>UPDATE</code> / <code>DELETE</code> 必须带有 <code>WHERE</code> 条件。</li>
            <li><strong>GET 与只读</strong>：<code>GET</code> 请求仅支持只读查询；禁止使用 <code>CREATE TABLE</code>、<code>DROP</code>、权限管理或显式事务语句（<code>BEGIN / COMMIT</code>），事务由平台统一托管。</li>
            <li><strong>事务保障</strong>：测试运行自动在事务末尾回滚 SQL（外部 HTTP 不可回滚），绝不污染真实业务库；正式调用在组合响应成功后一并提交。</li>
          </ul>
        </div>

        <div class="dialog-footer">
          <span></span>
          <button type="button" class="btn" @click="sqlHelpOpen = false">我知道了</button>
        </div>
      </section>
    </div>

    <!-- Confirm Modal Dialog -->
    <div v-if="confirmMessage" class="modal-shade confirm-modal-shade" @click.self="answerConfirm(false)">
      <section class="modal-dialog confirm-dialog" role="dialog" aria-modal="true" aria-label="确认操作">
        <div class="confirm-dialog-header">
          <div class="confirm-icon-wrap" :class="{ danger: confirmIsDanger, warning: !confirmIsDanger }">
            <AlertTriangle v-if="confirmIsDanger" :size="20" />
            <Terminal v-else-if="confirmMessage.includes('测试')" :size="20" />
            <AlertTriangle v-else :size="20" />
          </div>
          <div class="confirm-title-box">
            <h3 class="confirm-title">{{ confirmMessage.includes('测试') ? '开始测试' : '确认操作' }}</h3>
            <span class="confirm-sub">{{ confirmIsDanger ? '请确认您的操作以保证数据安全' : confirmMessage.includes('测试') ? '草稿已保存，请确认是否打开测试工作台并开始测试' : '请确认您的操作' }}</span>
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
          <button
            type="button"
            class="btn btn-sm"
            :class="{ danger: confirmIsDanger }"
            autofocus
            @click="answerConfirm(true)"
          >
            {{ confirmOkText }}
          </button>
        </div>
      </section>
    </div>

    <!-- Validation Error Modal Dialog -->
    <div v-if="errorModalOpen && errors.length" class="modal-shade validation-modal-shade" @click.self="errorModalOpen = false">
      <section class="modal-dialog validation-dialog" role="dialog" aria-modal="true" aria-label="保存校验未通过">
        <div class="validation-dialog-header">
          <div class="validation-icon-wrap" :class="{ danger: !conflict, warning: conflict }">
            <AlertCircle v-if="!conflict" :size="20" />
            <AlertTriangle v-else :size="20" />
          </div>
          <div class="validation-title-box">
            <h3 class="validation-title">{{ conflict ? (conflictType === 'publish' ? '版本冲突未发布' : '配置保存冲突') : '保存校验未通过' }}</h3>
            <span class="validation-sub">
              {{ conflict ? (conflictType === 'publish' ? '服务端草稿已变化，请重新加载并确认测试' : '服务端配置已更新，请先重新加载') : `发现 ${errors.length} 项未完善的配置，请处理后重试` }}
            </span>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="errorModalOpen = false">
            <X :size="16" />
          </button>
        </div>

        <div class="validation-dialog-body">
          <div v-if="conflict" class="conflict-notice-block">
            <p v-for="e in errors" :key="e">{{ e }}</p>
            <button class="btn line btn-sm" @click="reloadConflictAndClose">重新加载服务端配置</button>
          </div>
          <div v-else class="validation-error-list">
            <div
              v-for="(e, index) in errors"
              :key="e"
              class="validation-error-item"
              :class="{ clickable: isLocatable(e) }"
              @click="isLocatable(e) && jumpToFix(e)"
            >
              <div class="error-item-left">
                <span class="error-item-index">{{ index + 1 }}</span>
                <span class="error-item-text">{{ e }}</span>
              </div>
              <button
                v-if="isLocatable(e)"
                type="button"
                class="btn line btn-xs error-item-action"
                @click.stop="jumpToFix(e)"
              >
                <span>{{ errorActionLabel(e) }}</span>
                <ChevronRight :size="12" />
              </button>
            </div>
          </div>
        </div>

        <div class="validation-dialog-footer">
          <div class="footer-tip">
            <span v-if="!conflict">点击任意项可快速定位到对应输入位置</span>
          </div>
          <div class="footer-actions">
            <button type="button" class="btn ghost btn-sm" @click="errorModalOpen = false">我知道了</button>
            <button
              v-if="!conflict && errors.length && isLocatable(errors[0])"
              type="button"
              class="btn btn-sm"
              @click="jumpToFix(errors[0])"
            >
              前往完善首项
            </button>
          </div>
        </div>
      </section>
    </div>

    <!-- Sticky Bottom Bar -->
    <footer class="workbench-bottom-bar">
      <div class="bottom-bar-left">
        <span class="rollback-note">试运行 SQL 自动回滚（外部 HTTP 不可回滚），不写入业务库</span>
        <span v-if="dirty" class="dirty-badge">● 配置有未保存修改</span>
      </div>

      <div class="bottom-bar-right">
        <span class="session-id">{{ copyHint }}</span>
        <button v-if="endpoint" class="delete-link" :disabled="!!busy" @click="remove">
          <Trash2 :size="12" /> 删除接口
        </button>
      </div>
    </footer>

    <SqlAgentDrawer
      id="sql-agent-drawer"
      :open="sqlAgentOpen"
      :app-id="app?.id || String(route.params.appId || '')"
      :endpoint="endpoint"
      :form="form"
      :datasource-name="sources.find(source => source.id === form.datasourceId)?.name || ''"
      :datasource-schema="sources.find(source => source.id === form.datasourceId)?.schema"
      :status-data="sqlAgentStatus"
      @close="closeSqlAgent"
      @apply="handleApplySqlAgent"
      @update-agent-context="form.agentContext = $event"
      @update:selected-tables="form.selectedTables = $event"
      @go-to-test="handleSqlAgentGoToTest"
    />
  </div>
</template>

<style scoped>
.sql-agent-active { color: #2563eb; background: #eff6ff; border-color: #bfdbfe; }
.publish-log-shortcut { display: flex; justify-content: flex-end; }
/* Full-height Workbench container within main layout */
.workbench-viewport {
  width: 100%;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: #f5f8fc;
}

/* Floating Toast */
.toast-notice {
  position: fixed;
  top: 18px;
  left: 50%;
  transform: translateX(-50%);
  background: #1e293b;
  color: #f8fafc;
  font-size: 12.5px;
  font-weight: 500;
  padding: 6px 16px;
  border-radius: 20px;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.2);
  display: inline-flex;
  align-items: center;
  gap: 7px;
  z-index: 2500;
  pointer-events: none;
}

.toast-ico {
  color: #4ade80;
}

.toast-enter-active,
.toast-leave-active {
  transition: all 0.25s ease;
}

.toast-enter-from,
.toast-leave-to {
  opacity: 0;
  transform: translate(-50%, -12px);
}

.loading-hint, .error-hint {
  padding: 24px;
}

/* Integrated Top Toolbar */
.workbench-top-toolbar {
  height: 46px;
  min-height: 46px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 14px;
  background: #ffffff;
  border-bottom: 1px solid #e2eaf5;
  gap: 12px;
  flex-shrink: 0;
  z-index: 10;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 0 1 auto;
  flex-shrink: 0;
}

.back-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #64748b;
  font-size: 12px;
  font-weight: 500;
  text-decoration: none;
  white-space: nowrap;
}

.back-link:hover {
  color: #0052d9;
}

.app-crumb-name {
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.crumb-sep {
  color: #cbd5e1;
  font-size: 12px;
}

.endpoint-ident {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex-shrink: 0;
}

.workbench-top-toolbar input.endpoint-name-input,
.endpoint-name-input {
  width: 104px;
  height: 26px;
  line-height: 20px;
  padding: 2px 8px !important;
  font-size: 13px !important;
  font-weight: 600 !important;
  color: #1e3a5f !important;
  background: #ffffff !important;
  border: 1px solid #cbd5e1 !important;
  border-radius: 6px !important;
  box-sizing: border-box !important;
  box-shadow: none !important;
  outline: none !important;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, width 0.15s ease;
  flex-shrink: 0;
}

.workbench-top-toolbar input.endpoint-name-input:hover,
.endpoint-name-input:hover {
  border-color: #94a3b8 !important;
  background: #ffffff !important;
}

.workbench-top-toolbar input.endpoint-name-input:focus,
.endpoint-name-input:focus {
  border-color: #0052d9 !important;
  background: #ffffff !important;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12) !important;
}

.workbench-top-toolbar input.endpoint-name-input.has-error,
.endpoint-name-input.has-error {
  border-color: #e53e3e !important;
  background-color: #fffaf0 !important;
}

.method-tag {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 10px;
  font-weight: 700;
  height: 20px;
  line-height: 1;
  padding: 0 6px;
  border-radius: 4px;
  letter-spacing: 0.5px;
  text-transform: uppercase;
  white-space: nowrap;
  flex-shrink: 0;
}

.method-tag.post {
  background: #e7f0ff;
  color: #0052d9;
}

.method-tag.get {
  background: #e9f8ef;
  color: #1f9d55;
}

.endpoint-path-badge {
  display: inline-flex;
  align-items: center;
  font-size: 11px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  color: #475569;
  background: #f1f5fa;
  border: 1px solid #e2e8f0;
  height: 20px;
  line-height: 1;
  padding: 0 6px;
  border-radius: 4px;
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  flex-shrink: 0;
}

.status-chip {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 10.5px;
  line-height: 1;
  height: 18px;
  padding: 0 7px;
  border-radius: 999px;
  font-weight: 500;
  white-space: nowrap;
  flex-shrink: 0;
  user-select: none;
}

.status-chip.dirty {
  background: #fef3c7;
  color: #b45309;
}

.status-chip.published {
  background: #e7f0ff;
  color: #0052d9;
}

.status-chip.draft {
  background: #f1f5f9;
  color: #64748b;
}

/* Middle Nav - Step Guide and Standalone Tabs */
.toolbar-nav {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  background: transparent;
  flex-shrink: 0;
}

.step-guide-group {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  background: #f1f5fa;
  padding: 3px 5px;
  border-radius: 8px;
  border: 1px solid #e2e8f0;
}

.toolbar-nav .step-item {
  border: 0;
  background: transparent;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: #64748b;
  padding: 3px 8px;
  border-radius: 5px;
  cursor: pointer;
  transition: all 0.15s ease;
  line-height: normal;
  user-select: none;
}

.toolbar-nav .step-item:hover {
  color: #0f172a;
  background: rgba(255, 255, 255, 0.6);
}

.toolbar-nav .step-item.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(0, 82, 217, 0.08), 0 1px 2px rgba(0, 0, 0, 0.04);
}

.step-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #e2e8f0;
  color: #64748b;
  font-size: 10px;
  font-weight: 700;
  line-height: 1;
  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  transition: all 0.15s ease;
}

.toolbar-nav .step-item:hover .step-num {
  background: #cbd5e1;
  color: #1e293b;
}

.toolbar-nav .step-item.active .step-num {
  background: #0052d9;
  color: #ffffff;
}

.step-icon {
  flex-shrink: 0;
  opacity: 0.85;
}

.toolbar-nav .step-item.active .step-icon {
  opacity: 1;
}

.step-label {
  white-space: nowrap;
}

.step-divider {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: #94a3b8;
  padding: 0 1px;
  user-select: none;
}

/* Standalone Nav Items: Independent Color Themed Buttons */
.standalone-nav-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.toolbar-nav .standalone-nav-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  padding: 4px 10px;
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.15s ease;
  line-height: normal;
  user-select: none;
  font-weight: 500;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
}

.toolbar-nav .standalone-nav-item .nav-btn-icon {
  flex-shrink: 0;
  transition: transform 0.15s ease;
}

.toolbar-nav .standalone-nav-item:hover .nav-btn-icon {
  transform: scale(1.08);
}

/* 接口文档：优雅湖蓝主题 */
.toolbar-nav .standalone-nav-item.doc-btn {
  background: #f0f7ff;
  border: 1px solid #bfdbfe;
  color: #0369a1;
}

.toolbar-nav .standalone-nav-item.doc-btn .nav-btn-icon {
  color: #0284c7;
}

.toolbar-nav .standalone-nav-item.doc-btn:hover {
  background: #e0f2fe;
  border-color: #93c5fd;
  color: #0284c7;
}

.toolbar-nav .standalone-nav-item.doc-btn.active {
  background: #0284c7;
  border-color: #0284c7;
  color: #ffffff;
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(2, 132, 199, 0.35);
}

.toolbar-nav .standalone-nav-item.doc-btn.active .nav-btn-icon {
  color: #ffffff;
}

/* 版本记录：典雅紫罗兰主题 */
.toolbar-nav .standalone-nav-item.version-btn {
  background: #faf5ff;
  border: 1px solid #e9d5ff;
  color: #6b21a8;
}

.toolbar-nav .standalone-nav-item.version-btn .nav-btn-icon {
  color: #7c3aed;
}

.toolbar-nav .standalone-nav-item.version-btn:hover {
  background: #f3e8ff;
  border-color: #d8b4fe;
  color: #581c87;
}

.toolbar-nav .standalone-nav-item.version-btn.active {
  background: #7c3aed;
  border-color: #7c3aed;
  color: #ffffff;
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(124, 58, 237, 0.35);
}

.toolbar-nav .standalone-nav-item.version-btn.active .nav-btn-icon {
  color: #ffffff;
}

/* Toolbar Right */
.toolbar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.toolbar-ds-select {
  min-width: 130px;
  max-width: 220px;
}

:deep(.toolbar-ds-select .ui-select-trigger) {
  height: 28px;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 12px;
  color: #334155;
  padding: 0 8px;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
}

:deep(.toolbar-ds-select .ui-select-trigger:hover) {
  border-color: #94a3b8;
  background: #f8fafc;
}

:deep(.toolbar-ds-select.is-open .ui-select-trigger) {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

.ds-ico {
  color: #64748b;
  flex-shrink: 0;
}

.btn-primary-run {
  background: #0052d9;
  color: #ffffff;
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.btn-primary-run:hover:not(:disabled) {
  background: #0045b8;
}

/* Quick Config Drawer */
.quick-config-drawer {
  background: #ffffff;
  border-bottom: 1px solid #e2e8f0;
  padding: 10px 16px 8px;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.03);
  position: relative;
  z-index: 9;
}

.config-drawer-content {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

/* Row 1: Core Form Inputs */
.config-row-main {
  display: grid;
  grid-template-columns: 1.1fr 100px 2.2fr 130px 140px 1.2fr;
  gap: 12px;
  align-items: flex-end;
}

.route-path-controls { display: flex; gap: 6px; min-width: 0; align-items: center; }
.route-path-controls .path-mode-select { width: 130px; flex-shrink: 0; }
.route-path-controls input { min-width: 0; width: 100%; }
.route-config-preview { display: flex; flex-wrap: wrap; gap: 4px 18px; color: #64748b; font-size: 11px; line-height: 1.6; }
.route-config-preview code { overflow-wrap: anywhere; }
.route-config-error { flex-basis: 100%; color: #b42318; }
.route-config-warning { flex-basis: 100%; color: #b45309; }
.route-snapshot-meta { display: block; margin: 6px 0 0; font-size: 11px; color: #64748b; }

.config-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.config-field .field-title {
  font-size: 11.5px;
  font-weight: 500;
  color: #64748b;
}

.config-field input {
  height: 28px;
  padding: 0 8px;
  font-size: 12px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  color: #1e293b;
  outline: none;
  transition: all 0.15s;
}

.config-field input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

/* Row 2: Subbar (Mode & Quick Actions) */
.config-row-sub {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-top: 6px;
  border-top: 1px dashed #f1f5f9;
  font-size: 12px;
}

.sub-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.mode-info {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: #475569;
}

.mode-badge {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 4px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #dbeafe;
}

.mode-badge.workflow {
  background: #fdf4ff;
  color: #9333ea;
  border-color: #f5d0fe;
}

.sub-right {
  display: flex;
  align-items: center;
}

.drawer-collapse-btn {
  border: 0;
  background: transparent;
  color: #94a3b8;
  font-size: 11.5px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border-radius: 4px;
  transition: all 0.15s;
}

.drawer-collapse-btn:hover {
  background: #f1f5f9;
  color: #475569;
}

/* Workbench Main Container */
.workbench-main {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  padding: 8px 10px 4px;
}

.workflow-fields {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  border: 0;
  padding: 0;
  margin: 0;
  overflow: hidden;
  gap: 6px;
}

/* Two-Pane Splitting */
.workbench-panes {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(420px, 1fr);
  gap: 8px;
  overflow: hidden;
}

.pane-card {
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
  background: #ffffff;
  border: 1px solid #e2eaf5;
  border-radius: 8px;
  padding: 8px 10px;
}

.pane-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-bottom: 6px;
  border-bottom: 1px solid #f1f5f9;
  flex-wrap: wrap;
}

.pane-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.pane-title-group h3 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 650;
  color: #1e3a5f;
}

.db-dialect {
  font-size: 11px;
  color: #94a3b8;
}

.analysis-pill {
  font-size: 11px;
  color: #64748b;
  padding: 1px 6px;
  border-radius: 4px;
  background: #f1f5f9;
}

.analysis-pill.valid {
  color: #16a34a;
  background: #dcfce7;
}

.analysis-pill.invalid {
  color: #dc2626;
  background: #fee2e2;
}

.pane-header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pane-header-actions .btn-sm,
.pane-header-actions .btn {
  padding: 4px 8px;
  font-size: 11.5px;
  line-height: normal;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.sql-editor-container {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: row;
  gap: 8px;
  position: relative;
  margin-top: 6px;
}

.table-context-active { color: #0052d9; background: #edf3ff; border-color: #b8d1ff; }
.sql-editor-container > :deep(.primary-sql-editor) { min-width: 0; flex: 1 1 0; }
@media (max-width: 1100px) {
  .sql-editor-container:has(#sql-table-context) { flex-direction: column; overflow-y: auto; }
  .sql-editor-container:has(#sql-table-context) > :deep(.table-context-panel) { width: 100%; height: 280px; min-height: 220px; flex: 0 0 280px; }
  .sql-editor-container:has(#sql-table-context) > :deep(.primary-sql-editor) { min-height: 340px; height: 340px !important; flex: 0 0 340px; }
}

.sql-editor-container :deep(.primary-sql-editor) {
  flex: 1;
  height: 100% !important;
  min-height: 140px;
}

/* Docked Bottom Console */
.docked-console {
  flex-shrink: 0;
  background: #ffffff;
  border: 1px solid #e2eaf5;
  border-radius: 8px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  transition: height 0.15s ease;
  box-shadow: 0 -2px 10px rgba(0, 0, 0, 0.03);
}

.docked-console:not(.expanded) {
  height: 38px;
}

.docked-console.expanded {
  height: 320px;
}

.docked-console.expanded.size-large {
  height: 480px;
}

/* Upper Right Card Header Tabs */
.card-tabs-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid #eef2f7;
  padding-bottom: 6px;
  margin-bottom: 6px;
  flex-shrink: 0;
}

.tab-buttons {
  display: inline-flex;
  background: #f1f5f9;
  border-radius: 6px;
  padding: 2px;
  gap: 2px;
}

.card-tab-btn {
  border: 0;
  background: transparent;
  color: #64748b;
  font-size: 12px;
  font-weight: 500;
  padding: 3px 10px;
  border-radius: 5px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  position: relative;
  transition: all 0.15s ease;
}


.test-workbench-trigger-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
  color: #0052d9;
  font-weight: 500;
  transition: all 0.15s ease;
}

.test-workbench-trigger-btn:hover {
  background: #e7f0ff;
  color: #003cab;
}

.test-workbench-trigger-btn.is-pass {
  color: #16a34a;
}

.test-workbench-trigger-btn.is-fail {
  color: #dc2626;
}

.test-workbench-trigger-btn.is-running {
  color: #0284c7;
}

.badge-mini {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 5px;
  border-radius: 4px;
}

.badge-mini.pass {
  background: #dcfce7;
  color: #16a34a;
}

.badge-mini.fail {
  background: #fee2e2;
  color: #dc2626;
}

.card-tab-btn:hover {
  color: #1e293b;
}

.card-tab-btn.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08);
}

.card-tab-content {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

/* Console Layout Segmented */
.console-bar-center {
  display: flex;
  align-items: center;
}

.console-view-segmented {
  display: inline-flex;
  background: #e2e8f0;
  border-radius: 5px;
  padding: 2px;
  gap: 1px;
}

.console-view-segmented button {
  border: 0;
  background: transparent;
  color: #64748b;
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 4px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.console-view-segmented button.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}

/* Workbench Split Layout */
.workbench-layout {
  display: flex;
  height: 100%;
  width: 100%;
  gap: 12px;
}

.workbench-layout .workbench-input-pane {
  flex: 0 0 38%;
  min-width: 320px;
  max-width: 480px;
  border-right: 1px solid #f1f5f9;
  padding-right: 12px;
}

.workbench-layout .workbench-result-pane {
  flex: 1;
  min-width: 0;
}

.workbench-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  height: 100%;
  overflow-y: auto;
}

.console-bar {
  height: 38px;
  min-height: 38px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 10px;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  cursor: pointer;
  user-select: none;
}

.console-bar-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.console-toggle-btn {
  border: 0;
  background: transparent;
  color: #64748b;
  display: grid;
  place-items: center;
  cursor: pointer;
  padding: 2px;
}

.console-ico {
  color: #0052d9;
}

.console-bar-left strong {
  font-size: 12.5px;
  color: #1e3a5f;
}

.console-status-pill {
  display: inline-flex;
  align-items: center;
  font-size: 11px;
}

.status-running {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #0284c7;
}

.status-pass {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #16a34a;
  font-weight: 600;
}

.status-fail {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #dc2626;
  font-weight: 600;
}

.status-stale {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: #d97706;
}

.status-idle {
  color: #94a3b8;
}

.console-rollback-note {
  font-size: 11px;
  color: #94a3b8;
  margin-left: 6px;
}

.console-bar-right {
  display: flex;
  align-items: center;
  gap: 6px;
}

.console-dirty-hint {
  font-size: 11px;
  color: #d97706;
}

.console-size-btn {
  border: 0;
  background: transparent;
  color: #64748b;
  display: grid;
  place-items: center;
  cursor: pointer;
  padding: 3px;
  border-radius: 4px;
}

.console-size-btn:hover {
  background: #e2e8f0;
}

.console-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 8px 12px;
}


/* Validation Modal Dialog */
.validation-modal-shade {
  z-index: 1200;
}

.validation-dialog {
  width: min(480px, 94vw);
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 20px 60px rgba(15, 23, 42, 0.28), 0 0 0 1px rgba(0, 0, 0, 0.06);
  overflow: hidden;
}

.validation-dialog-header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 16px 20px;
  border-bottom: 1px solid #f1f5f9;
  background: #ffffff;
}

.validation-icon-wrap {
  width: 38px;
  height: 38px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.validation-icon-wrap.danger {
  background: #fef2f2;
  color: #dc2626;
  border: 1px solid #fee2e2;
}

.validation-icon-wrap.warning {
  background: #fffbeb;
  color: #d97706;
  border: 1px solid #fef3c7;
}

.validation-title-box {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
  min-width: 0;
}

.validation-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: #0f172a;
}

.validation-sub {
  font-size: 12px;
  color: #64748b;
}

.validation-dialog-body {
  padding: 16px 20px;
  background: #ffffff;
  max-height: 380px;
  overflow-y: auto;
}

.validation-error-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.validation-error-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 9px 12px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  transition: all 0.15s ease;
}

.validation-error-item.clickable {
  cursor: pointer;
}

.validation-error-item.clickable:hover {
  background: #fef2f2;
  border-color: #fca5a5;
  transform: translateY(-1px);
}

.error-item-left {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex: 1;
}

.error-item-index {
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: #fee2e2;
  color: #dc2626;
  font-size: 11px;
  font-weight: 600;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.error-item-text {
  font-size: 13px;
  color: #1e293b;
  font-weight: 500;
  word-break: break-word;
}

.error-item-action {
  flex-shrink: 0;
  gap: 3px;
  display: inline-flex;
  align-items: center;
}

.validation-dialog-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 12px 20px;
  background: #f8fafc;
  border-top: 1px solid #eef2f7;
}

.footer-tip {
  font-size: 11.5px;
  color: #94a3b8;
}

.footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.conflict-notice-block {
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
  color: #475569;
}

/* Error highlight on form fields */
.endpoint-name-input.has-error {
  border-color: #e53e3e !important;
  background-color: #fffaf0 !important;
}

.config-field.has-error input {
  border-color: #e53e3e !important;
  background-color: #fffaf0 !important;
}

.config-field.has-error input:focus {
  box-shadow: 0 0 0 3px rgba(229, 62, 62, 0.15) !important;
}

.config-field.has-error :deep(.ui-select-trigger) {
  border-color: #e53e3e !important;
  background-color: #fffaf0 !important;
}

.sql-workspace.has-error {
  border-color: #feb2b2 !important;
}

.test-err-box {
  margin-bottom: 8px;
  padding: 8px 12px;
  background: #fff8f8;
  border: 1px solid #fed7d7;
  border-left: 3.5px solid #e53e3e;
  border-radius: 6px;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  font-size: 12.5px;
  color: #9b2c2c;
}

.test-err-icon {
  color: #e53e3e;
  margin-top: 1px;
  flex-shrink: 0;
}

.test-err-list {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.test-err-item {
  line-height: 1.4;
}


/* Auxiliary Pages (Publish, Versions, Docs) Styling */
.aux-card {
  background: #ffffff;
  border: 1px solid #e2eaf5;
  border-radius: 9px;
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  box-shadow: 0 1px 3px rgba(15, 39, 68, 0.04);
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

.card-desc {
  font-size: 11.5px;
  color: #64748b;
  display: block;
}

.title-ico {
  color: #64748b;
}

.title-ico.blue {
  color: #0052d9;
}

.title-ico.green {
  color: #16a34a;
}

/* Pipeline Status */
.revision-pipeline {
  display: flex;
  align-items: center;
  gap: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 7px;
  padding: 8px 14px;
}

.pipeline-step {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #475569;
}

.pipeline-step code {
  font-family: ui-monospace, 'SF Mono', monospace;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  padding: 2px 7px;
  border-radius: 4px;
  color: #0052d9;
  font-weight: 600;
  font-size: 11.5px;
}

.pipeline-step code.published-badge {
  background: #f0fdf4;
  border-color: #bbf7d0;
  color: #16a34a;
}

.pipeline-step code.is-stale {
  border-color: #fed7aa;
  color: #d97706;
}

.pipeline-arrow {
  color: #cbd5e1;
  font-size: 13px;
}

.status-alert-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 11.5px;
}

.status-alert-banner.warning {
  background: #fffbeb;
  border: 1px solid #fef3c7;
  color: #b45309;
}

.status-alert-banner.error {
  background: #fef2f2;
  border: 1px solid #fee2e2;
  color: #dc2626;
}

.status-alert-banner.success {
  background: #f0fdf4;
  border: 1px solid #dcfce7;
  color: #16a34a;
}

.aux-card-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.publish-sync-banner .banner-content {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  gap: 12px;
}

.publish-address-section {
  margin-top: 10px;
}

.publish-address-section .field-title {
  display: block;
  font-size: 12px;
  font-weight: 600;
  color: #475569;
  margin-bottom: 5px;
}

.endpoint-urls-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.endpoint-url-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  background: #f8fafc;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  padding: 6px 10px;
  margin-top: 2px;
}

.endpoint-url-text {
  flex: 1;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
  font-size: 12px;
  color: #0f172a;
  word-break: break-all;
  user-select: all;
  letter-spacing: -0.01em;
}

.empty-url-hint {
  font-size: 11.5px;
  color: #94a3b8;
  padding: 6px 0;
}

/* Invocation Grid */
.invoke-body-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
  align-items: stretch;
}

.invoke-input-col,
.invoke-output-col {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.section-subhead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
  min-height: 24px;
}

.section-subhead strong {
  font-size: 13px;
  font-weight: 600;
  color: #1e3a5f;
}

.subhead-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.subhead-title strong {
  font-size: 13px;
  font-weight: 600;
  color: #1e3a5f;
}

.invoke-editor {
  height: 340px !important;
  max-height: 340px !important;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
}

.code-viewport {
  background: #0f172a;
  border: 1px solid #1e293b;
  border-radius: 6px;
  padding: 12px 14px;
  height: 340px;
  max-height: 340px;
  overflow-y: auto;
  overflow-x: auto;
  position: relative;
  box-sizing: border-box;
}

.formatted-json {
  margin: 0;
  font-family: ui-monospace, 'SF Mono', Menlo, Consolas, monospace;
  font-size: 12.5px;
  line-height: 1.6;
  color: #38bdf8;
  white-space: pre;
  word-break: normal;
  tab-size: 2;
}

.invoke-status-badge {
  display: inline-flex;
  align-items: center;
  font-size: 11px;
  font-weight: 500;
  line-height: 1;
  padding: 2px 6px;
  border-radius: 4px;
  border: 1px solid transparent;
}

.invoke-status-badge.pass {
  background: #ecfdf5;
  color: #059669;
  border-color: #a7f3d0;
}

.invoke-status-badge.fail {
  background: #fef2f2;
  color: #dc2626;
  border-color: #fecaca;
}

.btn-copy-res {
  font-size: 11.5px;
  padding: 2px 7px;
}

.audit-time-cell {
  white-space: nowrap;
  font-size: 12px;
  color: #334155 !important;
}

.empty-code-hint {
  margin: 0;
  font-size: 12px;
  color: #64748b;
  padding: 40px 0;
  text-align: center;
}

.real-response-tag {
  font-size: 10.5px;
  color: #4ade80;
  margin-bottom: 6px;
  font-weight: 600;
}

/* Aux Table */
.aux-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
}

.aux-table th {
  background: #f8fafc;
  color: #64748b;
  font-size: 11.5px;
  font-weight: 600;
  text-align: left;
  padding: 7px 10px;
  border-bottom: 1px solid #e2e8f0;
}

.aux-table td {
  padding: 7px 10px;
  border-bottom: 1px solid #f1f5f9;
  vertical-align: middle;
}

.path-mono {
  font-family: ui-monospace, monospace;
  font-size: 11.5px;
  color: #334155;
  margin-left: 6px;
}

.path-val {
  font-family: ui-monospace, monospace;
  font-size: 11px;
  color: #0284c7;
  background: #f0f9ff;
  border: 1px solid #bae6fd;
  border-radius: 3px;
  padding: 1px 4px;
}

.log-status-pill {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
}

.log-status-pill.pass {
  background: #dcfce7;
  color: #16a34a;
}

.log-status-pill.fail {
  background: #fee2e2;
  color: #dc2626;
}

.log-details summary {
  cursor: pointer;
  font-size: 11px;
  color: #0052d9;
}

.log-json {
  margin: 6px 0 0;
  font-size: 11px;
  background: #f8fafc;
  padding: 6px;
  border-radius: 4px;
  border: 1px solid #e2e8f0;
}

/* Versions */
.revision-code {
  font-family: ui-monospace, monospace;
  font-size: 11px;
  background: #f1f5f9;
  padding: 2px 5px;
  border-radius: 3px;
  color: #0052d9;
}

.badge-tag {
  font-size: 10.5px;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: 4px;
}

.badge-tag.published {
  background: #dcfce7;
  color: #16a34a;
}

.badge-tag.draft {
  background: #e7f0ff;
  color: #0052d9;
}

.badge-tag.history {
  background: #f1f5f9;
  color: #64748b;
}

.sql-preview-snippet {
  font-family: ui-monospace, monospace;
  font-size: 11px;
  color: #475569;
  display: block;
  max-width: 480px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.action-cell {
  text-align: right;
  white-space: nowrap;
}

.btn-rollback {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 3px 9px;
  font-size: 11.5px;
  font-weight: 500;
  color: #0052d9;
  background: #f0f6ff;
  border: 1px solid #cce0ff;
  border-radius: 5px;
  cursor: pointer;
  white-space: nowrap;
  line-height: normal;
  transition: all 0.15s ease;
}

.btn-rollback:hover:not(:disabled) {
  background: #0052d9;
  color: #ffffff;
  border-color: #0052d9;
  box-shadow: 0 1px 4px rgba(0, 82, 217, 0.2);
}

.btn-rollback:active:not(:disabled) {
  background: #003cab;
  border-color: #003cab;
}

.btn-rollback:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.current-draft-label {
  font-size: 11.5px;
  color: #94a3b8;
  display: inline-block;
  padding: 3px 6px;
}

/* Docs View */
.doc-switch-group {
  display: flex;
  align-items: center;
}

.doc-switch-group .segmented {
  display: inline-flex;
  background: #f1f5fa;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 2px;
  gap: 2px;
}

.doc-switch-group .segmented button {
  border: 0;
  background: transparent;
  color: #64748b;
  font-size: 11.5px;
  padding: 3px 10px;
  border-radius: 4px;
  cursor: pointer;
  line-height: 1.4;
  font-weight: 500;
  transition: all 0.15s ease;
  white-space: nowrap;
}

.doc-switch-group .segmented button:hover {
  color: #1e293b;
}

.doc-switch-group .segmented button.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}

.doc-overview-bar {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.doc-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.doc-path {
  font-family: ui-monospace, monospace;
  font-size: 14px;
  font-weight: 600;
  color: #0f172a;
}

.doc-name {
  font-size: 13px;
  color: #64748b;
  margin-left: 6px;
}

.doc-sub-pills {
  display: flex;
  gap: 6px;
}

.doc-pill {
  font-size: 11px;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  padding: 2px 7px;
  border-radius: 4px;
  color: #475569;
}

.doc-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid #f1f5f9;
}

.doc-section .code-viewport {
  height: auto;
  min-height: 60px;
  max-height: 360px;
}

.doc-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.doc-section-head h3 {
  margin: 0;
  font-size: 13px;
  font-weight: 650;
  color: #1e3a5f;
}

.doc-count {
  font-size: 11px;
  color: #94a3b8;
}

.type-badge {
  font-size: 10.5px;
  background: #e7f0ff;
  color: #0052d9;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: ui-monospace, monospace;
}

.flag-badge {
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 3px;
}

.flag-badge.required {
  background: #fee2e2;
  color: #dc2626;
  font-weight: 600;
}

.flag-badge.optional {
  background: #f1f5f9;
  color: #64748b;
}

.res-codes-summary {
  display: flex;
  gap: 8px;
}

.code-pill {
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 4px;
  font-weight: 500;
}

.code-pill.pass {
  background: #dcfce7;
  color: #16a34a;
}

.code-pill.fail {
  background: #fee2e2;
  color: #dc2626;
}

.template-source-details {
  margin-top: 8px;
}

.template-source-details summary {
  cursor: pointer;
  font-size: 11.5px;
  color: #0052d9;
}

/* Auxiliary Pages Main (publish / versions / docs) */
.aux-page-main {
  flex: 1;
  overflow: auto;
  padding: 16px 20px 24px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  max-width: 1600px;
  width: 100%;
  margin: 0 auto;
  box-sizing: border-box;
}


/* Test Workbench Modal Dialog */
.test-workbench-shade {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.55);
  backdrop-filter: blur(4px);
  z-index: 1000;
  display: grid;
  place-items: center;
}

.test-workbench-dialog {
  width: min(1360px, 95vw);
  height: min(840px, 90vh);
  background: #ffffff;
  border-radius: 10px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  box-shadow: 0 24px 50px rgba(0, 0, 0, 0.25);
  transition: all 0.2s ease;
}

.test-workbench-dialog.is-fullscreen {
  width: 100vw;
  height: 100vh;
  max-width: 100vw;
  max-height: 100vh;
  border-radius: 0;
}

.workbench-modal-header {
  height: 48px;
  min-height: 48px;
  padding: 0 16px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  gap: 12px;
  flex-shrink: 0;
}

.modal-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
}

.modal-title-wrap h3 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 650;
  color: #1e3a5f;
}

.rollback-badge {
  font-size: 11px;
  color: #94a3b8;
  background: #f1f5f9;
  padding: 2px 7px;
  border-radius: 4px;
}

.modal-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.btn-publish-nav {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  background: #059669;
  color: #ffffff;
  font-weight: 600;
  border-radius: 6px;
  padding: 0 10px;
  height: 28px;
  font-size: 12px;
  box-shadow: 0 1px 2px rgba(5, 150, 105, 0.2);
  transition: all 0.15s ease;
  border: 1px solid #059669;
  cursor: pointer;
}

.btn-publish-nav:hover {
  background: #047857;
  border-color: #047857;
}

.dialog-tool-btn {
  border: 0;
  background: transparent;
  color: #64748b;
  display: grid;
  place-items: center;
  cursor: pointer;
  padding: 5px;
  border-radius: 4px;
}

.dialog-tool-btn:hover {
  background: #e2e8f0;
  color: #1e293b;
}

.workbench-modal-body {
  flex: 1;
  min-height: 0;
  padding: 12px 16px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

/* Enhanced Bottom Status Bar */
.bottom-bar-left {
  display: flex;
  align-items: center;
  gap: 10px;
}

.status-bar-pill-btn {
  border: 1px solid #e2e8f0;
  background: #f8fafc;
  color: #334155;
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 5px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  transition: all 0.15s ease;
}

.status-bar-pill-btn:hover {
  background: #e7f0ff;
  border-color: #93c5fd;
  color: #0052d9;
}

.status-bar-pill-btn.pass {
  color: #16a34a;
  border-color: #bbf7d0;
  background: #f0fdf4;
}

.status-bar-pill-btn.fail {
  color: #dc2626;
  border-color: #fecaca;
  background: #fef2f2;
}

.status-bar-pill-btn.running {
  color: #0284c7;
  border-color: #bae6fd;
  background: #f0f9ff;
}

.status-title {
  font-weight: 600;
}

.status-summary {
  font-size: 11px;
}

.dirty-badge {
  font-size: 11px;
  color: #d97706;
}

.bottom-bar-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.run-quick-btn {
  font-size: 11px;
  padding: 2px 7px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.session-id {
  font-size: 11px;
  color: #94a3b8;
}

.workbench-bottom-bar {
  height: 24px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 12px;
  font-size: 11px;
  color: #94a3b8;
  border-top: 1px solid #eef2f7;
  background: #ffffff;
  flex-shrink: 0;
}

.delete-link {
  border: 0;
  background: transparent;
  color: #ef4444;
  font-size: 11px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

/* Responsive adjustments */
@media (max-width: 1024px) {
  .workbench-panes {
    grid-template-columns: 1fr;
    overflow-y: auto;
  }
  .config-row-main {
    grid-template-columns: 1fr 110px;
  }
}

/* Diagnostics */
.diagnostics {
  margin: 6px 0 0;
  padding: 0;
  list-style: none;
  max-height: 90px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.diagnostics li button {
  width: 100%;
  text-align: left;
  border: 1px solid #fed7aa;
  background: #fff7ed;
  color: #c2410c;
  border-radius: 4px;
  padding: 3px 8px;
  font-size: 11px;
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  transition: all 0.15s;
}

.diagnostics li button:hover:not(:disabled) {
  background: #ffedd5;
}

/* Statement Summary Dropdown */
.statement-summary {
  margin-top: 6px;
  background: #f8fafc;
  border: 1px solid #e2eaf5;
  border-radius: 6px;
  font-size: 11.5px;
  color: #475569;
  overflow: hidden;
}

.statement-summary summary {
  padding: 5px 8px;
  font-size: 11.5px;
  font-weight: 500;
  color: #475569;
  cursor: pointer;
  user-select: none;
  display: flex;
  align-items: center;
  gap: 6px;
  list-style: none;
  transition: all 0.15s;
}

.statement-summary summary::-webkit-details-marker {
  display: none;
}

.statement-summary summary:hover {
  background: #edf2f9;
  color: #1e3a5f;
}

.statement-summary[open] summary {
  border-bottom: 1px solid #e2eaf5;
  color: #0052d9;
}

.summary-arrow {
  color: #94a3b8;
  transition: transform 0.2s ease;
  flex-shrink: 0;
}

.statement-summary[open] .summary-arrow {
  transform: rotate(90deg);
  color: #0052d9;
}

.statement-items {
  padding: 6px 10px;
  max-height: 120px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
  background: #ffffff;
}

.statement-item {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11px;
  line-height: 1.5;
}

.stmt-tag {
  font-weight: 600;
  color: #334155;
  white-space: nowrap;
}

.stmt-kind {
  font-size: 10px;
  padding: 1px 5px;
  border-radius: 3px;
  white-space: nowrap;
}

.stmt-kind.read {
  background: #e0f2fe;
  color: #0369a1;
}

.stmt-kind.write {
  background: #fef3c7;
  color: #b45309;
}

.stmt-cols {
  color: #64748b;
  font-size: 11px;
}

.stmt-cols code {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  background: #f1f5f9;
  padding: 1px 4px;
  border-radius: 3px;
  font-size: 10.5px;
}


/* Modal Dialogs */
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

.modal-dialog {
  background: #ffffff;
  border-radius: 10px;
  box-shadow: 0 20px 60px rgba(15, 30, 60, 0.2), 0 0 0 1px rgba(0, 0, 0, 0.05);
  display: flex;
  flex-direction: column;
  max-height: 90vh;
  overflow: hidden;
  animation: modalIn 0.15s ease-out;
}

@keyframes modalIn {
  from { opacity: 0; transform: scale(0.97) translateY(-6px); }
  to { opacity: 1; transform: scale(1) translateY(0); }
}

.response-dialog {
  width: min(620px, 94vw);
}

.limits-dialog {
  width: min(500px, 94vw);
}

.help-dialog {
  width: min(560px, 94vw);
}

.dialog-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  border-bottom: 1px solid #eef2f7;
  background: #fcfdfe;
}

.dialog-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dialog-title-group h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
  color: #1e3a5f;
}

.dialog-desc {
  margin: 2px 0 0;
  font-size: 11.5px;
  color: #64748b;
}

.dialog-ico {
  color: #0052d9;
}

.dialog-close-btn {
  border: 0;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 4px;
  border-radius: 4px;
  display: grid;
  place-items: center;
}

.dialog-close-btn:hover {
  background: #f1f5f9;
  color: #334155;
}

.dialog-body {
  padding: 16px 18px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 18px;
  border-top: 1px solid #eef2f7;
  background: #fcfdfe;
}

.form-grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.form-grid-3 {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr;
  gap: 10px;
}

.form-grid-4 {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
}

.form-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.form-field span {
  font-size: 11.5px;
  color: #64748b;
  font-weight: 500;
}

.form-field input,
.form-field select {
  padding: 6px 8px;
  font-size: 12px;
  border: 1px solid #dbe2ec;
  border-radius: 5px;
  background: #ffffff;
}

.form-section-title {
  font-size: 12px;
  font-weight: 600;
  color: #1e3a5f;
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 4px;
}

.form-section-title .tip {
  font-size: 11px;
  color: #64748b;
  font-weight: 400;
}

.template-textarea {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  line-height: 1.6;
  padding: 8px 10px;
  border: 1px solid #dbe2ec;
  border-radius: 6px;
  width: 100%;
  resize: vertical;
}

.preview-hint {
  font-size: 11.5px;
  color: #94a3b8;
}

.dot-indicator {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: #0052d9;
  display: inline-block;
  margin-left: 2px;
}

.btn-has-val {
  color: #0052d9 !important;
  border-color: #bfdbfe !important;
  background: #eff6ff !important;
}

.rule-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.8;
  color: #475569;
}


/* Confirm Modal Dialog */
.confirm-modal-shade {
  z-index: 1200;
}

.confirm-dialog {
  width: min(440px, 92vw);
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 20px 60px rgba(15, 23, 42, 0.28), 0 0 0 1px rgba(0, 0, 0, 0.06);
  overflow: hidden;
}

.confirm-dialog-header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 16px 20px;
  border-bottom: 1px solid #f1f5f9;
  background: #ffffff;
}

.confirm-icon-wrap {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.confirm-icon-wrap.danger {
  background: #fef2f2;
  color: #dc2626;
  border: 1px solid #fee2e2;
}

.confirm-icon-wrap.warning {
  background: #fffbeb;
  color: #d97706;
  border: 1px solid #fef3c7;
}

.confirm-title-box {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1;
}

.confirm-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: #0f172a;
}

.confirm-sub {
  font-size: 11.5px;
  color: #64748b;
}

.confirm-dialog-body {
  padding: 18px 20px;
  background: #ffffff;
}

.confirm-dialog-text {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.6;
  color: #334155;
  word-break: break-word;
}

.confirm-dialog-footer {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 10px;
  padding: 12px 20px;
  background: #f8fafc;
  border-top: 1px solid #eef2f7;
}

.btn-update-params {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  transition: all 0.2s ease;
}

.btn-update-params.is-highlight {
  border-color: #2563eb !important;
  color: #1d4ed8 !important;
  background-color: #eff6ff !important;
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.12);
}

.param-count-badge {
  display: inline-block;
  padding: 0 4px;
  border-radius: 8px;
  background: #dbeafe;
  color: #1e40af;
  font-size: 10px;
  font-weight: 600;
  line-height: 14px;
}

.auto-sync-toggle {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: #64748b;
  cursor: pointer;
  user-select: none;
  padding: 3px 6px;
  line-height: normal;
}

.auto-sync-toggle input[type="checkbox"] {
  cursor: pointer;
  margin: 0;
}

.auto-sync-toggle:hover {
  color: #1e293b;
}

.spin {
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.btn-check-sql {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.analysis-pill-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 12px;
  font-size: 11px;
  font-weight: 500;
  border: 1px solid #cbd5e1;
  background: #f1f5f9;
  color: #475569;
  cursor: pointer;
  transition: all 0.15s;
}

.analysis-pill-btn:hover:not(:disabled) {
  background: #e2e8f0;
  border-color: #94a3b8;
}

.analysis-pill-btn.valid {
  background: #ecfdf5;
  border-color: #a7f3d0;
  color: #065f46;
}

.analysis-pill-btn.invalid {
  background: #fef2f2;
  border-color: #fecaca;
  color: #991b1b;
}

.analysis-pill-btn.busy {
  background: #eff6ff;
  border-color: #bfdbfe;
  color: #1e40af;
}

.analysis-pill-btn.untested {
  background: #f8fafc;
  border-color: #e2e8f0;
  color: #64748b;
}

.analysis-pill-btn:disabled {
  opacity: 0.6;
  cursor: default;
}

</style>

<style scoped>
.execution-choice {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 16px;
  background: #ffffff;
  border-bottom: 1px solid #e6edf5;
  flex-wrap: wrap;
  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "SF Pro Display", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
}
.execution-label {
  font-size: 12.5px;
  font-weight: 600;
  color: #334155;
  letter-spacing: 0.2px;
  white-space: nowrap;
  user-select: none;
  font-family: inherit;
}
.execution-btn-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.execution-choice .btn-sm {
  padding: 4px 12px;
  font-size: 12px;
  font-weight: 500;
  border-radius: 6px;
  transition: all 0.15s ease;
}
.execution-divider {
  width: 1px;
  height: 14px;
  background: #e2e8f0;
  flex-shrink: 0;
}
.execution-hint {
  color: #64748b;
  font-size: 12px;
  line-height: 1.4;
  font-family: inherit;
}
.groovy-workspace { padding: 12px; display: flex; flex-direction: column; min-height: 480px; }
.groovy-workspace :deep(.response-config-panel) { flex: 1; }
</style>
