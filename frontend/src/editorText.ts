import { format as formatSqlString } from 'sql-formatter'
export type TextEdit = { text: string; start: number; end: number }

export class EditorHistory {
  private entries: TextEdit[]
  private index = 0
  constructor(initial: TextEdit) { this.entries = [{ ...initial }] }
  get current(): TextEdit { return { ...this.entries[this.index]! } }
  record(value: TextEdit) {
    if (value.text === this.current.text) { this.entries[this.index] = { ...value }; return }
    this.entries = this.entries.slice(0, this.index + 1)
    this.entries.push({ ...value })
    if (this.entries.length > 200) this.entries.shift()
    this.index = this.entries.length - 1
  }
  undo(): TextEdit | undefined {
    if (this.index === 0) return undefined
    this.index--
    return this.current
  }
  redo(): TextEdit | undefined {
    if (this.index >= this.entries.length - 1) return undefined
    this.index++
    return this.current
  }
}

export function editIndent(text: string, start: number, end: number, outdent = false): TextEdit {
  const firstLine = text.slice(0, start).lastIndexOf('\n') + 1
  if (!outdent && start === end) {
    const spaces = ' '.repeat(2 - ((start - firstLine) % 2))
    return { text: text.slice(0, start) + spaces + text.slice(end), start: start + spaces.length, end: start + spaces.length }
  }
  const lastLine = text.slice(0, Math.max(start, end - 1)).lastIndexOf('\n') + 1
  const changes: { at: number; remove: number; insert: string }[] = []
  let at = firstLine
  while (at <= lastLine) {
    const remove = outdent ? (text.slice(at).match(/^(?:\t| {1,2})/)?.[0].length ?? 0) : 0
    changes.push({ at, remove, insert: outdent ? '' : '  ' })
    const next = text.indexOf('\n', at)
    if (next < 0) break
    at = next + 1
  }
  const mapPosition = (position: number) => position + changes.reduce((delta, change) => {
    if (change.at > position) return delta
    return delta + change.insert.length - Math.min(change.remove, position - change.at)
  }, 0)
  let result = text
  for (const change of changes.slice().reverse()) {
    result = result.slice(0, change.at) + change.insert + result.slice(change.at + change.remove)
  }
  return { text: result, start: mapPosition(start), end: mapPosition(end) }
}

export function insertIndentedLine(text: string, start: number, end: number): TextEdit {
  const lineStart = text.slice(0, start).lastIndexOf('\n') + 1
  const indent = text.slice(lineStart, start).match(/^[\t ]*/)?.[0] ?? ''
  const insert = '\n' + indent
  return { text: text.slice(0, start) + insert + text.slice(end), start: start + insert.length, end: start + insert.length }
}

// Mark SQL literals/comments before touching whitespace. An unfinished region remains protected.
function protectedCharacters(text: string): Uint8Array {
  const protectedAt = new Uint8Array(text.length)
  let index = 0
  while (index < text.length) {
    const start = index
    if (text.startsWith('--', index)) {
      const newline = text.indexOf('\n', index)
      index = newline < 0 ? text.length : newline
    } else if (text.startsWith('/*', index)) {
      index += 2
      let depth = 1
      while (index < text.length && depth) {
        if (text.startsWith('/*', index)) { depth++; index += 2 }
        else if (text.startsWith('*/', index)) { depth--; index += 2 }
        else index++
      }
    } else if (text[index] === "'" || text[index] === '"' || text[index] === '`') {
      const quote = text[index++]
      const escaped = quote === "'" && /(?:^|[^\w$])[eE]$/.test(text.slice(0, start))
      while (index < text.length) {
        if (escaped && text[index] === '\\') { index = Math.min(index + 2, text.length); continue }
        if (text[index++] === quote) {
          if (text[index] === quote) index++
          else break
        }
      }
    } else if (text[index] === '$') {
      const delimiter = text.slice(index).match(/^\$(?:[A-Za-z_]\w*)?\$/)?.[0]
      if (!delimiter) { index++; continue }
      const close = text.indexOf(delimiter, index + delimiter.length)
      index = close < 0 ? text.length : close + delimiter.length
    } else { index++; continue }
    protectedAt.fill(1, start, index)
  }
  return protectedAt
}

export function tidySqlWhitespace(text: string): string {
  const protectedAt = protectedCharacters(text)
  let offset = 0
  return text.split('\n').map((line) => {
    let end = line.length
    while (end > 0 && /[\t ]/.test(line[end - 1]!) && !protectedAt[offset + end - 1]) end--
    let leading = true
    let result = ''
    for (let index = 0; index < end; index++) {
      const character = line[index]!
      if (leading && character === '\t' && !protectedAt[offset + index]) result += '  '
      else result += character
      if (character !== ' ' && character !== '\t') leading = false
    }
    offset += line.length + 1
    return result
  }).join('\n')
}

export function findMatches(text: string, query: string): number[] {
  if (!query) return []
  const result: number[] = []
  // A literal regex preserves source offsets for non-ASCII case conversions.
  const pattern = new RegExp(query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'gi')
  for (const match of text.matchAll(pattern)) result.push(match.index!)
  return result
}

export function lineSelection(text: string, requested: number) {
  const lines = text.split('\n')
  const line = Math.max(1, Math.min(lines.length, Math.floor(requested) || 1))
  const start = lines.slice(0, line - 1).reduce((offset, value) => offset + value.length + 1, 0)
  return { start, end: start + lines[line - 1]!.length, line }
}

export function sqlParameterAt(text: string, position: number): string | null {
  const protectedAt = protectedCharacters(text)
  for (const match of text.matchAll(/(?<!:):([A-Za-z_]\w*)/g)) {
    const start = match.index!
    if (!protectedAt[start] && position >= start && position <= start + match[0].length) return match[1]!
  }
  return null
}

export function statementStartLine(text: string, statementIndex: number): number {
  const protectedAt = protectedCharacters(text)
  let current = 0
  let line = 1
  let started = false
  for (let index = 0; index < text.length; index++) {
    if (text[index] === '\n') line++
    if (protectedAt[index]) continue
    if (text[index] === ';') { started = false; continue }
    if (!started && !/\s/.test(text[index]!)) {
      started = true
      current++
      if (current === statementIndex) return line
    }
  }
  return 1
}

export function formatJson(text: string): { formatted: string; changed: boolean; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) return { formatted: '', changed: text !== '' }
  try {
    const parsed = JSON.parse(trimmed)
    const formatted = JSON.stringify(parsed, null, 2)
    return { formatted, changed: formatted !== text }
  } catch (err) {
    return {
      formatted: text,
      changed: false,
      error: err instanceof Error ? err.message : 'JSON 格式错误，无法解析'
    }
  }
}

export function minifyJson(text: string): { formatted: string; changed: boolean; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) return { formatted: '', changed: text !== '' }
  try {
    const parsed = JSON.parse(trimmed)
    const formatted = JSON.stringify(parsed)
    return { formatted, changed: formatted !== text }
  } catch (err) {
    return {
      formatted: text,
      changed: false,
      error: err instanceof Error ? err.message : 'JSON 格式错误，无法解析'
    }
  }
}

export const compactJson = minifyJson

export function formatSql(text: string): { formatted: string; changed: boolean; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) return { formatted: '', changed: text !== '' }
  try {
    let formatted = formatSqlString(trimmed, {
      language: 'postgresql',
      tabWidth: 2,
      keywordCase: 'upper',
      linesBetweenQueries: 2,
    })
    const protectedAt = protectedCharacters(formatted)
    formatted = formatted.replace(/([=><!]+):([a-zA-Z_]\w*)/g, (match, op, param, offset) =>
      protectedAt[offset] ? match : `${op} :${param}`
    )
    return { formatted, changed: formatted !== text }
  } catch {
    const fallback = tidySqlWhitespace(text)
    return {
      formatted: fallback,
      changed: fallback !== text,
      error: 'SQL 存在语法异常，已降级整理空白'
    }
  }
}

interface GroovyChunk {
  type: 'code' | 'string' | 'comment'
  raw: string
}

function scanGroovyChunks(text: string): { chunks: GroovyChunk[]; error?: string } {
  const chunks: GroovyChunk[] = []
  let i = 0
  const len = text.length
  let codeStart = 0

  function flushCode(end: number) {
    if (end > codeStart) {
      chunks.push({ type: 'code', raw: text.slice(codeStart, end) })
    }
  }

  while (i < len) {
    const ch = text[i]

    if (ch === '/' && text[i + 1] === '/') {
      flushCode(i)
      const start = i
      i += 2
      while (i < len && text[i] !== '\n') i++
      chunks.push({ type: 'comment', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    if (ch === '/' && text[i + 1] === '*') {
      flushCode(i)
      const start = i
      i += 2
      const end = text.indexOf('*/', i)
      if (end === -1) {
        return { chunks: [], error: '未闭合的多行注释' }
      }
      i = end + 2
      chunks.push({ type: 'comment', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    if (text.startsWith("'''", i)) {
      flushCode(i)
      const start = i
      i += 3
      let closed = false
      while (i < len) {
        if (text[i] === '\\') { i += 2; continue }
        if (text.startsWith("'''", i)) { i += 3; closed = true; break }
        i++
      }
      if (!closed) return { chunks: [], error: '未闭合的三引号字符串' }
      chunks.push({ type: 'string', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    if (text.startsWith('"""', i)) {
      flushCode(i)
      const start = i
      i += 3
      let closed = false
      while (i < len) {
        if (text[i] === '\\') { i += 2; continue }
        if (text.startsWith('"""', i)) { i += 3; closed = true; break }
        i++
      }
      if (!closed) return { chunks: [], error: '未闭合的三双引号字符串' }
      chunks.push({ type: 'string', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    if (ch === "'") {
      flushCode(i)
      const start = i
      i++
      let closed = false
      while (i < len) {
        if (text[i] === '\\') { i += 2; continue }
        if (text[i] === '\n') return { chunks: [], error: '单引号字符串包含未转义换行' }
        if (text[i] === "'") { i++; closed = true; break }
        i++
      }
      if (!closed) return { chunks: [], error: '未闭合的单引号字符串' }
      chunks.push({ type: 'string', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    if (ch === '"') {
      flushCode(i)
      const start = i
      i++
      let closed = false
      while (i < len) {
        if (text[i] === '\\') { i += 2; continue }
        if (text[i] === '\n') return { chunks: [], error: '双引号字符串包含未转义换行' }
        if (text[i] === '"') { i++; closed = true; break }
        i++
      }
      if (!closed) return { chunks: [], error: '未闭合的双引号字符串' }
      chunks.push({ type: 'string', raw: text.slice(start, i) })
      codeStart = i
      continue
    }

    i++
  }

  flushCode(len)
  return { chunks }
}

function checkBracketBalance(chunks: GroovyChunk[]): { error?: string } {
  const stack: string[] = []
  const pairs: Record<string, string> = { '(': ')', '[': ']', '{': '}' }

  for (const chunk of chunks) {
    if (chunk.type !== 'code') continue
    for (let i = 0; i < chunk.raw.length; i++) {
      const c = chunk.raw[i]
      if (c === '(' || c === '[' || c === '{') {
        stack.push(c)
      } else if (c === ')' || c === ']' || c === '}') {
        if (!stack.length || pairs[stack.pop()!] !== c) {
          return { error: '括号不匹配' }
        }
      }
    }
  }

  if (stack.length > 0) {
    return { error: '未闭合的开括号' }
  }
  return {}
}

export function formatGroovy(text: string): { formatted: string; changed: boolean; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) return { formatted: '', changed: text !== '' }

  try {
    const { chunks, error: scanError } = scanGroovyChunks(trimmed)
    if (scanError || !chunks.length) {
      return { formatted: text, changed: false, error: scanError || '无法解析 Groovy 文本' }
    }

    // 包含任何注释或代码区域裸斜杠/美元slashy整体原文回退并提示无法安全格式化；勿扩大parser
    const hasComment = chunks.some(c => c.type === 'comment')
    const hasSlashOrDollarInCode = chunks.some(c => c.type === 'code' && (c.raw.includes('/') || c.raw.includes('$')))
    if (hasComment || hasSlashOrDollarInCode) {
      return {
        formatted: text,
        changed: false,
        error: '包含注释或特殊斜杠/美元语法，已保留原文'
      }
    }

    const { error: bracketError } = checkBracketBalance(chunks)
    if (bracketError) {
      return { formatted: text, changed: false, error: bracketError }
    }

    // Conservative whitespace and indentation formatting:
    // 1. In top-level statements, separate trailing code after semicolon on same line onto a new line.
    // 2. In map literals [key:value, ...], format fields onto indented lines while preserving all tokens, comments, and strings.
    const formatted = formatConservative(chunks)
    return {
      formatted,
      changed: formatted !== text
    }
  } catch (err) {
    return {
      formatted: text,
      changed: false,
      error: err instanceof Error ? err.message : 'Groovy 格式化异常，已保留原文'
    }
  }
}

function formatConservative(chunks: GroovyChunk[]): string {
  // Reconstruct unified text with string/comment index markers so we can format safely
  let fullText = ''
  const isProtected: boolean[] = []

  for (const c of chunks) {
    const start = fullText.length
    fullText += c.raw
    const end = fullText.length
    const prot = c.type !== 'code'
    for (let k = start; k < end; k++) {
      isProtected[k] = prot
    }
  }

  // Phase 1: Separate statements at semicolons:
  // e.g. "def a=1;return [x:2]" -> "def a=1;\nreturn [x:2]"
  let afterSemicolon = ''
  let parenDepth = 0
  let bracketDepth = 0
  let braceDepth = 0

  for (let i = 0; i < fullText.length; i++) {
    const ch = fullText[i]
    if (isProtected[i]) {
      afterSemicolon += ch
      continue
    }

    if (ch === '(') parenDepth++
    else if (ch === ')') parenDepth = Math.max(0, parenDepth - 1)
    else if (ch === '[') bracketDepth++
    else if (ch === ']') bracketDepth = Math.max(0, bracketDepth - 1)
    else if (ch === '{') braceDepth++
    else if (ch === '}') braceDepth = Math.max(0, braceDepth - 1)

    afterSemicolon += ch

    if (ch === ';' && parenDepth === 0 && bracketDepth === 0) {
      // Check if there is non-whitespace following on the same line
      let j = i + 1
      while (j < fullText.length && (fullText[j] === ' ' || fullText[j] === '\t')) j++
      if (j < fullText.length && fullText[j] !== '\n' && fullText[j] !== '\r') {
        afterSemicolon += '\n'
        i = j - 1 // skip the trailing inline spaces
      }
    }
  }

  // Phase 2: Format Map literals
  // Re-scan afterSemicolon to protect strings/comments again
  const rescanned = scanGroovyChunks(afterSemicolon)
  if (rescanned.error || !rescanned.chunks.length) {
    return afterSemicolon
  }

  return formatMapsInChunks(rescanned.chunks)
}

function formatMapsInChunks(chunks: GroovyChunk[]): string {
  // Map formatting: find non-subscript brackets '[' that contain ':' at depth 0
  let text = ''
  const isProtected: boolean[] = []

  for (const c of chunks) {
    const start = text.length
    text += c.raw
    const end = text.length
    const prot = c.type !== 'code'
    for (let k = start; k < end; k++) {
      isProtected[k] = prot
    }
  }

  // Find bracket matching pairs
  const matching = new Map<number, number>()
  const stack: number[] = []

  for (let i = 0; i < text.length; i++) {
    if (isProtected[i]) continue
    if (text[i] === '[') {
      stack.push(i)
    } else if (text[i] === ']') {
      if (stack.length) {
        const open = stack.pop()!
        matching.set(open, i)
        matching.set(i, open)
      }
    }
  }

  function getWord(pos: number): string {
    let s = pos
    while (s >= 0 && /[a-zA-Z0-9_$]/.test(text[s])) s--
    return text.slice(s + 1, pos + 1)
  }

  function isIndexAccess(openIdx: number): boolean {
    let p = openIdx - 1
    while (p >= 0 && /\s/.test(text[p])) p--
    if (p < 0) return false
    if (text[p] === ')' || text[p] === ']') return true
    if (text[p] === '?') {
      let pp = p - 1
      while (pp >= 0 && /\s/.test(text[pp])) pp--
      if (pp < 0) return false
      const w = getWord(pp)
      return !!w && !['return', 'in', 'as', 'def', 'new'].includes(w)
    }
    const word = getWord(p)
    if (!word) return false
    if (['return', 'in', 'as', 'def', 'new'].includes(word)) return false
    return true
  }

  function formatRange(start: number, end: number, currentIndent: number): string {
    let out = ''
    let i = start

    while (i < end) {
      if (isProtected[i]) {
        out += text[i]
        i++
        continue
      }

      if (text[i] === '[') {
        const closeIdx = matching.get(i)
        if (closeIdx === undefined || isIndexAccess(i)) {
          out += '['
          i++
          continue
        }

        // Check if bracket contains Map colon ':' at direct depth
        let k = i + 1
        let pDepth = 0
        let bDepth = 0
        let cDepth = 0
        let tDepth = 0
        let hasMapColon = false

        while (k < closeIdx) {
          if (!isProtected[k]) {
            const ch = text[k]
            if (ch === '(') pDepth++
            else if (ch === ')') pDepth = Math.max(0, pDepth - 1)
            else if (ch === '[') bDepth++
            else if (ch === ']') bDepth = Math.max(0, bDepth - 1)
            else if (ch === '{') cDepth++
            else if (ch === '}') cDepth = Math.max(0, cDepth - 1)
            else if (pDepth === 0 && bDepth === 0 && cDepth === 0) {
              if (ch === '?') tDepth++
              else if (ch === ':') {
                if (tDepth > 0) tDepth--
                else { hasMapColon = true; break }
              }
            }
          }
          k++
        }

        // Check for empty map [:] or empty list []
        const innerTrimmed = text.slice(i + 1, closeIdx).trim()
        if (innerTrimmed === ':' || innerTrimmed === '') {
          out += '[' + innerTrimmed + ']'
          i = closeIdx + 1
          continue
        }

        if (!hasMapColon) {
          // Regular list, format nested expressions without splitting items unless already multi-line
          out += '[' + formatRange(i + 1, closeIdx, currentIndent) + ']'
          i = closeIdx + 1
          continue
        }

        // It is a Map literal!
        // Format entries onto indented lines
        const entryIndent = currentIndent + 2
        const entryIndentSpaces = ' '.repeat(entryIndent)
        const outerIndentSpaces = ' '.repeat(currentIndent)

        out += '[\n' + entryIndentSpaces

        let entryStart = i + 1
        let entryIdx = i + 1
        pDepth = 0
        bDepth = 0
        cDepth = 0
        tDepth = 0

        while (entryIdx < closeIdx) {
          if (!isProtected[entryIdx]) {
            const ch = text[entryIdx]
            if (ch === '(') pDepth++
            else if (ch === ')') pDepth = Math.max(0, pDepth - 1)
            else if (ch === '[') bDepth++
            else if (ch === ']') bDepth = Math.max(0, bDepth - 1)
            else if (ch === '{') cDepth++
            else if (ch === '}') cDepth = Math.max(0, cDepth - 1)
            else if (pDepth === 0 && bDepth === 0 && cDepth === 0) {
              if (ch === '?') tDepth++
              else if (ch === ':') {
                if (tDepth > 0) tDepth--
              } else if (ch === ',') {
                const rawEntry = text.slice(entryStart, entryIdx).trim()
                const hasMore = text.slice(entryIdx + 1, closeIdx).trim().length > 0
                if (rawEntry) {
                  out += formatSingleMapEntry(rawEntry, entryIndent) + (hasMore ? ',\n' + entryIndentSpaces : ',\n')
                } else {
                  out += (hasMore ? ',\n' + entryIndentSpaces : ',\n')
                }
                entryStart = entryIdx + 1
              }
            }
          }
          entryIdx++
        }

        if (entryStart < closeIdx) {
          const rawLast = text.slice(entryStart, closeIdx).trim()
          if (rawLast) {
            out += formatSingleMapEntry(rawLast, entryIndent) + '\n'
          }
        }

        out += outerIndentSpaces + ']'
        i = closeIdx + 1
        continue
      }

      out += text[i]
      i++
    }

    return out
  }

  function formatSingleMapEntry(entryText: string, indent: number): string {
    const entryChunks = scanGroovyChunks(entryText)
    if (entryChunks.error) return entryText

    let fullEntry = ''
    const isProt: boolean[] = []
    for (const c of entryChunks.chunks) {
      const s = fullEntry.length
      fullEntry += c.raw
      const e = fullEntry.length
      const p = c.type !== 'code'
      for (let k = s; k < e; k++) isProt[k] = p
    }

    let colonPos = -1
    let pD = 0
    let bD = 0
    let cD = 0
    let tD = 0

    for (let k = 0; k < fullEntry.length; k++) {
      if (!isProt[k]) {
        const ch = fullEntry[k]
        if (ch === '(') pD++
        else if (ch === ')') pD = Math.max(0, pD - 1)
        else if (ch === '[') bD++
        else if (ch === ']') bD = Math.max(0, bD - 1)
        else if (ch === '{') cD++
        else if (ch === '}') cD = Math.max(0, cD - 1)
        else if (pD === 0 && bD === 0 && cD === 0) {
          if (ch === '?') tD++
          else if (ch === ':') {
            if (tD > 0) tD--
            else { colonPos = k; break }
          }
        }
      }
    }

    if (colonPos === -1) {
      return entryText
    }

    const key = fullEntry.slice(0, colonPos).trim()
    const val = fullEntry.slice(colonPos + 1).trim()

    // If value contains a nested map, format it with inner indentation
    const valChunks = scanGroovyChunks(val)
    if (!valChunks.error && valChunks.chunks.length) {
      const formattedVal = formatMapsInChunksNested(valChunks.chunks, indent)
      return `${key}: ${formattedVal}`
    }

    return `${key}: ${val}`
  }

  function formatMapsInChunksNested(nestedChunks: GroovyChunk[], indent: number): string {
    let t = ''
    for (const c of nestedChunks) t += c.raw
    if (t.trim().startsWith('[')) {
      return formatRangeNested(t, indent)
    }
    return t
  }

  function formatRangeNested(nestedText: string, indent: number): string {
    const rescanned = scanGroovyChunks(nestedText)
    if (rescanned.error || !rescanned.chunks.length) return nestedText

    let textN = ''
    const isProtN: boolean[] = []
    for (const c of rescanned.chunks) {
      const s = textN.length
      textN += c.raw
      const e = textN.length
      const p = c.type !== 'code'
      for (let k = s; k < e; k++) isProtN[k] = p
    }

    const matchN = new Map<number, number>()
    const stk: number[] = []
    for (let i = 0; i < textN.length; i++) {
      if (isProtN[i]) continue
      if (textN[i] === '[') stk.push(i)
      else if (textN[i] === ']') {
        if (stk.length) {
          const o = stk.pop()!
          matchN.set(o, i)
          matchN.set(i, o)
        }
      }
    }

    function isIndexAccessN(openIdx: number): boolean {
      let p = openIdx - 1
      while (p >= 0 && /\s/.test(textN[p])) p--
      if (p < 0) return false
      if (textN[p] === ')' || textN[p] === ']') return true
      if (textN[p] === '?') {
        let pp = p - 1
        while (pp >= 0 && /\s/.test(textN[pp])) pp--
        if (pp < 0) return false
        let s = pp
        while (s >= 0 && /[a-zA-Z0-9_$]/.test(textN[s])) s--
        const w = textN.slice(s + 1, pp + 1)
        return !!w && !['return', 'in', 'as', 'def', 'new'].includes(w)
      }
      let s = p
      while (s >= 0 && /[a-zA-Z0-9_$]/.test(textN[s])) s--
      const word = textN.slice(s + 1, p + 1)
      if (!word) return false
      if (['return', 'in', 'as', 'def', 'new'].includes(word)) return false
      return true
    }

    let out = ''
    let i = 0
    while (i < textN.length) {
      if (isProtN[i]) {
        out += textN[i]
        i++
        continue
      }
      if (textN[i] === '[') {
        const closeIdx = matchN.get(i)
        if (closeIdx === undefined || isIndexAccessN(i)) {
          out += '['
          i++
          continue
        }

        const innerTrim = textN.slice(i + 1, closeIdx).trim()
        if (innerTrim === ':' || innerTrim === '') {
          out += '[' + innerTrim + ']'
          i = closeIdx + 1
          continue
        }

        let k = i + 1
        let pD = 0; let bD = 0; let cD = 0; let tD = 0
        let hasCol = false
        while (k < closeIdx) {
          if (!isProtN[k]) {
            const ch = textN[k]
            if (ch === '(') pD++
            else if (ch === ')') pD = Math.max(0, pD - 1)
            else if (ch === '[') bD++
            else if (ch === ']') bD = Math.max(0, bD - 1)
            else if (ch === '{') cD++
            else if (ch === '}') cD = Math.max(0, cD - 1)
            else if (pD === 0 && bD === 0 && cD === 0) {
              if (ch === '?') tD++
              else if (ch === ':') {
                if (tD > 0) tD--
                else { hasCol = true; break }
              }
            }
          }
          k++
        }

        if (!hasCol) {
          out += '[' + innerTrim + ']'
          i = closeIdx + 1
          continue
        }

        const entryIndent = indent + 2
        const entrySpaces = ' '.repeat(entryIndent)
        const outerSpaces = ' '.repeat(indent)

        out += '[\n' + entrySpaces
        let eStart = i + 1
        let eIdx = i + 1
        pD = 0; bD = 0; cD = 0; tD = 0

        while (eIdx < closeIdx) {
          if (!isProtN[eIdx]) {
            const ch = textN[eIdx]
            if (ch === '(') pD++
            else if (ch === ')') pD = Math.max(0, pD - 1)
            else if (ch === '[') bD++
            else if (ch === ']') bD = Math.max(0, bD - 1)
            else if (ch === '{') cD++
            else if (ch === '}') cD = Math.max(0, cD - 1)
            else if (pD === 0 && bD === 0 && cD === 0) {
              if (ch === '?') tD++
              else if (ch === ':') {
                if (tD > 0) tD--
              } else if (ch === ',') {
                const rawEntry = textN.slice(eStart, eIdx).trim()
                const hasMore = textN.slice(eIdx + 1, closeIdx).trim().length > 0
                if (rawEntry) {
                  out += formatSingleMapEntry(rawEntry, entryIndent) + (hasMore ? ',\n' + entrySpaces : ',\n')
                } else {
                  out += (hasMore ? ',\n' + entrySpaces : ',\n')
                }
                eStart = eIdx + 1
              }
            }
          }
          eIdx++
        }

        if (eStart < closeIdx) {
          const rawLast = textN.slice(eStart, closeIdx).trim()
          if (rawLast) {
            out += formatSingleMapEntry(rawLast, entryIndent) + '\n'
          }
        }

        out += outerSpaces + ']'
        i = closeIdx + 1
        continue
      }

      out += textN[i]
      i++
    }

    return out
  }

  let formatted = formatRange(0, text.length, 0)
  formatted = normalizeStatementSpacing(formatted)
  return formatted
}

function normalizeStatementSpacing(text: string): string {
  const scan = scanGroovyChunks(text)
  if (scan.error || !scan.chunks.length) return text

  let out = ''
  for (const chunk of scan.chunks) {
    if (chunk.type !== 'code') {
      out += chunk.raw
      continue
    }

    let code = chunk.raw
    // def var= -> def var = (use [ \t]+ so def\nx is not merged)
    code = code.replace(/\bdef[ \t]+([a-zA-Z_$][a-zA-Z0-9_$]*)=/g, 'def $1 = ')
    // Ternary in statement: ? null :
    code = code.replace(/([a-zA-Z0-9_$)\]])\?([a-zA-Z0-9_$'"])/g, '$1 ? $2')
    code = code.replace(/(\?\s*[^:\n]+?):([a-zA-Z0-9_$'"])/g, '$1 : $2')
    out += code
  }
  return out
}
