import json,pathlib,urllib.request,urllib.error,subprocess,sys
run=pathlib.Path(__file__).parent;meta=json.loads((run/'runtime.json').read_text());base=f"http://127.0.0.1:{meta['apiport']}";checks=[];http=[]
def req(method,path,body=None,status=200,raw=None):
 data=raw.encode() if raw is not None else None if body is None else json.dumps(body).encode()
 request=urllib.request.Request(base+path,data,{'Content-Type':'application/json','X-Request-Id':'custom-route-independent-acceptance'},method=method)
 try:
  with urllib.request.urlopen(request,timeout=15) as r:s=r.status;text=r.read().decode();headers=dict(r.headers)
 except urllib.error.HTTPError as e:s=e.code;text=e.read().decode();headers=dict(e.headers)
 try:v=json.loads(text)
 except ValueError:v=text
 http.append({'method':method,'path':path,'httpStatus':s,'body':v,'headers':headers})
 if status is not None:assert s==status,(method,path,s,v)
 return v if status is not None else (s,v)
def check(name,ok,detail=None):
 assert ok,(name,detail);checks.append({'check':name,'status':'passed','detail':detail});print('PASS',name,flush=True)
def path(ep,app=None):return f"/api/apps/{app or meta['appId']}/endpoints/{ep['id']}"
def create(name,p,mode=None,status=None,method='POST',sql='SELECT 1 AS n',app=None,params=None):
 b={'name':name,'path':p,'method':method,'datasourceId':meta['datasourceId'],'sql':sql,'params':params or [],'timeoutSec':2,'maxReturnRows':10,'maxAffectedRows':1}
 if mode is not None:b['pathMode']=mode
 if status is not None:b['successHttpStatus']=status
 return req('POST',f"/api/apps/{app or meta['appId']}/endpoints",b)
def test(ep,payload=None,app=None):
 t=req('POST',path(ep,app)+'/test',{'payload':payload or {},'revisionId':ep['revisionId']});assert t['outcome']=='passed',t;return t
def publish(ep,payload=None,app=None):
 t=test(ep,payload,app);v=req('POST',path(ep,app)+'/publish',{'expectedRevisionId':ep['revisionId']});assert v['ok'] is True,v;return t,v
def invoke(p,status,body=None):return req('POST',p,{} if body is None else body,status=status)
def value(body):return body.get('data',body)
try:
 old=create('默认兼容','/legacy');op=path(old);old_id=old['revisionId']
 check('A04 old defaults preserve prefixed path and200',old['pathMode']=='prefixed' and old['successHttpStatus']==200 and old['requestPath']=='/api/open/custom_route_acceptance/legacy')
 old['pathMode']='prefixed';old['successHttpStatus']=200;old=req('PUT',op,old)
 check('A04 explicit defaults do not change revision',old['revisionId']==old_id and old['revisionNumber']==1)
 publish(old);check('A04 old prefixed invocation remains200 withJSON',invoke(old['requestPath'],200)['rows'][0]['n']==1)
 params=[{'name':'state','sourceKey':'state','type':'string','required':True,'requestPath':'request.filter.state'}]
 ep=create('完整路径与201报文','/acceptance/staff/query','custom',201,sql='SELECT :state AS state',params=params);p=path(ep);v1=ep['revisionId']
 ep['responseTemplate']='{"code":"0000","message":"成功","data":{{data}}}';ep=req('PUT',p,ep);v1=ep['revisionId'];first_number=ep['revisionNumber']
 loaded=req('GET',p);check('A08 save and reload preserve custom full path and201',all(loaded[k]==ep[k] for k in ['path','pathMode','successHttpStatus','params']) and loaded['requestPath']=='/acceptance/staff/query')
 payload={'request':{'filter':{'state':'X'}}};preview,receipt=publish(ep,payload);ep=req('GET',p)
 check('A05/A15 preview and published contract show201',preview['responsePreview']['status']==201 and ep['publishedContract']['successHttpStatus']==201 and ep['publishedContract']['requestPath']=='/acceptance/staff/query')
 body=invoke('/acceptance/staff/query',201,payload)
 check('A05/A20 custom201 returns intact configuredJSON',body=={'code':'0000','message':'成功','data':{'rows':[{'state':'X'}]}},body)
 s,_=req('POST','/api/open/custom_route_acceptance/acceptance/staff/query',payload,status=None);check('A05 custom has no silent prefixed alias',s>=400,s)
 for code in [200,202,207,226,299]:
  c=create('code'+str(code),'/acceptance/code/'+str(code),'custom',code,sql=f'SELECT {code} AS n');publish(c);b=invoke(c['requestPath'],code);check('A06 status'+str(code)+' returns JSON',b['rows'][0]['n']==code)
 for code in [204,205,199,300,200.5,'201',None]:
  b={**loaded,'name':'invalid','path':'/acceptance/invalid'+str(code).replace('.','_'),'successHttpStatus':code};e=req('POST',f"/api/apps/{meta['appId']}/endpoints",b,status=400)
  assert e.get('field')=='successHttpStatus',e
  b={**req('GET',p),'successHttpStatus':code};req('PUT',p,b,status=400)
 check('A06/A07 reject204205 and invalid statuses on create/update',True)
 for code in [204,205]:
  b={**req('GET',p),'successHttpStatus':code,'draft':True,'payload':payload};req('POST',p+'/test',b,status=400)
 check('A07 reject204205 in draft test',True)
 for bad in ['/api/apps/hidden','/api/admin/probe','/apps/conflict','/assets/file','/x//y','/x/../y','/x/','https://example.com/x','/x%2fy','/x?q=1']:
  b={**loaded,'name':'badpath','path':bad};req('POST',f"/api/apps/{meta['appId']}/endpoints",b,status=400)
 check('A13 reserved and malformed paths rejected',True)
 # An unpublished draft must not influence the old published contract.
 ep=req('GET',p);ep.update(path='/acceptance/staff/query-v2',successHttpStatus=202);ep=req('PUT',p,ep)
 check('A09 draft change invalidates proof',ep['revisionId']!=v1 and ep.get('testCurrent') is False)
 check('A09 old published path still returns201JSON',invoke('/acceptance/staff/query',201,payload)['data']['rows'][0]['state']=='X')
 s,_=req('POST',ep['requestPath'],payload,status=None);check('A09 new draft path not callable',s>=400,s)
 s,b=req('POST',p+'/publish',{'expectedRevisionId':ep['revisionId']},status=None);check('A09 untested publish blocked',s>=400 or b.get('ok') is False,b)
 publish(ep,payload);s,_=req('POST','/acceptance/staff/query',payload,status=None)
 check('A10 publish switches old and new paths/status',s>=400 and invoke('/acceptance/staff/query-v2',202,payload)['data']['rows'][0]['state']=='X')
 # Same complete path, different method resolves distinct contracts.
 getter=create('sharedGET','/acceptance/shared','custom',200,method='GET',sql='SELECT 1 AS kind');poster=create('sharedPOST','/acceptance/shared','custom',201,sql='SELECT 2 AS kind');publish(getter);publish(poster)
 check('A12 method+full path dispatches correctly',req('GET','/acceptance/shared')['rows'][0]['kind']==1 and invoke('/acceptance/shared',201)['rows'][0]['kind']==2)
 other=req('POST','/api/apps',{'name':'冲突验收应用','code':'custom_route_other'})['id']
 duplicate=create('conflict','/acceptance/staff/query-v2','custom',201,app=other);test(duplicate,payload,other)
 conflict=req('POST',path(duplicate,other)+'/publish',{'expectedRevisionId':duplicate['revisionId']},status=409)
 check('A11 cross app conflict409 retains old publication',invoke('/acceptance/staff/query-v2',202,payload)['data']['rows'][0]['state']=='X',conflict.get('code'))
 duplicate2=create('prefixConflict','/api/open/custom_route_acceptance/legacy','custom',201,app=other);test(duplicate2,app=other);req('POST',path(duplicate2,other)+'/publish',{'expectedRevisionId':duplicate2['revisionId']},status=409)
 check('A11 custom and prefixed collisions share unique key',True)
 missing=invoke('/acceptance/staff/query-v2',400,{})
 badjson=req('POST','/acceptance/staff/query-v2',status=400,raw='{')
 check('A14 validation and malformedJSON keep error status/body',missing.get('code')!='0000' and badjson.get('code')!='0000',{'missing':missing,'invalidJSON':badjson})
 histories=req('GET',p+'/revisions');h1=next(h for h in histories if h['revisionId']==v1)
 check('A18 historical custom201 config remains immutable',h1['pathMode']=='custom' and h1['successHttpStatus']==201 and h1['path']=='/acceptance/staff/query')
 restored=req('POST',p+'/rollback',{'revisionId':v1})
 check('A18 restore creates untested new draft without publishing',restored['revisionId']!=v1 and restored['revisionNumber']>first_number and restored['pathMode']=='custom' and restored['successHttpStatus']==201 and restored['testStatus']=='untested' and invoke('/acceptance/staff/query-v2',202,payload)['data']['rows'][0]['state']=='X')
 # Fresh UI fixture starts at defaults for real edit/save/reload checks.
 browser=create('浏览器完整路径保存验收','/browser-default',sql='SELECT 1 AS n');publish(browser)
 before=req('GET',p);beforeHistory=req('GET',p+'/revisions')
 subprocess.run([sys.executable,str(run/'runtime.py'),'restart'],check=True)
 meta=json.loads((run/'runtime.json').read_text())
 fresh=req('GET',p)
 check('A16/A17 PG reopen preserves draft and published contract',all(fresh[k]==before[k] for k in ['revisionId','revisionNumber','pathMode','path','successHttpStatus','publishedContract']) and req('GET',p+'/revisions')==beforeHistory)
 logs=req('GET',p+'/calls');rows=logs.get('items',[])
 check('A15 invocation log carries published path/status/revision',any(x.get('path')=='/acceptance/staff/query-v2' and x.get('httpStatus')==202 and x.get('revisionId')==ep['revisionId'] for x in rows))
 meta.update(endpointId=browser['id'],endpointPath=path(browser),httpStatus='passed',coreEndpointPath=p);(run/'runtime.json').write_text(json.dumps(meta,indent=2))
 (run/'http-results.json').write_text(json.dumps({'status':'passed','checks':checks,'requests':http},ensure_ascii=False,indent=2))
except Exception as e:
 (run/'http-results.json').write_text(json.dumps({'status':'failed','checks':checks,'requests':http,'error':str(e)},ensure_ascii=False,indent=2));raise
