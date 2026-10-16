import { describe, it, expect, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import CodeEditor from './CodeEditor.vue'

describe('CodeEditor component rendering and features', () => {
  it('renders toolbar with copy, format, search and fullscreen buttons', async () => {
    const html = await renderToString(createSSRApp(CodeEditor, {
      modelValue: 'SELECT staff_id FROM bfm_staff;',
      label: 'SQL 编辑器',
      language: 'sql'
    }))
    expect(html).toContain('SQL')
    expect(html).toContain('复制')
    expect(html).toContain('格式化 SQL')
    expect(html).toContain('整理空白')
    expect(html).toContain('查找')
    expect(html).toContain('全屏')
    expect(html).toContain('Tab 缩进')
  })

  it('renders json mode toolbar correctly with JSON copy and format actions', async () => {
    const html = await renderToString(createSSRApp(CodeEditor, {
      modelValue: '{"name": "test"}',
      label: 'JSON 编辑器',
      language: 'json'
    }))
    expect(html).toContain('JSON')
    expect(html).toContain('复制')
    expect(html).toContain('格式化 JSON')
    expect(html).toContain('压缩')
  })

  it('renders read-only state without edit buttons', async () => {
    const html = await renderToString(createSSRApp(CodeEditor, {
      modelValue: 'SELECT 1;',
      label: 'SQL 编辑器',
      readonly: true
    }))
    expect(html).toContain('只读')
    expect(html).not.toContain('格式化 SQL')
  })

  it('renders groovy mode toolbar correctly with GROOVY label and 格式化 Groovy button', async () => {
    const html = await renderToString(createSSRApp(CodeEditor, {
      modelValue: 'return [data: rows]',
      label: 'Groovy 编辑器',
      language: 'groovy'
    }))
    expect(html).toContain('GROOVY')
    expect(html).toContain('复制')
    expect(html).toContain('格式化 Groovy')
    expect(html).not.toContain('格式化 SQL')
    expect(html).not.toContain('格式化 JSON')
  })
})
