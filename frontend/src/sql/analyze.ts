import type { HttpMethod } from '../types'

export interface StatementView {
  index: number
  readWrite: '读' | '写' | '不支持'
  verb: string
  where: '有' | '没有' | '—'
  /** 写入句显示影响行数上限；读句不适用 */
  maxAffectText: string
}

export interface ScriptAnalysis {
  statements: StatementView[]
  errors: string[]
}

interface Token {
  text: string
  depth: number
  quoted: boolean
  kind: 'word' | 'punct' | 'star'
}

const WRITE_WORDS = new Set(['INSERT', 'UPDATE', 'DELETE', 'MERGE'])
const DDL_WORDS = new Set(['CREATE', 'DROP', 'ALTER', 'GRANT', 'REVOKE', 'TRUNCATE', 'COMMENT', 'VACUUM', 'REINDEX'])
const SCRIPT_START = new Set(['DEF', 'PRINTLN', 'FUNCTION', 'IMPORT', 'CLASS', 'PACKAGE', 'VAR', 'LET', 'CONST', 'GROOVY', 'DO'])

function isIdentChar(ch: string): boolean {
  return /[A-Za-z0-9_]/.test(ch)
}

/** 注释、字符串、美元引用、转义字符串。引用标识符单独处理。返回跳过后的下标，不是这些就返回 -1。 */
function skipDecor(sql: string, i: number, prev: string): number {
  const n = sql.length
  const c = sql[i]
  const next = i + 1 < n ? sql[i + 1] : ''
  if (c === '-' && next === '-') {
    let j = i + 2
    while (j < n && sql[j] !== '\n') j++
    return j
  }
  if (c === '/' && next === '*') {
    let j = i + 2
    let depth = 1
    while (j < n && depth > 0) {
      if (sql[j] === '/' && sql[j + 1] === '*') { depth++; j += 2 }
      else if (sql[j] === '*' && sql[j + 1] === '/') { depth--; j += 2 }
      else j++
    }
    return Math.min(n, j)
  }
  if ((c === 'E' || c === 'e') && next === "'" && !isIdentChar(prev)) {
    let j = i + 2
    while (j < n) {
      if (sql[j] === '\\') {
        j += 2
        continue
      }
      if (sql[j] === "'" && sql[j + 1] === "'") {
        j += 2
        continue
      }
      if (sql[j] === "'") return j + 1
      j++
    }
    return n
  }
  if (c === "'") {
    let j = i + 1
    while (j < n) {
      if (sql[j] === "'" && sql[j + 1] === "'") {
        j += 2
        continue
      }
      if (sql[j] === "'") return j + 1
      j++
    }
    return n
  }
  if (c === '$') {
    const m = /^\$([A-Za-z_][A-Za-z0-9_]*)?\$/.exec(sql.slice(i))
    if (m) {
      const tag = m[0]
      const end = sql.indexOf(tag, i + tag.length)
      return end === -1 ? n : end + tag.length
    }
  }
  return -1
}

function hasCode(sql: string): boolean {
  let prev = ''
  for (let i = 0; i < sql.length;) {
    const skipped = skipDecor(sql, i, prev)
    if (skipped !== -1) {
      prev = sql[skipped - 1] ?? ''
      i = skipped
      continue
    }
    if (sql[i] === '"') {
      i++
      while (i < sql.length) {
        if (sql[i] === '"' && sql[i + 1] === '"') {
          i += 2
          continue
        }
        if (sql[i] === '"') {
          i++
          break
        }
        i++
      }
      prev = '"'
      continue
    }
    if (!/\s/.test(sql[i])) return true
    prev = sql[i]
    i++
  }
  return false
}

export function splitSql(sql: string): string[] {
  const parts: string[] = []
  let start = 0
  let prev = ''
  let i = 0
  while (i < sql.length) {
    const skipped = skipDecor(sql, i, prev)
    if (skipped !== -1) {
      prev = sql[skipped - 1] ?? ''
      i = skipped
      continue
    }
    if (sql[i] === '"') {
      i++
      while (i < sql.length) {
        if (sql[i] === '"' && sql[i + 1] === '"') {
          i += 2
          continue
        }
        if (sql[i] === '"') {
          i++
          break
        }
        i++
      }
      prev = '"'
      continue
    }
    if (sql[i] === ';') {
      const piece = sql.slice(start, i).trim()
      if (piece && hasCode(piece)) parts.push(piece)
      i++
      start = i
      prev = ';'
      continue
    }
    prev = sql[i]
    i++
  }
  const tail = sql.slice(start).trim()
  if (tail && hasCode(tail)) parts.push(tail)
  return parts
}

function tokenize(sql: string): Token[] {
  const tokens: Token[] = []
  let depth = 0
  let prev = ''
  let i = 0
  while (i < sql.length) {
    const skipped = skipDecor(sql, i, prev)
    if (skipped !== -1) {
      prev = sql[skipped - 1] ?? ''
      i = skipped
      continue
    }
    const c = sql[i]
    if (c === '"') {
      let j = i + 1
      let text = ''
      while (j < sql.length) {
        if (sql[j] === '"' && sql[j + 1] === '"') {
          text += '"'
          j += 2
          continue
        }
        if (sql[j] === '"') {
          j++
          break
        }
        text += sql[j]
        j++
      }
      tokens.push({ text, depth, quoted: true, kind: 'word' })
      prev = '"'
      i = j
      continue
    }
    if (/\s/.test(c)) {
      prev = c
      i++
      continue
    }
    if (c === '(') {
      tokens.push({ text: '(', depth, quoted: false, kind: 'punct' })
      depth++
      prev = c
      i++
      continue
    }
    if (c === ')') {
      depth = Math.max(0, depth - 1)
      tokens.push({ text: ')', depth, quoted: false, kind: 'punct' })
      prev = c
      i++
      continue
    }
    if (c === '*') {
      tokens.push({ text: '*', depth, quoted: false, kind: 'star' })
      prev = c
      i++
      continue
    }
    if (c === '.' || c === ',' || c === '=' || c === '<' || c === '>' || c === '+' || c === '-' || c === '/' || c === '%') {
      tokens.push({ text: c, depth, quoted: false, kind: 'punct' })
      prev = c
      i++
      continue
    }
    if (/[A-Za-z_\u0080-\uFFFF]/.test(c)) {
      let j = i + 1
      while (j < sql.length && /[A-Za-z0-9_$\u0080-\uFFFF]/.test(sql[j])) j++
      tokens.push({ text: sql.slice(i, j), depth, quoted: false, kind: 'word' })
      prev = sql[j - 1] ?? c
      i = j
      continue
    }
    if (/[0-9]/.test(c)) {
      let j = i + 1
      while (j < sql.length && /[0-9.]/.test(sql[j])) j++
      prev = sql[j - 1] ?? c
      i = j
      continue
    }
    prev = c
    i++
  }
  return tokens
}

function word(token: Token | undefined): string {
  if (!token || token.quoted || token.kind !== 'word') return ''
  return token.text.toUpperCase()
}

function commandIndexes(tokens: Token[], verbs: Set<string>): number[] {
  const found: number[] = []
  for (let i = 0; i < tokens.length; i++) {
    if (!verbs.has(word(tokens[i]))) continue
    // 句首，或括号后（WITH ... AS (UPDATE ...)），避免把列名 update 当成命令
    if (i === 0 || tokens[i - 1]?.text === '(') found.push(i)
  }
  return found
}

function writesMissingWhere(tokens: Token[]): string[] {
  const missing: string[] = []
  for (const i of commandIndexes(tokens, new Set(['UPDATE', 'DELETE']))) {
    const verb = word(tokens[i])
    const depth = tokens[i].depth
    let hasWhere = false
    for (let j = i + 1; j < tokens.length; j++) {
      if (tokens[j].depth < depth) break
      if (tokens[j].depth === depth && word(tokens[j]) === 'WHERE') {
        hasWhere = true
        break
      }
    }
    if (!hasWhere) missing.push(verb)
  }
  return missing
}

const SELECT_END = new Set([
  'FROM', 'WHERE', 'GROUP', 'HAVING', 'WINDOW', 'ORDER', 'LIMIT', 'OFFSET', 'FETCH', 'UNION', 'EXCEPT', 'INTERSECT', 'FOR', 'RETURNING',
])

function listIssues(tokens: Token[], keyword: 'SELECT' | 'RETURNING'): string[] {
  const issues: string[] = []
  for (let i = 0; i < tokens.length; i++) {
    if (word(tokens[i]) !== keyword) continue
    const depth = tokens[i].depth
    let k = i + 1
    if (keyword === 'SELECT' && (word(tokens[k]) === 'DISTINCT' || word(tokens[k]) === 'ALL')) k++
    const items: Token[][] = []
    let current: Token[] = []
    const flush = () => {
      if (current.length) items.push(current)
      current = []
    }
    for (; k < tokens.length; k++) {
      const t = tokens[k]
      if (t.depth < depth) break
      if (t.depth === depth && t.kind === 'word' && SELECT_END.has(word(t)) && keyword === 'SELECT') break
      if (t.depth === depth && t.text === ',' && t.kind === 'punct') {
        flush()
        continue
      }
      current.push(t)
    }
    flush()
    const names: string[] = []
    items.forEach((item, itemIndex) => {
      const base = item.filter((t) => t.depth === depth)
      const star = base.find((t) => t.kind === 'star')
      if (star) {
        issues.push(keyword === 'SELECT' ? 'SELECT 用了星号，必须写明返回字段' : 'RETURNING 用了星号，必须写明返回字段')
        return
      }
      let alias = ''
      let quotedAlias = false
      for (let n = 0; n < base.length; n++) {
        if (word(base[n]) === 'AS' && base[n + 1] && base[n + 1].kind === 'word') {
          alias = base[n + 1].text
          quotedAlias = base[n + 1].quoted
          break
        }
      }
      if (!alias) {
        const words = base.filter((t) => t.kind === 'word')
        const onlyCall = words.length === 1 && base.some((t) => t.text === '(')
        const dotted = base.every((t) => t.kind === 'word' || t.text === '.')
        if (onlyCall || dotted) {
          const last = words[words.length - 1]
          if (last) {
            alias = last.text
            quotedAlias = last.quoted
          }
        }
      }
      if (!alias) alias = `#expr${itemIndex}`
      names.push(quotedAlias ? `q:${alias}` : `u:${alias.toLowerCase()}`)
    })
    const seen = new Set<string>()
    for (const name of names) {
      if (name.startsWith('#expr')) continue
      if (seen.has(name)) {
        const show = name.slice(2)
        issues.push(`返回列名重复：${show}。要用 AS 区分`)
      }
      seen.add(name)
    }
  }
  return issues
}

function insertMissingColumns(tokens: Token[]): boolean {
  let missing = false
  for (let i = 0; i < tokens.length; i++) {
    if (word(tokens[i]) !== 'INSERT') continue
    let k = i + 1
    if (word(tokens[k]) === 'INTO') k++
    if (tokens[k]?.kind === 'word') {
      k++
      while (tokens[k]?.text === '.' && tokens[k + 1]?.kind === 'word') k += 2
    }
    if (word(tokens[k]) === 'AS') {
      k++
      if (tokens[k]?.kind === 'word') k++
    } else if (tokens[k]?.kind === 'word' && !['VALUES', 'SELECT', 'DEFAULT', 'TABLE', 'OVERRIDING'].includes(word(tokens[k]))) {
      k++
    }
    if (tokens[k]?.text === '(') {
      const depth = tokens[k].depth
      let m = k + 1
      let any = false
      for (; m < tokens.length; m++) {
        if (tokens[m].text === ')' && tokens[m].depth === depth) break
        if (tokens[m].kind === 'word') any = true
      }
      if (!any) missing = true
    } else {
      missing = true
    }
  }
  return missing
}

function hasSecret(sql: string): boolean {
  if (/postgres(?:ql)?:\/\/[^/\s:@]+:[^/\s@]+@/i.test(sql)) return true
  if (/(?<!:)\b(?:password|passwd|pwd)\b\s*(?:=|\s)\s*'(?:[^']|'')*'/i.test(sql)) return true
  if (/(?<!:)\b(?:password|passwd|pwd)\b\s*(?:=|\s)\s*"(?:[^"]|"")*"/i.test(sql)) return true
  if (/\bidentified\s+by\b/i.test(sql)) return true
  return false
}

function containsGroovy(sql: string, tokens: Token[]): boolean {
  if (sql.includes('<%') || sql.includes('%>')) return true
  return tokens.some((t) => !t.quoted && t.kind === 'word' && t.text.toLowerCase() === 'groovy')
}

function classify(tokens: Token[]): { verb: string; bucket: 'read' | 'write' | 'ddl' | 'txn' | 'script' | 'table' | 'unknown' } {
  const first = word(tokens[0])
  const second = word(tokens[1])
  if (first === 'START' && second === 'TRANSACTION') return { verb: 'START TRANSACTION', bucket: 'txn' }
  if (first === 'BEGIN' || first === 'COMMIT' || first === 'ROLLBACK' || first === 'SAVEPOINT') {
    return { verb: first, bucket: 'txn' }
  }
  if (first === 'END' && (second === 'TRANSACTION' || second === 'WORK')) return { verb: 'END', bucket: 'txn' }
  if (DDL_WORDS.has(first)) return { verb: first, bucket: 'ddl' }
  if (SCRIPT_START.has(first)) return { verb: first, bucket: 'script' }
  if (first === 'TABLE') return { verb: 'TABLE', bucket: 'table' }
  const writeAt = commandIndexes(tokens, WRITE_WORDS)
  if (first === 'WITH') return { verb: 'WITH', bucket: writeAt.length ? 'write' : 'read' }
  if (writeAt.length) {
    const verb = word(tokens[writeAt[0]])
    return { verb, bucket: 'write' }
  }
  if (first === 'SELECT' || first === 'VALUES' || first === 'SHOW' || first === 'EXPLAIN') {
    return { verb: first, bucket: 'read' }
  }
  return { verb: first || '未知', bucket: 'unknown' }
}

function topWhere(tokens: Token[]): boolean {
  return tokens.some((t) => t.depth === 0 && word(t) === 'WHERE')
}

export function extractBinds(sql: string): string[] {
  const names: string[] = []
  let prev = ''
  let i = 0
  while (i < sql.length) {
    const skipped = skipDecor(sql, i, prev)
    if (skipped !== -1) {
      prev = sql[skipped - 1] ?? ''
      i = skipped
      continue
    }
    if (sql[i] === '"') {
      i++
      while (i < sql.length) {
        if (sql[i] === '"' && sql[i + 1] === '"') {
          i += 2
          continue
        }
        if (sql[i] === '"') {
          i++
          break
        }
        i++
      }
      prev = '"'
      continue
    }
    if (sql[i] === ':' && sql[i + 1] !== ':' && sql[i - 1] !== ':') {
      const m = /^[A-Za-z_][A-Za-z0-9_]*/.exec(sql.slice(i + 1))
      if (m) {
        names.push(m[0])
        i += 1 + m[0].length
        prev = m[0].slice(-1)
        continue
      }
    }
    prev = sql[i]
    i++
  }
  return names
}

export function scriptParams(sql: string): string[] {
  const names: string[] = []
  const seen = new Set<string>()
  for (const name of extractBinds(sql)) {
    if (seen.has(name)) continue
    seen.add(name)
    names.push(name)
  }
  return names
}

export function analyzeScript(sql: string, opts: {
  method: HttpMethod
  maxAffectedRows: number
}): ScriptAnalysis {
  const pieces = splitSql(sql)
  const errors: string[] = []
  const statements: StatementView[] = pieces.map((text, idx) => {
    const index = idx + 1
    const tokens = tokenize(text)
    const info = classify(tokens)
    const missingWhere = writesMissingWhere(tokens)
    const isWrite = info.bucket === 'write' || missingWhere.length > 0
    let readWrite: StatementView['readWrite'] = isWrite ? '写' : '读'
    let where: StatementView['where'] = '—'
    if (missingWhere.length) where = '没有'
    else if (tokens.some((t) => word(t) === 'UPDATE' || word(t) === 'DELETE')) where = '有'
    else if (info.bucket === 'read' || info.bucket === 'write') where = topWhere(tokens) ? '有' : '没有'

    if (info.bucket === 'ddl' || info.bucket === 'txn' || info.bucket === 'script' || info.bucket === 'table' || info.bucket === 'unknown') {
      readWrite = '不支持'
    }

    if (missingWhere.length) {
      errors.push(`第 ${index} 句是 ${missingWhere.join('、')}，没有 WHERE，不能保存。`)
    }
    if (info.bucket === 'ddl') {
      errors.push(`第 ${index} 句是 ${info.verb}，本期不能写建表、删表、改权限这类语句。`)
    }
    if (info.bucket === 'txn') {
      errors.push(`第 ${index} 句是 ${info.verb}，事务由平台管理，脚本里不能写 BEGIN / COMMIT / ROLLBACK。`)
    }
    if (info.bucket === 'script' || containsGroovy(text, tokens)) {
      errors.push(`第 ${index} 句本期不支持 Groovy 或额外脚本语言，不会执行。`)
    }
    if (info.bucket === 'table') {
      errors.push(`第 ${index} 句用了 TABLE，没有写明返回字段。`)
    }
    if (info.bucket === 'unknown') {
      errors.push(`第 ${index} 句无法识别为业务 SQL，本期不支持。`)
    }
    for (const issue of listIssues(tokens, 'SELECT')) {
      errors.push(`第 ${index} 句${issue}。`)
    }
    for (const issue of listIssues(tokens, 'RETURNING')) {
      errors.push(`第 ${index} 句${issue}。`)
    }
    if (insertMissingColumns(tokens)) {
      errors.push(`第 ${index} 句的 INSERT 没有写明列名，不能保存。`)
    }
    if (hasSecret(text)) {
      errors.push(`第 ${index} 句里写了数据库账号或密码，不能保存。`)
    }
    if (opts.method === 'GET' && (isWrite || info.bucket === 'ddl')) {
      errors.push(`请求方式是 GET，第 ${index} 句有写入或管理命令，只能只读。保存和测试都会拒绝。`)
    }
    return {
      index,
      readWrite,
      verb: info.verb || (isWrite ? '写入' : '读取'),
      where: info.bucket === 'ddl' || info.bucket === 'txn' || info.bucket === 'script' ? '—' : where,
      maxAffectText: isWrite && info.bucket !== 'ddl' && info.bucket !== 'txn' && info.bucket !== 'script'
        ? String(opts.maxAffectedRows)
        : '—',
    }
  })
  return { statements, errors }
}

/** 设计页出参预览：优先 RETURNING 列名；没有则尝试顶层 SELECT 列表。仅展示用。 */
export function previewOutputColumns(sql: string): string[] {
  const names: string[] = []
  const seen = new Set<string>()
  const addName = (raw: string) => {
    let s = raw.trim()
    if (!s || s === '*') return
    const asMatch = /\bas\s+(?:"([^"]+)"|([A-Za-z_][A-Za-z0-9_]*))\s*$/i.exec(s)
    if (asMatch) s = asMatch[1] || asMatch[2] || s
    else {
      s = s.replace(/^\s*"[^"]+"\s*\.\s*/, '')
      const dotted = /(?:"([^"]+)"|([A-Za-z_][A-Za-z0-9_]*))\s*$/.exec(s)
      if (dotted) s = dotted[1] || dotted[2] || s
    }
    s = s.replace(/^"|"$/g, '').trim()
    if (!s || seen.has(s)) return
    seen.add(s)
    names.push(s)
  }
  const splitList = (chunk: string): string[] => {
    const parts: string[] = []
    let depth = 0
    let cur = ''
    for (let i = 0; i < chunk.length; i++) {
      const ch = chunk[i]
      if (ch === '(') depth++
      if (ch === ')') depth = Math.max(0, depth - 1)
      if (ch === ',' && depth === 0) {
        parts.push(cur)
        cur = ''
        continue
      }
      cur += ch
    }
    if (cur.trim()) parts.push(cur)
    return parts
  }
  const collect = (keyword: string) => {
    const re = new RegExp(`\\b${keyword}\\b([\\s\\S]*?)(?:;|$)`, 'gi')
    let m: RegExpExecArray | null
    while ((m = re.exec(sql)) !== null) {
      let body = m[1]
      if (keyword === 'SELECT') {
        const from = /\bFROM\b/i.exec(body)
        if (from) body = body.slice(0, from.index)
        body = body.replace(/^\s*(DISTINCT|ALL)\s+/i, '')
      }
      for (const part of splitList(body)) addName(part)
    }
  }
  collect('RETURNING')
  if (!names.length) collect('SELECT')
  return names
}
