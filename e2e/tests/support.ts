import { expect, type APIRequestContext, type Page } from '@playwright/test'
import { backendUrl } from '../playwright.config'

/** 各用例共用的页面步骤。按角色和名称定位，页面文案改了在这里同步改。 */

export function toolbar(page: Page) {
  return page.locator('header.workbench-top-toolbar')
}

export function callUrl(code: string, path: string) {
  return `${backendUrl}/api/open/${code}${path}`
}

export async function createApp(page: Page, name: string, code: string) {
  await page.goto('/')
  await page.getByRole('button', { name: '新建应用', exact: true }).click()
  await page.getByRole('textbox', { name: '应用显示名称 *' }).fill(name)
  await page.getByRole('textbox', { name: '唯一标识代码 (Code) *' }).fill(code)
  await page.getByRole('button', { name: '创建并进入' }).click()
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible()
}

/** 在当前应用下新建“仅 Groovy”接口并保存，停在保存后的“开始测试”确认框。 */
export async function createGroovyEndpoint(page: Page, name: string, path: string, version: number) {
  await page.getByRole('button', { name: '新建接口', exact: true }).click()
  await page.getByRole('textbox', { name: '接口名称', exact: true }).fill(name)
  await page.getByRole('textbox', { name: '调用路径' }).fill(path)
  await page.getByRole('button', { name: '仅 Groovy' }).click()
  await setScript(page, version)
  await expect(toolbar(page).getByText('未保存', { exact: true })).toBeVisible()
  await save(page)
  await expect(page).toHaveURL(/\/endpoints\/[0-9a-f-]{36}$/)
}

export async function setScript(page: Page, version: number) {
  await page.getByRole('textbox', { name: 'Groovy 响应转换脚本' }).fill(`return [version: ${version}]`)
}

export async function save(page: Page) {
  await toolbar(page).getByRole('button', { name: '保存', exact: true }).click()
}

/** 保存后会弹出“开始测试”确认，确认后在测试工作台里看到测试通过与本次返回。 */
export async function startTest(page: Page, version: number) {
  await page.getByRole('dialog', { name: '确认操作' }).getByRole('button', { name: '开始测试' }).click()
  const workbench = page.getByRole('dialog', { name: '测试工作台' })
  await expect(workbench.getByText('测试通过')).toBeVisible()
  await expect(workbench).toContainText(`"version": ${version}`)
  return workbench
}

/** 测试通过后关闭工作台，用工具栏“发布”发布首个版本。 */
export async function testAndPublish(page: Page, version: number) {
  const workbench = await startTest(page, version)
  await workbench.getByRole('button', { name: '关闭' }).click()
  const publish = toolbar(page).getByRole('button', { name: '发布', exact: true })
  await expect(publish).toBeEnabled()
  await publish.click()
  await expect(toolbar(page).getByText('已发布', { exact: true })).toBeVisible()
}

export async function expectLive(request: APIRequestContext, url: string, version: number) {
  const response = await request.post(url, { data: {} })
  expect(response.status(), await response.text()).toBe(200)
  expect(await response.json()).toEqual({ version })
}

export function watchBrowserErrors(page: Page) {
  const problems: string[] = []
  page.on('pageerror', error => problems.push(`页面异常：${error.message}`))
  page.on('console', message => {
    if (message.type() !== 'error') return
    if (message.location().url.endsWith('/favicon.ico')) return
    problems.push(`控制台错误：${message.text()}`)
  })
  return problems
}
