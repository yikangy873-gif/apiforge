import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import TablePickerDialog from './TablePickerDialog.vue'

describe('TablePickerDialog SSR & static rendering', () => {
  it('renders nothing when open is false', async () => {
    const context: any = {}
    const html = await renderToString(
      createSSRApp(TablePickerDialog, {
        open: false,
        datasourceId: 'ds-1',
        modelValue: []
      }),
      context
    )
    const content = (context.teleports?.body || '') + html
    expect(content).not.toContain('table-picker')
  })

  it('renders dialog with search bar and title when open is true', async () => {
    const context: any = {}
    const html = await renderToString(
      createSSRApp(TablePickerDialog, {
        open: true,
        datasourceId: 'ds-1',
        datasourceSchema: 'public',
        modelValue: [{ schema: 'public', name: 'users' }]
      }),
      context
    )
    const content = (context.teleports?.body || '') + html
    expect(content).toContain('添加数据表')
    expect(content).toContain('输入表名或注释')
    expect(content).toContain('确认添加')
    expect(content).toContain('users')
  })

  it('renders warning when datasourceId is null', async () => {
    const context: any = {}
    const html = await renderToString(
      createSSRApp(TablePickerDialog, {
        open: true,
        datasourceId: null,
        modelValue: []
      }),
      context
    )
    const content = (context.teleports?.body || '') + html
    expect(content).toContain('请先在编辑区选择有效的数据源')
  })
})
