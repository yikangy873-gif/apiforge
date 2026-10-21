import { describe, it, expect } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import ParameterPanel from './ParameterPanel.vue'

async function render(props: Record<string, unknown> = {}) {
  const merged = {
    params: [
      { name: 'staffId', requestPath: 'data.staff_id', type: 'integer', required: true }
    ],
    jsonExample: '{"data":{"staff_id":1}}',
    binds: ['staffId'],
    scriptOnly: false,
    method: 'POST',
    ...props
  }
  return renderToString(createSSRApp(ParameterPanel, merged))
}

describe('ParameterPanel Search & Toolbar Optimization', () => {
  it('renders search input with proper wrapper, aria-label and placeholder', async () => {
    const html = await render()
    expect(html).toContain('class="search-wrap"')
    expect(html).toContain('class="search-input"')
    expect(html).toContain('placeholder="搜索请求参数..."')
    expect(html).toContain('aria-label="搜索请求参数"')
  })

  it('renders parameter contract and actions properly', async () => {
    const html = await render()
    expect(html).toContain('从 SQL 更新')
    expect(html).toContain('导入 JSON')
    expect(html).toContain('添加参数')
    expect(html).toContain('staffId')
    expect(html).toContain('data.staff_id')
  })
})
