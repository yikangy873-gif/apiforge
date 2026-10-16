export interface CodeToken {
  text: string
  kind: string
}

const SQL_KEYWORD_REGEX = /^(SELECT|FROM|WHERE|AND|OR|NOT|IN|IS|NULL|LIKE|ILIKE|AS|ON|JOIN|LEFT|RIGHT|INNER|FULL|OUTER|CROSS|GROUP|BY|HAVING|ORDER|ASC|DESC|NULLS|FIRST|LAST|LIMIT|OFFSET|UNION|ALL|INTERSECT|EXCEPT|INSERT|INTO|VALUES|UPDATE|SET|DELETE|RETURNING|WITH|CASE|WHEN|THEN|ELSE|END|BETWEEN|EXISTS|DISTINCT|TRUE|FALSE|DEFAULT)$/i
const SQL_FUNCTION_REGEX = /^(COUNT|SUM|AVG|MIN|MAX|COALESCE|NULLIF|CONCAT|CONCAT_WS|SUBSTRING|TRIM|LOWER|UPPER|LENGTH|NOW|CURRENT_TIMESTAMP|CURRENT_DATE|DATE_TRUNC|TO_CHAR|TO_DATE|ROUND|ABS|ROW_NUMBER|RANK|DENSE_RANK|JSON_BUILD_OBJECT|JSON_AGG|JSONB_BUILD_OBJECT|JSONB_AGG|ARRAY_AGG)$/i

const GROOVY_KEYWORD_REGEX = /^(def|return|if|else|for|while|try|catch|finally|throw|new|import|package|class|interface|enum|extends|implements|static|final|public|private|protected|void|as|in|instanceof|switch|case|break|continue|default)$/
const GROOVY_BUILTIN_REGEX = /^(rows|it|params|request|context|session|response|log|body|headers|query)$/
const LITERAL_REGEX = /^(true|false|null)$/

export function tokenizeCode(code: string, language: 'sql' | 'groovy' | 'json'): CodeToken[] {
  if (!code) return []

  let pattern: RegExp
  if (language === 'sql') {
    pattern = /(--[^\n]*|\/\*[\s\S]*?\*\/|\$(?:[A-Za-z_]\w*)?\$[\s\S]*?\$(?:[A-Za-z_]\w*)?\$|'(?:''|\\.|[^'\\])*'|"(?:""|[^"])*"|(?<!:):[a-zA-Z_]\w*|::[a-zA-Z_]\w*|\b(?:SELECT|FROM|WHERE|AND|OR|NOT|IN|IS|NULL|LIKE|ILIKE|AS|ON|JOIN|LEFT|RIGHT|INNER|FULL|OUTER|CROSS|GROUP|BY|HAVING|ORDER|ASC|DESC|NULLS|FIRST|LAST|LIMIT|OFFSET|UNION|ALL|INTERSECT|EXCEPT|INSERT|INTO|VALUES|UPDATE|SET|DELETE|RETURNING|WITH|CASE|WHEN|THEN|ELSE|END|BETWEEN|EXISTS|DISTINCT|TRUE|FALSE|DEFAULT)\b|\b(?:COUNT|SUM|AVG|MIN|MAX|COALESCE|NULLIF|CONCAT|CONCAT_WS|SUBSTRING|TRIM|LOWER|UPPER|LENGTH|NOW|CURRENT_TIMESTAMP|CURRENT_DATE|DATE_TRUNC|TO_CHAR|TO_DATE|ROUND|ABS|ROW_NUMBER|RANK|DENSE_RANK|JSON_BUILD_OBJECT|JSON_AGG|JSONB_BUILD_OBJECT|JSONB_AGG|ARRAY_AGG)\b|\b\d+(?:\.\d+)?\b|[=><!~+\-*\/%]+|[(),;.])/gi
  } else if (language === 'groovy') {
    pattern = /(\/\/[^\n]*|\/\*[\s\S]*?\*\/|'''[\s\S]*?'''|"""[\s\S]*?"""|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|\b[a-zA-Z_]\w*(?=\s*:)|(?<=\.)[a-zA-Z_]\w*|\b(?:def|return|if|else|for|while|try|catch|finally|throw|new|import|package|class|interface|enum|extends|implements|static|final|public|private|protected|void|as|in|instanceof|switch|case|break|continue|default)\b|\b(?:true|false|null)\b|\b(?:rows|it|params|request|context|session|response|log|body|headers|query)\b|\b\d+(?:\.\d+)?\b|[+\-*\/%=!><&|^~?:]+|[(),;.{}[\]])/gi
  } else {
    // json
    pattern = /("(?:\\.|[^"\\])*"(?=\s*:)|"(?:\\.|[^"\\])*"|\b(?:true|false|null)\b|-?\b\d+(?:\.\d+)?\b|[{}\[\],:])/g
  }

  const tokens: CodeToken[] = []
  let offset = 0

  for (const match of code.matchAll(pattern)) {
    const idx = match.index!
    if (idx > offset) {
      tokens.push({ text: code.slice(offset, idx), kind: '' })
    }
    const text = match[0]
    let kind = ''

    if (language === 'sql') {
      if (text.startsWith('--') || text.startsWith('/*')) {
        kind = 'comment'
      } else if (text.startsWith('$') || text.startsWith("'") || text.startsWith('"')) {
        kind = text.startsWith('"') ? 'identifier' : 'string'
      } else if (text.startsWith('::')) {
        kind = 'type'
      } else if (text.startsWith(':')) {
        kind = 'param'
      } else if (/^\d/.test(text)) {
        kind = 'number'
      } else if (SQL_KEYWORD_REGEX.test(text)) {
        kind = 'keyword'
      } else if (SQL_FUNCTION_REGEX.test(text)) {
        kind = 'function'
      } else if (/^[=><!~+\-*\/%]/.test(text)) {
        kind = 'operator'
      } else if (/^[(),;.]/.test(text)) {
        kind = 'punctuation'
      }
    } else if (language === 'groovy') {
      if (text.startsWith('//') || text.startsWith('/*')) {
        kind = 'comment'
      } else if (text.startsWith("'") || text.startsWith('"')) {
        kind = 'string'
      } else if (GROOVY_KEYWORD_REGEX.test(text)) {
        kind = 'keyword'
      } else if (LITERAL_REGEX.test(text)) {
        kind = 'literal'
      } else if (GROOVY_BUILTIN_REGEX.test(text)) {
        kind = 'builtin'
      } else if (/^\d/.test(text)) {
        kind = 'number'
      } else if (code.slice(idx + text.length).trim().startsWith(':')) {
        kind = 'property'
      } else if (idx > 0 && code[idx - 1] === '.') {
        kind = 'method'
      } else if (/^[+\-*\/%=!><&|^~?:]/.test(text)) {
        kind = 'operator'
      } else if (/^[(),;.{}[\]]/.test(text)) {
        kind = 'punctuation'
      }
    } else {
      // json
      if (text.startsWith('"') && code.slice(idx + text.length).trim().startsWith(':')) {
        kind = 'property'
      } else if (text.startsWith('"')) {
        kind = 'string'
      } else if (LITERAL_REGEX.test(text)) {
        kind = 'literal'
      } else if (/^-?\d/.test(text)) {
        kind = 'number'
      } else if (/^[{}\[\],:]/.test(text)) {
        kind = 'punctuation'
      }
    }

    tokens.push({ text, kind })
    offset = idx + text.length
  }

  if (offset < code.length) {
    tokens.push({ text: code.slice(offset), kind: '' })
  }

  return tokens
}

export function highlightCodeToLines(code: string, language: 'sql' | 'groovy' | 'json'): CodeToken[][] {
  if (!code) return []
  const tokens = tokenizeCode(code, language)
  const lines: CodeToken[][] = [[]]

  for (const token of tokens) {
    const parts = token.text.split('\n')
    for (let i = 0; i < parts.length; i++) {
      if (i > 0) {
        lines.push([])
      }
      if (parts[i]) {
        lines[lines.length - 1].push({ text: parts[i], kind: token.kind })
      }
    }
  }

  return lines
}
