import { connectionStamp, endpointStamp } from '../stamp'
import type {
  App,
  AppInput,
  AppUpdateInput,
  ConnectionProof,
  Datasource,
  DatasourceInput,
  DatasourceUpdateInput,
  DatasourceReference,
  DatasourceStatus,
  DeleteDatasourceResult,
  Endpoint,
  EndpointInput,
  EndpointUpdateInput,
  EndpointSummary,
  RealScriptTest,
  HttpMethod,
} from '../types'

export interface Kv {
  getItem(key: string): string | null
  setItem(key: string, value: string): void
  removeItem(key: string): void
}

interface Secret {
  password: string
  stamp: string
  testedStamp: string | null
  forceStale: boolean
}

interface DatasourceRecord {
  id: string
  name: string
  dbType: 'postgresql'
  host: string
  port: number
  database: string
  schema: string
  username: string
  options: string
  rowVersion: number
  createdAt: string
  updatedAt: string
}

function assertRowVersion(inputVersion: unknown, currentVersion: number | undefined): number {
  if (typeof inputVersion !== 'number' || !Number.isSafeInteger(inputVersion) || inputVersion < 1) {
    throw new Error('缺少有效版本信息，请重新加载最新配置后再保存')
  }
  const actual = typeof currentVersion === 'number' && Number.isSafeInteger(currentVersion) && currentVersion >= 1 ? currentVersion : 1
  if (inputVersion !== actual) {
    const err = new Error(`配置已被他人更新（VERSION_CONFLICT），当前版本 ${actual}`) as Error & {
      status?: number
      code?: string
      data?: { code: string; rowVersion: number }
    }
    err.status = 409
    err.code = 'VERSION_CONFLICT'
    err.data = { code: 'VERSION_CONFLICT', rowVersion: actual }
    throw err
  }
  return actual
}

const APP_KEY = 'lingye.apps'
const ENDPOINT_KEY = 'lingye.endpoints'
const SOURCE_KEY = 'lingye.datasources'
const SECRET_KEY = 'lingye.datasourceSecrets'

function now(): string {
  return new Date().toISOString()
}

function read<T>(storage: Kv, key: string): T[] {
  const raw = storage.getItem(key)
  if (!raw) return []
  try {
    const parsed = JSON.parse(raw) as T[]
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
}

function write<T>(storage: Kv, key: string, value: T[]): void {
  storage.setItem(key, JSON.stringify(value))
}

function readSecrets(storage: Kv): Record<string, Secret> {
  const raw = storage.getItem(SECRET_KEY)
  if (!raw) return {}
  try {
    const parsed = JSON.parse(raw) as Record<string, Secret>
    return parsed && typeof parsed === 'object' ? parsed : {}
  } catch {
    return {}
  }
}

function writeSecrets(storage: Kv, secrets: Record<string, Secret>): void {
  storage.setItem(SECRET_KEY, JSON.stringify(secrets))
}

function statusOf(secret: Secret | undefined): DatasourceStatus {
  if (!secret?.testedStamp) return secret?.forceStale ? 'stale' : 'untested'
  if (secret.forceStale || secret.testedStamp !== secret.stamp) return 'stale'
  return 'connected'
}

function refsFor(storage: Kv, datasourceId: string): DatasourceReference[] {
  const apps = read<App>(storage, APP_KEY)
  const endpoints = read<Endpoint>(storage, ENDPOINT_KEY)
  return endpoints
    .filter((item) => item.datasourceId === datasourceId)
    .map((item) => ({
      appId: item.appId,
      appName: apps.find((app) => app.id === item.appId)?.name ?? item.appId,
      endpointId: item.id,
      endpointName: item.name || '未命名接口',
      path: item.path,
    }))
}

function toDatasource(storage: Kv, record: DatasourceRecord, secret?: Secret): Datasource {
  return {
    id: record.id,
    name: record.name,
    dbType: record.dbType,
    host: record.host,
    port: record.port,
    database: record.database,
    schema: record.schema,
    username: record.username,
    options: record.options,
    rowVersion: record.rowVersion ?? 1,
    status: statusOf(secret),
    references: refsFor(storage, record.id),
    createdAt: record.createdAt,
    updatedAt: record.updatedAt,
  }
}

function stampFor(record: Pick<DatasourceRecord, 'dbType' | 'host' | 'port' | 'database' | 'schema' | 'username' | 'options'>, password: string): string {
  return connectionStamp({
    dbType: record.dbType,
    host: record.host.trim(),
    port: record.port,
    database: record.database.trim(),
    schema: record.schema.trim(),
    username: record.username.trim(),
    options: record.options.trim(),
    password,
  })
}

export function createStore(storage: Kv) {
  function apps(): App[] {
    const endpoints = read<Endpoint>(storage, ENDPOINT_KEY)
    return read<App>(storage, APP_KEY).map((app) => ({
      ...app,
      rowVersion: app.rowVersion ?? 1,
      endpointCount: endpoints.filter((item) => item.appId === app.id).length,
    }))
  }

  return {
    listApps(): App[] {
      return apps()
    },
    createApp(body: AppInput): App {
      const name = body.name.trim()
      const code = body.code.trim()
      if (!name) throw new Error('请填写应用名称')
      if (!/^[A-Za-z][A-Za-z0-9_-]*$/.test(code)) throw new Error('标识要用字母开头，只能含字母、数字、下划线和中划线')
      const all = read<App>(storage, APP_KEY)
      if (all.some((item) => item.code === code)) throw new Error('标识已存在')
      const ts = now()
      const app: App = { id: crypto.randomUUID(), name, code, endpointCount: 0, rowVersion: 1, createdAt: ts, updatedAt: ts }
      all.push(app)
      write(storage, APP_KEY, all)
      return app
    },
    getApp(id: string): App {
      const app = apps().find((item) => item.id === id)
      if (!app) throw new Error('应用不存在')
      return app
    },
    updateApp(id: string, body: AppUpdateInput): App {
      const all = read<App>(storage, APP_KEY)
      const app = all.find((item) => item.id === id)
      if (!app) throw new Error('应用不存在')
      const currentVersion = assertRowVersion(body?.rowVersion, app.rowVersion)
      const name = body.name.trim()
      const code = body.code.trim()
      if (!name) throw new Error('请填写应用名称')
      if (!/^[A-Za-z][A-Za-z0-9_-]*$/.test(code)) throw new Error('标识要用字母开头，只能含字母、数字、下划线和中划线')
      if (all.some((item) => item.code === code && item.id !== id)) throw new Error('标识已存在')
      app.name = name
      app.code = code
      app.rowVersion = currentVersion + 1
      app.updatedAt = now()
      write(storage, APP_KEY, all)
      return apps().find((item) => item.id === id) as App
    },
    deleteApp(id: string): void {
      write(storage, APP_KEY, read<App>(storage, APP_KEY).filter((item) => item.id !== id))
      write(storage, ENDPOINT_KEY, read<Endpoint>(storage, ENDPOINT_KEY).filter((item) => item.appId !== id))
    },
    listEndpoints(appId: string): EndpointSummary[] {
      const sources = read<DatasourceRecord>(storage, SOURCE_KEY)
      return read<Endpoint>(storage, ENDPOINT_KEY)
        .filter((item) => item.appId === appId)
        .map((item) => ({
          id: item.id,
          appId: item.appId,
          name: item.name,
          path: item.path,
          method: item.method,
          datasourceId: item.datasourceId,
          datasourceName: sources.find((source) => source.id === item.datasourceId)?.name ?? (item.datasourceId ? '数据源不可用' : '未选择'),
          testStatus: item.testStatus,
        }))
    },
    getEndpoint(appId: string, endpointId: string): Endpoint {
      const found = read<Endpoint>(storage, ENDPOINT_KEY).find((item) => item.appId === appId && item.id === endpointId)
      if (!found) throw new Error('接口不存在')
      return { ...found, rowVersion: found.rowVersion ?? 1 }
    },
    createEndpoint(appId: string, body: EndpointInput): Endpoint {
      if (!read<App>(storage, APP_KEY).some((item) => item.id === appId)) throw new Error('应用不存在')
      const ts = now()
      const endpoint: Endpoint = {
        ...normalizeInput(body),
        id: crypto.randomUUID(),
        appId,
        contentType: 'application/json',
        testStatus: 'untested',
        testedStamp: null,
        outputFields: [],
        lastTest: null,
        rowVersion: 1,
        createdAt: ts,
        updatedAt: ts,
      }
      const all = read<Endpoint>(storage, ENDPOINT_KEY)
      all.push(endpoint)
      write(storage, ENDPOINT_KEY, all)
      return endpoint
    },
    updateEndpoint(appId: string, endpointId: string, body: EndpointUpdateInput): Endpoint {
      const all = read<Endpoint>(storage, ENDPOINT_KEY)
      const current = all.find((item) => item.appId === appId && item.id === endpointId)
      if (!current) throw new Error('接口不存在')
      const currentVersion = assertRowVersion(body?.rowVersion, current.rowVersion)
      const next = normalizeInput(body)
      const stamp = endpointStamp(next)
      const same = stamp === endpointStamp(current)
      current.name = next.name
      current.path = next.path
      current.method = next.method
      current.datasourceId = next.datasourceId
      current.jsonExample = next.jsonExample
      current.params = next.params
      current.sql = next.sql
      current.timeoutSec = next.timeoutSec
      current.maxReturnRows = next.maxReturnRows
      current.maxAffectedRows = next.maxAffectedRows
      if (next.responseShape) current.responseShape = next.responseShape
      else delete current.responseShape
      if (next.responseTemplate !== undefined) current.responseTemplate = next.responseTemplate
      else delete current.responseTemplate
      if (next.responseScript !== undefined) current.responseScript = next.responseScript
      else delete current.responseScript
      current.rowVersion = currentVersion + 1
      current.updatedAt = now()
      if (!same) {
        current.testStatus = 'untested'
        current.testedStamp = null
        current.outputFields = []
        current.lastTest = null
      }
      write(storage, ENDPOINT_KEY, all)
      return current
    },
    deleteEndpoint(appId: string, endpointId: string): void {
      write(
        storage,
        ENDPOINT_KEY,
        read<Endpoint>(storage, ENDPOINT_KEY).filter((item) => !(item.appId === appId && item.id === endpointId)),
      )
    },
    recordTest(appId: string, endpointId: string, result: RealScriptTest): Endpoint {
      const all = read<Endpoint>(storage, ENDPOINT_KEY)
      const current = all.find((item) => item.appId === appId && item.id === endpointId)
      if (!current) throw new Error('接口不存在')
      current.lastTest = result
      current.testedStamp = endpointStamp(current)
      current.updatedAt = now()
      if (result.outcome === 'passed') {
        current.testStatus = 'passed'
        current.outputFields = result.outputFields
      } else if (result.outcome === 'unknown') {
        current.testStatus = 'unknown'
        current.outputFields = []
      } else {
        current.testStatus = 'failed'
        current.outputFields = []
      }
      write(storage, ENDPOINT_KEY, all)
      return current
    },
    listDatasources(): Datasource[] {
      const secrets = readSecrets(storage)
      return read<DatasourceRecord>(storage, SOURCE_KEY).map((record) => toDatasource(storage, record, secrets[record.id]))
    },
    getDatasource(id: string): Datasource {
      const secrets = readSecrets(storage)
      const record = read<DatasourceRecord>(storage, SOURCE_KEY).find((item) => item.id === id)
      if (!record) throw new Error('数据源不存在')
      return toDatasource(storage, record, secrets[id])
    },
    createDatasource(body: DatasourceInput, proof?: ConnectionProof): Datasource {
      const prepared = prepareSource(body, '')
      const ts = now()
      const record: DatasourceRecord = { ...prepared.record, id: crypto.randomUUID(), rowVersion: 1, createdAt: ts, updatedAt: ts }
      const secret: Secret = {
        password: prepared.password,
        stamp: prepared.stamp,
        testedStamp: proof?.token === 'backend' ? prepared.stamp : null,
        forceStale: false,
      }
      const all = read<DatasourceRecord>(storage, SOURCE_KEY)
      all.push(record)
      write(storage, SOURCE_KEY, all)
      const secrets = readSecrets(storage)
      secrets[record.id] = secret
      writeSecrets(storage, secrets)
      return toDatasource(storage, record, secret)
    },
    updateDatasource(id: string, body: DatasourceUpdateInput, proof?: ConnectionProof): Datasource {
      const all = read<DatasourceRecord>(storage, SOURCE_KEY)
      const record = all.find((item) => item.id === id)
      if (!record) throw new Error('数据源不存在')
      const currentVersion = assertRowVersion(body?.rowVersion, record.rowVersion)
      const secrets = readSecrets(storage)
      const prev = secrets[id]
      const password = body.password ? body.password : prev?.password ?? ''
      const prepared = prepareSource(body, password)
      record.name = prepared.record.name
      record.dbType = 'postgresql'
      record.host = prepared.record.host
      record.port = prepared.record.port
      record.database = prepared.record.database
      record.schema = prepared.record.schema
      record.username = prepared.record.username
      record.options = prepared.record.options
      record.rowVersion = currentVersion + 1
      record.updatedAt = now()
      const nextSecret: Secret = {
        password,
        stamp: prepared.stamp,
        testedStamp: proof?.token === 'backend' ? prepared.stamp : prev?.testedStamp ?? null,
        forceStale: proof?.token === 'backend' ? false : Boolean(prev?.forceStale) || prev?.stamp !== prepared.stamp,
      }
      if (proof?.token !== 'backend' && prev && prev.stamp !== prepared.stamp) {
        nextSecret.testedStamp = prev.testedStamp
        nextSecret.forceStale = true
      }
      secrets[id] = nextSecret
      write(storage, SOURCE_KEY, all)
      writeSecrets(storage, secrets)
      return toDatasource(storage, record, nextSecret)
    },
    invalidateDatasource(id: string): Datasource {
      const secrets = readSecrets(storage)
      const all = read<DatasourceRecord>(storage, SOURCE_KEY)
      const record = all.find((item) => item.id === id)
      if (!record) throw new Error('数据源不存在')
      record.rowVersion = (record.rowVersion ?? 1) + 1
      record.updatedAt = now()
      const prev = secrets[id] ?? { password: '', stamp: '', testedStamp: null, forceStale: false }
      prev.forceStale = true
      secrets[id] = prev
      write(storage, SOURCE_KEY, all)
      writeSecrets(storage, secrets)
      return toDatasource(storage, record, prev)
    },
    listDatasourceReferences(id: string): DatasourceReference[] {
      return refsFor(storage, id)
    },
    deleteDatasource(id: string, opts?: { force?: boolean }): DeleteDatasourceResult {
      const references = refsFor(storage, id)
      if (references.length && !opts?.force) return { deleted: false, references }
      write(storage, SOURCE_KEY, read<DatasourceRecord>(storage, SOURCE_KEY).filter((item) => item.id !== id))
      const secrets = readSecrets(storage)
      delete secrets[id]
      writeSecrets(storage, secrets)
      if (opts?.force && references.length) {
        const endpoints = read<Endpoint>(storage, ENDPOINT_KEY).map((item) => {
          if (item.datasourceId !== id) return item
          return {
            ...item,
            datasourceId: null,
            testStatus: 'untested' as const,
            testedStamp: null,
            outputFields: [],
            lastTest: null,
          }
        })
        write(storage, ENDPOINT_KEY, endpoints)
      }
      return { deleted: true, references }
    },
  }
}

function normalizeInput(body: EndpointInput): EndpointInput {
  return {
    name: body.name.trim(),
    path: body.path.trim(),
    method: (['GET', 'POST', 'PUT', 'DELETE'].includes(body.method) ? body.method : 'POST') as HttpMethod,
    datasourceId: body.datasourceId,
    jsonExample: body.jsonExample,
    params: body.params.map((item) => ({
      sourceKey: item.sourceKey,
      name: item.name.trim(),
      type: item.type,
      required: Boolean(item.required),
    })),
    sql: body.sql,
    timeoutSec: body.timeoutSec,
    maxReturnRows: body.maxReturnRows,
    maxAffectedRows: body.maxAffectedRows,
    ...(body.responseShape === 'rows' || body.responseShape === 'array' || body.responseShape === 'object'
      ? { responseShape: body.responseShape }
      : {}),
    ...(body.responseTemplate !== undefined ? { responseTemplate: body.responseTemplate } : {}),
    ...(body.responseScript !== undefined ? { responseScript: body.responseScript } : {}),
    successCode: body.successCode?.trim() || '0000',
    successMessage: body.successMessage?.trim() || '成功',
    failureCode: body.failureCode?.trim() || '9999',
    failureMessage: body.failureMessage?.trim() || '失败',
  }
}

function prepareSource(body: DatasourceInput, password: string): { record: Omit<DatasourceRecord, 'id' | 'rowVersion' | 'createdAt' | 'updatedAt'>; password: string; stamp: string } {
  const name = body.name.trim()
  if (!name) throw new Error('请填写数据源名称')
  if (!body.host.trim()) throw new Error('请填写地址')
  if (!Number.isInteger(body.port) || body.port < 1 || body.port > 65535) throw new Error('端口不正确')
  if (!body.database.trim()) throw new Error('请填写数据库名称')
  if (!body.schema.trim()) throw new Error('请填写 Schema')
  if (!body.username.trim()) throw new Error('请填写用户名')
  const record = {
    name,
    dbType: 'postgresql' as const,
    host: body.host.trim(),
    port: body.port,
    database: body.database.trim(),
    schema: body.schema.trim(),
    username: body.username.trim(),
    options: body.options.trim(),
  }
  return { record, password, stamp: stampFor(record, password) }
}

export function browserStore(): ReturnType<typeof createStore> {
  return createStore(localStorage)
}
