'use strict';
// Independent L14-L17 acceptance. Only reads isolated fixture APIs; UI scenarios
// use page.route for controlled edge cases and never save, publish, or edit data.
const { chromium } = require('/Users/yangyikang/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const ROOT = '/tmp/lingye-call-logs-acceptance-20261014';
const API = '/api/admin/call-logs';
const read = name => fs.existsSync(path.join(ROOT, name)) ? JSON.parse(fs.readFileSync(path.join(ROOT, name), 'utf8')) : {};
const meta = { ...read('runtime.json'), ...read('browser-fixture.json') };
const webport = process.env.LINGYE_BROWSER_WEBPORT || meta.webport || meta.webPort;
assert.ok(webport, 'root must start isolated Vite and set runtime.json.webport or LINGYE_BROWSER_WEBPORT');
const base = `http://127.0.0.1:${webport}`;
const checks = [], pageErrors = [], requests = [], owned = [], hmr = [];
let browser, context, real;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const processList = () => {
  const lines = execFileSync('ps', ['-axo', 'pid=,ppid=,state=,command='], { encoding: 'utf8' }).trim().split('\n');
  return lines.map(line => {
    const m = line.match(/^\s*(\d+)\s+(\d+)\s+(\S+)\s+(.*)$/);
    return m ? { pid: +m[1], ppid: +m[2], state: m[3], command: m[4] } : null;
  }).filter(Boolean);
};
const visibleProcesses = () => processList().filter(p => /Google Chrome|SkyComputerUseService/.test(p.command)).map(p => ({ pid: p.pid, ppid: p.ppid, state: p.state, kind: /SkyComputerUseService/.test(p.command) ? 'screen-control' : 'chrome' }));
const beforeProcesses = visibleProcesses();
const url = p => new URL(p, base);
const isCalls = response => new URL(response.url()).pathname === API && response.request().method() === 'GET';
const queryOf = u => Object.fromEntries(new URL(u).searchParams);
const matches = (u, expected = {}) => {
  const actual = queryOf(u);
  return Object.entries(expected).every(([key, value]) => String(actual[key] || (key === 'offset' ? '0' : '')) === String(value ?? ''));
};
const shape = body => {
  assert.ok(body && Array.isArray(body.items), 'response.items must be array');
  for (const key of ['total', 'limit', 'offset']) assert.ok(Number.isInteger(body[key]) && body[key] >= 0, `invalid ${key}`);
  return body;
};
async function receive(page, expected, action) {
  const waiting = page.waitForResponse(r => isCalls(r) && matches(r.url(), expected));
  await action();
  const response = await waiting;
  assert.equal(response.status(), 200, await response.text());
  const body = shape(await response.json());
  await page.waitForTimeout(100);
  return body;
}
async function getJson(p) {
  const response = await context.request.get(base + p);
  assert.equal(response.status(), 200, await response.text());
  return response.json();
}
async function gotoLogs(page, params = {}) {
  const expected = Object.fromEntries(Object.entries(params).filter(([key]) => key !== 'page'));
  if (params.page !== undefined) expected.offset = (Number(params.page) - 1) * 50;
  return receive(page, expected, () => page.goto(base + '/call-logs' + (Object.keys(params).length ? '?' + new URLSearchParams(params) : ''), { waitUntil: 'networkidle' }));
}
async function choose(page, index, value, label) {
  const labelled = page.getByLabel(['应用', '接口', '执行结果'][index], { exact: true });
  if (await labelled.count() === 1) {
    await labelled.selectOption(String(value));
    return;
  }
  const native = page.locator('select');
  if (await native.count() >= 3) {
    await native.nth(index).selectOption(String(value));
    return;
  }
  const custom = page.locator('.ui-select');
  assert.ok(await custom.count() >= 3, 'expected three application/endpoint/outcome filters');
  await custom.nth(index).locator('button').first().click();
  const option = page.getByRole('option').filter({ hasText: label });
  assert.equal(await option.count(), 1, `one filter option should match ${label}`);
  await option.click();
}
const refresh = page => page.getByRole('button', { name: /刷新/ }).first().click();
const next = page => page.getByRole('button', { name: /下一页/ }).click();
const previous = page => page.getByRole('button', { name: /上一页/ }).click();
const bodyText = page => page.locator('body').innerText();
async function waitText(page, text) { await page.getByText(text, { exact: false }).filter({ visible: true }).first().waitFor({ state: 'visible' }); }
async function run(name, kind, action) {
  try {
    const detail = await action();
    checks.push({ name, kind, status: 'passed', detail });
    console.log('PASS', name);
  } catch (error) {
    const file = name.replace(/[^a-zA-Z0-9_-]/g, '_') + '-failed.png';
    await real?.screenshot({ path: path.join(ROOT, file), fullPage: true, animations: 'disabled' }).catch(() => {});
    checks.push({ name, kind, status: 'failed', error: error.stack, screenshot: file });
    console.error('FAIL', name, error.message);
  }
}
function watchPage(page, tag) {
  page.setDefaultTimeout(15000);
  page.on('pageerror', error => pageErrors.push({ tag, message: error.message }));
  page.on('request', request => {
    const u = new URL(request.url());
    if (u.pathname.startsWith('/api/') || !['GET', 'HEAD', 'OPTIONS'].includes(request.method())) {
      requests.push({ tag, method: request.method(), path: u.pathname, query: Object.fromEntries(u.searchParams), mocked: tag !== 'real' });
    }
  });
  page.on('websocket', ws => ws.on('framereceived', frame => {
    try { if (JSON.parse(String(frame.payload)).type === 'connected') hmr.push({ tag, path: new URL(ws.url()).pathname }); } catch {}
  }));
}
const mockRow = (suffix, overrides = {}) => ({
  id: `ui-${suffix}`, at: '2026-10-14T11:22:33+08:00',
  appId: meta.appId, appCode: 'ui_fixture', appName: '独立验收应用',
  endpointId: meta.endpointId, endpointName: `独立验收接口-${suffix}`,
  method: 'POST', path: `/acceptance/ui/${suffix}/complete-request-path`,
  revisionId: `revision-uuid-${suffix}`, revisionNumber: 7,
  clientAddress: '127.0.0.1', requestParams: { profile: { password: '***', ordinary: 'visible-value' }, list: [{ accessToken: '***' }] },
  outcome: 'success', resultCode: '0000', httpStatus: 201, durationMs: 0, rowCount: 0,
  errorMessage: null, errorId: null, test: false, source: 'published', ...overrides,
});
function statusColor(row, label) {
  return row.getByText(label, { exact: true }).first().evaluate(el => ({
    color: getComputedStyle(el).color, background: getComputedStyle(el).backgroundColor, className: el.className,
  }));
}
function rgb(color) { return color.match(/[\d.]+/g).slice(0, 3).map(Number); }
const fixtures = [
  mockRow('zero-success', { appId: 'deleted-app-id', appName: '已删除应用快照', endpointId: 'deleted-endpoint-id', endpointName: '已删除接口快照' }),
  mockRow('failed', { outcome: 'failed', httpStatus: 400, durationMs: 12, resultCode: '9999', errorMessage: '独立验收缺少参数', errorId: 'ui-error-trace-1', revisionNumber: undefined }),
  mockRow('unknown', { outcome: 'unknown', httpStatus: 500, resultCode: 'unknown', durationMs: 1, errorMessage: '独立验收结果未知' }),
];
async function mockPage(handler, tag) {
  const page = await context.newPage();
  watchPage(page, tag);
  await page.route('**/api/admin/call-logs**', handler);
  return page;
}
async function trackOwned() {
  const cdp = await browser.newBrowserCDPSession();
  try {
    const info = await cdp.send('SystemInfo.getProcessInfo');
    const all = processList();
    for (const p of info.processInfo) {
      const found = all.find(row => row.pid === p.id);
      owned.push({ pid: p.id, type: p.type, command: found?.command || '', state: found?.state || '' });
    }
  } finally { await cdp.detach(); }
}
(async () => {
  try {
    browser = await chromium.launch({ headless: true, executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' });
    await trackOwned();
    context = await browser.newContext({ viewport: { width: 1920, height: 1080 } });
    real = await context.newPage();
    watchPage(real, 'real');
    const apps = await getJson('/api/apps');
    assert.ok(meta.appId && meta.endpointId && meta.secondAppId && meta.secondEndpointId, 'browser fixture must supply two existing app/endpoint pairs');
    const appA = apps.find(row => row.id === meta.appId), appB = apps.find(row => row.id === meta.secondAppId);
    assert.ok(appA && appB, 'fixture applications must still exist');
    const endpointsA = await getJson(`/api/apps/${meta.appId}/endpoints`);
    const endpointA = endpointsA.find(row => row.id === meta.endpointId);
    const endpointsB = await getJson(`/api/apps/${meta.secondAppId}/endpoints`);
    assert.ok(endpointA, 'primary fixture endpoint must still exist');

    await run('L14_real_sidebar_paging_refresh', 'real-http-ui', async () => {
      const first = await gotoLogs(real);
      await real.getByRole('heading', { name: '调用日志', exact: true }).waitFor();
      assert.equal(await real.locator('aside.nav-aside button.on').count(), 1);
      assert.match(await real.locator('aside.nav-aside button.on').innerText(), /调用日志/);
      assert.ok(first.total > first.limit, `fixture needs >${first.limit} logs, got ${first.total}`);
      const second = await receive(real, { offset: first.limit }, () => next(real));
      assert.equal(second.total, first.total);
      assert.notEqual(second.items[0]?.id, first.items[0]?.id);
      const returned = await receive(real, { offset: 0 }, () => previous(real));
      assert.equal(returned.items[0].id, first.items[0].id);
      await receive(real, { offset: first.limit }, () => next(real));
      const refreshed = await receive(real, { offset: 0 }, () => refresh(real));
      assert.equal(refreshed.items[0].id, first.items[0].id);
      await real.screenshot({ path: path.join(ROOT, 'L14-real-global-logs.png'), fullPage: true, animations: 'disabled' });
      return { total: first.total, firstPageCount: first.items.length, secondPageCount: second.items.length };
    });

    await run('L14_real_filters_url_back_forward', 'real-http-ui', async () => {
      await gotoLogs(real);
      const appRows = await receive(real, { appId: appA.id, endpointId: '', offset: 0 }, () => choose(real, 0, appA.id, appA.name));
      assert.ok(appRows.items.every(row => row.appId === appA.id));
      const epRows = await receive(real, { appId: appA.id, endpointId: endpointA.id, offset: 0 }, () => choose(real, 1, endpointA.id, endpointA.name));
      assert.ok(epRows.items.every(row => row.endpointId === endpointA.id));
      const successRows = await receive(real, { appId: appA.id, endpointId: endpointA.id, outcome: 'success', offset: 0 }, () => choose(real, 2, 'success', '成功'));
      assert.ok(successRows.items.length > 0 && successRows.items.every(row => row.outcome === 'success'));
      assert.ok(matches(real.url(), { appId: appA.id, endpointId: endpointA.id, outcome: 'success' }));
      const bRows = await receive(real, { appId: appB.id, endpointId: '', outcome: 'success', offset: 0 }, () => choose(real, 0, appB.id, appB.name));
      assert.ok(bRows.items.every(row => row.appId === appB.id));
      assert.ok(!new URL(real.url()).searchParams.get('endpointId'));
      await receive(real, { appId: appA.id, endpointId: endpointA.id, outcome: 'success' }, () => real.goBack({ waitUntil: 'networkidle' }));
      assert.ok(matches(real.url(), { appId: appA.id, endpointId: endpointA.id, outcome: 'success' }));
      await receive(real, { appId: appB.id, endpointId: '', outcome: 'success' }, () => real.goForward({ waitUntil: 'networkidle' }));
      const deep = await gotoLogs(real, { appId: appA.id, endpointId: endpointA.id, outcome: 'failed' });
      assert.ok(deep.items.every(row => row.appId === appA.id && row.endpointId === endpointA.id && row.outcome === 'failed'));
      await real.screenshot({ path: path.join(ROOT, 'L14-real-filtered-deep-link.png'), fullPage: true, animations: 'disabled' });
      return { appRows: appRows.total, endpointRows: epRows.total, successfulRows: successRows.total, secondAppRows: bRows.total, failedRows: deep.total };
    });

    await run('L14_real_endpoint_only_deep_link_can_clear_to_all_records', 'real-http-ui', async () => {
      const global = shape(await getJson(API + '?limit=50&offset=0'));
      const selected = await gotoLogs(real, { endpointId: endpointA.id });
      assert.ok(selected.items.length > 0 && selected.items.every(row => row.endpointId === endpointA.id));
      assert.ok(!new URL(real.url()).searchParams.get('appId'));
      const control = real.getByLabel('接口', { exact: true });
      assert.equal(await control.inputValue(), endpointA.id, 'endpoint-only selection should remain visible');
      assert.equal(await control.isDisabled(), false, 'endpoint-only filter must be clearable without an app');
      const all = await receive(real, { appId: '', endpointId: '', outcome: '', offset: 0 }, () => choose(real, 1, '', '全部接口'));
      assert.equal(all.total, global.total);
      assert.ok(!new URL(real.url()).searchParams.get('endpointId'));
      await real.screenshot({ path: path.join(ROOT, 'L14-endpoint-only-cleared.png'), fullPage: true, animations: 'disabled' });
      return { endpointTotal: selected.total, allTotalAfterClear: all.total, endpointOnlyFilterClearable: true };
    });

    await run('L15_editor_removes_embedded_logs_and_preserves_guarded_link', 'real-http-ui', async () => {
      const before = requests.length;
      await real.goto(base + `/apps/${appA.id}/endpoints/${endpointA.id}`, { waitUntil: 'networkidle' });
      await real.getByRole('button', { name: '发布与调用', exact: true }).click();
      await real.waitForTimeout(350);
      assert.equal(await real.getByRole('heading', { name: '调用审计日志', exact: true }).count(), 0);
      assert.equal(await real.getByRole('columnheader', { name: '调用时间', exact: true }).count(), 0);
      const automatic = requests.slice(before).filter(row => row.path === API || /\/calls$/.test(row.path));
      assert.equal(automatic.length, 0, 'editor mount/publish tab must not fetch any log endpoint');
      const link = real.getByRole('button', { name: '查看本接口调用日志', exact: true }).or(real.getByRole('link', { name: '查看本接口调用日志', exact: true }));
      assert.equal(await link.count(), 1);
      const input = real.getByTitle('接口名称（点击直接修改）', { exact: true });
      await input.fill((await input.inputValue()).slice(0, 35) + '_unsaved_browser');
      await link.click();
      const dialog = real.getByRole('dialog', { name: '确认操作', exact: true });
      await dialog.waitFor();
      assert.match(await dialog.innerText(), /未保存|离开/);
      await dialog.getByRole('button', { name: '取消', exact: true }).click();
      assert.ok(new URL(real.url()).pathname.includes('/endpoints/'));
      const waiting = real.waitForResponse(r => isCalls(r) && matches(r.url(), { appId: appA.id, endpointId: endpointA.id }));
      await link.click();
      await dialog.getByRole('button', { name: '确认离开', exact: true }).click();
      assert.equal((await waiting).status(), 200);
      assert.equal(new URL(real.url()).pathname, '/call-logs');
      assert.ok(matches(real.url(), { appId: appA.id, endpointId: endpointA.id }));
      return { editorAutomaticLogRequests: automatic.length, link: new URL(real.url()).pathname + new URL(real.url()).search, unsavedDraftNotSaved: true };
    });

    await run('L16_mock_colors_zero_duration_versions_details_and_deleted_names', 'isolated-page-route', async () => {
      const page = await mockPage(route => route.fulfill({ json: { items: fixtures, total: fixtures.length, limit: 50, offset: 0 } }), 'visual-edge');
      try {
        await gotoLogs(page);
        const success = page.locator('tbody tr').filter({ hasText: fixtures[0].path }).first();
        const failed = page.locator('tbody tr').filter({ hasText: fixtures[1].path }).first();
        const unknown = page.locator('tbody tr').filter({ hasText: fixtures[2].path }).first();
        await success.waitFor();
        assert.match(await success.innerText(), /0\s*ms/);
        assert.match(await success.innerText(), /v7/);
        assert.match(await success.innerText(), /已删除应用快照/);
        assert.match(await success.innerText(), /已删除接口快照/);
        assert.match(await failed.innerText(), /历史版本/);
        const colors = { success: await statusColor(success, '成功'), failed: await statusColor(failed, '失败'), unknown: await statusColor(unknown, '未知') };
        const green = rgb(colors.success.color), red = rgb(colors.failed.color), neutral = rgb(colors.unknown.color);
        assert.ok(green[1] > green[0] + 30, 'success should be green');
        assert.ok(red[0] > red[1] + 30, 'failed should be red');
        assert.ok(Math.max(...neutral) - Math.min(...neutral) < 80, 'unknown should have neutral color even with HTTP500');
        for (const [row, item] of [[success, fixtures[0]], [failed, fixtures[1]]]) {
          await row.getByRole('button', { name: '详情', exact: true }).click();
          const drawer = page.locator('.detail-drawer');
          await drawer.waitFor();
          await drawer.evaluate(async el => { await Promise.all(el.getAnimations().map(animation => animation.finished.catch(() => {}))); });
          const box = await drawer.boundingBox();
          assert.ok(box && box.x >= 0 && box.y >= 0 && box.x + box.width <= 1921 && box.y + box.height <= 1081, 'detail drawer must finish its animation inside the viewport');
          assert.match(await drawer.innerText(), new RegExp(item.revisionId));
          assert.match(await drawer.innerText(), /visible-value/);
          assert.match(await drawer.innerText(), /\*\*\*/);
          if (item.errorId) assert.match(await drawer.innerText(), new RegExp(item.errorId));
          assert.match(await drawer.innerText(), new RegExp(String(item.httpStatus)));
          assert.equal(await drawer.getByRole('heading', { name: /响应正文|响应报文/ }).count(), 0);
          await page.screenshot({ path: path.join(ROOT, `L16-ui-detail-${item.outcome}.png`), fullPage: true, animations: 'disabled' });
          await drawer.getByRole('button', { name: '关闭', exact: true }).click();
        }
        const overflow = await page.evaluate(() => ({ document: document.documentElement.scrollWidth, viewport: innerWidth }));
        assert.ok(overflow.document <= overflow.viewport + 2, 'long values must scroll within their container');
        await page.screenshot({ path: path.join(ROOT, 'L16-ui-details-states.png'), fullPage: true, animations: 'disabled' });
        return { colors, overflow, rows: fixtures.length, responseBodiesInvented: false };
      } finally { await page.close(); }
    });

    await run('L16_mock_empty_error_retry_and_loading', 'isolated-page-route', async () => {
      let mode = 'empty', release;
      const page = await mockPage(async route => {
        if (mode === 'error') return route.fulfill({ status: 503, json: { message: '独立验收模拟服务不可用', requestId: 'ui-error-request' } });
        if (mode === 'loading') await new Promise(resolve => { release = resolve; });
        return route.fulfill({ json: { items: mode === 'loaded' ? [fixtures[0]] : [], total: mode === 'loaded' ? 1 : 0, limit: 50, offset: 0 } });
      }, 'empty-error');
      try {
        await gotoLogs(page);
        assert.match(await bodyText(page), /暂无.*(调用|日志)|没有.*(调用|日志)/);
        mode = 'error';
        const errorResponse = page.waitForResponse(isCalls);
        await refresh(page); assert.equal((await errorResponse).status(), 503);
        await waitText(page, '独立验收模拟服务不可用');
        assert.equal(await page.locator('tbody tr').count(), 0);
        await page.screenshot({ path: path.join(ROOT, 'L16-ui-error-state.png'), fullPage: true, animations: 'disabled' });
        mode = 'loading';
        await refresh(page);
        await page.waitForFunction(() => /加载中|加载调用日志|正在加载/.test(document.body.innerText));
        for (let i = 0; i < 100 && !release; i++) await delay(20);
        assert.ok(release, 'pending response must be held');
        mode = 'loaded';
        const recovered = page.waitForResponse(isCalls); release();
        assert.equal((await recovered).status(), 200);
        await waitText(page, fixtures[0].path);
        assert.doesNotMatch(await bodyText(page), /独立验收模拟服务不可用/);
        return { emptyDistinctFromError: true, real503: true, loadingVisible: true, retryRecovered: true };
      } finally { release?.(); await page.close(); }
    });

    await run('L16_mock_late_response_cannot_replace_newer_route', 'isolated-page-route', async () => {
      let releaseOld, oldStarted = false;
      const stale = mockRow('STALE-APP-A', { endpointName: 'STALE_RESPONSE_MUST_NOT_RENDER' });
      const newest = mockRow('NEWEST-ALL', { endpointName: 'NEWEST_RESPONSE_IS_VISIBLE' });
      const page = await mockPage(async route => {
        const q = queryOf(route.request().url());
        if (q.appId === appA.id) {
          oldStarted = true;
          await new Promise(resolve => { releaseOld = resolve; });
          return route.fulfill({ json: { items: [stale], total: 1, limit: 50, offset: 0 } }).catch(() => {});
        }
        return route.fulfill({ json: { items: [newest], total: 1, limit: 50, offset: 0 } });
      }, 'race');
      try {
        await gotoLogs(page);
        await waitText(page, newest.path);
        await choose(page, 0, appA.id, appA.name);
        for (let i = 0; i < 100 && !oldStarted; i++) await delay(20);
        assert.ok(oldStarted && releaseOld, 'first filter response is pending');
        const changed = await receive(page, { appId: appB.id, endpointId: '', outcome: '' }, () => choose(page, 0, appB.id, appB.name));
        assert.equal(changed.items[0].id, newest.id);
        await waitText(page, newest.path);
        releaseOld();
        await page.waitForTimeout(600);
        assert.match(await bodyText(page), /NEWEST_RESPONSE_IS_VISIBLE/);
        assert.doesNotMatch(await bodyText(page), /STALE_RESPONSE_MUST_NOT_RENDER/);
        assert.equal(new URL(page.url()).searchParams.get('appId'), appB.id);
        await page.screenshot({ path: path.join(ROOT, 'L16-race-newest-response.png'), fullPage: true, animations: 'disabled' });
        return { slowerResponseReleasedAfterNewFilter: true, staleResponseRendered: false };
      } finally { releaseOld?.(); await page.close(); }
    });

    await run('L16_mock_old_application_metadata_cannot_replace_new_options', 'isolated-page-route', async () => {
      let releaseOld, oldStarted = false;
      const page = await mockPage(route => route.fulfill({ json: { items: [fixtures[0]], total: 1, limit: 50, offset: 0 } }), 'metadata-race');
      await page.route('**/api/apps/*/endpoints', async route => {
        const appId = new URL(route.request().url()).pathname.split('/')[3];
        if (appId === appA.id) {
          oldStarted = true;
          await new Promise(resolve => { releaseOld = resolve; });
          return route.fulfill({ json: [{ ...endpointA, id: 'slow-only-app-a', name: 'SLOW_A_ONLY_ENDPOINT' }] }).catch(() => {});
        }
        return route.fulfill({ json: [{ ...endpointsB[0], id: 'fast-only-app-b', name: 'FAST_B_ONLY_ENDPOINT' }] });
      });
      try {
        await gotoLogs(page);
        await choose(page, 0, appA.id, appA.name);
        for (let i = 0; i < 100 && !oldStarted; i++) await delay(20);
        assert.ok(oldStarted && releaseOld);
        await receive(page, { appId: appB.id }, () => choose(page, 0, appB.id, appB.name));
        await page.waitForFunction(() => [...document.querySelectorAll('#select-endpoint option')].some(el => el.textContent.includes('FAST_B_ONLY_ENDPOINT')));
        releaseOld();
        await page.waitForTimeout(500);
        const options = await page.getByLabel('接口', { exact: true }).locator('option').allTextContents();
        assert.ok(options.some(text => text.includes('FAST_B_ONLY_ENDPOINT')));
        assert.ok(!options.some(text => text.includes('SLOW_A_ONLY_ENDPOINT')), 'late app-A metadata must not replace current app-B options');
        return { selectedApp: appB.id, endpointOptions: options };
      } finally { releaseOld?.(); await page.screenshot({ path: path.join(ROOT, 'L16-metadata-race-final.png'), fullPage: true, animations: 'disabled' }).catch(() => {}); await page.close(); }
    });

    await run('L16_mock_cleared_application_cannot_resurrect_old_options', 'isolated-page-route', async () => {
      let releaseOld, oldStarted = false;
      const page = await mockPage(route => route.fulfill({ json: { items: [], total: 0, limit: 50, offset: 0 } }), 'metadata-clear');
      await page.route(`**/api/apps/${appA.id}/endpoints`, async route => {
        oldStarted = true;
        await new Promise(resolve => { releaseOld = resolve; });
        return route.fulfill({ json: [{ ...endpointA, id: 'slow-clear-app-a', name: 'STALE_AFTER_CLEAR' }] }).catch(() => {});
      });
      try {
        await gotoLogs(page);
        await choose(page, 0, appA.id, appA.name);
        for (let i = 0; i < 100 && !oldStarted; i++) await delay(20);
        assert.ok(oldStarted && releaseOld);
        await receive(page, { appId: '' }, () => choose(page, 0, '', '全部应用'));
        releaseOld(); await page.waitForTimeout(500);
        assert.equal(await page.getByLabel('接口', { exact: true }).isDisabled(), true);
        const options = await page.getByLabel('接口', { exact: true }).locator('option').allTextContents();
        assert.equal(options.length, 1);
        assert.ok(!options.some(text => text.includes('STALE_AFTER_CLEAR')));
        return { endpointOptions: options, disabled: true };
      } finally { releaseOld?.(); await page.close(); }
    });

    for (const resource of ['apps', 'endpoints']) {
      await run(`L16_mock_logs_load_while_${resource}_metadata_is_pending`, 'isolated-page-route', async () => {
        let releaseMeta, metadataStarted = false;
        const page = await mockPage(route => route.fulfill({ json: { items: [fixtures[0]], total: 1, limit: 50, offset: 0 } }), `metadata-independent-${resource}`);
        const target = resource === 'apps' ? '**/api/apps' : `**/api/apps/${appA.id}/endpoints`;
        await page.route(target, async route => {
          metadataStarted = true;
          await new Promise(resolve => { releaseMeta = resolve; });
          return route.fulfill({ json: resource === 'apps' ? apps : endpointsA }).catch(() => {});
        });
        try {
          const received = page.waitForResponse(isCalls, { timeout: 4000 });
          await page.goto(base + '/call-logs?appId=' + encodeURIComponent(appA.id), { waitUntil: 'domcontentloaded' });
          assert.equal((await received).status(), 200, 'logs should not wait for optional application/endpoint names');
          assert.ok(metadataStarted && releaseMeta);
          await waitText(page, fixtures[0].path);
          return { resource, logRowsLoadedBeforeMetadata: true };
        } finally { releaseMeta?.(); await page.close(); }
      });
    }

    await run('L16_mock_metadata_failure_preserves_logs_without_false_archive_labels', 'isolated-page-route', async () => {
      const record = mockRow('metadata-error-known', { appId: appA.id, appName: appA.name, appCode: appA.code, endpointId: endpointA.id, endpointName: endpointA.name });
      const page = await mockPage(route => route.fulfill({ json: { items: [record], total: 1, limit: 50, offset: 0 } }), 'metadata-failure');
      await page.route('**/api/apps', route => route.fulfill({ status: 503, json: { message: '目录暂时不可用' } }));
      await page.route(`**/api/apps/${appA.id}/endpoints`, route => route.fulfill({ status: 503, json: { message: '接口目录暂时不可用' } }));
      try {
        await gotoLogs(page, { appId: appA.id, endpointId: endpointA.id });
        await waitText(page, record.path);
        const appLabel = await page.getByLabel('应用', { exact: true }).locator('option:checked').innerText();
        const endpointLabel = await page.getByLabel('接口', { exact: true }).locator('option:checked').innerText();
        assert.match(appLabel, new RegExp(appA.name));
        assert.match(endpointLabel, new RegExp(endpointA.name));
        assert.doesNotMatch(appLabel + endpointLabel, /已归档|已删除/);
        assert.ok(!(await page.locator('.error-box').isVisible()), 'metadata errors should not hide successful logs');
        return { appLabel, endpointLabel, rowsVisibleDespiteMetadataErrors: true };
      } finally { await page.screenshot({ path: path.join(ROOT, 'L16-metadata-failure-fallback.png'), fullPage: true, animations: 'disabled' }).catch(() => {}); await page.close(); }
    });

    await run('L14_mock_page_two_deep_link_and_out_of_range_recovery', 'isolated-page-route', async () => {
      const all = Array.from({ length: 65 }, (_, index) => mockRow(`paged-${index}`, { id: `ui-page-${index}` }));
      const offsets = [];
      const page = await mockPage(route => {
        const q = queryOf(route.request().url()), offset = Number(q.offset || 0), limit = Number(q.limit || 50);
        offsets.push(offset);
        return route.fulfill({ json: { items: all.slice(offset, offset + limit), total: all.length, limit, offset } });
      }, 'pagination-deep-link');
      try {
        const second = await gotoLogs(page, { page: '2' });
        assert.equal(second.offset, 50);
        assert.equal(second.items[0].id, all[50].id);
        await waitText(page, all[50].path);
        assert.match(await page.locator('.page-indicator').innerText(), /2\s*\/\s*2/);
        await page.goto(base + '/call-logs?page=999', { waitUntil: 'networkidle' });
        await page.waitForFunction(() => {
          const text = document.querySelector('.page-indicator')?.textContent || '';
          const parsed = text.match(/(\d+)\s*\/\s*(\d+)/);
          return parsed && +parsed[1] >= 1 && +parsed[1] <= +parsed[2] && document.querySelectorAll('tbody tr').length > 0;
        }, null, { timeout: 4000 });
        const current = Number(new URL(page.url()).searchParams.get('page') || 1);
        assert.ok(current >= 1 && current <= 2, 'out-of-range URL should normalize to a valid page');
        return { initialPageTwoOffset: second.offset, recoveredPage: current, offsets };
      } finally { await page.screenshot({ path: path.join(ROOT, 'L14-pagination-deep-link-final.png'), fullPage: true, animations: 'disabled' }).catch(() => {}); await page.close(); }
    });

    await run('L14_mock_invalid_page_values_fall_back_to_first_page', 'isolated-page-route', async () => {
      const offsets = [];
      const page = await mockPage(route => {
        const offset = Number(queryOf(route.request().url()).offset || 0); offsets.push(offset);
        return route.fulfill({ json: { items: offset === 0 ? [fixtures[0]] : [], total: 100, limit: 50, offset } });
      }, 'invalid-pages');
      try {
        for (const value of ['2abc', '2.5', '0', '-1', '9007199254740992']) {
          const received = page.waitForResponse(isCalls);
          await page.goto(base + '/call-logs?page=' + encodeURIComponent(value), { waitUntil: 'networkidle' });
          const response = await received;
          assert.equal(Number(queryOf(response.url()).offset || 0), 0, `invalid page ${value} must request first page`);
          await waitText(page, fixtures[0].path);
        }
        return { offsets };
      } finally { await page.close(); }
    });

    await run('L17_real_vite_spa_api_and_reserved_path_boundary', 'real-http-ui', async () => {
      for (const p of ['/call-logs', '/call-logs?outcome=success']) {
        const response = await context.request.get(base + p);
        assert.equal(response.status(), 200, await response.text());
        assert.match(response.headers()['content-type'], /text\/html/);
      }
      shape(await getJson(API + '?limit=1&offset=0'));
      for (const p of ['/src/main.ts', '/@vite/client']) {
        const response = await context.request.get(base + p);
        assert.equal(response.status(), 200);
        assert.match(response.headers()['content-type'], /javascript/);
      }
      const policy = await real.evaluate(async () => {
        const routes = await import('/src/endpointRoute.ts');
        return {
          reserved: routes.customRequestPathError('/call-logs'),
          reservedChild: routes.customRequestPathError('/call-logs/demo'),
          boundary: routes.customRequestPathError('/call-logs-extra/query'),
          spa: routes.shouldBypassProxy('/call-logs?appId=a'),
          boundaryBypass: routes.shouldBypassProxy('/call-logs-extra/query'),
          apiBypass: routes.shouldBypassProxy('/api/admin/call-logs'),
        };
      });
      assert.ok(policy.reserved && policy.reservedChild);
      assert.equal(policy.boundary, null);
      assert.equal(policy.spa, true);
      assert.equal(policy.boundaryBypass, false);
      assert.equal(policy.apiBypass, false);
      const boundary = meta.boundaryRoute;
      assert.ok(boundary && boundary.path === '/call-logs-extra/query' && boundary.method === 'GET', 'fixture must publish a read-only GET boundary route');
      const response = await context.request.get(base + boundary.path);
      assert.equal(response.status(), boundary.expectedStatus ?? 201, await response.text());
      const responseBody = await response.json();
      assert.ok(responseBody && typeof responseBody === 'object', 'boundary route must return JSON instead of SPA HTML');
      assert.ok(hmr.length, 'isolated Vite HMR should connect');
      return { policy, boundaryStatus: response.status(), boundaryResponse: responseBody, hmrConnections: hmr.length };
    });

    await run('L14_L17_no_page_errors_or_management_mutations', 'browser-observation', async () => {
      assert.equal(pageErrors.length, 0, JSON.stringify(pageErrors));
      const mutations = requests.filter(row => !['GET', 'HEAD', 'OPTIONS'].includes(row.method));
      assert.equal(mutations.length, 0, JSON.stringify(mutations));
      return { pageErrors: pageErrors.length, mutations: mutations.length };
    });
  } catch (error) {
    checks.push({ name: 'browser_setup_or_fixture', kind: 'setup', status: 'failed', error: error.stack });
  } finally {
    if (browser?.isConnected()) await trackOwned().catch(() => {});
    await context?.close().catch(error => checks.push({ name: 'context-close', status: 'failed', error: error.message }));
    await browser?.close().catch(error => checks.push({ name: 'browser-close', status: 'failed', error: error.message }));
    const ownedIds = new Set(owned.map(p => p.pid));
    let remaining = [];
    for (let i = 0; i < 60; i++) {
      remaining = processList().filter(p => ownedIds.has(p.pid));
      if (!remaining.length) break;
      await delay(50);
    }
    // A residual must still have the exact captured command and belong to this
    // automation profile before any termination; user Chrome is never targeted.
    const terminated = [];
    for (const p of remaining) {
      const captured = owned.find(row => row.pid === p.pid);
      if (p.command === captured.command && /playwright_chromiumdev_profile|--headless/.test(p.command)) {
        try { process.kill(p.pid, 'SIGTERM'); terminated.push(p.pid); } catch {}
      }
    }
    if (terminated.length) await delay(500);
    remaining = processList().filter(p => ownedIds.has(p.pid));
    const afterProcesses = visibleProcesses();
    const beforeScreen = new Set(beforeProcesses.filter(p => p.kind === 'screen-control').map(p => p.pid));
    const newScreen = afterProcesses.filter(p => p.kind === 'screen-control' && !beforeScreen.has(p.pid));
    const cleanup = { closed: !remaining.length, browserPids: [...ownedIds], remaining: remaining.map(p => ({ pid: p.pid, ppid: p.ppid, state: p.state })), terminated, beforeProcesses, afterProcesses, newScreenServices: newScreen, at: new Date().toISOString() };
    fs.writeFileSync(path.join(ROOT, 'browser-closed.json'), JSON.stringify(cleanup, null, 2));
    if (remaining.length || newScreen.length) checks.push({ name: 'L18_browser_cleanup', status: 'failed', detail: cleanup });
    else checks.push({ name: 'L18_browser_cleanup', status: 'passed', detail: { closed: true, trackedBrowserPids: [...ownedIds], screenServiceStarted: false } });
    const status = checks.every(check => check.status === 'passed') ? 'passed' : 'failed';
    fs.writeFileSync(path.join(ROOT, 'browser-results.json'), JSON.stringify({ status, base, checks, pageErrors, requests, hmr, cleanup }, null, 2));
    console.log('RESULT', status, `${checks.filter(check => check.status === 'passed').length}/${checks.length}`);
    process.exitCode = status === 'passed' ? 0 : 1;
  }
})();
