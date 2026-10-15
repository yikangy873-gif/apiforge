import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import TableContextPanel from './TableContextPanel.vue'

describe('SQL configuration table context panel', () => {
  it('prompts for a datasource, with no fabricated table metadata', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, { datasourceId: null, sql: '', modelValue: [] }))
    expect(html).toContain('请先选择数据源')
    expect(html).toContain('选择表')
    expect(html).not.toContain('order_code')
  })
  it('forwards the toolbar target id to the panel despite its Teleport sibling', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, { id: 'sql-table-context', class: 'integration-panel', datasourceId: null, sql: '', modelValue: [] }))
    expect(html).toMatch(/<section[^>]*id="sql-table-context"/)
    expect(html).toContain('integration-panel')
  })
  it('shows persisted manual selections and an accessible structure expander', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, { datasourceId: 'a', sql: '', modelValue: [{ schema: 'business', name: 'order_history' }] }))
    expect(html).toContain('business')
    expect(html).toContain('order_history')
    expect(html).toContain('手动选择')
    expect(html).toContain('aria-expanded="false"')
  })
  it('shows accurate disclaimer indicating SQL analysis is offline while structures are on demand', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, { datasourceId: 'a', sql: 'SELECT 1', modelValue: [] }))
    expect(html).toContain('SQL 识别不连库 · 表结构按需读取')
  })
  it('renders correctly with id="sql-agent-table-context" for Agent management pane', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, { id: 'sql-agent-table-context', datasourceId: 'a', sql: '', modelValue: [] }))
    expect(html).toMatch(/<section[^>]*id="sql-agent-table-context"/)
    expect(html).toContain('数据表')
    expect(html).toContain('还没有数据表')
  })
  it('renders table list grid with id="sql-agent-table-context" when tables are selected', async () => {
    const html = await renderToString(createSSRApp(TableContextPanel, {
      id: 'sql-agent-table-context',
      datasourceId: 'a',
      sql: '',
      modelValue: [{ schema: 'public', name: 'users' }, { schema: 'public', name: 'orders' }]
    }))
    expect(html).toMatch(/<section[^>]*id="sql-agent-table-context"/)
    expect(html).toContain('context-table-list')
    expect(html).toContain('users')
    expect(html).toContain('orders')
    expect(html).toContain('手动选择 2')
  })
})
