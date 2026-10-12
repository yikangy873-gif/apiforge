<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import * as api from '../api/client'
import type { ConnectionProof, Datasource, DatasourceReference } from '../types'

const rows = ref<Datasource[]>([])
const open = ref(false)
const editingId = ref<string | null>(null)
const error = ref('')
const testMessage = ref('')
const testOk = ref(false)
const proof = ref<ConnectionProof | null>(null)
const testedSnap = ref('')
const password = ref('')
const passwordDirty = ref(false)
const references = ref<DatasourceReference[]>([])
const confirmDelete = ref(false)
const saving = ref(false)
const testing = ref(false)
const deleting = ref(false)

const form = reactive({
  name: '',
  host: '',
  port: '' as string | number,
  database: '',
  schema: '',
  username: '',
  options: '',
})

const snap = computed(() => JSON.stringify({
  host: form.host.trim(),
  port: Number(form.port),
  database: form.database.trim(),
  schema: form.schema.trim(),
  username: form.username.trim(),
  options: form.options.trim(),
  passwordDirty: passwordDirty.value,
  password: password.value,
}))

function statusText(row: Datasource): string {
  if (row.status === 'connected') return '已连接'
  if (row.status === 'stale') return '已改，待重测'
  return '未连接'
}

async function reload() {
  rows.value = await api.listDatasources()
}

onMounted(reload)

function blank() {
  editingId.value = null
  form.name = ''
  form.host = ''
  form.port = ''
  form.database = ''
  form.schema = ''
  form.username = ''
  form.options = ''
  password.value = ''
  passwordDirty.value = false
  error.value = ''
  testMessage.value = ''
  testOk.value = false
  proof.value = null
  testedSnap.value = ''
  references.value = []
  confirmDelete.value = false
  open.value = true
}

async function edit(row: Datasource) {
  blank()
  editingId.value = row.id
  form.name = row.name
  form.host = row.host
  form.port = row.port
  form.database = row.database
  form.schema = row.schema
  form.username = row.username
  form.options = row.options
  password.value = ''
  passwordDirty.value = false
  open.value = true
  references.value = row.references
}

function dropProof() {
  proof.value = null
  testOk.value = false
  testedSnap.value = ''
}

/**
 * S02：编辑只动本地草稿，禁止输入即 invalidate。
 * 线上生效状态保持到「保存数据源」之后由 PUT 切换。
 */
function onConnectionInput() {
  dropProof()
  if (!editingId.value) {
    testMessage.value = ''
    return
  }
  testOk.value = false
  testMessage.value = '正在编辑草稿，尚未保存。线上仍用已保存配置；保存并测试成功后才会按新连接生效。'
}

function onPasswordInput() {
  passwordDirty.value = true
  onConnectionInput()
}

async function test() {
  if (testing.value || saving.value || deleting.value) return
  error.value = ''
  testMessage.value = ''
  testOk.value = false
  proof.value = null
  testing.value = true
  try {
    const result = await api.testConnection({
      id: editingId.value ?? undefined,
      name: form.name.trim(),
      dbType: 'postgresql',
      host: form.host.trim(),
      port: Number(form.port),
      database: form.database.trim(),
      schema: form.schema.trim(),
      username: form.username.trim(),
      password: passwordDirty.value || !editingId.value ? password.value : undefined,
      options: form.options.trim(),
    })
    if (result.unreachable || !result.ok) {
      testMessage.value = result.reason
      return
    }
    proof.value = result.proof
    testedSnap.value = snap.value
    testOk.value = true
    testMessage.value = '连接测试成功（针对当前草稿）。保存后才会记成已连接并生效。不会因为没扫表而拦住。'
  } finally {
    testing.value = false
  }
}

async function save() {
  if (saving.value || testing.value || deleting.value) return
  error.value = ''
  const port = Number(form.port)
  const body = {
    name: form.name,
    dbType: 'postgresql' as const,
    host: form.host,
    port,
    database: form.database,
    schema: form.schema,
    username: form.username,
    password: passwordDirty.value || !editingId.value ? password.value : '',
    options: form.options,
  }
  if (!editingId.value && !password.value) {
    error.value = '新建时要填写密码。密码不会回显，也不会写进页面日志。'
    return
  }
  const canProve = Boolean(proof.value && testedSnap.value === snap.value)
  saving.value = true
  try {
    if (editingId.value) await api.updateDatasource(editingId.value, body, canProve ? proof.value ?? undefined : undefined)
    else await api.createDatasource(body, canProve ? proof.value ?? undefined : undefined)
    open.value = false
    await reload()
  } catch (err) {
    // 保存失败保留表单输入
    error.value = err instanceof Error ? err.message : '保存失败'
  } finally {
    saving.value = false
  }
}

async function askDelete() {
  if (!editingId.value) return
  references.value = await api.listDatasourceReferences(editingId.value)
  confirmDelete.value = true
}

async function remove() {
  if (!editingId.value || deleting.value) return
  deleting.value = true
  try {
    const result = await api.deleteDatasource(editingId.value, { force: references.value.length > 0 })
    if (!result.deleted) {
      references.value = result.references
      confirmDelete.value = true
      return
    }
    open.value = false
    confirmDelete.value = false
    await reload()
  } finally {
    deleting.value = false
  }
}
</script>

<template>
  <div class="top">
    <div>
      <h1>数据源管理</h1>
      <p class="sub">连上就能保存，不检查表和字段。编辑中的改动只在本地草稿，不会一输入就作废线上连接；保存后再生效。改过连接信息保存前请重新测试。支持 PostgreSQL 12 及以上，没测过的版本不会标成兼容。</p>
    </div>
    <button class="btn" @click="blank">新增数据源</button>
  </div>
  <table v-if="rows.length" class="data">
    <thead>
      <tr><th>名称</th><th>类型</th><th>连接状态</th><th>被引用</th><th>操作</th></tr>
    </thead>
    <tbody>
      <tr v-for="row in rows" :key="row.id">
        <td>{{ row.name }}</td>
        <td>PostgreSQL</td>
        <td>
          <span class="dot" :class="row.status === 'connected' ? '' : row.status === 'stale' ? 'warn' : 'muted'"></span>
          {{ statusText(row) }}
        </td>
        <td>{{ row.references.length ? row.references.map((item) => `${item.appName} / ${item.endpointName}`).join('、') : '无' }}</td>
        <td><button class="linkish" @click="edit(row)">编辑</button></td>
      </tr>
    </tbody>
  </table>
  <div v-else class="empty">还没有数据源。</div>

  <div v-if="open" class="mask">
    <div class="modal">
      <div class="top">
        <h2>{{ editingId ? '编辑数据源' : '新增数据源' }}</h2>
        <button class="btn ghost" @click="open = false">关闭</button>
      </div>
      <p class="sub">配置数据库连接信息。密码保存后不再显示。</p>
      <div class="sec" style="margin-top: 12px">数据库类型</div>
      <div class="chips">
        <button type="button" class="chip on">PostgreSQL</button>
        <button type="button" class="chip" disabled>MySQL 本期不做</button>
        <button type="button" class="chip" disabled>MariaDB 本期不做</button>
        <button type="button" class="chip" disabled>Oracle 本期不做</button>
        <button type="button" class="chip" disabled>SQL Server 本期不做</button>
        <button type="button" class="chip" disabled>DB2 本期不做</button>
      </div>
      <p class="sub">只支持 PostgreSQL 12 及以上。界面不会把没测过的版本写成已兼容。</p>
      <div class="sec" style="margin-top: 12px">连接信息</div>
      <div class="field">
        <label class="lbl">名称</label>
        <input v-model="form.name" placeholder="业务数据库" />
      </div>
      <div class="grid">
        <div class="field">
          <label class="lbl">地址</label>
          <input v-model="form.host" placeholder="192.168.1.10" @input="onConnectionInput" />
        </div>
        <div class="field">
          <label class="lbl">端口</label>
          <input v-model="form.port" inputmode="numeric" placeholder="5432" @input="onConnectionInput" />
        </div>
        <div class="field">
          <label class="lbl">数据库</label>
          <input v-model="form.database" placeholder="demo_db" @input="onConnectionInput" />
        </div>
        <div class="field">
          <label class="lbl">Schema</label>
          <input v-model="form.schema" placeholder="business" @input="onConnectionInput" />
        </div>
      </div>
      <div class="field">
        <label class="lbl">连接选项</label>
        <input v-model="form.options" placeholder="例如 sslmode=require，没有就留空" @input="onConnectionInput" />
      </div>
      <div class="sec">账号信息</div>
      <div class="grid">
        <div class="field">
          <label class="lbl">用户名</label>
          <input v-model="form.username" placeholder="demo_reader" autocomplete="off" @input="onConnectionInput" />
        </div>
        <div class="field">
          <label class="lbl">密码</label>
          <input
            v-model="password"
            type="password"
            autocomplete="new-password"
            :placeholder="editingId ? '已保存的密码不会回显，留空表示不修改' : '密码'"
            @input="onPasswordInput"
          />
        </div>
      </div>
      <p v-if="testMessage" :class="testOk ? 'okbox' : 'badbox'">{{ testMessage }}</p>
      <p v-if="error" class="inline-error">{{ error }}</p>
      <div v-if="confirmDelete" class="badbox">
        <template v-if="references.length">
          这些接口正在用这个数据源，删掉后它们会不可用：
          {{ references.map((item) => `${item.appName} / ${item.endpointName}（${item.path || '未填路径'}）`).join('、') }}
        </template>
        <template v-else>确定删除这个数据源？</template>
        <div class="foot">
          <button class="btn ghost" @click="confirmDelete = false">取消</button>
          <button class="btn danger" @click="remove">仍要删除</button>
        </div>
      </div>
      <div class="foot">
        <button v-if="editingId" class="btn danger" @click="askDelete">删除</button>
        <button class="btn line" :disabled="testing || saving || deleting" @click="test">{{ testing ? '测试中…' : '测试连接' }}</button>
        <button class="btn" :disabled="testing || saving || deleting" @click="save">{{ saving ? '保存中…' : '保存数据源' }}</button>
      </div>
    </div>
  </div>
</template>
