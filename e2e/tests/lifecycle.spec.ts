import { test, expect } from '@playwright/test'
import { callUrl, createApp, createGroovyEndpoint, expectLive, testAndPublish, watchBrowserErrors } from './support'

/** 调用后在日志管理页按 requestId 定位到这次调用，详情里能看到脱敏后的入参和返回。 */
test('调用日志：按 requestId 定位并查看详情', async ({ page, request }) => {
  const problems = watchBrowserErrors(page)
  const code = `logs_${Date.now()}`
  const url = callUrl(code, '/ping')
  const marker = `marker-${Date.now()}`
  let requestId = ''

  await test.step('发布接口并带标记调用', async () => {
    await createApp(page, '日志应用', code)
    await createGroovyEndpoint(page, '日志接口', '/ping', 1)
    await testAndPublish(page, 1)
    const response = await request.post(url, { data: { note: marker } })
    expect(response.status(), await response.text()).toBe(200)
    requestId = response.headers()['x-request-id'] ?? ''
    expect(requestId, '响应应带 X-Request-Id').not.toBe('')
  })

  await test.step('按 requestId 定位', async () => {
    await page.getByRole('button', { name: '日志管理' }).click()
    await expect(page.getByRole('heading', { level: 1, name: '日志管理' })).toBeVisible()
    await page.getByRole('textbox', { name: '按 requestId 或 errorId 定位' }).fill(requestId)
    await page.getByRole('button', { name: '查询', exact: true }).click()
    await expect(page).toHaveURL(new RegExp(`lookup=${requestId}`))
    const rows = page.locator('table tbody tr')
    await expect(rows).toHaveCount(1)
    await expect(rows.first()).toContainText('日志接口')
    await expect(rows.first()).toContainText(`/api/open/${code}/ping`)
    await expect(rows.first()).toContainText('200')
  })

  await test.step('详情里看到入参与返回', async () => {
    await page.locator('table tbody tr').first().getByRole('button', { name: '详情' }).click()
    await expect(page.getByRole('heading', { name: '调用日志审计详情' })).toBeVisible()
    await expect(page.getByText(requestId, { exact: true })).toBeVisible()
    await expect(page.getByRole('region', { name: '请求入参 JSON' })).toContainText(marker)
    await expect(page.getByRole('heading', { name: '返回报文（已脱敏）' })).toBeVisible()
    await page.getByRole('button', { name: '关闭详情 (Esc)' }).click()
    await expect(page.getByRole('heading', { name: '调用日志审计详情' })).toBeHidden()
  })

  expect(problems, '页面不应出现脚本异常或控制台报错').toEqual([])
})

/** 应用下有接口时不能删；删除已发布接口后调用立即 404，再删应用回到应用列表。 */
test('删除：已发布接口下线后再删除应用', async ({ page, request }) => {
  const problems = watchBrowserErrors(page)
  const code = `delete_${Date.now()}`
  const url = callUrl(code, '/ping')
  const deleteApp = page.getByRole('button', { name: '删除应用' })

  await test.step('发布接口', async () => {
    await createApp(page, '下线应用', code)
    await createGroovyEndpoint(page, '下线接口', '/ping', 1)
    await testAndPublish(page, 1)
    await expectLive(request, url, 1)
  })

  await test.step('有接口时不能删除应用', async () => {
    await page.goto(new URL(page.url()).pathname.replace(/\/endpoints\/.*$/, ''))
    await expect(page.getByRole('heading', { level: 1, name: '下线应用' })).toBeVisible()
    await expect(deleteApp).toBeDisabled()
    await expect(page.getByText('请先删除该应用下的所有接口')).toBeVisible()
  })

  await test.step('删除已发布接口后调用返回 404', async () => {
    const row = page.locator('table tbody tr').filter({ hasText: '下线接口' })
    await expect(row).toContainText('线上运行')
    await row.getByRole('button', { name: '删除接口' }).click()
    const confirm = page.getByRole('dialog', { name: '确认删除接口' })
    await expect(confirm).toContainText('线上运行状态')
    await confirm.getByRole('button', { name: '确认删除' }).click()
    await expect(confirm).toBeHidden()
    await expect(page.getByText('该应用下暂无接口')).toBeVisible()
    const response = await request.post(url, { data: {} })
    expect(response.status(), await response.text()).toBe(404)
    expect((await response.json()).code).toBe('NOT_FOUND')
  })

  await test.step('删除应用', async () => {
    await expect(deleteApp).toBeEnabled()
    await deleteApp.click()
    await page.getByRole('dialog', { name: '确认删除应用' }).getByRole('button', { name: '确认删除' }).click()
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('heading', { level: 1, name: '应用管理' })).toBeVisible()
    await expect(page.getByText(code)).toHaveCount(0)
  })

  expect(problems, '页面不应出现脚本异常或控制台报错').toEqual([])
})
