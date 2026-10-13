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
    formatted = formatted.replace(/([=><!]+):([a-zA-Z_]\w*)/g, '$1 :$2')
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
