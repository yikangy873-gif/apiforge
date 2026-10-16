import { describe, expect, it, vi, beforeEach } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'

const mockGetSession = vi.fn()
const mockGetSqlSpecification = vi.fn()

vi.mock('../api/admin', () => ({
  getSession: () => mockGetSession(),
  getSqlSpecification: () => mockGetSqlSpecification(),
}))

import SqlSpecificationView from './SqlSpecificationView.vue'

describe('SqlSpecificationView SQL 规范全局只读页面', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('正确渲染页面标题、全局只读标签与开发者真实提示词，绝无编辑或保存控件', async () => {
    mockGetSession.mockResolvedValue({
      username: '本机开发',
      mode: 'local-single-user',
      csrfToken: 'test-csrf-123',
    })
    mockGetSqlSpecification.mockResolvedValue({
      scope: 'global',
      readOnly: true,
      contractVersion: 'sql.generate.v1',
      prompt: '你是一个严格的 SQL 专家。遵循下列规范生成 SQL：只使用 SELECT...',
    })

    const app = createSSRApp(SqlSpecificationView)
    const html = await renderToString(app)

    // 页面标题与标签
    expect(html).toContain('SQL 规范')
    expect(html).toContain('全局只读')
    expect(html).toContain('sql.generate.v1')

    // 渲染真实提示词内容
    expect(html).toContain('你是一个严格的 SQL 专家')
    expect(html).toContain('只使用 SELECT')

    // 包含复制提示词按钮
    expect(html).toContain('复制提示词')

    // 严格只读契约：绝无编辑、保存按钮或保存草稿入口
    expect(html).not.toContain('保存规范')
    expect(html).not.toContain('编辑规范')
    expect(html).not.toContain('保存草稿')
    expect(html).not.toContain('type="submit"')
  })

  it('服务返回 401 或 503 时展示服务未就绪/错误提示与重试按钮，不伪装成功也不展示登录表单', async () => {
    mockGetSession.mockRejectedValue(new Error('503 Service Unavailable: Agent service DOWN'))
    mockGetSqlSpecification.mockRejectedValue(new Error('503 Service Unavailable'))

    const app = createSSRApp(SqlSpecificationView)
    const html = await renderToString(app)

    // 错误提示与重试按钮
    expect(html).toContain('服务不可用')
    expect(html).toContain('重试')

    // 绝不展示登录页表单
    expect(html).not.toContain('name="username"')
    expect(html).not.toContain('name="password"')
    expect(html).not.toContain('立即登录')
  })
})
