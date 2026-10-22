import { test, expect, type APIRequestContext, type Page } from '@playwright/test'
import { backendUrl } from '../playwright.config'

/** 主链路冒烟：新建 → 保存 → 测试 → 发布 → 调用 → 改版发布 → 直接回退发布。仅 Groovy 接口，不需要业务数据库。 */
test('新建 → 保存 → 测试 → 发布 → 调用 → 回退', async ({ page, request }) => {
  const problems = watchBrowserErrors(page)
  const code = `smoke_${Date.now()}`
  const callUrl = `${backendUrl}/api/open/${code}/ping`
  const toolbar = page.locator('header.workbench-top-toolbar')
  const publish = toolbar.getByRole('button', { name: '发布', exact: true })

  await test.step('新建应用', async () => {
    await page.goto('/')
    await page.getByRole('button', { name: '新建应用', exact: true }).click()
    await page.getByRole('textbox', { name: '应用显示名称 *' }).fill('冒烟应用')
    await page.getByRole('textbox', { name: '唯一标识代码 (Code) *' }).fill(code)
    await page.getByRole('button', { name: '创建并进入' }).click()
    await expect(page.getByRole('heading', { level: 1, name: '冒烟应用' })).toBeVisible()
  })

  await test.step('新建接口并保存', async () => {
    await page.getByRole('button', { name: '新建接口', exact: true }).click()
    await page.getByRole('textbox', { name: '接口名称', exact: true }).fill('冒烟接口')
    await page.getByRole('textbox', { name: '调用路径' }).fill('/ping')
    await page.getByRole('button', { name: '仅 Groovy' }).click()
    await setScript(page, 1)
    await expect(toolbar.getByText('未保存', { exact: true })).toBeVisible()
    await save(page)
    await expect(page).toHaveURL(/\/endpoints\/[0-9a-f-]{36}$/)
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

async function setScript(page: Page, version: number) {
  await page.getByRole('textbox', { name: 'Groovy 响应转换脚本' }).fill(`return [version: ${version}]`)
}

async function save(page: Page) {
  await page.locator('header.workbench-top-toolbar').getByRole('button', { name: '保存', exact: true }).click()
}

/** 保存后会弹出“开始测试”确认，确认后在测试工作台里看到测试通过与本次返回。 */
async function startTest(page: Page, version: number) {
  await page.getByRole('dialog', { name: '确认操作' }).getByRole('button', { name: '开始测试' }).click()
  const workbench = page.getByRole('dialog', { name: '测试工作台' })
  await expect(workbench.getByText('测试通过')).toBeVisible()
  await expect(workbench).toContainText(`"version": ${version}`)
  return workbench
}

async function expectLive(request: APIRequestContext, url: string, version: number) {
  const response = await request.post(url, { data: {} })
  expect(response.status(), await response.text()).toBe(200)
  expect(await response.json()).toEqual({ version })
}

function watchBrowserErrors(page: Page) {
  const problems: string[] = []
  page.on('pageerror', error => problems.push(`页面异常：${error.message}`))
  page.on('console', message => {
    if (message.type() !== 'error') return
    if (message.location().url.endsWith('/favicon.ico')) return
    problems.push(`控制台错误：${message.text()}`)
  })
  return problems
}
