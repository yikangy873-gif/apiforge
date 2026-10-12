<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import * as api from '../api/client'
import { ApiError } from '../api/client'
import CodeEditor from '../components/CodeEditor.vue'
import ParameterPanel from '../components/editor/ParameterPanel.vue'
import WorkflowPanel from '../components/editor/WorkflowPanel.vue'
import ResponseMappingPanel from '../components/editor/ResponseMappingPanel.vue'
import JsonConfigEditor from '../components/editor/JsonConfigEditor.vue'
import { convertScript, flowErrors, requestInputStamp } from '../flowConfig'
import ResultPanel from '../components/editor/ResultPanel.vue'
import { paramNameError, validatePayload, paramTypeLabel, paramContractErrors, queryPayloadErrors } from '../json/params'
import { scriptParams } from '../sql/analyze'
import { statementStartLine } from '../editorText'
import { endpointStamp, executionStamp } from '../stamp'
import { publishedSnapshot, editorPrimaryAction, captureInvocation, invocationIsCurrent, confirmInvocation } from '../publishedState'
import { contractPayload, requestExample, responseStructureExample, usableResponsePreview, type PublishedContract } from '../publishedContract'
import { reconcileSqlParams, resultIsCurrent, savedTestIsCurrent, saveThenTest, testRequest } from '../workflow'
import { DEFAULT_RESULT_CODES, cellText, copyText, formatCallAddress, invokeRequestPath, normalizeEndpointCall,
  responseTemplateError, shortId, type NormalizedEndpointCall } from '../open/call'
import type { App, Datasource, Endpoint, EndpointInput, RevisionSummary, ScriptTestResult, SqlAnalysis, SqlAsset } from '../types'
const route = useRoute()
const router = useRouter()
const app = ref<App | null>(null)
const sources = ref<Datasource[]>([])
const endpoint = ref<Endpoint | null>(null)
const loading = ref(true)
const loadError = ref('')
const section = ref<'work' | 'publish' | 'versions' | 'docs'>('work')
const form = ref<EndpointInput>(blank())
const savedStamp = ref(endpointStamp(form.value))
const savedExecutionStamp = ref(executionStamp(form.value))
const testBody = ref('{}')
const testHeaders = ref<Record<string,string>>({})
const testQuery = ref<Record<string,unknown>>({})
const queryProblem=ref('')
const flowProblems = ref<string[]>([])
const mappingProblem = ref('')
const headerProblem = ref('')
const assets = ref<SqlAsset[]>([])
const assetError = ref('')
const promoteIndex=ref<number|null>(null),promoteCode=ref(''),promoteName=ref('')
function choosePromotion(index:number){promoteIndex.value=index;promoteCode.value=form.value.workflow?.steps[index]?.name??'';promoteName.value=promoteCode.value}
async function promoteStep(){
 const index=promoteIndex.value,step=index===null?null:form.value.workflow?.steps[index];if(index===null||!step||!app.value||busy.value)return
 const token=session;busy.value='save';errors.value=[]
 try {const asset=await api.createSqlAsset(app.value.id,{code:promoteCode.value,name:promoteName.value,datasourceId:form.value.datasourceId??'',sql:step.sql??'',params:step.params??[]});if(token!==session)return;form.value.workflow!.steps[index]={...step,sqlAssetCode:asset.code,sqlRevision:asset.latestRevision};promoteIndex.value=null;await refreshAssets();notice.value='SQL 已存入库，接口草稿已改为固定版本引用，请保存并重新测试。'}catch(e){if(token===session)errors.value=[capture(e)]}finally{if(token===session)busy.value=''}
}
async function refreshAssets() { const token=session;try { const list=await api.listSqlAssets(String(route.params.appId));if(token===session){assets.value=list;assetError.value=''} } catch(e) {if(token===session)assetError.value=capture(e)} }
async function enableWorkflow() {
  if (form.value.mode==='workflow') return
  if (form.value.responseShape==='object' && !await confirmAction('流程单对象输出要求最多一行；超过一行将回滚。转换后请检查映射并重新测试。继续转换？')) return
  try {form.value=convertScript(form.value); paramDraftErrors.value=[]; await refreshAssets()} catch(e) {errors.value=[capture(e)]}
}
const errors = ref<string[]>([])
const testErrors = ref<string[]>([])
const notice = ref('')
const conflict = ref(false)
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
const configOpen = ref(false)
const sqlHelpOpen = ref(false)
const docMode = ref<'draft' | 'published'>('draft')
const responseOpen = ref(false)
const editor = ref<InstanceType<typeof CodeEditor> | null>(null)
const parameterPanel = ref<InstanceType<typeof ParameterPanel> | null>(null)
const confirmMessage = ref('')
let confirmResolve: ((accepted: boolean) => void) | null = null
function confirmAction(message: string): Promise<boolean> {
  confirmResolve?.(false)
  confirmMessage.value = message
  return new Promise(resolve => { confirmResolve = resolve })
}
function answerConfirm(accepted: boolean) {
  confirmMessage.value = ''
  const resolve = confirmResolve; confirmResolve = null; resolve?.(accepted)
}
function diagnosticParameter(d: SqlAnalysis['diagnostics'][number]): string | undefined {
  if (d.field && form.value.params.some(p => p.name === d.field)) return d.field
  return form.value.params.find(p => /^[A-Za-z_][A-Za-z0-9_]*$/.test(p.name) && new RegExp(`(^|[^A-Za-z0-9_])${p.name}([^A-Za-z0-9_]|$)`).test(d.message))?.name
}
function locateDiagnostic(d: SqlAnalysis['diagnostics'][number]) {
  const param = diagnosticParameter(d)
  if (param) parameterPanel.value?.focusParam(param)
  else if (d.range) editor.value?.jumpToLine(d.range.startLine)
  else if (d.statementIndex) editor.value?.jumpToLine(statementStartLine(form.value.sql, d.statementIndex))
}
const publishedAddress = ref('')
const publishedContract = ref<PublishedContract | null>(null)
const invokeBody = ref('{}')
const invokeHeaders=ref<Record<string,string>>({}),invokeQuery=ref<Record<string,unknown>>({})
const invokeInputProblem=ref(''),invokeQueryProblem=ref('')
const invokeBusy = ref(false)
const invokeText = ref<string | null>(null)
const invokeStatus = ref<number | null>(null)
const invokeRevisionId = ref('')
const calls = ref<NormalizedEndpointCall[]>([])
const callsReason = ref('')
const callsBusy = ref(false)
const revisions = ref<RevisionSummary[]>([])
const revisionsBusy = ref(false)
const versionsError = ref('')
const copyHint = ref('')
let session = 0
let testSequence = 0
let analyzeSequence = 0
let analyzeTimer: ReturnType<typeof setTimeout> | undefined
let skipLoadPath = ''
const stamp = computed(() => endpointStamp(form.value))
const dirty = computed(() => stamp.value !== savedStamp.value || (form.value.mode==='workflow' && (flowProblems.value.length>0 || !!mappingProblem.value)))
const binds = computed(() => scriptParams(form.value.sql))
const currentPayloadStamp = computed(() => requestInputStamp(testBody.value,form.value.mode==='workflow'?testHeaders.value:undefined,form.value.mode==='workflow'&&form.value.method==='POST'?testQuery.value:undefined))
const expired = computed(() => !!result.value && (resultHistorical.value ? dirty.value || endpoint.value?.testedRevisionId !== endpoint.value?.revisionId : dirty.value || !!headerProblem.value || (form.value.method==='POST' && !!queryProblem.value) || resultStamp.value !== stamp.value || resultPayload.value !== currentPayloadStamp.value))
const testedSaved = computed(() => !dirty.value && !expired.value && savedTestIsCurrent(endpoint.value))
const sqlChanged = computed(() => executionStamp(form.value) !== savedExecutionStamp.value)
const connected = computed(() => sources.value.filter(s => s.status === 'connected' || s.id === form.value.datasourceId))
const diagnostics = computed(() => (analysis.value?.diagnostics ?? []).filter(d => d.range).map(d => ({
  startLine: d.range!.startLine, endLine: d.range!.endLine, message: d.message,
  severity: d.severity === 'error' ? 'error' as const : 'warning' as const,
})))
const analyzeLabel = computed(() => !form.value.sql.trim() ? '输入 SQL，使用 :参数名 绑定请求字段' : analysisBusy.value ? '检查中…' : analysisError.value || (analysis.value?.status === 'valid' ? `检查通过 · ${analysis.value.statements.length} 句 · ${binds.value.length} 个参数` : analysis.value?.status === 'invalid' ? 'SQL 需要修正' : '尚未校验'))
const primaryAction = computed(() => editorPrimaryAction(!!endpoint.value, dirty.value, testedSaved.value))
const primaryLabel = computed(() => busy.value === 'publish' ? '发布中…' : busy.value === 'save-test' ? '保存并测试中…' : busy.value === 'test' ? '测试中…' : primaryAction.value === 'publish' ? '发布' : primaryAction.value === 'test' ? '重新测试' : '保存并测试')
const draftContract = computed<PublishedContract>(() => ({ ...form.value, revisionId: endpoint.value?.revisionId ?? '', contentType: 'application/json' }))
const docContract = computed(() => docMode.value === 'published' ? publishedContract.value : draftContract.value)
const docRequest = computed(() => {
  if (!docContract.value) return ''
  return requestExample({ ...docContract.value, path: docMode.value === 'published' && publishedAddress.value ? invokeRequestPath(publishedAddress.value) : docContract.value.path || '/' })
})
const docRealResponse = computed(() => {
  if (docMode.value === 'draft' && (dirty.value || expired.value)) return null
  return usableResponsePreview(result.value, { historical: resultHistorical.value, draft: resultDraft.value, revisionId: docContract.value?.revisionId })
})
const publishedRequest = computed(() => publishedContract.value ? requestExample({ ...publishedContract.value, path: invokeRequestPath(publishedAddress.value) }) : '')
function runPrimaryAction() { return primaryAction.value === 'publish' ? publish() : primaryTest() }
function showPublishedDocs() { docMode.value = 'published'; section.value = 'docs' }
function blank(): EndpointInput {
  return { mode:'script', name: '', path: '', method: 'POST', datasourceId: null, jsonExample: '', params: [], sql: '', timeoutSec: 5, maxReturnRows: 1000, maxAffectedRows: 1, responseEncoding: 'legacy', responseShape: 'rows', responseTemplate: '', ...DEFAULT_RESULT_CODES }
}
function configOf(ep: Endpoint): EndpointInput {
  return { mode:ep.mode??'script', workflow:ep.workflow?JSON.parse(JSON.stringify(ep.workflow)):undefined, responseMapping:ep.responseMapping===undefined?undefined:JSON.parse(JSON.stringify(ep.responseMapping)), name: ep.name, path: ep.path, method: ep.method, datasourceId: ep.datasourceId, jsonExample: ep.jsonExample || '',
    params: ep.params.map(p => ({ ...p })), sql: ep.sql, timeoutSec: ep.timeoutSec, maxReturnRows: ep.maxReturnRows, maxAffectedRows: ep.maxAffectedRows,
    responseEncoding: ep.responseEncoding ?? 'legacy', responseShape: ep.responseShape ?? 'rows', responseTemplate: ep.responseTemplate ?? '',
    successCode: ep.successCode ?? DEFAULT_RESULT_CODES.successCode, successMessage: ep.successMessage ?? DEFAULT_RESULT_CODES.successMessage,
    failureCode: ep.failureCode ?? DEFAULT_RESULT_CODES.failureCode, failureMessage: ep.failureMessage ?? DEFAULT_RESULT_CODES.failureMessage }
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
    publishedAddress.value = formatCallAddress(ep.callUrl ?? null, app.value?.code ?? '', contract.path, contract.method)
    if (resetInput || previousRevision !== contract.revisionId) {
      invokeBody.value = JSON.stringify(contractPayload(contract), null, 2)
      invokeText.value = null; invokeStatus.value = null; invokeRevisionId.value = ''
    }
  } else {
    publishedAddress.value = ''
    invokeBody.value = '{}'
    invokeText.value = null; invokeStatus.value = null; invokeRevisionId.value = ''
  }
}
function fill(ep: Endpoint) {
  panelGeneration.value++
  flowProblems.value=[]; mappingProblem.value=''; headerProblem.value='';queryProblem.value='';invokeQueryProblem.value='';invokeInputProblem.value=''
  endpoint.value = ep
  const saved = configOf(ep)
  savedStamp.value = endpointStamp(saved)
  savedExecutionStamp.value = executionStamp(saved)
  form.value = saved
  testBody.value = ep.jsonExample?.trim() || '{}'
  result.value = ep.lastTest
  resultHistorical.value = !!ep.lastTest
  resultStamp.value = ep.testedRevisionId === ep.revisionId ? savedStamp.value : ''
  resultPayload.value = currentPayloadStamp.value
  resultDraft.value = false
  errors.value = []; testErrors.value = []; paramDraftErrors.value = []; conflict.value = false
  setPublished(ep, true)
}
async function load() {
  const token = ++session
  testSequence++
  queryProblem.value='';headerProblem.value='';mappingProblem.value='';flowProblems.value=[];invokeQueryProblem.value='';invokeInputProblem.value='';promoteIndex.value=null
  invokeBusy.value = false
  busy.value = ''; loading.value = true; loadError.value = ''; notice.value = ''; result.value = null
  try {
    const appId = String(route.params.appId)
    const [a, s] = await Promise.all([api.getApp(appId), api.listDatasources()])
    if (token !== session) return
    app.value = a; sources.value = s
    void refreshAssets()
    if (route.name === 'endpoint-new') {
      panelGeneration.value++
      endpoint.value = null; form.value = blank(); savedStamp.value = endpointStamp(form.value); savedExecutionStamp.value = executionStamp(form.value)
      testBody.value = '{}'; errors.value = []; testErrors.value = []; conflict.value = false; publishedAddress.value = ''; publishedContract.value = null; invokeBody.value = '{}'
    } else {
      const ep = await api.getEndpoint(appId, String(route.params.endpointId))
      if (token !== session) return
      fill(ep)
    }
    invokeText.value = null; invokeStatus.value = null; invokeRevisionId.value = ''; calls.value = []; revisions.value = []; section.value = 'work'
  } catch (e) { if (token === session) loadError.value = capture(e) }
  finally { if (token === session) loading.value = false }
}
watch(() => route.fullPath, () => {
  if (route.path === skipLoadPath) { skipLoadPath = ''; return }
  void load()
})
watch(() => form.value.sql, (value, previous) => {
  if (form.value.mode==='workflow') return
  let protectedNames = form.value.params.map(p => p.name)
  try { const body = JSON.parse(testBody.value || '{}'); if (body && typeof body === 'object' && !Array.isArray(body)) protectedNames = Object.keys(body) } catch { /* Preserve all when input is unfinished. */ }
  form.value.params = reconcileSqlParams(form.value.params, value, previous, protectedNames)
}, { flush: 'sync' })
watch(() => [form.value.sql, form.value.method, JSON.stringify(form.value.params)] as const, ([sql, method]) => {
  const token = ++analyzeSequence
  if (analyzeTimer) clearTimeout(analyzeTimer)
  analysis.value = null; analysisError.value = ''; analysisBusy.value = false
  if (form.value.mode==='workflow' || !sql.trim()) return
  analysisBusy.value = true
  analyzeTimer = setTimeout(async () => {
    try { const answer = await api.analyzeSql(sql, method, form.value.params); if (token === analyzeSequence) analysis.value = answer }
    catch { if (token === analyzeSequence) analysisError.value = '静态检查不可用；保存和测试仍由服务端校验' }
    finally { if (token === analyzeSequence) analysisBusy.value = false }
  }, 350)
})
function configErrors(input: EndpointInput, forSave: boolean): string[] {
  const list = input.mode==='workflow' ? [...flowErrors(input.workflow),...flowProblems.value,...[mappingProblem.value,headerProblem.value,input.method==='POST'?queryProblem.value:''].filter(Boolean)] : [...paramNameError(input.params), ...paramContractErrors(input.params, input.method), ...paramDraftErrors.value]
  if (forSave && !input.name.trim()) list.push('填写接口名称')
  if (forSave && !input.path.startsWith('/')) list.push('调用路径须以 / 开头')
  if (input.mode!=='workflow' && !input.sql.trim()) list.push('填写 SQL')
  if (!input.datasourceId) list.push('选择数据源')
  for (const p of input.mode==='workflow'?[]:input.params) if (p.typeConfirmed === false) list.push(`确认参数 ${p.name} 的类型`)
  for (const [key, label] of [['timeoutSec','超时秒数'],['maxReturnRows','每句最多返回行数'],['maxAffectedRows','每句最多写入行数']] as const) {
    if (!Number.isInteger(input[key]) || input[key] < 1) list.push(`${label}须为正整数`)
  }
  const templateError = responseTemplateError(input.responseTemplate ?? '')
  if (input.mode!=='workflow' && templateError) list.push(templateError)
  return list
}
function payloadFor(input: EndpointInput): unknown | undefined {
  if(input.mode==='workflow') { try { const value=JSON.parse(testBody.value||'{}'); if(!value||typeof value!=='object'||Array.isArray(value))throw new Error();testErrors.value=[];return value } catch {testErrors.value=['测试请求须为 JSON 对象'];return undefined} }
  const list = validatePayload(testBody.value, input.params, input.method)
  testErrors.value = list
  if (list.length) return undefined
  return JSON.parse(testBody.value.trim() || '{}')
}
async function persist(input: EndpointInput, token: number): Promise<Endpoint | null> {
  errors.value = configErrors(input, true)
  if (errors.value.length || !app.value || conflict.value) return null
  const appId = app.value.id
  const existingId = endpoint.value?.id
  const sentStamp = endpointStamp(input)
  const body = { ...input, ...(existingId ? { rowVersion: endpoint.value?.rowVersion } : {}) }
  try {
    const ep = existingId ? await api.updateEndpoint(appId, existingId, body) : await api.createEndpoint(appId, body)
    if (token !== session) return null
    endpoint.value = ep
    const saved = configOf(ep)
    savedStamp.value = endpointStamp(saved); savedExecutionStamp.value = executionStamp(saved)
    if (stamp.value === sentStamp) form.value = saved
    setPublished(ep)
    conflict.value = false
    notice.value = dirty.value ? '已保存发送时的配置，后续修改仍未保存。' : '草稿已保存'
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
      const serverVersion = api.readServerRowVersion(e.data)
      errors.value = [`服务端配置已更新${serverVersion !== null ? `（版本 ${serverVersion}）` : ''}。本地输入已保留，可先复制内容，再重新加载。`]
    }
    return null
  }
}
async function save() {
  if (busy.value) return
  const token = session; busy.value = 'save'; notice.value = ''
  try { await persist(snapshot(), token) } finally { if (token === session) busy.value = '' }
}
async function execute(ep: Endpoint, input: EndpointInput, payload: unknown, token: number) {
  if (!app.value || token !== session) return
  const seq = ++testSequence
  const sentStamp = endpointStamp(input)
  const sentRevision = ep.revisionId ?? null
  const draft = sentStamp !== savedStamp.value
  const sentHeaders=input.mode==='workflow'?JSON.parse(JSON.stringify(testHeaders.value)):undefined
  const sentQuery=input.mode==='workflow'&&input.method==='POST'?JSON.parse(JSON.stringify(testQuery.value)):undefined
  const payloadText = requestInputStamp(payload,sentHeaders,sentQuery)
  const response = await api.testScript(app.value.id, ep.id, { ...testRequest(input, payload), headers:sentHeaders, query:sentQuery, draft, revisionId: sentRevision ?? undefined })
  if (token !== session || seq !== testSequence || endpoint.value?.id !== ep.id) return
  resultHistorical.value = false
  result.value = response; resultStamp.value = sentStamp; resultPayload.value = payloadText; resultDraft.value = draft
  if (!response.unreachable) {
    if (response.requestId) lastRequestId.value = response.requestId
    if (!draft && resultIsCurrent(sentStamp, stamp.value, savedStamp.value, sentRevision, endpoint.value.revisionId ?? null)) {
      // Metadata refresh is read-only; never replace edits or synthesize revision proof from outcome.
      try {
        const fresh = await api.getEndpoint(app.value.id, ep.id)
        if (token === session && seq === testSequence && fresh.revisionId === sentRevision && endpoint.value?.id === ep.id) {
          endpoint.value = fresh
          setPublished(fresh)
        }
      } catch (e) { if (token === session) notice.value = `测试结果已返回，修订状态刷新失败：${capture(e)}` }
    }
  }
}
async function runTest() {
  if (busy.value) return
  const input = snapshot(); testErrors.value = configErrors(input, false)
  if (!endpoint.value) testErrors.value.push('新接口先点「保存并测试」取得修订。')
  if (testErrors.value.length) return
  const payload = payloadFor(input); if (payload === undefined) return
  const token = session; busy.value = 'test'; notice.value = ''
  try { await execute(endpoint.value!, input, payload, token) }
  catch (e) { if (token === session) testErrors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}
function primaryTest() {
  return endpoint.value && !dirty.value ? runTest() : saveAndRun()
}
async function saveAndRun() {
  if (busy.value) return
  const input = snapshot(); errors.value = configErrors(input, true); if (errors.value.length) return
  const payload = payloadFor(input); if (payload === undefined) return
  const token = session; busy.value = 'save-test'; notice.value = ''
  try { await saveThenTest(input, payload, sent => persist(sent, token), (ep, _sent, body) => execute(ep, configOf(ep), body, token)) }
  catch (e) { if (token === session) testErrors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}
async function reloadConflict() {
  if (!endpoint.value || !app.value || busy.value) return
  if (!await confirmAction('重新加载会替换本地未保存内容，确认继续？')) return
  const token = session
  try { const fresh = await api.getEndpoint(app.value.id, endpoint.value.id); if (token === session) fill(fresh) }
  catch (e) { errors.value = [capture(e)] }
}
async function publish() {
  if (busy.value || invokeBusy.value || dirty.value || !endpoint.value || !app.value) return
  errors.value=configErrors(snapshot(),true); if(errors.value.length)return
  const token = session; busy.value = 'publish'; errors.value = []; notice.value = ''
  try {
    const published = await api.publishEndpoint(app.value.id, endpoint.value.id)
    if (token !== session) return
    if (published.requestId) lastRequestId.value = published.requestId
    if (!published.ok || published.blocked) { errors.value = published.blockReasons.length ? published.blockReasons.map(r => r.message) : [published.message]; return }
    const fresh = await api.getEndpoint(app.value.id, endpoint.value.id)
    if (token !== session) return
    endpoint.value = fresh; setPublished(fresh)
    if (published.callUrl && publishedContract.value) publishedAddress.value = formatCallAddress(published.callUrl, app.value.code, publishedContract.value.path, publishedContract.value.method)
    notice.value = dirty.value ? '已发布保存的草稿，后续修改仍未保存。' : '发布成功'; section.value = 'publish'
  } catch (e) { if (token === session) errors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}
async function copy(value: string) { copyHint.value = await copyText(value) ? '已复制' : '复制失败'; setTimeout(() => { copyHint.value = '' }, 1800) }
async function invoke() {
  if (busy.value || invokeBusy.value || !publishedAddress.value || !publishedContract.value) return
  if(invokeInputProblem.value||(publishedContract.value.method==='POST'&&invokeQueryProblem.value)){invokeText.value=invokeInputProblem.value||invokeQueryProblem.value;return}
  let payload: unknown
  try { payload = JSON.parse(invokeBody.value || '{}') } catch { invokeText.value = '请求 JSON 无效'; return }
  const target = captureInvocation(session, publishedContract.value, invokeRequestPath(publishedAddress.value), payload)
  if (target.method === 'GET') { const issues = queryPayloadErrors(target.payload); if (issues.length) { invokeText.value = issues.join('；'); return } }
  const requestHeaders=JSON.parse(JSON.stringify(invokeHeaders.value)),requestQuery=JSON.parse(JSON.stringify(invokeQuery.value))
  invokeBusy.value = true
  try {
    const decision = await confirmInvocation(target, confirmAction('正式调用使用线上版本，写入会提交并记录调用日志。确认执行？'), () => ({ session, contract: publishedContract.value }))
    if (decision !== 'confirmed' || !invocationIsCurrent(target, session, publishedContract.value)) {
      if (decision !== 'cancelled' && target.session === session) notice.value = '线上修订已变化，已取消本次调用，请重新确认。'
      return
    }
    const answer = await api.invokeOpen(target.path, target.payload, { method: target.method, headers:requestHeaders, query:target.method==='POST'?requestQuery:undefined })
    if (!invocationIsCurrent(target, session, publishedContract.value)) return
    invokeText.value = answer.text || (answer.status === 0 ? '无法连接服务端' : '（空响应）'); invokeStatus.value = answer.status
    invokeRevisionId.value = target.revisionId
    if (answer.requestId) lastRequestId.value = answer.requestId
    await loadCalls()
  } catch (e) { if (invocationIsCurrent(target, session, publishedContract.value)) invokeText.value = capture(e) }
  finally { if (target.session === session) invokeBusy.value = false }
}
async function loadCalls() {
  if (!endpoint.value || !app.value) return
  const token = session; callsBusy.value = true
  try { const r = await api.listEndpointCalls(app.value.id, endpoint.value.id); if (token === session) { calls.value = r.calls.map(normalizeEndpointCall); callsReason.value = r.unavailableReason || '' } }
  finally { if (token === session) callsBusy.value = false }
}
async function loadRevisions() {
  if (!endpoint.value || !app.value) return
  const token = session; revisionsBusy.value = true; versionsError.value = ''
  try { const rows = await api.listRevisions(app.value.id, endpoint.value.id); if (token === session) revisions.value = rows }
  catch (e) { if (token === session) versionsError.value = capture(e) }
  finally { if (token === session) revisionsBusy.value = false }
}
async function rollback(id: string) {
  if (!endpoint.value || !app.value || busy.value) return
  if (!await confirmAction('将此历史版本复制为未测试的新草稿。当前未保存修改会被替换，线上版本不变。继续？')) return
  const token = session; busy.value = 'rollback'
  try { const ep = await api.rollbackEndpoint(app.value.id, endpoint.value.id, { revisionId: id }); if (token === session) { fill(ep); notice.value = '已回退为新草稿，请测试后发布'; await loadRevisions() } }
  catch (e) { if (token === session) errors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}
async function remove() {
  if (!endpoint.value || !app.value || busy.value || !await confirmAction('确定删除此接口？')) return
  const token = session; busy.value = 'delete'
  try { await api.deleteEndpoint(app.value.id, endpoint.value.id); if (token === session) { savedStamp.value = stamp.value; await router.push(`/apps/${app.value.id}`) } }
  catch (e) { if (token === session) errors.value = [capture(e)] }
  finally { if (token === session) busy.value = '' }
}
function go(sectionName: typeof section.value) { section.value = sectionName; if (sectionName === 'versions') void loadRevisions(); if (sectionName === 'publish') void loadCalls() }
function beforeUnload(e: BeforeUnloadEvent) { if (dirty.value) { e.preventDefault(); e.returnValue = '' } }
onBeforeRouteLeave(() => !dirty.value || confirmAction('有未保存修改，确定离开？'))
onMounted(() => { window.addEventListener('beforeunload', beforeUnload); void load() })
onBeforeUnmount(() => { confirmResolve?.(false); session++; testSequence++; analyzeSequence++; if (analyzeTimer) clearTimeout(analyzeTimer); window.removeEventListener('beforeunload', beforeUnload) })
</script>

<template>
  <p v-if="loading" class="sub">加载中…</p><p v-else-if="loadError" class="badbox">{{ loadError }}</p>
  <div v-else-if="app" class="workflow-page">
    <div class="crumb"><RouterLink to="/">应用管理</RouterLink><span>/</span><RouterLink :to="`/apps/${app.id}`">{{ app.name }}</RouterLink><span>/</span><span>{{ endpoint ? '接口配置' : '新建接口' }}</span></div>
    <header class="workflow-head"><div><div class="title-line"><h1>{{ form.name || '新建接口' }}</h1><span class="method-badge">{{ form.method }}</span><code class="header-path">{{ form.path }}</code><span class="draft-label">{{ dirty ? '未保存' : endpoint?.published ? '已发布' : '草稿' }}</span></div><p class="revision-note">{{ endpoint ? `草稿 ${shortId(endpoint.revisionId)} · ${testedSaved ? '已通过测试' : sqlChanged ? 'SQL 有修改' : '待测试'}` : '配置 SQL，测试通过后发布接口' }}<span v-if="publishedContract"> · 线上 {{ shortId(publishedContract.revisionId) }}</span></p></div>
      <div class="actions"><button class="btn ghost" :disabled="!!busy || conflict" @click="save">{{ busy === 'save' ? '保存中…' : '保存草稿' }}</button><button v-if="primaryAction === 'publish'" class="btn line" :disabled="!!busy" @click="runTest">重新测试</button><button class="btn" :disabled="!!busy || conflict || (primaryAction === 'publish' && invokeBusy)" @click="runPrimaryAction">{{ primaryLabel }}</button></div>
    </header>
    <div v-if="errors.length" class="badbox workflow-alert"><div v-for="e in errors" :key="e">{{ e }}</div><button v-if="conflict" class="btn line btn-sm" @click="reloadConflict">重新加载服务端配置</button></div>
    <p v-if="notice" class="workflow-notice">{{ notice }}</p>
    <nav class="workspace-nav"><button :class="{ active: section === 'work' }" @click="go('work')">{{ form.mode==='workflow'?'流程工作区':'编辑配置' }}</button><button :class="{ active: section === 'publish' }" @click="go('publish')">发布与调用</button><button :class="{ active: section === 'versions' }" @click="go('versions')">版本记录</button><button :class="{ active: section === 'docs' }" @click="go('docs')">接口文档</button><span v-if="lastRequestId" class="request-id">requestId {{ shortId(lastRequestId) }} <button @click="copy(lastRequestId)">复制</button></span></nav>
    <main v-show="section === 'work'" :class="['workspace-main', {'sql-main':form.mode!=='workflow'}]"><fieldset class="workflow-fields" :disabled="!!busy && form.mode==='workflow'">
      <section v-show="configOpen || !endpoint" class="work-card basic-compact"><label>接口名称<input v-model="form.name" maxlength="50" placeholder="例如：查询员工" /></label><label class="method-field">方法<select v-model="form.method"><option>POST</option><option>GET</option></select></label><label>调用路径<input v-model="form.path" placeholder="/staff/by-id" /></label><label>数据源<select v-model="form.datasourceId"><option :value="null">选择数据源</option><option v-for="s in connected" :key="s.id" :value="s.id">{{ s.name }}{{ s.status !== 'connected' ? '（需重测连接）' : '' }}</option></select></label></section>
      <section class="work-card mode-card"><button class="btn ghost btn-sm" :aria-expanded="configOpen" @click="configOpen = !configOpen">基本信息 {{ configOpen ? '⌃' : '⌄' }}</button><span class="source-summary">{{ sources.find(s => s.id === form.datasourceId)?.name || '未选择数据源' }}</span><strong>{{ form.mode==='workflow'?'流程模式':'脚本模式' }}</strong><span class="sub">{{ form.mode==='workflow'?'引用固定 SQL 版本，组合多个步骤结果':'多句 SQL 在一个事务中执行' }}</span><button v-if="form.mode!=='workflow'" class="btn line btn-sm" @click="enableWorkflow">转换为流程草稿</button><RouterLink :to="`/apps/${app.id}/sql-assets`">管理 SQL 库</RouterLink></section>
      <section v-if="form.mode==='workflow' && form.workflow" class="work-card"><p v-if="assetError" class="badbox">SQL 库加载失败：{{ assetError }} <button @click="refreshAssets">重试</button></p><WorkflowPanel :key="panelGeneration" v-model="form.workflow" :assets="assets" :method="form.method" @invalid="flowProblems=$event" @promote="choosePromotion" /><div v-if="promoteIndex!==null" class="promotion"><strong>将步骤存入 SQL 库</strong><label>稳定标识<input v-model="promoteCode" /></label><label>名称<input v-model="promoteName" /></label><button class="btn line" @click="promoteStep">创建并引用固定版本</button><button class="btn ghost" @click="promoteIndex=null">取消</button></div><div class="limits-row"><label>总超时（秒）<input v-model.number="form.timeoutSec" type="number" min="1" /></label><label>单句最多返回行数<input v-model.number="form.maxReturnRows" type="number" min="1" /></label><label>流程累计写入上限<input v-model.number="form.maxAffectedRows" type="number" min="1" /></label><label>响应编码<select v-model="form.responseEncoding"><option value="legacy">兼容模式</option><option value="structured">结构化数组 / JSON</option></select></label></div></section>
      <section v-if="form.mode!=='workflow'" class="work-card sql-workspace"><div class="panel-heading"><h2>SQL 编辑器</h2><div class="actions"><span class="sub">PostgreSQL · {{ form.method === 'GET' ? '只读' : '事务执行' }}</span><button class="btn ghost btn-sm" @click="sqlHelpOpen = !sqlHelpOpen">SQL 规范</button><button class="btn ghost btn-sm" @click="limitsOpen = !limitsOpen">执行限制 {{ limitsOpen ? '收起' : '⌄' }}</button></div></div>
        <aside v-if="sqlHelpOpen" class="sql-help"><strong>PostgreSQL 规则</strong><ul><li>使用 :参数名 绑定请求字段，可保留 ::numeric 等显式类型转换。</li><li>SELECT / RETURNING 明确列名且不重复；INSERT 明确列名；UPDATE / DELETE 必须有 WHERE。</li><li>GET 只读；不允许建表、权限管理或显式事务命令。事务由平台管理。</li><li>支持多语句和只读 WITH；试运行回滚事务性写入，正式调用成功后提交。</li></ul></aside>
        <p v-if="!limitsOpen" class="limits-summary">超时 {{ form.timeoutSec }} 秒 · 每句返回 ≤ {{ form.maxReturnRows }} 行 · 每句写入 ≤ {{ form.maxAffectedRows }} 行</p>
        <div v-if="limitsOpen" class="limits-row"><label>超时（秒）<input v-model.number="form.timeoutSec" type="number" min="1" /></label><label>每句最多返回行数<input v-model.number="form.maxReturnRows" type="number" min="1" /></label><label>每句最多写入行数<input v-model.number="form.maxAffectedRows" type="number" min="1" /></label></div>
        <CodeEditor ref="editor" v-model="form.sql" label="SQL 编辑器" :diagnostics="diagnostics" @parameter-click="parameterPanel?.focusParam($event)" placeholder="SELECT staff_id, staff_name FROM staff WHERE staff_id = :staffId;" class="primary-sql-editor" />
        <div :class="['analysis-status', { invalid: analysis?.status === 'invalid' }]">{{ analyzeLabel }}</div>
        <ul v-if="analysis?.diagnostics.length" class="diagnostics"><li v-for="(d,i) in analysis.diagnostics" :key="i"><button :disabled="!d.range && !d.statementIndex && !diagnosticParameter(d)" @click="locateDiagnostic(d)">{{ d.range ? `第 ${d.range.startLine} 行 · ` : '' }}{{ d.message }}</button></li></ul>
        <details v-if="analysis?.statements.length" class="statement-summary"><summary>语句概览</summary><div v-for="s in analysis.statements" :key="s.index">第 {{ s.index }} 句 · {{ s.kind === 'read' ? '读取' : s.kind === 'write' ? '写入' : '不支持' }} <span v-if="s.predictedColumns?.length" class="sub">预测列名 {{ s.predictedColumns.join('、') }}（类型以执行结果为准）</span></div></details>
      </section>
      <section v-if="form.mode!=='workflow'" class="work-card parameter-card"><ParameterPanel ref="parameterPanel" :key="panelGeneration" v-model:params="form.params" v-model:payload="testBody" v-model:json-example="form.jsonExample" :binds="binds" :method="form.method" @invalid-inputs="paramDraftErrors = $event" /></section>
      <section v-if="form.mode==='workflow'" class="work-card"><ResponseMappingPanel :key="panelGeneration" v-model="form.responseMapping" :steps="form.workflow?.steps.map(s=>s.name)??[]" @invalid="mappingProblem=$event" /></section>
      <section v-if="form.mode==='workflow'" class="work-card"><h2>测试请求</h2><p class="sub">{{ form.method==='GET'?'字段通过 query 传入':'允许嵌套对象和数组' }}</p><CodeEditor v-model="testBody" label="流程测试 JSON" language="json" /><button class="btn ghost btn-sm" @click="form.jsonExample=testBody">保存为接口请求示例</button><details><summary>测试 Query 和请求头</summary><JsonConfigEditor v-if="form.method==='POST'" v-model="testQuery" label="Query JSON" object-only @invalid="queryProblem=$event" /><JsonConfigEditor v-model="testHeaders" label="请求头 JSON" object-only string-values @invalid="headerProblem=$event" /></details></section>
      <section v-if="form.mode!=='workflow'" class="work-card response-config"><button class="response-toggle" @click="responseOpen = !responseOpen"><span>响应配置</span><span class="sub">{{ form.responseEncoding === 'structured' ? '结构化 JSON' : '兼容模式' }} · {{ form.responseShape }}{{ form.responseTemplate ? ' · 自定义外壳' : '' }} {{ responseOpen ? '⌃' : '⌄' }}</span></button><div v-if="responseOpen" class="response-fields"><p v-if="form.responseShape === 'object'" class="sub">object 在返回多行时只取首行。</p><div class="response-codes"><label>结果编码<select v-model="form.responseEncoding"><option value="legacy">兼容模式</option><option value="structured">结构化数组 / JSON</option></select></label><label>返回外形<select v-model="form.responseShape"><option value="rows">rows · 行列表</option><option value="array">array · 数组</option><option value="object">object · 单对象</option></select></label><label>成功码<input v-model="form.successCode" /></label><label>成功消息<input v-model="form.successMessage" /></label><label>失败码<input v-model="form.failureCode" /></label><label>失败消息<input v-model="form.failureMessage" /></label></div><label>响应外壳（可空，使用 <code v-text="'{{data}}'"></code> 占位）<textarea v-model="form.responseTemplate" rows="3" placeholder='{"data": {{data}}}' spellcheck="false"></textarea></label><p v-if="responseTemplateError(form.responseTemplate ?? '')" class="badbox">{{ responseTemplateError(form.responseTemplate ?? '') }}</p></div></section>
      <section class="work-card test-card"><div class="test-toolbar"><div><strong>试运行</strong><span class="sub">事务回滚，不提交写入</span></div><div class="actions"><span v-if="dirty" class="sub">当前修改尚未保存</span><button class="btn line" :disabled="!!busy" @click="runTest">{{ busy === 'test' ? '执行中…' : '测试当前配置' }}</button><button class="btn" :disabled="!!busy || conflict" @click="primaryTest">{{ endpoint && !dirty ? '▶ 测试运行' : '保存并测试' }}</button></div></div><div v-if="testErrors.length" class="badbox"><div v-for="e in testErrors" :key="e">{{ e }}</div></div><div v-if="result && !result.unreachable && result.workflowSteps?.length" class="flow-trace"><h3>逐步骤执行</h3><details v-for="step in result.workflowSteps" :key="step.name"><summary>{{ step.name }} · {{ step.status }} · {{ step.durationMs??0 }} ms · 写入 {{ step.affectedRows??0 }} 行</summary><p v-if="step.error" class="badbox">{{ step.error }}</p><pre class="json-output">{{ JSON.stringify(step.data,null,2) }}</pre></details></div><ResultPanel @focus-parameter="parameterPanel?.focusParam($event)" :value="result" :expired="expired" :unsaved-test="resultDraft" :historical="resultHistorical" :testing="busy === 'test' || busy === 'save-test'" /></section>
    </fieldset></main>
    <main v-show="section === 'publish'" class="workspace-main">
      <section class="work-card"><div class="panel-heading"><h2>发布版本</h2><button class="btn line" :disabled="!!busy || invokeBusy || dirty || !endpoint || !testedSaved" @click="publish">发布当前草稿</button></div><p class="sub">草稿 {{ shortId(endpoint?.revisionId) }} · 测试 {{ shortId(endpoint?.testedRevisionId) }} · 线上 {{ shortId(publishedContract?.revisionId) }}</p><p v-if="publishedAddress" class="published-url"><code>{{ publishedAddress }}</code><button class="btn ghost btn-sm" @click="copy(publishedAddress)">复制地址</button></p><p v-else class="sub">尚未发布。保存并测试后，点击发布。</p><p v-if="endpoint?.draftDiffersFromPublished || dirty" class="sub">草稿有变更，线上继续使用已发布版本。</p><button v-if="publishedContract" class="btn ghost btn-sm" @click="showPublishedDocs">查看发布配置文档</button></section>
      <section v-if="publishedContract" class="work-card"><div class="panel-heading"><h2>正式调用</h2><button class="btn line" :disabled="invokeBusy || !!busy" @click="invoke">{{ invokeBusy ? '调用中…' : '执行正式调用' }}</button></div><p class="sub">使用线上修订 {{ shortId(publishedContract.revisionId) }}，写入会提交并计入调用日志。</p><details class="request-sample"><summary>已发布请求示例</summary><pre class="json-output">{{ publishedRequest }}</pre><button class="btn ghost btn-sm" @click="invokeBody = JSON.stringify(contractPayload(publishedContract), null, 2)">填入发布示例</button></details><CodeEditor v-model="invokeBody" label="正式调用 JSON" language="json" /><details v-if="publishedContract.mode==='workflow'"><summary>Query 和请求头</summary><JsonConfigEditor v-if="publishedContract.method==='POST'" v-model="invokeQuery" label="正式 Query JSON" object-only @invalid="invokeQueryProblem=$event" /><JsonConfigEditor v-model="invokeHeaders" label="正式请求头 JSON" object-only string-values @invalid="invokeInputProblem=$event" /></details><p v-if="invokeStatus !== null" class="sub">HTTP {{ invokeStatus }} · 修订 {{ shortId(invokeRevisionId) }}</p><pre v-if="invokeText !== null" class="json-output">{{ invokeText }}</pre></section>
      <section class="work-card"><div class="panel-heading"><h2>调用日志</h2><button class="btn ghost btn-sm" :disabled="callsBusy || !endpoint" @click="loadCalls">刷新</button></div><p v-if="callsReason" class="sub">{{ callsReason }}</p><div class="table-scroll"><table v-if="calls.length" class="data-table"><thead><tr><th>时间</th><th>方法 / 路径</th><th>结果</th><th>耗时</th><th>行数</th><th>详情</th></tr></thead><tbody><tr v-for="(c,i) in calls" :key="i"><td>{{ c.time }}</td><td>{{ c.method }} {{ c.path }}</td><td>{{ c.result }}</td><td>{{ c.durationMs ?? '—' }}</td><td>{{ c.rowOrAffectedCount ?? '—' }}</td><td><details><summary>查看</summary><pre>{{ JSON.stringify(c, null, 2) }}</pre></details></td></tr></tbody></table><p v-else-if="!callsReason" class="empty-inline">暂无调用记录</p></div></section>
    </main>
    <main v-show="section === 'versions'" class="workspace-main"><section class="work-card"><div class="panel-heading"><h2>版本记录</h2><button class="btn ghost btn-sm" :disabled="revisionsBusy || !endpoint" @click="loadRevisions">刷新</button></div><p v-if="versionsError" class="badbox">{{ versionsError }}</p><table v-if="revisions.length" class="data-table"><thead><tr><th>修订</th><th>请求</th><th>SQL</th><th>状态</th><th></th></tr></thead><tbody><tr v-for="r in revisions" :key="r.revisionId"><td><code>{{ shortId(r.revisionId) }}</code></td><td>{{ r.method }} {{ r.path }}</td><td><code>{{ r.sqlPreview }}</code></td><td>{{ r.published ? '线上' : '' }} {{ r.currentDraft ? '当前草稿' : '' }}</td><td><button class="btn ghost btn-sm" :disabled="!!busy || r.currentDraft" @click="rollback(r.revisionId)">回退为新草稿</button></td></tr></tbody></table><p v-else class="empty-inline">{{ revisionsBusy ? '加载中…' : '暂无修订记录' }}</p></section></main>
    <main v-show="section === 'docs'" class="workspace-main"><section class="work-card">
      <div class="panel-heading"><h2>接口文档</h2><div class="doc-switch"><button :class="{ active: docMode === 'draft' }" @click="docMode = 'draft'">当前草稿</button><button :class="{ active: docMode === 'published' }" @click="docMode = 'published'">已发布</button></div></div>
      <template v-if="docContract">
        <p class="sub">{{ docMode === 'published' ? '发布快照 ' + shortId(docContract.revisionId) : dirty ? '当前草稿，含未保存修改' : '已保存草稿 ' + shortId(docContract.revisionId) }}</p>
        <p><strong>{{ docMode === 'published' ? '已发布接口' : form.name || '未命名接口' }}</strong></p>
        <code>{{ docContract.method }} {{ docContract.path || '（未填写路径）' }}</code>
        <h3>请求示例</h3><pre class="json-output">{{ docRequest }}</pre>
        <h3>请求参数</h3><div class="table-scroll"><table class="data-table"><thead><tr><th>请求字段</th><th>类型</th><th>必填</th><th>可空</th><th>缺字段默认值</th><th>说明</th></tr></thead><tbody><tr v-for="p in docContract.params" :key="p.name"><td>{{ p.name }}</td><td>{{ p.typeConfirmed === false ? '待确认' : paramTypeLabel(p.type) }}{{ p.itemType ? ' / ' + p.itemType : '' }}</td><td>{{ p.required ? '是' : '否' }}</td><td>{{ (p.nullable ?? !p.required) ? '是' : '否' }}</td><td>{{ p.hasDefault ? JSON.stringify(p.defaultValue) : '—' }}</td><td>{{ p.description || '—' }}</td></tr></tbody></table></div>
        <h3>返回配置</h3><p class="sub">{{ docContract.responseShape ?? 'rows' }} · {{ docContract.responseEncoding ?? 'legacy' }} · 成功 {{ docContract.successCode }} / {{ docContract.successMessage }} · 失败 {{ docContract.failureCode }} / {{ docContract.failureMessage }}</p>
        <template v-if="docRealResponse"><p class="sub">本次会话该修订的真实测试响应 · HTTP {{ docRealResponse.status }}</p><pre class="json-output">{{ JSON.stringify(docRealResponse.body, null, 2) }}</pre></template>
        <pre v-else class="json-output">{{ responseStructureExample(docContract) }}</pre>
        <details v-if="docContract.responseTemplate" class="request-sample"><summary>响应外壳原文</summary><pre class="json-output">{{ docContract.responseTemplate }}</pre></details>
      </template><p v-else class="empty-inline">没有可用的发布契约，请先发布接口。</p>
    </section></main>
    <div v-if="confirmMessage" class="confirm-shade" @click.self="answerConfirm(false)"><section class="confirm-dialog" role="dialog" aria-modal="true" aria-label="确认操作"><h2>确认操作</h2><p>{{ confirmMessage }}</p><div class="actions"><button class="btn ghost" @click="answerConfirm(false)">取消</button><button class="btn" autofocus @click="answerConfirm(true)">确认执行</button></div></section></div>
    <footer class="workflow-footer"><span>{{ copyHint }}</span><button v-if="endpoint" class="delete-link" :disabled="!!busy" @click="remove">删除接口</button></footer>
  </div>
</template>

<style scoped>
.promotion{padding:16px;background:#eef4ff;display:flex;gap:12px;align-items:end;flex-wrap:wrap;margin:14px 0}.workflow-fields{display:contents;border:0;padding:0;margin:0}.mode-card{display:flex;gap:14px;align-items:center;flex-wrap:wrap;grid-column:1/-1}.mode-card a{margin-left:auto;font-size:12px}.flow-trace details{margin:10px 0;font-size:12px}.flow-trace summary{cursor:pointer;color:#55749d}.workflow-page{max-width:1380px;margin:0 auto;padding-bottom:28px}.crumb{display:flex;gap:10px;align-items:center;font-size:12px;color:#8994a6;margin-bottom:19px}.crumb a{color:#75839a;text-decoration:none}.workflow-head{display:flex;align-items:center;justify-content:space-between;gap:16px;margin-bottom:18px}.title-line{display:flex;gap:12px;align-items:center}.title-line h1{font-size:25px;margin:0;font-weight:650;letter-spacing:-.5px;color:#26364d}.draft-label{font-size:11px;background:#edf2fa;color:#67809f;border:1px solid #e0e8f3;border-radius:4px;padding:3px 7px}.revision-note{font-size:12px;color:#8692a5;margin:8px 0 0}.workspace-nav{display:flex;gap:28px;border-bottom:1px solid #dfe5ee;margin-bottom:18px}.workspace-nav>button{background:none;border:0;padding:12px 2px;color:#748197;font-size:13px;border-bottom:2px solid transparent;cursor:pointer}.workspace-nav>button.active{color:#246adb;border-bottom-color:#246adb;font-weight:600}.request-id{margin-left:auto;align-self:center;font-size:11px;color:#8a97aa}.request-id button{border:0;background:none;color:#4a7cc7;cursor:pointer}.workspace-main{display:flex;flex-direction:column;gap:16px}.work-card{background:white;border:1px solid #e4e9f1;border-radius:9px;padding:20px;box-shadow:0 2px 3px #233a6010;min-width:0}.basic-compact{display:grid;grid-template-columns:1.1fr 100px 1.2fr 1.2fr;gap:16px;padding:18px 20px}.work-card label{display:flex;flex-direction:column;gap:7px;color:#6d7c91;font-size:12px}.work-card label input,.work-card label select,.work-card label textarea{width:100%;font-size:13px;color:#31445f}.panel-heading{display:flex;justify-content:space-between;align-items:center;gap:12px;margin-bottom:13px}.panel-heading h2,.work-card>h2{font-size:15px;font-weight:600;margin:0;color:#35475f}.sub{font-size:12px;color:#8490a3}.limits-row{display:grid;grid-template-columns:repeat(3,1fr);gap:14px;background:#f6f8fc;padding:12px;border-radius:6px;margin-bottom:12px}.sql-workspace{padding-bottom:11px}.analysis-status{font-size:12px;color:#598577;margin-top:10px;line-height:1.5}.analysis-status.invalid{color:#c3505d}.diagnostics{padding:7px 0 0;margin:0;list-style:none}.diagnostics button{border:0;background:none;color:#c2535b;text-align:left;padding:3px 0;font-size:12px;cursor:pointer}.statement-summary{font-size:12px;color:#8491a5;margin-top:7px}.statement-summary summary{cursor:pointer}.statement-summary>div{padding:5px 0}.response-config{padding:16px 20px}.response-toggle{display:flex;width:100%;justify-content:space-between;background:none;border:0;padding:0;cursor:pointer;font-size:14px;font-weight:600;color:#42546e}.response-fields{margin-top:16px}.response-codes{display:grid;grid-template-columns:1.3fr .6fr 1fr .6fr 1fr;gap:12px;margin-bottom:14px}.test-toolbar{display:flex;justify-content:space-between;gap:12px;align-items:center;margin-bottom:20px;padding-bottom:15px;border-bottom:1px solid #edf0f6}.test-toolbar>div:first-child{display:flex;align-items:center;gap:12px}.test-toolbar strong{font-size:14px;color:#52627b}.workflow-alert{margin-bottom:12px}.workflow-alert button{margin-top:8px}.workflow-notice{font-size:12px;color:#277b58;padding:10px 14px;background:#eef8f2;border-radius:6px;margin:0 0 12px}.published-url{display:flex;align-items:center;gap:12px;flex-wrap:wrap;background:#f4f8ff;border:1px solid #e1eafa;padding:12px;border-radius:6px;color:#3c669e;font-size:13px}.json-output{max-height:400px;overflow:auto;background:#f6f8fc;border-radius:6px;padding:16px;font:12px/1.7 ui-monospace,monospace}.table-scroll{overflow:auto}.data-table{border-collapse:collapse;width:100%;font-size:12px;text-align:left}.data-table th{background:#f6f8fb;color:#77859a;font-weight:500}.data-table th,.data-table td{padding:10px;border-bottom:1px solid #edf0f5}.data-table td{color:#52637b;max-width:420px;overflow-wrap:anywhere}.data-table pre{white-space:pre-wrap;max-width:450px}.data-table summary{cursor:pointer;color:#3378d0}.empty-inline{text-align:center;color:#9aa5b5;font-size:12px;padding:22px}.work-card h3{font-size:14px;margin-top:22px}.workflow-footer{display:flex;justify-content:space-between;margin-top:18px;font-size:12px;color:#8391a6}.delete-link{border:0;background:none;font-size:12px;color:#c46e78;cursor:pointer}.actions{display:flex;align-items:center;gap:8px}.btn{white-space:nowrap}@media(max-width:900px){.workflow-head{align-items:flex-start;flex-direction:column}.basic-compact{grid-template-columns:1fr 1fr}.response-codes{grid-template-columns:1fr 1fr}.request-id{display:none}.workspace-nav{gap:18px}.test-toolbar{align-items:flex-start;flex-direction:column}}
.confirm-shade{position:fixed;inset:0;z-index:200;display:grid;place-items:center;background:#18243c66}.confirm-dialog{width:min(460px,90vw);border-radius:12px;padding:24px;background:white;box-shadow:0 20px 80px #13203a44}.confirm-dialog h2{font-size:17px;margin:0 0 12px}.confirm-dialog p{font-size:14px;color:#67788f;line-height:1.8;margin-bottom:22px}.confirm-dialog .actions{justify-content:flex-end}
@media(min-width:1600px){.sql-main{display:grid;grid-template-columns:minmax(0,1fr) minmax(680px,1.15fr);align-items:start}.sql-main .basic-compact,.sql-main .response-config,.sql-main .test-card{grid-column:1/-1}.sql-main .sql-workspace{grid-column:1}.sql-main .parameter-card{grid-column:2}}
.limits-summary{font-size:11px;color:#8b98aa;margin:0 0 10px}.sql-help{background:#f4f8fe;border:1px solid #e2ebf8;border-radius:6px;padding:12px 14px;font-size:12px;color:#67809f;margin-bottom:12px}.sql-help strong{font-weight:500;color:#496789}.sql-help ul{margin:6px 0 0;padding-left:18px;line-height:1.8}.doc-switch{display:flex;gap:2px;border:1px solid #dfe6f1;padding:3px;border-radius:6px}.doc-switch button{border:0;background:none;border-radius:4px;padding:5px 10px;color:#76869c;cursor:pointer;font-size:12px}.doc-switch .active{background:#eaf2ff;color:#286dcc}.request-sample{font-size:12px;color:#7386a0;margin:12px 0}.request-sample summary{cursor:pointer}

/* Editor workbench: bounded editing panes, independent scrolling, persistent result area. */
.workflow-page{max-width:none;padding-bottom:12px}.crumb{margin-bottom:12px}.workflow-head{margin-bottom:12px}.title-line{flex-wrap:wrap;gap:10px}.title-line h1{font-size:23px}.method-badge{font-size:11px;font-weight:650;color:#1870ec;background:#e8f1ff;padding:3px 6px;border-radius:4px}.header-path{font-size:12px;color:#6f85a5}.revision-note{font-size:11px;margin-top:6px}.workspace-nav{margin-bottom:12px;gap:26px}.workspace-nav>button{padding:10px 2px}.workspace-main{gap:12px}.work-card{padding:14px;border-color:#e0e9f5;box-shadow:none;border-radius:8px}.basic-compact{padding:10px 14px;gap:14px}.basic-compact label{flex-direction:row;align-items:center;gap:8px;white-space:nowrap;font-size:11px}.basic-compact input,.basic-compact select{min-width:0;padding:5px 7px!important;font-size:12px!important}.mode-card{padding:7px 14px;font-size:12px;gap:12px}.mode-card .btn{padding:4px 8px}.panel-heading{margin-bottom:8px}.panel-heading h2{font-size:14px}.sql-workspace{display:flex;flex-direction:column;min-height:560px}.sql-workspace :deep(.primary-sql-editor){flex:1;min-height:300px;resize:none;max-height:none;background:#172331;border-color:#26374c}.limits-summary{margin:0 0 8px}.analysis-status{font-size:11px;margin-top:7px}.statement-summary{font-size:11px}.response-config{padding:12px 14px}.response-codes{grid-template-columns:repeat(3,minmax(0,1fr))}.test-toolbar{margin-bottom:10px;padding-bottom:10px}.test-toolbar strong{font-size:13px}.test-card :deep(.result-json){max-height:250px;margin-bottom:0}.test-card :deep(.result-scroll){max-height:250px}.test-card :deep(.result-tabs){margin-top:8px}.test-card :deep(.empty-result){padding:16px 10px}.sql-help{max-height:180px;overflow:auto}.sql-workspace .diagnostics{max-height:100px;overflow:auto}.sql-workspace .statement-summary{max-height:90px;overflow:auto}
@media(min-width:1150px){.sql-main{display:grid;grid-template-columns:minmax(0,1.08fr) minmax(470px,1fr);align-items:stretch}.sql-main .basic-compact,.sql-main .mode-card,.sql-main .response-config,.sql-main .test-card{grid-column:1/-1}.sql-main .sql-workspace{grid-column:1;height:clamp(410px,calc(100dvh - 510px),580px);min-height:0}.sql-main .parameter-card{grid-column:2;height:clamp(410px,calc(100dvh - 510px),580px)}.sql-workspace :deep(.primary-sql-editor){min-height:180px}.sql-workspace .panel-heading .sub{display:none}}
@media(max-width:1149px){.parameter-card{min-height:580px}.primary-sql-editor{--editor-height:420px}.header-path{max-width:50vw;overflow:hidden;text-overflow:ellipsis}.basic-compact{grid-template-columns:1fr 100px 1fr 1fr}}
@media(max-width:700px){.basic-compact{grid-template-columns:1fr 1fr}.basic-compact label{flex-direction:column;align-items:stretch}.mode-card .sub{display:none}.workspace-nav{gap:14px;overflow-x:auto}.workspace-nav>button{white-space:nowrap}.title-line h1{font-size:19px}.response-codes{grid-template-columns:1fr 1fr}.parameter-card{padding:10px}.test-toolbar .actions{flex-wrap:wrap}}

.workspace-main{padding:0;overflow:visible;background:transparent}.source-summary{font-size:11px;color:#67809f;border-right:1px solid #dfe7f2;padding-right:12px}.mode-card{gap:10px}.sql-main .mode-card>.sub{margin-right:auto}.sql-main .mode-card a{margin-left:0}
@media(min-width:1150px) and (max-height:850px){.sql-main .sql-workspace,.sql-main .parameter-card{height:410px}.sql-main .parameter-card :deep(.parameter-panel>.table-scroll){height:145px;flex-basis:145px}.sql-main .parameter-card :deep(.test-input-section .code-editor){min-height:120px}.sql-main .parameter-card :deep(.test-form-scroll){min-height:120px;max-height:160px}.sql-main .parameter-card :deep(.parameter-summary span){display:none}.sql-workspace :deep(.primary-sql-editor){min-height:140px}.sql-workspace .panel-heading{flex-wrap:wrap}.test-card{padding:12px 14px}}

@media(min-width:1150px){.sql-main .parameter-card :deep(.parameter-panel>.table-scroll){height:clamp(145px,calc(38dvh - 194px),244px);flex-basis:clamp(145px,calc(38dvh - 194px),244px)}.sql-main .parameter-card :deep(.test-input-section .code-editor){min-height:120px}.sql-main .parameter-card :deep(.test-form-scroll){min-height:120px}}
</style>
