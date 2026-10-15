const {chromium}=require('/Users/yangyikang/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright');
const fs=require('node:fs');const assert=require('node:assert/strict');
const root='/tmp/lingye-custom-route-status-acceptance-20261014';const meta=JSON.parse(fs.readFileSync(root+'/runtime.json'));
const base=`http://127.0.0.1:${meta.webport}`;const api=meta.endpointPath;const checks=[];const errors=[];const mutations=[];const hmr=[];
(async()=>{
 const browser=await chromium.launch({headless:true,executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
 const browserPids=[];try{const cdp=await browser.newBrowserCDPSession();const info=await cdp.send('SystemInfo.getProcessInfo');browserPids.push(...info.processInfo.map(p=>p.id));await cdp.detach()}catch{}
 const context=await browser.newContext({viewport:{width:1920,height:1080}});const page=await context.newPage();page.setDefaultTimeout(15000);
 const check=(name,detail)=>{checks.push({name,status:'passed',detail});console.log('PASS',name)};
 page.on('websocket',ws=>ws.on('framereceived',frame=>{try{const data=JSON.parse(String(frame.payload));if(data.type==='connected')hmr.push({connected:true,path:new URL(ws.url()).pathname})}catch{}}));
 page.on('pageerror',e=>errors.push(e.message));page.on('dialog',d=>d.accept());page.on('request',r=>{if(['PUT','POST'].includes(r.method()))mutations.push({method:r.method(),path:new URL(r.url()).pathname,body:r.postData()})});
 const tab=async(name)=>{await page.getByRole('button',{name,exact:true}).first().click()};
 const config=async()=>{if(!await page.getByLabel('路径模式',{exact:true}).isVisible())await page.getByTitle('接口属性配置（路径、请求方法、数据源等）',{exact:true}).click()};
 try{
  await page.goto(base+`/apps/${meta.appId}/endpoints/${meta.endpointId}`,{waitUntil:'networkidle'});await config();
  assert.equal(await page.getByLabel('路径模式',{exact:true}).inputValue(),'prefixed');assert.equal(await page.getByLabel('成功 HTTP 状态码',{exact:true}).inputValue(),'200');
  await page.getByLabel('路径模式',{exact:true}).selectOption('custom');await page.getByLabel('调用路径',{exact:true}).fill('/acceptance/browser/recheck');await page.getByLabel('成功 HTTP 状态码',{exact:true}).fill('201');
  assert.match(await page.locator('.route-config-preview').innerText(),/POST \/acceptance\/browser\/recheck/);
  const savedResponse=page.waitForResponse(r=>new URL(r.url()).pathname===api&&r.request().method()==='PUT');
  await page.getByTitle('保存当前草稿',{exact:true}).click();const sr=await savedResponse;assert.equal(sr.status(),200,await sr.text());const sent=sr.request().postDataJSON();const saved=await sr.json();
  assert.equal(sent.pathMode,'custom');assert.equal(sent.successHttpStatus,201);assert.equal(saved.path,'/acceptance/browser/recheck');assert.equal(saved.pathMode,'custom');assert.equal(saved.successHttpStatus,201);
  check('A08 real browser save sends and persists custom path and201',{sent:{path:sent.path,pathMode:sent.pathMode,successHttpStatus:sent.successHttpStatus},revisionId:saved.revisionId});
  await page.reload({waitUntil:'networkidle'});await config();
  assert.equal(await page.getByLabel('路径模式',{exact:true}).inputValue(),'custom');assert.equal(await page.getByLabel('调用路径',{exact:true}).inputValue(),'/acceptance/browser/recheck');assert.equal(await page.getByLabel('成功 HTTP 状态码',{exact:true}).inputValue(),'201');
  check('A08 refresh preserves mode path and status');await page.screenshot({path:root+'/config-saved-and-reloaded.png',fullPage:true});
  for(const status of ['204','205']){
   await page.getByLabel('成功 HTTP 状态码',{exact:true}).fill(status);const before=mutations.length;await page.getByTitle('保存当前草稿',{exact:true}).click();await page.waitForTimeout(300);
   assert.equal(mutations.length,before,'excluded status must not send save/test');assert.match(await page.locator('body').innerText(),/不支持204\/205/);
   check('A07 browser refuses '+status+' before network mutation');await page.reload({waitUntil:'networkidle'});await config();assert.equal(await page.getByLabel('成功 HTTP 状态码',{exact:true}).inputValue(),'201');
  }
  await page.getByTitle('打开测试工作台弹窗',{exact:true}).click();const dialog=page.getByRole('dialog',{name:'测试工作台',exact:true});await dialog.waitFor();
  const testResponse=page.waitForResponse(r=>new URL(r.url()).pathname===api+'/test'&&r.request().method()==='POST');
  await dialog.getByRole('button',{name:/^(测试运行|保存并测试)$/}).click();const tr=await testResponse;assert.equal(tr.status(),200);const tested=await tr.json();assert.equal(tested.outcome,'passed');assert.equal(tested.responsePreview.status,201);
  check('A15 browser test management200 previews interface201 with body',tested.responsePreview);
  await dialog.getByRole('button',{name:'前往发布',exact:true}).click();
  const publishResponse=page.waitForResponse(r=>new URL(r.url()).pathname===api+'/publish'&&r.request().method()==='POST');
  await page.getByTitle('发布当前已测试通过的草稿版本',{exact:true}).click();const pr=await publishResponse;assert.equal(pr.status(),200,await pr.text());const receipt=await pr.json();assert.equal(receipt.ok,true);assert.equal(receipt.publishedContract.successHttpStatus,201);assert.equal(receipt.publishedContract.pathMode,'custom');
  await page.waitForFunction(()=>document.querySelector('.endpoint-url-text')?.textContent.includes('/acceptance/browser/recheck'));assert.match(await page.locator('.endpoint-url-text').innerText(),/\/acceptance\/browser\/recheck/);assert.doesNotMatch(await page.locator('.endpoint-url-text').innerText(),/\/api\/open\//);
  check('A05/A19 browser publishes exact full URL without fixed prefix');
  const invokeResponse=page.waitForResponse(r=>new URL(r.url()).pathname==='/acceptance/browser/recheck'&&r.request().method()==='POST');
  await page.getByRole('button',{name:'执行正式调用',exact:true}).click();
  const confirm=page.getByRole('dialog',{name:'确认操作'});await confirm.waitFor();await confirm.getByRole('button',{name:/^确认(执行|调用)$/}).click();
  const ir=await invokeResponse;assert.equal(new URL(ir.url()).origin,base);assert.equal(ir.status(),201,await ir.text());const body=await ir.json();assert.equal(body.rows[0].n,1);await page.locator('.invoke-status-badge.pass').waitFor();assert.match(await page.locator('.invoke-status-badge.pass').innerText(),/HTTP 201/);
  const displayed=JSON.parse(await page.locator('.invoke-output-col pre.formatted-json').innerText());assert.deepEqual(displayed,body);
  check('A05/A20 browser same-origin custom path returns real201 and intactJSON',{path:new URL(ir.url()).pathname,status:ir.status(),body});await page.screenshot({path:root+'/custom-path-http201-body.png',fullPage:true});
  await tab('接口文档');await page.getByRole('button',{name:'已发布版本 (线上态)',exact:true}).click();const doc=await page.locator('body').innerText();assert.match(doc,/成功 HTTP 201/);assert.match(doc,/\/acceptance\/browser\/recheck/);check('A19 published docs show actual full path and status');await page.screenshot({path:root+'/custom-path-documentation.png',fullPage:true});
  // Validate proxy handles names which resemble frontend paths or static files.
  const data=async(method,p,b)=>{const r=await context.request.fetch(base+p,{method,...(b===undefined?{}:{data:b})});assert.equal(r.status(),200,await r.text());return r.json()};
  for(const [path,status] of [['/acceptance/result.json',201],['/__report/query',207],['/apps-extra/query',202]]){
   const ep=await data('POST',`/api/apps/${meta.appId}/endpoints`,{name:'proxy_'+status,path,pathMode:'custom',successHttpStatus:status,method:'POST',datasourceId:meta.datasourceId,sql:'SELECT 1 AS n',params:[]});const p=`/api/apps/${meta.appId}/endpoints/${ep.id}`;
   const t=await data('POST',p+'/test',{payload:{},revisionId:ep.revisionId});assert.equal(t.outcome,'passed');const receipt=await data('POST',p+'/publish',{expectedRevisionId:ep.revisionId});assert.equal(receipt.ok,true);
   const r=await context.request.post(base+path,{data:{}});assert.equal(r.status(),status,await r.text());assert.equal((await r.json()).rows[0].n,1);check('A19 proxy forwards literal custom route '+path);
  }
  for(const status of [202,207,299]){
   const current=await data('GET',api);current.successHttpStatus=status;const changed=await data('PUT',api,current);
   const tested=await data('POST',api+'/test',{payload:{},revisionId:changed.revisionId});assert.equal(tested.outcome,'passed');assert.equal(tested.responsePreview.status,status);
   const pub=await data('POST',api+'/publish',{expectedRevisionId:changed.revisionId});assert.equal(pub.ok,true);
   await page.reload({waitUntil:'networkidle'});await tab('发布与调用');
   const response=page.waitForResponse(r=>new URL(r.url()).pathname==='/acceptance/browser/recheck'&&r.request().method()==='POST');
   await page.getByRole('button',{name:'执行正式调用',exact:true}).click();const confirm=page.getByRole('dialog',{name:'确认操作'});await confirm.waitFor();await confirm.getByRole('button',{name:'确认执行',exact:true}).click();
   const received=await response;assert.equal(new URL(received.url()).origin,base);assert.equal(received.status(),status);const body=await received.json();assert.equal(body.rows[0].n,1);
   await page.waitForFunction(code=>document.querySelector('.invoke-status-badge.pass')?.textContent.includes('HTTP '+code),status);
   assert.deepEqual(JSON.parse(await page.locator('.invoke-output-col pre.formatted-json').innerText()),body);check('A20 UI displays HTTP'+status+' success and full JSON');
  }
  const app=await context.request.get(base+`/apps/${meta.appId}`);assert.equal(app.status(),200);assert.match(app.headers()['content-type'],/text\/html/);
  const module=await context.request.get(base+'/src/main.ts');assert.equal(module.status(),200);assert.match(module.headers()['content-type'],/javascript/);
  const vite=await context.request.get(base+'/@vite/client');assert.equal(vite.status(),200);assert.match(vite.headers()['content-type'],/javascript/);
  const apps=await context.request.get(base+'/api/apps');assert.equal(apps.status(),200);assert.ok(Array.isArray(await apps.json()));assert.ok(hmr.length>0,'Vite HMR websocket must connect');check('A19 SPA refresh Vite modules HMR connection and management API remain accessible',hmr);
  assert.equal(errors.length,0,errors);check('A20 browser runtime has no page errors');
  fs.writeFileSync(root+'/browser-results.json',JSON.stringify({status:'passed',checks,errors,mutations,hmr},null,2));
 }catch(e){await page.screenshot({path:root+'/browser-failure.png',fullPage:true}).catch(()=>{});fs.writeFileSync(root+'/browser-results.json',JSON.stringify({status:'failed',checks,errors,mutations,error:e.stack},null,2));throw e;}
 finally{await context.close();await browser.close();fs.writeFileSync(root+'/browser-closed.json',JSON.stringify({closed:true,browserPids,at:new Date().toISOString()}));}
})().catch(e=>{console.error(e.stack);process.exitCode=1});
