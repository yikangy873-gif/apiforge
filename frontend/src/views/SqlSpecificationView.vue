<script setup lang="ts">
import { ref, onMounted, onServerPrefetch } from 'vue'
import {
  getSession,
  getSqlSpecification,
  type SqlSpecification,
} from '../api/admin'
import {
  FileCode,
  Copy,
  Check,
  RefreshCw,
  AlertTriangle,
  Loader2,
  ShieldAlert,
  Info,
} from 'lucide-vue-next'

const loading = ref(true)
const error = ref<string | null>(null)
const sqlSpec = ref<SqlSpecification | null>(null)
const copied = ref(false)

async function loadData() {
  loading.value = true
  error.value = null
  try {
    // 1. 获取管理端 session（初始化内存 CSRF Token）
    await getSession()
    // 2. 获取全局 SQL 规范
    const spec = await getSqlSpecification()
    sqlSpec.value = spec
  } catch (err: any) {
    const status = err?.status
    const msg = err?.message || '加载 SQL 规范失败'
    if (status === 401 || status === 503) {
      error.value = `服务不可用: ${msg}`
    } else {
      error.value = msg
    }
  } finally {
    loading.value = false
  }
}

async function copyPrompt() {
  if (!sqlSpec.value?.prompt) return
  try {
    if (navigator?.clipboard) {
      await navigator.clipboard.writeText(sqlSpec.value.prompt)
    }
    copied.value = true
    setTimeout(() => {
      copied.value = false
    }, 2000)
  } catch {
    // 忽略剪贴板权限异常
  }
}

onMounted(() => {
  loadData()
})

onServerPrefetch(loadData)
</script>

<template>
  <div class="sql-spec-view">
    <!-- 顶部面包屑与标题区 -->
    <div class="spec-header">
      <div class="breadcrumb">系统管理 / SQL 规范</div>
      <div class="header-main">
        <div class="title-group">
          <div class="title-with-icon">
            <FileCode :size="24" class="title-icon" />
            <h1 class="page-title">SQL 规范</h1>
          </div>
          <div class="badges">
            <span class="badge badge-scope">全局只读 (global)</span>
            <span v-if="sqlSpec?.contractVersion" class="badge badge-version">
              {{ sqlSpec.contractVersion }}
            </span>
          </div>
        </div>
        <div class="header-actions">
          <button
            type="button"
            class="btn secondary"
            :disabled="loading"
            @click="loadData"
            title="刷新规范"
          >
            <RefreshCw :size="14" :class="{ spinning: loading }" />
            <span>刷新</span>
          </button>
          <button
            v-if="sqlSpec?.prompt"
            type="button"
            class="btn primary"
            @click="copyPrompt"
            title="复制完整提示词内容"
          >
            <Check v-if="copied" :size="14" />
            <Copy v-else :size="14" />
            <span>{{ copied ? '已复制提示词' : '复制提示词' }}</span>
          </button>
        </div>
      </div>
      <p class="page-subtitle">
        展示开发者在公共服务中设定的真实系统提示词（System Prompt）。本规范为平台全局生成契约，对所有 SQL 接口 Agent 统一生效。
      </p>
    </div>

    <!-- 错误状态（401 / 503 / 网络不可用）：展示明确提示与重试，不提供登录页表单，不伪装成功 -->
    <div v-if="error" class="alert-box error" role="alert">
      <ShieldAlert :size="20" class="alert-icon" />
      <div class="alert-body">
        <div class="alert-title">服务不可用或未启用单用户免登录</div>
        <div class="alert-msg">{{ error }}</div>
      </div>
      <button type="button" class="btn retry-btn" @click="loadData">
        <RefreshCw :size="13" /> 重试
      </button>
    </div>

    <!-- 加载中状态 -->
    <div v-else-if="loading" class="state-box loading-box">
      <Loader2 :size="28" class="spinning loader-icon" />
      <span>正在加载全局 SQL 规范...</span>
    </div>

    <!-- 规范内容展示（严格只读） -->
    <div v-else-if="sqlSpec" class="spec-content-card">
      <div class="card-hint">
        <Info :size="15" />
        <span>
          本规范内容由后端开发者统一配置维护，当前环境只读展示。接口编辑页不提供针对此规范的编辑或保存。
        </span>
      </div>

      <div class="prompt-container">
        <div class="prompt-toolbar">
          <span class="prompt-meta">
            契约范围: {{ sqlSpec.scope }} · 状态: {{ sqlSpec.readOnly ? '只读保护' : '只读' }}
          </span>
          <span v-if="sqlSpec.prompt" class="prompt-length">
            共 {{ sqlSpec.prompt.length }} 字符
          </span>
        </div>
        <pre class="prompt-view"><code>{{ sqlSpec.prompt }}</code></pre>
      </div>
    </div>
  </div>
</template>

<style scoped>
.sql-spec-view {
  max-width: 1080px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.spec-header {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.breadcrumb {
  font-size: 12px;
  color: var(--muted);
}
.header-main {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.title-group {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.title-with-icon {
  display: flex;
  align-items: center;
  gap: 8px;
}
.title-icon {
  color: var(--blue);
}
.page-title {
  margin: 0;
  font-size: 20px;
  font-weight: 650;
  color: var(--title);
}
.badges {
  display: flex;
  align-items: center;
  gap: 8px;
}
.badge {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 12px;
  font-weight: 500;
}
.badge-scope {
  background: var(--blue-soft);
  color: var(--blue);
}
.badge-version {
  background: #f1f5f9;
  color: #475569;
  border: 1px solid var(--line);
}
.page-subtitle {
  margin: 0;
  font-size: 13px;
  color: var(--muted);
  line-height: 1.5;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  padding: 6px 14px;
  border-radius: 6px;
  border: 1px solid var(--line);
  background: #fff;
  color: var(--ink);
  cursor: pointer;
  transition: all 0.15s ease;
}
.btn.primary {
  background: var(--blue);
  color: #fff;
  border-color: var(--blue);
}
.btn.primary:hover {
  background: #0046ba;
}
.btn.secondary:hover {
  background: #f8fafc;
}
.spinning {
  animation: spin 1s linear infinite;
}
@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
.alert-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-radius: 8px;
  border: 1px solid transparent;
}
.alert-box.error {
  background: var(--danger-bg);
  border-color: #fca5a5;
  color: var(--danger);
}
.alert-icon {
  flex-shrink: 0;
}
.alert-body {
  flex: 1;
}
.alert-title {
  font-weight: 600;
  font-size: 14px;
}
.alert-msg {
  font-size: 12px;
  margin-top: 2px;
  opacity: 0.9;
}
.retry-btn {
  background: #fff;
  color: var(--danger);
  border-color: #fca5a5;
  font-size: 12px;
  padding: 4px 10px;
}
.retry-btn:hover {
  background: #fff1f2;
}
.state-box {
  padding: 48px;
  text-align: center;
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 8px;
  color: var(--muted);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}
.spec-content-card {
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}
.card-hint {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  background: #f8fafc;
  border-bottom: 1px solid var(--line);
  font-size: 12px;
  color: #64748b;
}
.prompt-container {
  display: flex;
  flex-direction: column;
}
.prompt-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 16px;
  background: #fafbfc;
  border-bottom: 1px solid var(--line);
  font-size: 12px;
  color: var(--muted);
}
.prompt-view {
  margin: 0;
  padding: 18px 20px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", "Courier New", monospace;
  font-size: 13px;
  line-height: 1.6;
  color: #1e293b;
  background: #ffffff;
  white-space: pre-wrap;
  word-break: break-word;
  user-select: text;
  max-height: 650px;
  overflow-y: auto;
}
</style>
