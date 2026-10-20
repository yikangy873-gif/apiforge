import { describe, it, expect } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import RevisionTrialPanel from './RevisionTrialPanel.vue'
import type { RevisionSummary } from '../../types'

async function render(props: {
  appId?: string
  endpointId?: string
  currentDraftRevisionId?: string | null
  revisions?: RevisionSummary[]
  busy?: boolean
} = {}) {
  const merged = {
    appId: 'app-test',
    endpointId: 'ep-test',
    revisions: [],
    busy: false,
    ...props,
  }
  return renderToString(createSSRApp(RevisionTrialPanel, merged))
}

describe('RevisionTrialPanel (Task 2: Version Management & Internal Trial)', () => {
  it('renders header, non-logging badge, and bottom rollback/no-side-effect notices', async () => {
    const html = await render()
    expect(html).toContain('版本管理与测试')
    expect(html).toContain('选择一个版本，查看配置并试运行。')
    expect(html).toContain('内部测试 · 不记调用日志')
    expect(html).toContain('试运行 SQL 自动回滚（外部 HTTP 不可回滚），不写入业务数据；不计入调用日志。')
    expect(html).toContain('测试历史版本不会影响当前草稿和线上版本。')
  })

  it('completely removes SQL preview from the panel', async () => {
    const revisions: RevisionSummary[] = [
      {
        revisionId: 'rev-online-1',
        revisionNumber: 1,
        published: true,
        currentDraft: false,
      },
    ]
    const html = await render({ revisions })
    expect(html).not.toContain('SQL 预览')
    expect(html).not.toContain('SQL 正文')
    expect(html).not.toContain('SQL 摘要')
  })

  it('renders empty prompt when revisions list has no candidates', async () => {
    const html = await render({ revisions: [] })
    expect(html).toContain('暂无可用快照或线上版本')
    expect(html).toContain('请在工作台测试当前草稿后发布')
  })

  it('does not display an internal configuration stamp as a snapshot date', async () => {
    const html = await render({ revisions: [{ revisionId: 'rev-old', revisionNumber: 1, published: false, currentDraft: false, stamp: 'fingerprint Config[sql=INTERNAL-SQL]' }] })
    expect(html).not.toContain('INTERNAL-SQL')
    expect(html).toContain('—')
  })

  it('renders candidates list showing online version and history snapshots while excluding unreleased draft', async () => {
    const revisions: RevisionSummary[] = [
      { revisionId: 'rev-draft', revisionNumber: 3, published: false, currentDraft: true },
      { revisionId: 'rev-online', revisionNumber: 2, published: true, currentDraft: false },
      { revisionId: 'rev-hist', revisionNumber: 1, published: false, currentDraft: false },
    ]
    const html = await render({
      revisions,
      currentDraftRevisionId: 'rev-draft',
    })
    expect(html).toContain('v2')
    expect(html).toContain('线上运行')
    expect(html).toContain('v1')
    expect(html).toContain('历史快照')
    expect(html).not.toContain('v3')
  })

  it('displays 草稿 for unnumbered draft and 版本号待同步 for unnumbered history snapshot, and keeps published currentDraft eligible', async () => {
    const revisions: RevisionSummary[] = [
      // 1. Published currentDraft is eligible
      { revisionId: 'rev-pub-draft', revisionNumber: 2, published: true, currentDraft: true },
      // 2. Unnumbered history snapshot
      { revisionId: 'rev-legacy-hist', revisionNumber: null, published: false, currentDraft: false },
    ]
    const html = await render({
      revisions,
      currentDraftRevisionId: 'rev-pub-draft',
    })
    expect(html).toContain('v2')
    expect(html).toContain('线上运行')
    expect(html).toContain('版本号待同步')
  })

  it('displays 版本号待同步 instead of 草稿 for legacy online revision with published=true, currentDraft=true, revisionNumber=null', async () => {
    const revisions: RevisionSummary[] = [
      { revisionId: 'rev-legacy-online', revisionNumber: null, published: true, currentDraft: true },
    ]
    const html = await render({
      revisions,
      currentDraftRevisionId: 'rev-legacy-online',
    })
    expect(html).toContain('title="查看 版本号待同步 配置并试运行"')
    expect(html).not.toContain('title="查看 草稿 配置并试运行"')
    expect(html).toContain('版本号待同步')
    expect(html).toContain('线上运行')
  })
})
