import { test, expect } from '@playwright/test'
import { callUrl as openUrl, createApp, createGroovyEndpoint, expectLive, save, setScript, startTest, toolbar as workbenchToolbar, watchBrowserErrors } from './support'

/** 主链路冒烟：新建 → 保存 → 测试 → 发布 → 调用 → 改版发布 → 直接回退发布。仅 Groovy 接口，不需要业务数据库。 */
test('新建 → 保存 → 测试 → 发布 → 调用 → 回退', async ({ page, request }) => {
  const problems = watchBrowserErrors(page)
  const code = `smoke_${Date.now()}`
  const callUrl = openUrl(code, '/ping')
  const toolbar = workbenchToolbar(page)
  const publish = toolbar.getByRole('button', { name: '发布', exact: true })

  await test.step('新建应用', async () => {
    await createApp(page, '冒烟应用', code)
  })

  await test.step('新建接口并保存', async () => {
    await createGroovyEndpoint(page, '冒烟接口', '/ping', 1)
    await expect(toolbar.getByText('草稿', { exact: true })).toBeVisible()
    await expect(publish).toBeDisabled()
  })

  await test.step('测试通过', async () => {
    const workbench = await startTest(page, 1)
    await workbench.getByRole('button', { name: '关闭' }).click()
    await expect(publish).toBeEnabled()
  })

  await test.step('发布 v1 并调用', async () => {
    await publish.click()
    await expect(toolbar.getByText('已发布', { exact: true })).toBeVisible()
    await expect(publish).toBeDisabled()
    await expect(page.getByText(callUrl, { exact: true })).toBeVisible()
    await expectLive(request, callUrl, 1)
  })

  await test.step('改版测试后发布 v2', async () => {
    await page.getByRole('button', { name: '1 工作台' }).click()
    await setScript(page, 2)
    await save(page)
    const workbench = await startTest(page, 2)
    await workbench.getByRole('button', { name: '前往发布' }).click()
    await page.getByRole('button', { name: '发布当前草稿' }).click()
    await expect(page.getByTitle('查看 v2 配置并试运行')).toContainText('线上运行')
    await expectLive(request, callUrl, 2)
  })

  await test.step('直接回退发布到 v1', async () => {
    await page.getByTitle('查看 v1 配置并试运行').click()
    await expect(page.getByRole('heading', { name: 'v1 版本配置' })).toBeVisible()
    await page.getByRole('button', { name: '直接回退发布' }).click()
    await page.getByRole('dialog', { name: '确认操作' }).getByRole('button', { name: '确认执行' }).click()
    await expect(page.getByRole('status').filter({ hasText: '已回退并发布 v3' })).toBeVisible()
    await expect(page.getByTitle('查看 v3 配置并试运行')).toContainText('线上运行')
    await expectLive(request, callUrl, 1)
  })

  expect(problems, '页面不应出现脚本异常或控制台报错').toEqual([])
})
