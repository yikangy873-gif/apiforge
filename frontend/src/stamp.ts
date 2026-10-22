import type { EndpointInput } from './types'
import { normalizeRequestPath } from './json/requestPath'

function fnv(text: string): string {
  let h = 2166136261
  for (let i = 0; i < text.length; i++) {
    h ^= text.charCodeAt(i)
    h = Math.imul(h, 16777619)
  }
  return (h >>> 0).toString(16)
}

/**
 * 不参与“未保存修改”判断的字段：rowVersion 由服务端维护；testInput 单独跟踪（测试输入未保存）。
 * 其余 EndpointInput 字段必须出现在 endpointStamp 里，漏写会在类型检查（npm run build）时报错。
 */
type UnstampedField = 'rowVersion' | 'testInput'
type StampedFields = Record<Exclude<keyof EndpointInput, UnstampedField>, unknown>

/**
 * 表单是否有未保存修改的依据：覆盖全部会被保存的用户配置，服务端版本号除外。
 * 只在前端比较“当前表单”和“上次保存”，能否发布、草稿与线上是否不同以后端返回为准。
 */
export function endpointStamp(input: Pick<EndpointInput,
  'path' | 'method' | 'datasourceId' | 'jsonExample' | 'params' | 'sql' |
  'timeoutSec' | 'maxReturnRows' | 'maxAffectedRows' | 'responseScript'
> & Partial<EndpointInput>): string {
  const fields: StampedFields = {
    name: input.name ?? '', path: input.path, method: input.method,
    datasourceId: input.datasourceId, jsonExample: input.jsonExample,
    selectedTables: input.selectedTables?.length ? input.selectedTables : undefined,
    params: input.params.map(p => ({ sourceKey: p.sourceKey, name: p.name, type: p.type,
      required: p.required, source: p.source, nullable: p.nullable ?? !p.required, hasDefault: p.hasDefault ?? false,
      defaultValue: p.hasDefault ? p.defaultValue : undefined, description: p.description ?? '', exampleValue: p.exampleValue, itemType: p.itemType,
      requestPath: normalizeRequestPath(p.requestPath) })),
    mode: input.mode ?? 'script', workflow: input.mode === 'workflow' ? input.workflow : undefined, responseMapping: input.mode === 'workflow' ? input.responseMapping : undefined,
    sql: input.sql, timeoutSec: input.timeoutSec,
    maxReturnRows: input.maxReturnRows, maxAffectedRows: input.maxAffectedRows,
    responseEncoding: input.responseEncoding ?? 'legacy', responseShape: input.responseShape ?? 'rows', responseTemplate: input.responseTemplate ?? '',
    responseScript: input.responseScript && input.responseScript.trim().length > 0 ? input.responseScript : undefined,
    successCode: input.successCode ?? '0000', successMessage: input.successMessage ?? '成功',
    failureCode: input.failureCode ?? '9999', failureMessage: input.failureMessage ?? '失败',
    pathMode: input.pathMode === undefined || input.pathMode === 'prefixed' ? undefined : input.pathMode,
    successHttpStatus: input.successHttpStatus === undefined || input.successHttpStatus === 200 ? undefined : input.successHttpStatus,
    transport: input.transport === undefined || input.transport === null || input.transport === 'https' ? undefined : input.transport,
    agentContext: input.agentContext ? {
      schemaVersion: input.agentContext.schemaVersion,
      datasourceId: input.agentContext.datasourceId,
      requirements: input.agentContext.requirements,
      relations: input.agentContext.relations,
    } : (input.agentContext === null ? null : undefined),
  }
  return fnv(JSON.stringify(fields))
}

export function connectionStamp(fields: {
  dbType: string
  host: string
  port: number
  database: string
  schema: string
  username: string
  options: string
  password: string
}): string {
  return fnv(JSON.stringify(fields))
}
