import { describe, expect, it, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'

vi.mock('vue-router', () => ({
  useRoute: () => ({
    path: '/sql-specification',
    name: 'sql-specification',
  }),
  useRouter: () => ({
    push: vi.fn(),
  }),
}))

import App from './App.vue'

describe('App.vue 左侧导航整合', () => {
  it('调用日志下面依次新增「SQL 规范」和「模型管理」导航按钮，顺序严格符合用户要求', async () => {
    const app = createSSRApp(App)
    const html = await renderToString(app)

    expect(html).toContain('接口管理')
    expect(html).toContain('缓存管理')
    expect(html).toContain('数据源管理')
    expect(html).toContain('调用日志')
    expect(html).toContain('SQL 规范')
    expect(html).toContain('模型管理')

    // 检查顺序：调用日志 -> SQL 规范 -> 模型管理
    const callLogsIndex = html.indexOf('调用日志')
    const sqlSpecIndex = html.indexOf('SQL 规范')
    const modelServicesIndex = html.indexOf('模型管理')

    expect(callLogsIndex).toBeGreaterThan(-1)
    expect(sqlSpecIndex).toBeGreaterThan(callLogsIndex)
    expect(modelServicesIndex).toBeGreaterThan(sqlSpecIndex)
  })
})
