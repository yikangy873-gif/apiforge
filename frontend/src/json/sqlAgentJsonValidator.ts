export interface JsonValidationResult {
  valid: boolean
  error?: string
}

const MAX_BYTES = 16 * 1024 // 16 KiB
const MAX_DEPTH = 16
const FORBIDDEN_KEYS = new Set(['__proto__', 'prototype', 'constructor'])

interface ASTNode {
  type: 'object' | 'array' | 'string' | 'number' | 'boolean' | 'null'
  keys?: string[]
  objectEntries?: { key: string; value: ASTNode }[]
  arrayItems?: ASTNode[]
}

class JsonScanner {
  private src: string
  private pos = 0
  private len: number

  constructor(src: string) {
    this.src = src
    this.len = src.length
  }

  private skipWhitespace() {
    while (this.pos < this.len) {
      const ch = this.src.charCodeAt(this.pos)
      if (ch === 0x20 || ch === 0x09 || ch === 0x0a || ch === 0x0d) {
        this.pos++
      } else {
        break
      }
    }
  }

  public parseRoot(): ASTNode {
    this.skipWhitespace()
    if (this.pos >= this.len) {
      throw new Error('JSON 文本不能为空')
    }
    const node = this.parseValue(1)
    this.skipWhitespace()
    if (this.pos < this.len) {
      throw new Error('JSON 包含尾随无效字符或存在多个根对象')
    }
    return node
  }

  private parseValue(depth: number): ASTNode {
    this.skipWhitespace()
    if (this.pos >= this.len) {
      throw new Error('未预期的 JSON 结束')
    }
    const ch = this.src[this.pos]
    if (ch === '{') {
      if (depth > MAX_DEPTH) {
        throw new Error(`JSON 示例最多嵌套 ${MAX_DEPTH} 层`)
      }
      return this.parseObject(depth)
    }
    if (ch === '[') {
      if (depth > MAX_DEPTH) {
        throw new Error(`JSON 示例最多嵌套 ${MAX_DEPTH} 层`)
      }
      return this.parseArray(depth)
    }
    if (ch === '"') {
      this.parseString()
      return { type: 'string' }
    }
    if (ch === '-' || (ch >= '0' && ch <= '9')) {
      this.parseNumber()
      return { type: 'number' }
    }
    if (this.src.startsWith('true', this.pos)) {
      this.pos += 4
      return { type: 'boolean' }
    }
    if (this.src.startsWith('false', this.pos)) {
      this.pos += 5
      return { type: 'boolean' }
    }
    if (this.src.startsWith('null', this.pos)) {
      this.pos += 4
      return { type: 'null' }
    }
    throw new Error(`位置 ${this.pos} 处存在语法错误: 无效字符 "${ch}"`)
  }

  private parseObject(depth: number): ASTNode {
    this.pos++ // consume '{'
    this.skipWhitespace()
    const keysSeen = new Set<string>()
    const entries: { key: string; value: ASTNode }[] = []

    if (this.pos < this.len && this.src[this.pos] === '}') {
      this.pos++
      return { type: 'object', keys: [], objectEntries: entries }
    }

    while (this.pos < this.len) {
      this.skipWhitespace()
      if (this.pos >= this.len || this.src[this.pos] !== '"') {
        throw new Error(`位置 ${this.pos} 处对象键必须使用双引号包裹的字符串`)
      }
      const key = this.parseString()
      if (FORBIDDEN_KEYS.has(key)) {
        throw new Error(`禁止使用的敏感属性键: "${key}"`)
      }
      if (keysSeen.has(key)) {
        throw new Error(`对象中存在重复的键: "${key}"`)
      }
      keysSeen.add(key)

      this.skipWhitespace()
      if (this.pos >= this.len || this.src[this.pos] !== ':') {
        throw new Error(`位置 ${this.pos} 处对象键后缺少冒号 ":"`)
      }
      this.pos++ // consume ':'

      const valNode = this.parseValue(depth + 1)
      entries.push({ key, value: valNode })

      this.skipWhitespace()
      if (this.pos >= this.len) {
        throw new Error('对象未正确闭合，缺少 "}"')
      }
      const nextCh = this.src[this.pos]
      if (nextCh === '}') {
        this.pos++
        return { type: 'object', keys: Array.from(keysSeen), objectEntries: entries }
      }
      if (nextCh === ',') {
        this.pos++
        this.skipWhitespace()
        if (this.pos < this.len && this.src[this.pos] === '}') {
          throw new Error('对象末尾不允许有多余的逗号')
        }
      } else {
        throw new Error(`位置 ${this.pos} 处未预期的字符: "${nextCh}"，期望 "," 或 "}"`)
      }
    }
    throw new Error('对象未正确闭合，缺少 "}"')
  }

  private parseArray(depth: number): ASTNode {
    this.pos++ // consume '['
    this.skipWhitespace()
    const items: ASTNode[] = []

    if (this.pos < this.len && this.src[this.pos] === ']') {
      this.pos++
      return { type: 'array', arrayItems: items }
    }

    while (this.pos < this.len) {
      const itemNode = this.parseValue(depth + 1)
      items.push(itemNode)

      this.skipWhitespace()
      if (this.pos >= this.len) {
        throw new Error('数组未正确闭合，缺少 "]"')
      }
      const nextCh = this.src[this.pos]
      if (nextCh === ']') {
        this.pos++
        return { type: 'array', arrayItems: items }
      }
      if (nextCh === ',') {
        this.pos++
        this.skipWhitespace()
        if (this.pos < this.len && this.src[this.pos] === ']') {
          throw new Error('数组末尾不允许有多余的逗号')
        }
      } else {
        throw new Error(`位置 ${this.pos} 处未预期的字符: "${nextCh}"，期望 "," 或 "]"`)
      }
    }
    throw new Error('数组未正确闭合，缺少 "]"')
  }

  private parseString(): string {
    this.pos++ // consume opening '"'
    let str = ''
    while (this.pos < this.len) {
      const ch = this.src[this.pos]
      if (ch === '"') {
        this.pos++
        return str
      }
      if (ch === '\\') {
        this.pos++
        if (this.pos >= this.len) {
          throw new Error('未完成的转义字符')
        }
        const esc = this.src[this.pos]
        if (esc === '"' || esc === '\\' || esc === '/') {
          str += esc
          this.pos++
        } else if (esc === 'b') {
          str += '\b'
          this.pos++
        } else if (esc === 'f') {
          str += '\f'
          this.pos++
        } else if (esc === 'n') {
          str += '\n'
          this.pos++
        } else if (esc === 'r') {
          str += '\r'
          this.pos++
        } else if (esc === 't') {
          str += '\t'
          this.pos++
        } else if (esc === 'u') {
          this.pos++
          if (this.pos + 4 > this.len) {
            throw new Error('未完成的 Unicode 转义序列')
          }
          const hex = this.src.substring(this.pos, this.pos + 4)
          if (!/^[0-9a-fA-F]{4}$/.test(hex)) {
            throw new Error(`无效的 Unicode 转义序列: \\u${hex}`)
          }
          str += String.fromCharCode(parseInt(hex, 16))
          this.pos += 4
        } else {
          throw new Error(`无效的转义字符: \\${esc}`)
        }
      } else if (ch.charCodeAt(0) < 0x20) {
        throw new Error(`字符串中包含未转义的控制字符 (0x${ch.charCodeAt(0).toString(16)})`)
      } else {
        str += ch
        this.pos++
      }
    }
    throw new Error('未闭合的字符串，缺少双引号')
  }

  private parseNumber() {
    const start = this.pos
    if (this.src[this.pos] === '-') {
      this.pos++
    }
    if (this.pos >= this.len) {
      throw new Error('无效的数字格式')
    }
    if (this.src[this.pos] === '0') {
      this.pos++
    } else if (this.src[this.pos] >= '1' && this.src[this.pos] <= '9') {
      while (this.pos < this.len && this.src[this.pos] >= '0' && this.src[this.pos] <= '9') {
        this.pos++
      }
    } else {
      throw new Error(`位置 ${this.pos} 处无效的数字开头`)
    }

    if (this.pos < this.len && this.src[this.pos] === '.') {
      this.pos++
      if (this.pos >= this.len || !(this.src[this.pos] >= '0' && this.src[this.pos] <= '9')) {
        throw new Error('小数部分缺少数字')
      }
      while (this.pos < this.len && this.src[this.pos] >= '0' && this.src[this.pos] <= '9') {
        this.pos++
      }
    }

    if (this.pos < this.len && (this.src[this.pos] === 'e' || this.src[this.pos] === 'E')) {
      this.pos++
      if (this.pos < this.len && (this.src[this.pos] === '+' || this.src[this.pos] === '-')) {
        this.pos++
      }
      if (this.pos >= this.len || !(this.src[this.pos] >= '0' && this.src[this.pos] <= '9')) {
        throw new Error('指数部分缺少数字')
      }
      while (this.pos < this.len && this.src[this.pos] >= '0' && this.src[this.pos] <= '9') {
        this.pos++
      }
    }
  }
}

const SEGMENT = /^[A-Za-z_][A-Za-z0-9_]{0,62}$/

function checkRequestNode(node: ASTNode, prefix = ''): string | null {
  if (node.type !== 'object') {
    return '请求示例必须是 JSON 对象'
  }
  for (const entry of node.objectEntries || []) {
    const key = entry.key
    const path = prefix ? `${prefix}.${key}` : key
    if (!SEGMENT.test(key) || FORBIDDEN_KEYS.has(key) || path.length > 512) {
      return `请求示例字段必须是安全的点分对象路径：${path}`
    }
    if (entry.value.type === 'array') {
      return `请求示例路径 ${path} 使用数组；当前仅支持标量参数`
    }
    if (entry.value.type === 'object') {
      const subErr = checkRequestNode(entry.value, path)
      if (subErr) return subErr
    }
  }
  return null
}

function validateObjectKeys(node: ASTNode): string | null {
  for (const entry of node.objectEntries || []) {
    const key = entry.key
    if (!key || key.trim().length === 0 || key.length > 128 || key.includes('.') || FORBIDDEN_KEYS.has(key)) {
      return '响应示例包含不支持的字段名'
    }
    for (let i = 0; i < key.length; i++) {
      const code = key.charCodeAt(i)
      if (code < 32 || code === 127) {
        return '响应示例包含不支持的字段名'
      }
    }
  }
  return null
}

function checkResponseNode(node: ASTNode): string | null {
  if (node.type === 'object') {
    const keyErr = validateObjectKeys(node)
    if (keyErr) return keyErr

    for (const entry of node.objectEntries || []) {
      const childErr = checkResponseNode(entry.value)
      if (childErr) return childErr
    }
    return null
  }

  if (node.type === 'array') {
    const items = node.arrayItems || []
    for (const item of items) {
      const itemErr = checkResponseNode(item)
      if (itemErr) return itemErr
    }
    return null
  }

  return null
}

/**
 * 校验请求示例 JSON 文本
 */
export function validateRequestJson(rawJson: string): JsonValidationResult {
  if (!rawJson || rawJson.trim().length === 0) {
    return { valid: true }
  }

  const byteLength = new TextEncoder().encode(rawJson).length
  if (byteLength > MAX_BYTES) {
    return { valid: false, error: `请求示例大小（${byteLength} 字节）超过 16 KiB 限制` }
  }

  try {
    const scanner = new JsonScanner(rawJson)
    const root = scanner.parseRoot()
    const shapeErr = checkRequestNode(root)
    if (shapeErr) {
      return { valid: false, error: shapeErr }
    }
    return { valid: true }
  } catch (err: unknown) {
    return { valid: false, error: err instanceof Error ? err.message : String(err) }
  }
}

/**
 * 校验响应示例 JSON 文本
 */
export function validateResponseJson(rawJson: string): JsonValidationResult {
  if (!rawJson || rawJson.trim().length === 0) {
    return { valid: true }
  }

  const byteLength = new TextEncoder().encode(rawJson).length
  if (byteLength > MAX_BYTES) {
    return { valid: false, error: `响应示例大小（${byteLength} 字节）超过 16 KiB 限制` }
  }

  try {
    const scanner = new JsonScanner(rawJson)
    const root = scanner.parseRoot()
    if (root.type !== 'object' && root.type !== 'array') {
      return { valid: false, error: '响应示例必须是 JSON 对象或对象数组' }
    }
    if (root.type === 'array') {
      const items = root.arrayItems || []
      if (items.length === 0) {
        return { valid: false, error: '响应示例若为数组，必须是非空的同结构对象数组' }
      }
      let firstRowTypes: Record<string, string> | null = null
      for (const item of items) {
        if (item.type !== 'object') {
          return { valid: false, error: '响应示例数组只能包含同结构对象，不能混入标量或数组' }
        }
        const entries = item.objectEntries || []
        const currentTypes: Record<string, string> = {}
        for (const e of entries) {
          currentTypes[e.key] = e.value.type
        }
        if (firstRowTypes === null) {
          firstRowTypes = currentTypes
        } else {
          const firstKeys = Object.keys(firstRowTypes)
          const currentKeys = Object.keys(currentTypes)
          if (firstKeys.length !== currentKeys.length || !firstKeys.every(k => k in currentTypes && currentTypes[k] === firstRowTypes![k])) {
            return { valid: false, error: '响应示例数组中的对象必须有相同字段和标量类型，不能混合结构' }
          }
        }
      }
    }
    const shapeErr = checkResponseNode(root)
    if (shapeErr) {
      return { valid: false, error: shapeErr }
    }
    return { valid: true }
  } catch (err: unknown) {
    return { valid: false, error: err instanceof Error ? err.message : String(err) }
  }
}
