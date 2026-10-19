import { describe, expect, it } from 'vitest'
import { createSSRApp, h } from 'vue'
import { renderToString } from '@vue/server-renderer'
import UiPagination from './UiPagination.vue'

describe('UiPagination 组件', () => {
  it('正确渲染总数、当前页数和每页选项', async () => {
    const app = createSSRApp({
      render() {
        return h(UiPagination, {
          total: 55,
          page: 1,
          pageSize: 10,
        })
      },
    })
    const html = await renderToString(app)

    expect(html).toContain('共 ')
    expect(html).toContain('55')
    expect(html).toContain('条记录')
    expect(html).toContain('第 1 / 6 页')
    expect(html).toContain('10 条 / 页')
    expect(html).toContain('20 条 / 页')
    expect(html).toContain('50 条 / 页')
    expect(html).toContain('pagination-nav-btn prev')
    expect(html).toContain('pagination-nav-btn next')
  })

  it('最后一页时下一页按钮被禁用', async () => {
    const app = createSSRApp({
      render() {
        return h(UiPagination, {
          total: 30,
          page: 3,
          pageSize: 10,
        })
      },
    })
    const html = await renderToString(app)

    expect(html).toContain('第 3 / 3 页')
    expect(html).toMatch(/<button[^>]*class="[^"]*pagination-nav-btn next[^"]*"[^>]*disabled/)
  })
})
