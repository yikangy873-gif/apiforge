<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { editIndent, EditorHistory, sqlParameterAt, findMatches, insertIndentedLine, lineSelection, tidySqlWhitespace, formatJson, minifyJson, formatSql, formatGroovy, type TextEdit } from '../editorText'

const props = withDefaults(defineProps<{
  modelValue: string
  label: string
  language?: 'sql' | 'json' | 'text' | 'groovy'
  languageLabel?: string
  readonly?: boolean
  placeholder?: string
  diagnostics?: { line?: number; startLine?: number; endLine?: number; message?: string; severity?: 'error' | 'warning' }[]
}>(), { language: 'sql', readonly: false, placeholder: '', diagnostics: () => [] })
const emit = defineEmits<{ 'update:modelValue': [value: string]; 'parameter-click': [name: string] }>()
const textarea = ref<HTMLTextAreaElement>()
const findInput = ref<HTMLInputElement>()
const lineInput = ref<HTMLInputElement>()
const scrollTop = ref(0)
const scrollLeft = ref(0)
const fullscreen = ref(false)
const findOpen = ref(false)
const query = ref('')
const matchIndex = ref(-1)
const jumpLine = ref(1)
const cursorLine = ref(1)
const cursorColumn = ref(1)
const status = ref('')
const lineCount = computed(() => props.modelValue.split('\n').length)
const matches = computed(() => findMatches(props.modelValue, query.value))
let history = new EditorHistory({ text: props.modelValue, start: 0, end: 0 })
const composing = ref(false)
let previousOverflow = ''

watch(() => props.modelValue, (value) => {
  if (textarea.value && textarea.value.value !== value) {
    const start = textarea.value.selectionStart
    const end = textarea.value.selectionEnd
    textarea.value.value = value
    const clampedStart = Math.min(start, value.length)
    const clampedEnd = Math.min(end, value.length)
    textarea.value.setSelectionRange(clampedStart, clampedEnd)
    updateCursor()
  }
  if (value !== history.current.text) history = new EditorHistory({ text: value, start: 0, end: 0 })
})
watch(query, () => { matchIndex.value = -1 })
watch(fullscreen, (value) => {
  if (value) { previousOverflow = document.body.style.overflow; document.body.style.overflow = 'hidden' }
  else document.body.style.overflow = previousOverflow
})
onBeforeUnmount(() => { if (fullscreen.value) document.body.style.overflow = previousOverflow })

const diagnosticLines = computed(() => {
  const result = new Map<number, { severity: string; message: string }>()
  for (const diagnostic of props.diagnostics) {
    const start = Math.max(1, diagnostic.startLine ?? diagnostic.line ?? 1)
    const end = Math.min(lineCount.value, diagnostic.endLine ?? start)
    for (let line = start; line <= end; line++) {
      const existing = result.get(line)
      result.set(line, {
        severity: existing?.severity === 'error' ? 'error' : diagnostic.severity ?? 'error',
        message: [existing?.message, diagnostic.message].filter(Boolean).join('；'),
      })
    }
  }
  return result
})

// Highlighting never changes the editable text.
const tokens = computed(() => {
  const pattern = props.language === 'sql'
    ? /(--[^\n]*|\/\*[\s\S]*?\*\/|\$(?:[A-Za-z_]\w*)?\$[\s\S]*?\$(?:[A-Za-z_]\w*)?\$|'(?:\\.|''|[^'\\])*'|"(?:""|[^"])*"|\b(?:SELECT|FROM|WHERE|UPDATE|SET|INSERT|INTO|VALUES|DELETE|RETURNING|AS|WITH|JOIN|LEFT|RIGHT|INNER|ON|AND|OR|NOT|NULL|LIMIT|ORDER|BY|GROUP|HAVING|UNION|ALL|DISTINCT|CASE|WHEN|THEN|ELSE|END)\b|(?<!:):[A-Za-z_]\w*|\b\d+(?:\.\d+)?\b)/gi
    : /("(?:\\.|[^"\\])*"|\b(?:true|false|null)\b|-?\b\d+(?:\.\d+)?\b)/g
  const result: { text: string; kind: string }[] = []
  let offset = 0
  for (const match of props.modelValue.matchAll(pattern)) {
    const index = match.index!
    if (index > offset) result.push({ text: props.modelValue.slice(offset, index), kind: '' })
    const text = match[0]
    const kind = text.startsWith('--') || text.startsWith('/*') ? 'comment'
      : /^["'$]/.test(text) ? 'string' : text.startsWith(':') ? 'param'
      : /^-?\d/.test(text) ? 'number' : 'keyword'
    result.push({ text, kind })
    offset = index + text.length
  }
  result.push({ text: props.modelValue.slice(offset) + '\n', kind: '' })
  return result
})

function snapshot(): TextEdit {
  return { text: textarea.value?.value ?? props.modelValue, start: textarea.value?.selectionStart ?? 0, end: textarea.value?.selectionEnd ?? 0 }
}
function clickEditor() {
  updateCursor()
  if (props.language !== 'sql') return
  const name = sqlParameterAt(props.modelValue, textarea.value?.selectionStart ?? 0)
  if (name) emit('parameter-click', name)
}
function updateCursor() {
  const selection = snapshot()
  const prefix = selection.text.slice(0, selection.start)
  cursorLine.value = prefix.split('\n').length
  cursorColumn.value = selection.start - prefix.lastIndexOf('\n')
}
function syncScroll(event?: Event) {
  const el = (event?.target as HTMLTextAreaElement | undefined) ?? textarea.value
  if (!el) return
  scrollTop.value = el.scrollTop
  scrollLeft.value = el.scrollLeft
}
function focus() { textarea.value?.focus() }
function onSurfaceClick(event: MouseEvent) {
  if (event.target === textarea.value) return
  focus()
}
async function select(start: number, end = start, reveal = false) {
  await nextTick()
  const el = textarea.value
  if (!el) return
  el.focus()
  el.setSelectionRange(start, end)
  if (reveal) {
    const top = props.modelValue.slice(0, start).split('\n').length * 20 - 20
    el.scrollTop = Math.max(0, top - el.clientHeight / 3)
    const column = start - props.modelValue.slice(0, start).lastIndexOf('\n') - 1
    el.scrollLeft = Math.max(0, column * 7.2 - el.clientWidth / 2)
  }
  updateCursor()
  syncScroll()
}
function commit(edit: TextEdit) {
  if (props.readonly) return
  history.record(snapshot())
  history.record(edit)
  emit('update:modelValue', edit.text)
  if (textarea.value) {
    textarea.value.value = edit.text
    textarea.value.setSelectionRange(edit.start, edit.end)
  }
  void select(edit.start, edit.end)
}
function input() {
  const value = snapshot()
  history.record(value)
  emit('update:modelValue', value.text)
  updateCursor()
  status.value = ''
}
function undo(redo = false) {
  if (props.readonly) return
  history.record(snapshot())
  const value = redo ? history.redo() : history.undo()
  if (!value) return
  emit('update:modelValue', value.text)
  if (textarea.value) {
    textarea.value.value = value.text
    textarea.value.setSelectionRange(value.start, value.end)
  }
  void select(value.start, value.end)
  status.value = redo ? '已重做' : '已撤销'
}
function beforeInput(event: InputEvent) {
  if (event.inputType === 'historyUndo' || event.inputType === 'historyRedo') {
    event.preventDefault()
    undo(event.inputType === 'historyRedo')
  } else if (!composing.value) {
    history.record(snapshot())
  }
}
function onCompositionEnd() {
  composing.value = false
  input()
}

function handleCopy(event: ClipboardEvent) {
  const el = textarea.value
  if (!el) return
  const start = el.selectionStart
  const end = el.selectionEnd
  if (start !== end) {
    const selected = el.value.slice(start, end)
    if (event.clipboardData) {
      event.clipboardData.setData('text/plain', selected)
      event.preventDefault()
    }
  }
}

function handleCut(event: ClipboardEvent) {
  if (props.readonly) return
  const el = textarea.value
  if (!el) return
  const start = el.selectionStart
  const end = el.selectionEnd
  if (start !== end) {
    const selected = el.value.slice(start, end)
    if (event.clipboardData) {
      event.clipboardData.setData('text/plain', selected)
      event.preventDefault()
    }
    const current = el.value
    const nextText = current.slice(0, start) + current.slice(end)
    commit({ text: nextText, start, end: start })
    status.value = '已剪切'
  }
}

function handlePaste(event: ClipboardEvent) {
  if (props.readonly) return
  const text = event.clipboardData?.getData('text/plain')
  if (text !== undefined && text !== null) {
    event.preventDefault()
    const el = textarea.value
    const current = el?.value ?? props.modelValue
    const start = el?.selectionStart ?? 0
    const end = el?.selectionEnd ?? start
    const nextText = current.slice(0, start) + text + current.slice(end)
    const nextPos = start + text.length
    commit({ text: nextText, start: nextPos, end: nextPos })
    status.value = '已粘贴'
  }
}

async function copyContent() {
  const text = props.modelValue
  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
    } else {
      throw new Error('No clipboard API')
    }
    status.value = '已复制全部到剪贴板'
  } catch {
    if (textarea.value) {
      const prevStart = textarea.value.selectionStart
      const prevEnd = textarea.value.selectionEnd
      textarea.value.select()
      document.execCommand('copy')
      textarea.value.setSelectionRange(prevStart, prevEnd)
      status.value = '已复制全部到剪贴板'
    }
  }
}

function formatSqlAction() {
  if (props.readonly) return
  const value = snapshot()
  const { formatted, changed, error } = formatSql(value.text)
  if (error) {
    status.value = error
    if (changed) {
      commit({ text: formatted, start: Math.min(value.start, formatted.length), end: Math.min(value.end, formatted.length) })
    }
    return
  }
  if (!changed) {
    status.value = 'SQL 格式已规范'
    return
  }
  commit({ text: formatted, start: Math.min(value.start, formatted.length), end: Math.min(value.end, formatted.length) })
  status.value = '已格式化 SQL，可撤销 (⌘Z)'
}

function formatJsonAction() {
  if (props.readonly) return
  const value = snapshot()
  const { formatted, changed, error } = formatJson(value.text)
  if (error) {
    status.value = `格式化失败：${error}`
    return
  }
  if (!changed) {
    status.value = 'JSON 格式已整齐'
    return
  }
  commit({ text: formatted, start: Math.min(value.start, formatted.length), end: Math.min(value.end, formatted.length) })
  status.value = '已格式化 JSON，可撤销 (⌘Z)'
}

function compactJsonAction() {
  if (props.readonly) return
  const value = snapshot()
  const { formatted, changed, error } = minifyJson(value.text)
  if (error) {
    status.value = `压缩失败：${error}`
    return
  }
  if (!changed) {
    status.value = 'JSON 已经是单行紧凑格式'
    return
  }
  commit({ text: formatted, start: Math.min(value.start, formatted.length), end: Math.min(value.end, formatted.length) })
  status.value = '已压缩 JSON，可撤销 (⌘Z)'
}

function formatGroovyAction() {
  if (props.readonly) return
  const value = snapshot()
  const { formatted, changed, error } = formatGroovy(value.text)
  if (error) {
    status.value = error
    return
  }
  if (!changed) {
    status.value = 'Groovy 格式已规范'
    return
  }
  commit({ text: formatted, start: Math.min(value.start, formatted.length), end: Math.min(value.end, formatted.length) })
  status.value = '已格式化 Groovy，可撤销 (⌘Z)'
}

function format() {
  if (props.readonly) return
  if (props.language === 'json') {
    formatJsonAction()
    return
  }
  if (props.language === 'groovy') {
    formatGroovyAction()
    return
  }
  formatSqlAction()
}

function formatWhitespace() {
  if (props.readonly) return
  const value = snapshot()
  const text = tidySqlWhitespace(value.text)
  if (text === value.text) { status.value = '缩进已整齐'; return }
  commit({ text, start: Math.min(value.start, text.length), end: Math.min(value.end, text.length) })
  status.value = '已整理空白，可撤销'
}
async function openFind() {
  findOpen.value = true
  const value = snapshot()
  if (value.start !== value.end && !value.text.slice(value.start, value.end).includes('\n')) query.value = value.text.slice(value.start, value.end)
  await nextTick()
  findInput.value?.focus()
  findInput.value?.select()
}
function findNext(backwards = false) {
  if (!matches.value.length) return
  const length = matches.value.length
  matchIndex.value = matchIndex.value < 0 ? (backwards ? length - 1 : 0) : (matchIndex.value + (backwards ? -1 : 1) + length) % length
  const at = matches.value[matchIndex.value]!
  void select(at, at + query.value.length, true)
}
function jumpToLine(line: number) {
  const selection = lineSelection(props.modelValue, line)
  jumpLine.value = selection.line
  void select(selection.start, selection.end, true)
}
function toggleFullscreen() { fullscreen.value = !fullscreen.value; void nextTick(focus) }
function keydown(event: KeyboardEvent) {
  if (composing.value || event.isComposing) return
  const modifier = event.metaKey || event.ctrlKey
  if (modifier && event.key.toLowerCase() === 'f') { event.preventDefault(); void openFind(); return }
  if (modifier && event.key.toLowerCase() === 'g') { event.preventDefault(); lineInput.value?.focus(); lineInput.value?.select(); return }
  if (event.shiftKey && event.altKey && event.key.toLowerCase() === 'f') {
    event.preventDefault()
    if (props.language === 'json') formatJsonAction()
    else if (props.language === 'groovy') formatGroovyAction()
    else formatSqlAction()
    return
  }
  if (modifier && (event.key.toLowerCase() === 'z' || event.key.toLowerCase() === 'y')) {
    event.preventDefault(); undo(event.shiftKey || event.key.toLowerCase() === 'y'); return
  }
  if (event.key === 'Escape') {
    if (findOpen.value) findOpen.value = false
    else fullscreen.value = false
    return
  }
  if (props.readonly || modifier || event.altKey) return
  const value = snapshot()
  if (event.key === 'Tab') { event.preventDefault(); commit(editIndent(value.text, value.start, value.end, event.shiftKey)) }
  if (event.key === 'Enter') { event.preventDefault(); commit(insertIndentedLine(value.text, value.start, value.end)) }
}
const displayLanguageLabel = computed(() => {
  if (props.languageLabel) return props.languageLabel
  if (props.language === 'sql') return 'SQL'
  if (props.language === 'groovy') return 'GROOVY'
  if (props.language === 'text') return 'TEXT'
  return 'JSON'
})

defineExpose({ format, formatSql: formatSqlAction, formatJson: formatJsonAction, formatGroovy: formatGroovyAction, compactJson: compactJsonAction, copy: copyContent, focus, jumpToLine, toggleFullscreen })
</script>

<template>
  <div class="code-editor" :class="[language, { 'read-only': readonly, fullscreen }]" @keydown.esc="fullscreen = false">
    <div class="code-toolbar">
      <span class="language-label">{{ displayLanguageLabel }}</span>
      <span class="editor-position">{{ cursorLine }}:{{ cursorColumn }}</span>
      <span class="editor-toolbar-spacer"></span>
      <button
        type="button"
        class="btn-copy"
        :title="language === 'sql' ? '复制完整 SQL 到剪贴板' : '复制完整内容到剪贴板'"
        @click="copyContent"
      >
        复制
      </button>
      <button
        v-if="!readonly && language === 'sql'"
        type="button"
        class="btn-format"
        title="格式化 SQL 语句（规范关键字与换行，Shift+Alt+F）"
        @click="formatSqlAction"
      >
        格式化 SQL
      </button>
      <button
        v-if="!readonly && language === 'sql'"
        type="button"
        title="仅整理空白，保留字面量与注释"
        @click="formatWhitespace"
      >
        整理空白
      </button>
      <button
        v-if="!readonly && language === 'groovy'"
        type="button"
        class="btn-format"
        title="格式化 Groovy 脚本（Shift+Alt+F）"
        @click="formatGroovyAction"
      >
        格式化 Groovy
      </button>
      <button
        v-if="!readonly && language === 'json'"
        type="button"
        class="btn-format"
        title="格式化 JSON（按 2 空格缩进排版，Shift+Alt+F）"
        @click="formatJsonAction"
      >
        格式化 JSON
      </button>
      <button
        v-if="!readonly && language === 'json'"
        type="button"
        title="压缩 JSON（单行紧凑排版）"
        @click="compactJsonAction"
      >
        压缩
      </button>
      <button type="button" title="查找（⌘/Ctrl F）" :aria-expanded="findOpen" @click="openFind">查找</button>
      <label class="jump-control">行 <input ref="lineInput" v-model.number="jumpLine" type="number" min="1" :max="lineCount" aria-label="跳转行号" @keydown.enter.prevent="jumpToLine(jumpLine)"></label>
      <button type="button" aria-label="跳转到行" @click="jumpToLine(jumpLine)">跳转</button>
      <button type="button" :aria-label="fullscreen ? '退出编辑器全屏' : '编辑器全屏'" @click="toggleFullscreen">{{ fullscreen ? '退出全屏' : '全屏' }}</button>
    </div>
    <div v-if="findOpen" class="code-find">
      <input ref="findInput" v-model="query" aria-label="查找文本" placeholder="查找文本" @keydown.enter.prevent="findNext($event.shiftKey)" @keydown.esc="findOpen = false; focus()">
      <span aria-live="polite">{{ matches.length ? `${Math.max(0, matchIndex + 1)} / ${matches.length}` : query ? '未找到' : '输入文本' }}</span>
      <button type="button" :disabled="!matches.length" aria-label="上一个匹配" @click="findNext(true)">↑</button>
      <button type="button" :disabled="!matches.length" aria-label="下一个匹配" @click="findNext()">↓</button>
      <button type="button" aria-label="关闭查找" @click="findOpen = false; focus()">×</button>
    </div>
    <div class="code-body">
      <div class="code-gutter" aria-hidden="true"><div :style="{ transform: `translateY(-${scrollTop}px)` }"><span v-for="line in lineCount" :key="line" :class="diagnosticLines.get(line)?.severity" :title="diagnosticLines.get(line)?.message">{{ line }}</span></div></div>
      <div class="code-surface" @click="onSurfaceClick">
        <div class="diagnostic-overlay" aria-hidden="true" :style="{ transform: `translateY(-${scrollTop}px)` }"><div v-for="[line, diagnostic] in diagnosticLines" :key="line" :class="diagnostic.severity" :style="{ top: `${13 + (line - 1) * 20}px` }"></div></div>
        <pre aria-hidden="true" class="code-highlight" :style="{ transform: `translate(-${scrollLeft}px, -${scrollTop}px)` }"><code><span v-for="(token, index) in tokens" :key="index" :class="token.kind">{{ token.text }}</span></code></pre>
        <textarea
          ref="textarea"
          :value="modelValue"
          :aria-label="label"
          :readonly="readonly"
          :placeholder="placeholder"
          spellcheck="false"
          autocapitalize="off"
          autocomplete="off"
          wrap="off"
          @beforeinput="beforeInput"
          @input="input"
          @keydown="keydown"
          @keyup="updateCursor"
          @click="clickEditor"
          @select="updateCursor"
          @scroll="syncScroll"
          @copy="handleCopy"
          @cut="handleCut"
          @paste="handlePaste"
          @compositionstart="composing = true"
          @compositionend="onCompositionEnd"
        ></textarea>
      </div>
    </div>
    <div class="code-status"><span>{{ status || (readonly ? '只读' : 'Tab 缩进 · Shift Tab 反缩进 · ⌘/Ctrl Z 撤销') }}</span><span>{{ lineCount }} 行</span></div>
  </div>
</template>

<style scoped>
.code-editor { display: flex; flex-direction: column; position: relative; height: var(--editor-height, 300px); min-height: 180px; max-height: 85vh; resize: vertical; overflow: hidden; border: 1px solid #29333f; border-radius: 7px; background: #222a34; color: #f0f3f7; }
.code-toolbar, .code-find { display: flex; flex: 0 0 auto; align-items: center; gap: 6px; min-height: 34px; padding: 4px 10px; border-bottom: 1px solid #ffffff12; background: #ffffff04; font-size: 11px; }
.language-label { color: #b8c8dc; font-weight: 600; letter-spacing: .7px; }
.editor-position { color: #8190a2; margin-left: 5px; }
.editor-toolbar-spacer { flex: 1; }
.code-toolbar button, .code-find button { border: 0; border-radius: 4px; padding: 4px 6px; background: transparent; color: inherit; font: inherit; cursor: pointer; white-space: nowrap; }
.code-toolbar button:hover, .code-find button:hover { background: #ffffff14; }
.code-toolbar button:focus-visible, .code-find button:focus-visible, .code-toolbar input:focus-visible, .code-find input:focus-visible { outline: 2px solid #63adff; outline-offset: 1px; }
.code-find button:disabled { opacity: .35; cursor: default; }
.jump-control { display: inline-flex; align-items: center; gap: 3px; color: #96a6bb; font-size: 11px; }
.code-toolbar input,
.code-find input,
.jump-control input {
  min-width: 0;
  width: auto;
  border: 1px solid rgba(255, 255, 255, 0.18) !important;
  border-radius: 4px !important;
  background: rgba(15, 23, 42, 0.6) !important;
  color: #f0f3f7 !important;
  font: inherit;
  font-size: 11px !important;
  padding: 1px 5px !important;
  height: 22px !important;
  line-height: 18px !important;
  box-shadow: none !important;
  outline: none !important;
  box-sizing: border-box !important;
}
.jump-control input {
  width: 38px !important;
  text-align: center;
  appearance: textfield;
  -moz-appearance: textfield;
}
.jump-control input::-webkit-inner-spin-button,
.jump-control input::-webkit-outer-spin-button {
  -webkit-appearance: none;
  margin: 0;
}
.code-toolbar input:focus,
.code-find input:focus,
.jump-control input:focus {
  border-color: #3b82f6 !important;
  background: rgba(15, 23, 42, 0.9) !important;
  box-shadow: 0 0 0 1px #3b82f6 !important;
}
.code-find input { width: min(260px, 55%) !important; }
.code-find > span { min-width: 55px; color: #9fb0c6; }
.code-body { display: flex; min-height: 0; flex: 1; overflow: hidden; }
.code-gutter { flex: 0 0 43px; padding-top: 13px; overflow: hidden; text-align: right; background: #ffffff03; color: #7d8a9c; }
.code-gutter span { display: block; padding-right: 12px; font: 12px/20px ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.code-gutter .error { color: #ff9299; background: #ff5b6725; box-shadow: inset 3px 0 #ed7279; }
.code-gutter .warning { color: #edc276; background: #edc27618; box-shadow: inset 3px 0 #edc276; }
.code-surface { flex: 1; position: relative; min-width: 0; overflow: hidden; cursor: text; }
.code-highlight, textarea { box-sizing: border-box; margin: 0; padding: 13px 12px; border: 0; border-radius: 0; font: 12px/20px ui-monospace, "SF Mono", SFMono-Regular, Menlo, Monaco, Consolas, monospace; letter-spacing: 0; tab-size: 2; white-space: pre; text-align: left; }
.code-highlight { position: absolute; top: 0; left: 0; min-width: 100%; pointer-events: none; }
.code-highlight code { font: inherit; }
.diagnostic-overlay { position: absolute; inset: 0; pointer-events: none; }
.diagnostic-overlay > div { position: absolute; left: 0; width: 100%; height: 20px; }
.diagnostic-overlay .error { background: #ed727912; border-bottom: 1px dotted #ed727965; }
.diagnostic-overlay .warning { background: #edc2760c; border-bottom: 1px dotted #edc27660; }
textarea {
  display: block;
  position: relative;
  width: 100%;
  height: 100%;
  resize: none;
  background: transparent;
  color: transparent;
  -webkit-text-fill-color: transparent;
  caret-color: #63adff;
  outline: 0;
  overflow: auto;
  user-select: text !important;
  -webkit-user-select: text !important;
}
textarea::placeholder { color: #8090a5; -webkit-text-fill-color: #8090a5; }
textarea::selection {
  background: #264f78 !important;
  color: #ffffff !important;
  -webkit-text-fill-color: #ffffff !important;
}
.code-status { display: flex; flex: 0 0 auto; justify-content: space-between; gap: 12px; padding: 4px 11px; color: #8292a6; font-size: 11px; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", sans-serif; border-top: 1px solid #ffffff0d; }
.code-editor:focus-within { border-color: #387ffc; box-shadow: 0 0 0 2px #1677ff15; }
.code-toolbar .btn-copy { color: #9ab4d6; }
.code-toolbar .btn-copy:hover { background: #ffffff18; color: #ffffff; }
.code-toolbar .btn-format { color: #63adff; font-weight: 550; }
.code-toolbar .btn-format:hover { background: #387ffc26; color: #8ac0ff; }
.json .code-toolbar .btn-format { color: #0052d9; font-weight: 550; }
.json .code-toolbar .btn-format:hover { background: #e7eef8; color: #0043b3; }
.keyword { color: #63adff; font-weight: 600; }
.param { color: #d9e8fb; }
.string, .number { color: #e7bd83; }
.comment { color: #829286; }
.json { background: #fbfdff; border-color: #e4edf9; color: #243654; height: var(--editor-height, 244px); }
.json .code-gutter { color: #8a9dbb; background: transparent; }
.json textarea { caret-color: #0052d9; }
.json textarea::selection {
  background: #b9d8ff !important;
  color: #002b75 !important;
  -webkit-text-fill-color: #002b75 !important;
}
.json .string { color: #d43b45; }
.json .keyword, .json .number { color: #2869ca; }
.json .code-toolbar, .json .code-find, .json .code-status { border-color: #e4edf9; }
.json .code-toolbar input,
.json .code-find input,
.json .jump-control input {
  background: #ffffff !important;
  border-color: #cbd5e1 !important;
  color: #1e293b !important;
}
.json .code-toolbar input:focus,
.json .code-find input:focus,
.json .jump-control input:focus {
  border-color: #2563eb !important;
  box-shadow: 0 0 0 1px #2563eb !important;
}
.json .language-label, .json .jump-control { color: #61758f; }
.json .code-toolbar button:hover, .json .code-find button:hover { background: #e7eef8; }
.read-only { height: var(--editor-height, 258px); }
.code-editor.fullscreen { position: fixed; inset: 18px; z-index: 1200; width: auto; height: auto !important; max-height: none; resize: none; box-shadow: 0 0 0 100vmax #0b142dcc, 0 20px 70px #0008; }
@media (max-width: 640px) { .code-toolbar { flex-wrap: wrap; gap: 3px; } .editor-position { display: none; } .code-editor.fullscreen { inset: 6px; } .code-status { font-size: 9px; } }
</style>
