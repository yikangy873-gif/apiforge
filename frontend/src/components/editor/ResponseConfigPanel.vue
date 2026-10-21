<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { RotateCcw, Code2, BookOpen, X, Copy, Check, AlertCircle } from 'lucide-vue-next'
import CodeEditor from '../CodeEditor.vue'
import { copyText } from '../../open/call'
import { groovyEntryTemplate, groovyGuideTemplate, requestScript } from '../../groovyExecution'
import { DEFAULT_GROOVY_RESPONSE_SCRIPT, GROOVY_EXAMPLES, getGroovySpecMarkdown } from '../../scriptResponse'

const props = withDefaults(
  defineProps<{
    responseEncoding?: 'legacy' | 'structured'
    responseShape?: 'rows' | 'array' | 'object'
    responseTemplate?: string
    responseScript?: string
    executionOnly?: boolean
    method?: string
    initialSpecModalOpen?: boolean
  }>(),
  {
    responseEncoding: 'structured',
    responseShape: 'array',
    responseTemplate: '',
    responseScript: '',
    initialSpecModalOpen: false,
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

function handleInsertDefaultScript() {
  updateScript(props.executionOnly ? requestScript(props.method ?? 'POST') : DEFAULT_GROOVY_RESPONSE_SCRIPT)
}

function handleClearScript() {
  updateScript('')
}

// 规范弹窗状态与交互
const specModalOpen = ref(props.initialSpecModalOpen ?? false)
const specViewMode = ref<'rich' | 'markdown'>('rich')
const openerButtonRef = ref<HTMLButtonElement | null>(null)
const modalContainerRef = ref<HTMLDivElement | null>(null)
const closeButtonRef = ref<HTMLButtonElement | null>(null)
const copyStatusMap = ref<Record<string, 'success' | 'error'>>({})
const mdCopyStatus = ref<'idle' | 'success' | 'error'>('idle')
let copyTimer: ReturnType<typeof setTimeout> | null = null
let mdCopyTimer: ReturnType<typeof setTimeout> | null = null

const RESTRICTED_IMPORTS_CODE = `import com.iwhalecloud.bassc.lcdp.orchestration.engine.util.OrchestrationContextUtil
import groovy.json.JsonGenerator
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle`

const markdownSpecText = computed(() => getGroovySpecMarkdown(props.executionOnly))

async function copyFullMarkdown(event?: MouseEvent | Event) {
  const triggerBtn = (event?.currentTarget as HTMLElement | null) || (typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null)
  let ok = false
  try {
    ok = await copyText(markdownSpecText.value)
  } catch {
    ok = false
  }

  if (specModalOpen.value && triggerBtn && typeof triggerBtn.focus === 'function') {
    triggerBtn.focus()
  }

  if (mdCopyTimer) clearTimeout(mdCopyTimer)
  mdCopyStatus.value = ok ? 'success' : 'error'

  if (ok) {
    mdCopyTimer = setTimeout(() => {
      mdCopyStatus.value = 'idle'
    }, 2000)
  }
}

function openSpecModal() {
  specModalOpen.value = true
  nextTick(() => {
    closeButtonRef.value?.focus()
  })
}

function closeSpecModal() {
  if (!specModalOpen.value) return
  specModalOpen.value = false
  nextTick(() => {
    openerButtonRef.value?.focus()
  })
}

function handleBackdropClick(event: MouseEvent) {
  if (event.target === event.currentTarget) {
    closeSpecModal()
  }
}

function handleKeydown(event: KeyboardEvent) {
  if (!specModalOpen.value) return
  if (event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    closeSpecModal()
    return
  }
  if (event.key === 'Tab' && modalContainerRef.value) {
    const focusable = modalContainerRef.value.querySelectorAll<HTMLElement>(
      'button:not([disabled]), [tabindex]:not([tabindex="-1"])'
    )
    if (focusable.length > 0) {
      const first = focusable[0]
      const last = focusable[focusable.length - 1]
      const active = document.activeElement as HTMLElement | null
      // 若活动元素不在弹窗容器内，重置回首个可聚焦元素
      if (!active || !modalContainerRef.value.contains(active)) {
        event.preventDefault()
        first.focus()
        return
      }
      if (event.shiftKey && active === first) {
        event.preventDefault()
        last.focus()
      } else if (!event.shiftKey && active === last) {
        event.preventDefault()
        first.focus()
      }
    }
  }
}

async function copyExampleCode(code: string, id: string, event?: MouseEvent | Event) {
  const triggerBtn = (event?.currentTarget as HTMLElement | null) || (typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null)
  let ok = false
  try {
    ok = await copyText(code)
  } catch {
    ok = false
  }

  // 无论成功还是降级 textarea 移除导致失焦，若弹窗仍处于打开状态，将焦点恢复到本次触发按钮（弹窗关闭后不可抢回焦点）
  if (specModalOpen.value && triggerBtn && typeof triggerBtn.focus === 'function') {
    triggerBtn.focus()
  }

  if (copyTimer) clearTimeout(copyTimer)
  copyStatusMap.value = { [id]: ok ? 'success' : 'error' }

  copyTimer = setTimeout(() => {
    copyStatusMap.value = {}
  }, 2000)
}

onMounted(() => {
  if (typeof window !== 'undefined') {
    window.addEventListener('keydown', handleKeydown)
  }
})

onBeforeUnmount(() => {
  if (typeof window !== 'undefined') {
    window.removeEventListener('keydown', handleKeydown)
  }
  if (copyTimer) clearTimeout(copyTimer)
  if (mdCopyTimer) clearTimeout(mdCopyTimer)
})

defineExpose({
  updateScript,
  handleInsertDefaultScript,
  handleClearScript,
  openSpecModal,
  closeSpecModal,
  specModalOpen,
  specViewMode,
  markdownSpecText,
  copyStatusMap,
  mdCopyStatus,
  copyFullMarkdown,
  copyExampleCode,
  RESTRICTED_IMPORTS_CODE,
})
</script>

<template>
  <div class="response-config-panel">
    <!-- Groovy Transformation Section -->
    <div class="config-card groovy-config-card">
      <div class="card-title-row">
        <div class="title-with-badge">
          <Code2 :size="14" class="title-ico" />
          <h4 class="card-title">{{ executionOnly ? 'Groovy 业务脚本' : 'Groovy 转换脚本' }}</h4>
          <span class="badge-tag pass">受限子集</span>
        </div>
        <div class="card-actions">
          <button v-if="executionOnly" type="button" class="btn ghost btn-xs" @click="updateScript(groovyGuideTemplate)">填入类入口模板</button>
          <button
            ref="openerButtonRef"
            type="button"
            class="btn ghost btn-xs"
            @click="openSpecModal"
            title="查看 GROOVY 规范与示例"
          >
            <BookOpen :size="11" /> GROOVY 规范
          </button>
          <button
            type="button"
            class="btn ghost btn-xs"
            @click="handleInsertDefaultScript"
            :title="executionOnly ? '填入接收参数、业务处理和返回结果的完整样例' : `填入默认脚本 ${DEFAULT_GROOVY_RESPONSE_SCRIPT}`"
          >
            <RotateCcw :size="11" /> 填入默认脚本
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
        <template v-if="executionOnly">从 invoke(Map params, String currentEnv) 开始：类入口 params 为完整 Body（GET 为 Query），按示例接收参数、编写业务逻辑，再 return 完整响应。</template>
        <template v-else>rows 是 SQL 查询结果数组，脚本 return 完整对象或数组；支持 def/return/if、Map/List 字面量、groupBy/collect/findAll/unique。</template>
      </p>
      <div class="template-editor-container">
        <CodeEditor
          :model-value="responseScript"
          label="Groovy 响应转换脚本"
          language="groovy"
          :placeholder="executionOnly ? groovyEntryTemplate : DEFAULT_GROOVY_RESPONSE_SCRIPT"
          @update:model-value="updateScript"
        />
      </div>

      <details class="groovy-preview-box">
        <summary class="preview-mini-title">
          <span class="preview-arrow" aria-hidden="true">▶</span>
          <span>转换执行说明</span>
          <span class="preview-hint-text">（点击展开）</span>
        </summary>
        <div class="preview-mini-content">
          <span>• 普通脚本可读取 request.body / request.query / request.headers、params；http.request 调用外部接口需要测试授权与地址白名单。</span>
          <span v-if="executionOnly">• 支持列明的 JSON、日期、JDBC、事务 import；OrchestrationContextUtil.getContext().getDataSource('default') 使用本接口绑定的数据源。</span>
          <span v-if="executionOnly">• JDBC 支持 queryForList / update / batchUpdate；事务支持 REQUIRED 与顺序 REQUIRES_NEW、READ_COMMITTED。测试回滚数据库写入，但序列和外部 HTTP 副作用无法回滚。</span>
          <span v-if="executionOnly">• currentEnv 由服务端配置，默认 local。运行环境为受限 API 子集，不支持任意 Java 类、反射、继承或嵌套 REQUIRES_NEW。</span>
          <span v-if="!executionOnly">• 输入变量：<code>rows</code>（SQL 查询所得的对象数组）</span>
          <span v-if="!hasScript && !executionOnly">• 未配置脚本时：直接返回查询结果；配置后以脚本 <code>return</code> 为完整响应</span>
          <span v-else>• 脚本输出：<code>return</code> 的完整对象或数组将直接作为 HTTP 响应体</span>
          <span>• 响应编码：自动使用 <code>structured</code> 结构化模式</span>
          <span>• 实际结果：静态配置不执行脚本，真实响应请在「测试工作台」执行验证</span>
        </div>
      </details>
    </div>

    <!-- GROOVY 规范弹窗 -->
    <div
      v-if="specModalOpen"
      class="groovy-spec-backdrop"
      @click="handleBackdropClick"
    >
      <div
        ref="modalContainerRef"
        class="groovy-spec-modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="groovy-spec-title"
        tabindex="-1"
      >
        <div class="modal-header">
          <div class="modal-title-wrap">
            <BookOpen :size="16" class="modal-title-ico" />
            <h3 id="groovy-spec-title" class="modal-title">GROOVY 脚本规范</h3>
            <span class="badge-tag pass">受限执行环境</span>
          </div>
          <div class="modal-header-actions">
            <div class="spec-tab-switch" role="tablist" aria-label="规范视图切换">
              <button
                type="button"
                role="tab"
                class="spec-tab-btn"
                :class="{ active: specViewMode === 'rich' }"
                :aria-selected="specViewMode === 'rich'"
                @click="specViewMode = 'rich'"
              >
                图文排版
              </button>
              <button
                type="button"
                role="tab"
                class="spec-tab-btn"
                :class="{ active: specViewMode === 'markdown' }"
                :aria-selected="specViewMode === 'markdown'"
                @click="specViewMode = 'markdown'"
              >
                Markdown 规范
              </button>
            </div>
            <button
              type="button"
              class="btn btn-sm btn-copy-md"
              :class="{
                copied: mdCopyStatus === 'success',
                'copy-failed': mdCopyStatus === 'error'
              }"
              @click="copyFullMarkdown($event)"
              title="复制完整 Markdown 规范到剪贴板"
              aria-label="复制完整 Markdown 规范"
            >
              <Check v-if="mdCopyStatus === 'success'" :size="13" class="text-success" />
              <AlertCircle v-else-if="mdCopyStatus === 'error'" :size="13" class="text-danger" />
              <Copy v-else :size="13" />
              <span role="status" aria-live="polite">
                {{ mdCopyStatus === 'success' ? '已复制 Markdown' : (mdCopyStatus === 'error' ? '复制失败' : '复制 Markdown 规范') }}
              </span>
            </button>
            <button
              ref="closeButtonRef"
              type="button"
              class="modal-close-btn"
              @click="closeSpecModal"
              title="关闭 (Escape)"
              aria-label="关闭规范弹窗"
            >
              <X :size="16" />
            </button>
          </div>
        </div>

        <div class="modal-body">
          <!-- Markdown 格式视图 -->
          <div v-if="specViewMode === 'markdown'" class="spec-markdown-wrap">
            <div class="markdown-banner">
              <div class="markdown-banner-desc">
                <span>标准 Markdown 文档格式（包含输入变量、受限 API 导入、常用示例与安全配额），支持选中文本直接复制，或点击按钮一键复制全文。</span>
              </div>
              <button
                type="button"
                class="btn btn-xs line btn-markdown-copy"
                :class="{ copied: mdCopyStatus === 'success' }"
                @click="copyFullMarkdown($event)"
              >
                <Check v-if="mdCopyStatus === 'success'" :size="12" class="text-success" />
                <Copy v-else :size="12" />
                <span>{{ mdCopyStatus === 'success' ? '已复制 Markdown' : '一键复制全文' }}</span>
              </button>
            </div>
            <pre class="markdown-code-card"><code>{{ markdownSpecText }}</code></pre>
          </div>

          <!-- 图文排版视图 -->
          <div v-else class="spec-rich-wrap">
            <!-- 编辑与输出指南 -->
            <section class="spec-section">
            <h4 class="spec-section-title">编辑与输出说明</h4>
            <div class="spec-info-card">
              <ul class="spec-bullet-list">
                <li>
                  <strong>输入变量：</strong><code>request</code>、<code>params</code>；SQL + Groovy 还提供 <code>rows</code>（SQL 最后一次查询的结果集对象数组）。键名严格来自 SQL 输出列别名且区分大小写；PostgreSQL 驼峰别名必须用双引号包裹，如 <code>AS "staffName"</code>。
                </li>
                <li>
                  <strong>返回内容：</strong>脚本 <code>return</code> 为完整 HTTP JSON 响应（对象、数组或 <code>null</code>），平台不会自动包裹 <code>code</code>/<code>data</code>/<code>info</code>。<template v-if="!executionOnly">默认 rows.singleOrNull()：0 条返回 <code>null</code>，1 条返回对象，多条直接报错（需收紧 WHERE 条件或改用数组）。</template>
                </li>
                <li>
                  <strong>字段来源：</strong>按业务需要从请求、SQL 或外部接口读取并组装，平台不补造业务数据。
                </li>
                <li>
                  <strong>保存与发布：</strong>手工修改仅改变当前界面草稿，修改脚本会使原测试证明失效，须在「测试工作台」显式测试验证通过后，再按原有流程保存和发布。
                </li>
              </ul>
            </div>
          </section>

          <!-- 5 个常用示例 -->
          <section class="spec-section">
            <div class="section-title-row">
              <h4 class="spec-section-title">常用脚本示例</h4>
              <span class="spec-subtitle-hint">示例字段与地址请按业务修改；复制仅写入剪贴板，不修改当前草稿</span>
            </div>
            <div class="examples-list">
              <div
                v-for="item in (executionOnly ? GROOVY_EXAMPLES.filter(example => example.id === 'http-request-pure') : GROOVY_EXAMPLES)"
                :key="item.id"
                class="example-card"
              >
                <div class="example-header">
                  <div class="example-meta">
                    <span class="example-title">{{ item.title }}</span>
                    <span class="example-desc">{{ item.description }}</span>
                  </div>
                  <button
                    type="button"
                    class="btn btn-xs copy-btn"
                    :class="{
                      'copied': copyStatusMap[item.id] === 'success',
                      'copy-failed': copyStatusMap[item.id] === 'error'
                    }"
                    @click="copyExampleCode(item.code, item.id, $event)"
                    :title="`复制 ${item.title} 示例代码`"
                    :aria-label="copyStatusMap[item.id] === 'error' ? '复制失败，请手动复制' : `复制 ${item.title} 示例代码`"
                  >
                    <Check v-if="copyStatusMap[item.id] === 'success'" :size="12" class="text-success" />
                    <AlertCircle v-else-if="copyStatusMap[item.id] === 'error'" :size="12" class="text-danger" />
                    <Copy v-else :size="12" />
                    <span role="status" aria-live="polite">
                      {{ copyStatusMap[item.id] === 'success' ? '已复制' : (copyStatusMap[item.id] === 'error' ? '复制失败，请手动复制' : '复制') }}
                    </span>
                  </button>
                </div>
                <pre class="example-code-block"><code>{{ item.code }}</code></pre>
              </div>
            </div>
          </section>

          <section class="spec-section">
            <div class="section-title-row">
              <h4 class="spec-section-title">业务脚本 import 与入口</h4>
              <span class="spec-subtitle-hint">「仅 Groovy」模式支持类入口、辅助方法与受限 API 引用</span>
            </div>
            <p class="spec-lead-text">
              在「仅 Groovy」中编写一个类与 <code>invoke(Map params, String currentEnv)</code>，支持辅助方法、字段、循环与 <code>try/catch/finally</code>。类入口 <code>params</code> 为完整请求数据。支持以下导入的受限 API，不等同于完整第三方库：
            </p>
            <div class="example-card">
              <div class="example-header">
                <div class="example-meta">
                  <span class="example-title">受限 API Import 清单</span>
                  <span class="example-desc">共 11 项受限类（OrchestrationContextUtil、JdbcTemplate、事务与时间类）</span>
                </div>
                <button
                  type="button"
                  class="btn btn-xs copy-btn"
                  :class="{
                    'copied': copyStatusMap['restricted-imports'] === 'success',
                    'copy-failed': copyStatusMap['restricted-imports'] === 'error'
                  }"
                  @click="copyExampleCode(RESTRICTED_IMPORTS_CODE, 'restricted-imports', $event)"
                  title="复制受限 API Import 代码"
                  aria-label="复制受限 API Import 代码"
                >
                  <Check v-if="copyStatusMap['restricted-imports'] === 'success'" :size="12" class="text-success" />
                  <AlertCircle v-else-if="copyStatusMap['restricted-imports'] === 'error'" :size="12" class="text-danger" />
                  <Copy v-else :size="12" />
                  <span role="status" aria-live="polite">
                    {{ copyStatusMap['restricted-imports'] === 'success' ? '已复制' : (copyStatusMap['restricted-imports'] === 'error' ? '复制失败，请手动复制' : '复制') }}
                  </span>
                </button>
              </div>
              <pre class="example-code-block"><code>{{ RESTRICTED_IMPORTS_CODE }}</code></pre>
            </div>
            <div class="spec-info-card neutral">
              <ul class="spec-bullet-list">
                <li>
                  <strong>数据源映射：</strong><code>default</code> 映射当前接口数据源；<code>currentEnv</code> 默认为 <code>local</code>。
                </li>
                <li>
                  <strong>JDBC 与事务：</strong>支持 <code>queryForList</code> / <code>update</code> / <code>batchUpdate</code>，事务支持 <code>REQUIRED</code>、顺序 <code>REQUIRES_NEW</code> 和 <code>READ_COMMITTED</code>。
                </li>
                <li>
                  <strong>回滚与提交：</strong>测试及历史试跑回滚数据库写入，序列和外部调用不可回滚；正式调用按脚本事务提交，多个独立事务不具有整体原子性。
                </li>
              </ul>
            </div>
          </section>

          <!-- 支持语法与安全限制 -->
          <section class="spec-section">
            <h4 class="spec-section-title">语法支持与安全限制</h4>
            <div class="syntax-grid">
              <div class="syntax-card allowed">
                <div class="syntax-card-title text-success">✓ 明确支持语法</div>
                <ul class="syntax-list">
                  <li><strong>基础语法：</strong><code>def</code>、<code>return</code>、<code>if</code> 分支</li>
                  <li><strong>数据结构：</strong>Map / List 字面量、固定字段访问、下标 <code>[]</code>、安全导航 <code>?.</code></li>
                  <li><strong>表达式：</strong>三元运算符 <code>? :</code>、Elvis 操作符 <code>?:</code>、标量比较、布尔运算、<code>null</code> 判空</li>
                  <li><strong>List 方法：</strong><code>groupBy</code>、<code>collect</code>、<code>findAll</code>、<code>unique</code></li>
                  <li><strong>Map 方法：</strong><code>collect</code>（双参数）、<code>values</code>、<code>get</code></li>
                  <li><strong>集合通用：</strong><code>size()</code>、<code>isEmpty()</code></li>
                  <li><strong>行对象转换：</strong>保留 SQL 行类型的列表 <code>singleOrNull()</code>（无参数）</li>
                </ul>
              </div>

              <div class="syntax-card forbidden">
                <div class="syntax-card-title text-danger">✕ 不支持与禁用特性</div>
                <ul class="syntax-list">
                  <li>不开放任意 Java API、反射、文件系统、系统执行或类加载。</li>
                  <li>外部网络仅通过受控 <code>http.request</code>，受白名单与测试授权限制。</li>
                  <li>class/import 业务脚本使用单独入口，只能用于「仅 Groovy」，不可与独立 SQL 混用。</li>
                  <li>业务脚本不支持继承、自定义构造器、方法重载、默认参数、多维数组或嵌套 REQUIRES_NEW。</li>
                  <li>脚本有总超时、操作次数、递归深度和数据大小限制；安全限额异常不能由业务 catch 忽略。</li>
                </ul>
              </div>
            </div>

            <!-- 执行限制与配额 -->
            <div class="limits-card">
              <div class="limits-title">配额与运行预算（以下为轻量响应脚本）</div>
              <p class="limits-desc"><strong>class/import 业务脚本：</strong>最多 65,536 字符、200,000 次操作、10,000 项集合、1 MiB 数据；遵守接口总超时，数据库行数按调用累计。</p>
              <div class="limits-items">
                <span class="limit-chip">脚本大小 ≤ 16 KiB</span>
                <span class="limit-chip">静态节点 ≤ 4000</span>
                <span class="limit-chip">执行操作 ≤ 200,000 步</span>
                <span class="limit-chip">超时限制 ≤ 500 ms</span>
                <span class="limit-chip">输入行数 ≤ 10,000 行</span>
                <span class="limit-chip">JSON 层级 ≤ 16 层</span>
                <span class="limit-chip">输入与输出各≤256KiB</span>
                <span class="limit-chip">受 SQL 最大返回行限制</span>
              </div>
            </div>
          </section>
          </div>
        </div>

        <div class="modal-footer">
          <span class="footer-hint">提示：在测试工作台执行验证，确认预期后再保存发布</span>
          <div class="modal-footer-actions">
            <button
              type="button"
              class="btn secondary btn-sm btn-footer-copy-md"
              :class="{ copied: mdCopyStatus === 'success' }"
              @click="copyFullMarkdown($event)"
              title="复制完整 Markdown 规范到剪贴板"
            >
              <Check v-if="mdCopyStatus === 'success'" :size="13" class="text-success" />
              <Copy v-else :size="13" />
              <span>{{ mdCopyStatus === 'success' ? '已复制 Markdown 规范' : '复制 Markdown 规范' }}</span>
            </button>
            <button
              type="button"
              class="btn secondary btn-sm"
              @click="closeSpecModal"
            >
              关闭
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.response-config-panel {
  display: flex;
  flex-direction: column;
  flex: 1;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  padding: 6px 0 0;
  box-sizing: border-box;
}

.config-card {
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  box-sizing: border-box;
}

.groovy-config-card {
  flex: 1;
  min-height: 0;
  height: 100%;
}

.card-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  flex-wrap: wrap;
  flex-shrink: 0;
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
  font-weight: 500;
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

.text-success {
  color: #16a34a !important;
}

.field-hint-desc {
  margin: 0;
  font-size: 11.5px;
  color: #475569;
  line-height: 1.45;
  flex-shrink: 0;
}

.template-editor-container {
  flex: 1;
  min-height: 180px;
  height: 100%;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.template-editor-container :deep(.code-editor) {
  flex: 1;
  height: 100% !important;
  max-height: none !important;
  resize: none !important;
}

.groovy-preview-box {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  overflow: hidden;
  transition: all 0.2s ease;
}

.groovy-preview-box summary.preview-mini-title {
  padding: 6px 10px;
  cursor: pointer;
  user-select: none;
  list-style: none;
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  font-weight: 600;
  color: #475569;
  transition: background 0.15s ease, color 0.15s ease;
}

.groovy-preview-box summary.preview-mini-title::-webkit-details-marker {
  display: none;
}

.groovy-preview-box summary.preview-mini-title:hover {
  background: #f1f5f9;
  color: #1e3a5f;
}

.groovy-preview-box[open] summary.preview-mini-title {
  border-bottom: 1px solid #e2e8f0;
  background: #f1f5fa;
  color: #0052d9;
}

.preview-arrow {
  display: inline-block;
  font-size: 8.5px;
  color: #94a3b8;
  transition: transform 0.2s ease;
  transform-origin: center;
}

.groovy-preview-box[open] .preview-arrow {
  transform: rotate(90deg);
  color: #0052d9;
}

.preview-hint-text {
  font-size: 11px;
  font-weight: 400;
  color: #94a3b8;
  margin-left: auto;
}

.groovy-preview-box .preview-mini-content {
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 11px;
  color: #64748b;
  background: #ffffff;
}

.preview-mini-content code {
  font-family: ui-monospace, 'SF Mono', Monaco, monospace;
  background: #e2e8f0;
  color: #0f172a;
  padding: 1px 4px;
  border-radius: 3px;
}

/* 规范弹窗样式 */
.groovy-spec-backdrop {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.5);
  backdrop-filter: blur(2px);
  z-index: 1050;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
  box-sizing: border-box;
}

.groovy-spec-modal {
  width: 100%;
  max-width: 680px;
  max-height: 88vh;
  background: #ffffff;
  border-radius: 8px;
  box-shadow: 0 20px 25px -5px rgba(0, 0, 0, 0.2), 0 8px 10px -6px rgba(0, 0, 0, 0.1);
  display: flex;
  flex-direction: column;
  outline: none;
  border: 1px solid #cbd5e1;
  box-sizing: border-box;
  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "SF Pro Display", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
  -webkit-font-smoothing: antialiased;
  -moz-osx-font-smoothing: grayscale;
  color: #1e293b;
  font-size: 12px;
  line-height: 1.5;
}

.groovy-spec-modal * {
  box-sizing: border-box;
}

.groovy-spec-modal p {
  margin: 0;
  font-family: inherit;
  font-size: 12px;
  line-height: 1.55;
  color: #334155;
}

.modal-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 16px;
  border-bottom: 1px solid #e2e8f0;
  background: #f8fafc;
  border-top-left-radius: 8px;
  border-top-right-radius: 8px;
  gap: 12px;
  flex-wrap: wrap;
}

.modal-header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.spec-tab-switch {
  display: inline-flex;
  background: #e2e8f0;
  padding: 2px;
  border-radius: 6px;
}

.spec-tab-btn {
  border: 0;
  background: transparent;
  padding: 3px 9px;
  font-size: 11.5px;
  font-weight: 500;
  color: #64748b;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
  font-family: inherit;
}

.spec-tab-btn:hover {
  color: #0f172a;
}

.spec-tab-btn.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.05);
}

.btn-copy-md {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  background: #0052d9;
  color: #ffffff;
  border: 1px solid #0052d9;
  border-radius: 6px;
  padding: 4px 10px;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.15s ease;
  font-family: inherit;
}

.btn-copy-md:hover {
  background: #0046ba;
  border-color: #0046ba;
}

.btn-copy-md.copied {
  background: #ecfdf5;
  color: #059669;
  border-color: #a7f3d0;
}

.btn-copy-md.copy-failed {
  background: #fef2f2;
  color: #dc2626;
  border-color: #fecaca;
}

.modal-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}

.modal-title-ico {
  color: #0052d9;
}

.modal-title {
  margin: 0;
  font-size: 13.5px;
  font-weight: 650;
  color: #0f172a;
  letter-spacing: -0.01em;
  font-family: inherit;
}

.modal-close-btn {
  background: transparent;
  border: none;
  cursor: pointer;
  color: #64748b;
  padding: 4px;
  border-radius: 4px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.modal-close-btn:hover {
  background: #e2e8f0;
  color: #0f172a;
}

.modal-body {
  flex: 1;
  overflow-y: auto;
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  font-family: inherit;
}

.spec-rich-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
  font-family: inherit;
}

.spec-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-family: inherit;
}

.section-title-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.spec-section-title {
  margin: 0;
  font-size: 12.5px;
  font-weight: 650;
  color: #1e293b;
  font-family: inherit;
}

.spec-subtitle-hint {
  font-size: 11px;
  color: #64748b;
  font-family: inherit;
}

.spec-lead-text {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: #334155;
  font-family: inherit;
}

.spec-info-card {
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  border-radius: 6px;
  padding: 10px 14px;
}

.spec-info-card.neutral {
  background: #f8fafc;
  border-color: #cbd5e1;
}

.spec-bullet-list {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
  color: #334155;
  line-height: 1.55;
  font-family: inherit;
}

.spec-rich-wrap code {
  font-family: ui-monospace, SFMono-Regular, "SF Mono", Monaco, Menlo, Consolas, monospace;
  font-size: 11px;
  background: rgba(15, 23, 42, 0.06);
  color: #0f172a;
  padding: 1.5px 4.5px;
  border-radius: 3px;
  font-weight: 500;
}

.examples-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.example-card {
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
  overflow: hidden;
}

.example-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 10px;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  gap: 8px;
}

.example-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.example-title {
  font-size: 12px;
  font-weight: 600;
  color: #1e293b;
  font-family: inherit;
}

.example-desc {
  font-size: 11px;
  color: #64748b;
  font-family: inherit;
}

.copy-btn {
  background: #ffffff;
  border: 1px solid #cbd5e1;
  color: #334155;
  cursor: pointer;
  border-radius: 4px;
  transition: all 0.15s ease;
  font-family: inherit;
}

.copy-btn:hover {
  background: #f1f5f9;
  border-color: #94a3b8;
}

.copy-btn.copied {
  background: #ecfdf5;
  border-color: #86efac;
  color: #15803d;
}

.copy-btn.copy-failed {
  background: #fef2f2;
  border-color: #fca5a5;
  color: #dc2626;
}

.example-code-block {
  margin: 0;
  padding: 8px 10px;
  background: #0f172a;
  color: #f1f5f9;
  font-family: ui-monospace, SFMono-Regular, "SF Mono", Monaco, Menlo, Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.45;
  overflow-x: auto;
  white-space: pre-wrap;
  word-break: break-all;
}

.example-code-block code {
  font-family: inherit !important;
  font-size: inherit !important;
  background: transparent !important;
  color: inherit !important;
  padding: 0 !important;
  border-radius: 0 !important;
  border: none !important;
  font-weight: normal !important;
}

.syntax-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

@media (max-width: 640px) {
  .syntax-grid {
    grid-template-columns: 1fr;
  }
}

.syntax-card {
  border-radius: 6px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.syntax-card.allowed {
  background: #f8fafc;
  border: 1px solid #cbd5e1;
}

.syntax-card.forbidden {
  background: #fef2f2;
  border: 1px solid #fecaca;
}

.syntax-card-title {
  font-size: 12px;
  font-weight: 650;
  margin: 0;
  font-family: inherit;
}

.syntax-list {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 11.5px;
  color: #334155;
  line-height: 1.45;
  font-family: inherit;
}

.syntax-list code {
  font-family: ui-monospace, SFMono-Regular, "SF Mono", Monaco, Menlo, Consolas, monospace;
  background: rgba(0, 0, 0, 0.06);
  padding: 1px 3px;
  border-radius: 3px;
}

.limits-card {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.limits-title {
  font-size: 11.5px;
  font-weight: 600;
  color: #475569;
  font-family: inherit;
}

.limits-desc {
  margin: 0;
  font-size: 11.5px;
  color: #475569;
  line-height: 1.5;
  font-family: inherit;
}

.limits-items {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.limit-chip {
  font-size: 11px;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  color: #334155;
  padding: 2px 6px;
  border-radius: 4px;
  font-family: inherit;
}

.modal-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 16px;
  border-top: 1px solid #e2e8f0;
  background: #f8fafc;
  border-bottom-left-radius: 8px;
  border-bottom-right-radius: 8px;
  gap: 8px;
  flex-wrap: wrap;
}

.footer-hint {
  font-size: 11.5px;
  color: #64748b;
}

.modal-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.btn-footer-copy-md {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.btn-footer-copy-md.copied {
  color: #059669;
}

.spec-markdown-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.markdown-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  font-size: 11.5px;
  color: #475569;
  line-height: 1.45;
}

.markdown-banner-desc {
  flex: 1;
}

.btn-markdown-copy {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.btn-markdown-copy.copied {
  color: #059669;
  border-color: #a7f3d0;
  background: #ecfdf5;
}

.markdown-code-card {
  margin: 0;
  padding: 14px 16px;
  background: #0f172a;
  color: #f1f5f9;
  border-radius: 8px;
  font-size: 12px;
  font-family: ui-monospace, 'SF Mono', Monaco, Consolas, monospace;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-y: auto;
  max-height: 520px;
  border: 1px solid #1e293b;
  user-select: text;
}

.markdown-code-card code {
  font-family: inherit;
  color: inherit;
}
</style>
