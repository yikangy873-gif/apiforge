import { describe, it, expect } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import ResponseConfigPanel from './ResponseConfigPanel.vue'

async function render(props = {}) {
  return renderToString(createSSRApp(ResponseConfigPanel, props))
}
function preview(html: string) {
  const json = html.match(/<pre class="preview-code"[^>]*>([\s\S]*?)<\/pre>/)![1]
    .replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&')
  return JSON.parse(json)
}
describe('response configuration matches the server contract', () => {
  it('labels samples as non-executed and does not invent an HTTP success', async () => {
    const html = await render()
    expect(html).not.toContain('HTTP 200 OK')
    expect(html).toContain('未执行 SQL')
  })
  it('keeps an empty template unwrapped and preserves rows shape', async () => {
    const data = preview(await render({ responseShape: 'rows', responseTemplate: '' }))
    expect(Array.isArray(data.rows)).toBe(true)
    expect(data.code).toBeUndefined()
  })
  it('keeps a raw array as an array', async () => {
    expect(Array.isArray(preview(await render({ responseShape: 'array' })))).toBe(true)
  })
  it('supports named placeholders and configured codes like the backend', async () => {
    const data = preview(await render({ responseShape: 'rows', responseTemplate: '{"code":0,"message":"old","data":{{items}}}', successCode: '2001', successMessage: '已查询' }))
    expect(data.code).toBe('2001')
    expect(data.message).toBe('已查询')
    expect(Array.isArray(data.data.rows)).toBe(true)
  })
})
