#!/usr/bin/env python3
"""Independent real HTTP acceptance, exclusively against this directory's runtime."""
import concurrent.futures, copy, hashlib, importlib.util, json, pathlib, sys, time, traceback, urllib.parse
RUN=pathlib.Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('isolated_runtime',RUN/'runtime-http.py')
rt=importlib.util.module_from_spec(spec);spec.loader.exec_module(rt)
meta=rt.load()
assert meta['run']==str(RUN) and meta['status']=='running','start only the isolated runtime first'
checks=[];requests=[];fixtures={}
GLOBAL='/api/admin/call-logs'

def emit(case,label,condition,detail=None):
    if not condition:
        raise AssertionError(case+' '+label)
    row={'case':case,'check':label,'entry':kind,'status':'passed'}
    if detail is not None:row['detail']=detail
    checks.append(row)
    print('PASS',kind,case,label,flush=True)

def req(method,path,body=None,status=200,raw=None):
    code,result=rt.request(entry,method,path,body,raw=raw)
    recorded_path=path
    if '?' in path:
        parsed=urllib.parse.urlsplit(path)
        pairs=urllib.parse.parse_qsl(parsed.query,keep_blank_values=True)
        safe_pairs=[(key,'***' if any(word in key.lower() for word in ('password','pwd','token','secret')) else value) for key,value in pairs]
        if safe_pairs!=pairs:
            recorded_path=urllib.parse.urlunsplit(('', '', parsed.path, urllib.parse.urlencode(safe_pairs), ''))
    requests.append({'entry':kind,'method':method,'path':recorded_path,'httpStatus':code})
    if status is not None and code!=status:
        message=result.get('message','') if isinstance(result,dict) else str(result)[:120]
        raise AssertionError(f'{kind} {method} {path}: expected HTTP {status}, got {code}, {message}')
    return result if status is not None else (code,result)

def logs(**query):
    query={key:value for key,value in query.items() if value is not None}
    result=req('GET',GLOBAL+('?' + urllib.parse.urlencode(query) if query else ''))
    assert isinstance(result,dict) and isinstance(result.get('items'),list) and isinstance(result.get('total'),int),'invalid global envelope'
    return result

def total():return logs()['total']
def ep_path(ep,app=None):return '/api/apps/'+(app or appId)+'/endpoints/'+ep['id']
def create(name,path,method='POST',mode='prefixed',status=200,sql='SELECT 1 AS n',params=None,app=None,timeout=3):
    body={'name':name,'method':method,'path':path,'pathMode':mode,'successHttpStatus':status,
          'datasourceId':datasourceId,'sql':sql,'params':params or [],'timeoutSec':timeout,
          'maxReturnRows':20,'maxAffectedRows':10,'responseEncoding':'structured'}
    return req('POST','/api/apps/'+(app or appId)+'/endpoints',body)

def create_workflow(name,path,method='POST'):
    step_params=[{'sourceKey':'q','name':'q','type':'string','required':True},
                 {'sourceKey':'channel','name':'channel','type':'string','required':True}]
    body={'name':name,'method':method,'path':path,'pathMode':'custom','successHttpStatus':201,
          'datasourceId':datasourceId,'mode':'workflow','sql':'SELECT 1 AS n','params':[],
          'timeoutSec':3,'maxReturnRows':20,'maxAffectedRows':10,'responseEncoding':'structured',
          'workflow':{'schemaVersion':1,'steps':[{'name':'query','sql':'SELECT :q AS q, :channel AS channel','params':step_params,
                       'bindings':{'channel':{'ref':'/request/query/channel','default':'query-not-supplied'}},'output':'one'}]},
          'responseMapping':{'q':{'ref':'/steps/query/data/q'},'queryValue':{'ref':'/steps/query/data/channel'},'path':{'ref':'/context/path'}}}
    return req('POST','/api/apps/'+appId+'/endpoints',body)

def test(ep,payload=None,app=None):
    result=req('POST',ep_path(ep,app)+'/test',{'payload':{} if payload is None else payload,'revisionId':ep['revisionId']})
    assert result.get('outcome')=='passed','isolated endpoint setup test failed'
    return result

def publish(ep,payload=None,app=None):
    test(ep,payload,app)
    result=req('POST',ep_path(ep,app)+'/publish',{'expectedRevisionId':ep['revisionId']})
    assert result.get('ok') is True,'isolated publication failed'
    return req('GET',ep_path(ep,app))

def invoke(ep,body=None,status=None,method=None,raw=None):
    verb=method or ep['method']
    data=None if verb=='GET' else ({} if body is None else body)
    return req(verb,ep['requestPath'],data,status=ep['successHttpStatus'] if status is None else status,raw=raw)

def one_row(ep):
    result=logs(appId=ep['appId'],endpointId=ep['id'],limit=1)
    assert result['items'],'expected a recorded formal call'
    return result['items'][0]

def digest(path):return hashlib.sha256(path.read_bytes()).hexdigest()

def run_entry():
    global appId,datasourceId
    source={'name':'调用日志隔离数据源','dbType':'postgresql','host':'127.0.0.1','port':meta['pgport'],
            'database':entry['database'],'schema':'public','username':'lingye','password':'fixture-only-pass','options':''}
    assert req('POST','/api/datasources/test-connection',source).get('ok') is True
    datasourceId=req('POST','/api/datasources',source)['id']
    app=req('POST','/api/apps',{'name':'调用日志验收应用','code':'calllogs_'+kind})
    appId=app['id'];code=app['code']
    other=req('POST','/api/apps',{'name':'第二调用日志验收应用','code':'calllogs_other_'+kind})
    otherId=other['id']
    emit('L09','fresh global envelope and defaults',logs()=={'items':[],'total':0,'limit':50,'offset':0})

    params=[{'sourceKey':'q','name':'q','type':'string','required':True}]
    draft=create('草稿测试不记日志','/draft',sql='SELECT :q AS q',params=params)
    test(draft,{'q':'draft-only'})
    req('POST',ep_path(draft)+'/test',{'payload':{},'draft':True})
    asset=req('POST','/api/apps/'+appId+'/sql-assets',{'name':'测试资产','code':'asset_probe','datasourceId':datasourceId,'sql':'SELECT 3 AS n','params':[]})
    req('POST','/api/apps/'+appId+'/sql-assets/'+asset['id']+'/test',{'payload':{}})
    emit('L04','draft, workbench and SQL asset tests leave total zero',total()==0)
    for method,path,body in [('POST','/api/open/'+code+'/missing',{}),('GET','/unrelated-unknown',None),('POST',draft['requestPath'],{'q':'x'})]:
        status,_=req(method,path,body,status=None)
        assert status>=400,'nonformal request unexpectedly succeeded'
    emit('L05','unknown and unpublished calls leave total zero',total()==0)

    live=publish(create('默认前缀正式接口','/live',sql='SELECT :q AS q',params=params),{'q':'setup'})
    before=total();good=invoke(live,{'q':'plain-value'});bad=invoke(live,{},400)
    rows=logs(endpointId=live['id'])['items']
    emit('L06','prefixed success and parameter failure each append once',total()==before+2 and {r['outcome'] for r in rows}=={'success','failed'})
    emit('L06','new log captures formal identity and source',all(r.get('source')=='published' and r.get('test') is False and r.get('revisionId')==live['publishedRevisionId'] and r.get('appName')==app['name'] for r in rows))
    before=total();status,_=req('GET',live['requestPath'],status=None)
    emit('L05','wrong method does not append',status>=400 and total()==before)

    custom=publish(create('自定义正式201接口','/acceptance/calllogs/custom','POST','custom',201))
    before=total();body=invoke(custom);row=one_row(custom)
    emit('L07','custom201 retains JSON and actual path/status',total()==before+1 and body['rows'][0]['n']==1 and row['path']==custom['requestPath'] and row['httpStatus']==201)
    getter=publish(create('同路径GET','/acceptance/calllogs/shared','GET','custom',200,'SELECT 1 AS kind'))
    poster=publish(create('同路径POST','/acceptance/calllogs/shared','POST','custom',202,'SELECT 2 AS kind'))
    got=invoke(getter);posted=invoke(poster)
    emit('L07','same path GET/POST retain distinct endpoint identity',got['rows'][0]['kind']==1 and posted['rows'][0]['kind']==2 and one_row(getter)['endpointId']==getter['id'] and one_row(poster)['endpointId']==poster['id'])

    before=total();req('POST',live['requestPath'],status=400,raw='{');invoke(live,{},400)
    huge='{"large":"'+'x'*1_000_001+'"}'
    req('POST',live['requestPath'],status=400,raw=huge)
    emit('L08','invalid JSON, missing parameter and oversized body each append',total()==before+3)
    rt.sql(meta,kind,"CREATE TABLE acceptance_control(id int PRIMARY KEY, fail boolean NOT NULL); INSERT INTO acceptance_control VALUES(1,false); CREATE FUNCTION acceptance_probe() RETURNS integer LANGUAGE plpgsql AS $$ BEGIN IF (SELECT fail FROM acceptance_control WHERE id=1) THEN RAISE EXCEPTION 'independent SQL fixture error'; END IF; RETURN 7; END $$;")
    broken=publish(create('正式SQL错误','/acceptance/calllogs/sql-error','POST','custom',200,'SELECT acceptance_probe() AS n'))
    rt.sql(meta,kind,'UPDATE acceptance_control SET fail=true WHERE id=1')
    before=total();invoke(broken,{},500);row=one_row(broken)
    emit('L08','SQL error records failure with error identity',total()==before+1 and row['outcome']=='failed' and row['httpStatus']==500 and bool(row.get('errorId')))
    rt.sql(meta,kind,'UPDATE acceptance_control SET fail=false WHERE id=1')
    before=total();logs();logs(outcome='failed');req('GET',ep_path(live)+'/calls')
    emit('L08','global and old log queries do not append',total()==before)

    sensitive={'q':'keep-visible','profile':{'Password':'synthetic-value','ordinary':{'note':'kept'},'arr':[{'AccessToken':'synthetic-value','name':'kept'},[{'pwd':'synthetic-value'}]]},'clientSecret':'synthetic-value'}
    invoke(live,sensitive);row=one_row(live);masked=row['requestParams']
    rawfile=pathlib.Path(entry['data'])/'open-calls.json'
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    def properly_masked(value):
        return value['profile']['Password']=='***' and value['profile']['arr'][0]['AccessToken']=='***' and value['profile']['arr'][1][0]['pwd']=='***' and value['clientSecret']=='***' and value['profile']['ordinary']['note']=='kept' and value['q']=='keep-visible'
    emit('L12','new Map/List sensitive fields masked in file and response',properly_masked(masked) and properly_masked(stored['requestParams']))

    # Workflows must retain the same request snapshot on both success and failure.
    before=total()
    workflow_post=publish(create_workflow('流程POST参数日志','/acceptance/calllogs/workflow-post'),{'q':'setup'})
    workflow_get=publish(create_workflow('流程GET参数日志','/acceptance/calllogs/workflow-get','GET'),{'q':'setup'})
    emit('L04','workflow workbench tests and publication do not append',total()==before)
    expected_body={'q':'keep-visible','profile':{'Password':'***','ordinary':{'note':'kept'},'arr':[{'AccessToken':'***','name':'kept'},[{'pwd':'***'}]]},'clientSecret':'***'}
    before=total();response=invoke(workflow_post,sensitive);row=one_row(workflow_post)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    emit('L08','workflow POST success records exactly one formal call',total()==before+1 and response['q']=='keep-visible' and response['path']==workflow_post['requestPath'] and row['outcome']=='success' and row['httpStatus']==201)
    expected_post={'body':expected_body,'query':{}}
    emit('L12','workflow POST success persists masked body/query envelope',row['requestParams']==expected_post and stored['requestParams']==expected_post)
    failure_body={key:value for key,value in sensitive.items() if key!='q'}
    failure_body['ordinaryFailureTag']='failed-visible'
    expected_failure={key:value for key,value in expected_body.items() if key!='q'}
    expected_failure['ordinaryFailureTag']='failed-visible'
    before=total();invoke(workflow_post,failure_body,400);row=one_row(workflow_post)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    emit('L08','workflow POST parameter failure records once',total()==before+1 and row['outcome']=='failed' and row['httpStatus']==400)
    expected_post_failure={'body':expected_failure,'query':{}}
    emit('L12','workflow POST failure retains masked body/query envelope',row['requestParams']==expected_post_failure and stored['requestParams']==expected_post_failure)
    query={'q':'query-visible','Password':'synthetic-value','ApiToken':'synthetic-value','clientSecret':'synthetic-value','pwd':'synthetic-value','ordinary':'query value kept'}
    expected_query={key:'***' if any(word in key.lower() for word in ('password','pwd','token','secret')) else value for key,value in query.items()}
    before=total();response=req('GET',workflow_get['requestPath']+'?'+urllib.parse.urlencode(query),status=201);row=one_row(workflow_get)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    emit('L08','workflow GET query success records once',total()==before+1 and response['q']=='query-visible' and row['outcome']=='success' and row['method']=='GET')
    expected_get={'body':{},'query':expected_query}
    emit('L12','workflow GET logs empty body and decoded masked query envelope',row['requestParams']==expected_get and stored['requestParams']==expected_get)
    failed_query={key:value for key,value in query.items() if key!='q'}
    expected_failed_query={key:value for key,value in expected_query.items() if key!='q'}
    before=total();req('GET',workflow_get['requestPath']+'?'+urllib.parse.urlencode(failed_query),status=400);row=one_row(workflow_get)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    emit('L08','workflow GET parameter failure records once',total()==before+1 and row['outcome']=='failed' and row['httpStatus']==400)
    expected_get_failure={'body':{},'query':expected_failed_query}
    emit('L12','workflow GET failure retains body/query envelope',row['requestParams']==expected_get_failure and stored['requestParams']==expected_get_failure)
    mixed_query={'channel':'from-post-query','AuthToken':'synthetic-value','ordinary':'post query value kept'}
    expected_mixed_query={'channel':'from-post-query','AuthToken':'***','ordinary':'post query value kept'}
    mixed_path=workflow_post['requestPath']+'?'+urllib.parse.urlencode(mixed_query)
    before=total();response=req('POST',mixed_path,sensitive,status=201);row=one_row(workflow_post)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    expected_mixed={'body':expected_body,'query':expected_mixed_query}
    emit('L08','workflow POST executes SQL with simultaneous body/query inputs',total()==before+1 and response['q']=='keep-visible' and response['queryValue']=='from-post-query' and row['outcome']=='success')
    emit('L12','workflow mixed POST records both masked parameter sources',row['requestParams']==expected_mixed and stored['requestParams']==expected_mixed)
    before=total();req('POST',mixed_path,failure_body,status=400);row=one_row(workflow_post)
    stored=next(r for r in json.loads(rawfile.read_text()) if r['id']==row['id'])
    expected_mixed_failure={'body':expected_failure,'query':expected_mixed_query}
    emit('L08','workflow mixed POST failure records exactly once',total()==before+1 and row['outcome']=='failed')
    emit('L12','workflow mixed POST failure retains both masked sources',row['requestParams']==expected_mixed_failure and stored['requestParams']==expected_mixed_failure)

    second=publish(create('第二应用正式接口','/second','GET',sql='SELECT 2 AS n',app=otherId),app=otherId)
    invoke(second)
    allrows=logs(limit=200)['items']
    for filters in ({'appId':appId},{'endpointId':live['id']},{'outcome':'failed'},{'appId':appId,'endpointId':live['id'],'outcome':'success'},{'appId':otherId,'endpointId':live['id']}):
        expected=[r for r in allrows if all(r.get(k)==v for k,v in filters.items())]
        actual=logs(**filters,limit=200)
        assert actual['total']==len(expected) and [r['id'] for r in actual['items']]==[r['id'] for r in expected],'combined filters are not AND'
    emit('L09','global and application/endpoint/outcome AND filters',True,{'total':len(allrows)})
    page=logs(limit=2,offset=1)
    emit('L09','filter-before-pagination and total',page['total']==len(allrows) and [r['id'] for r in page['items']]==[r['id'] for r in allrows[1:3]] and page['limit']==2 and page['offset']==1 and logs(offset=9999)['items']==[])
    clamped=logs(limit=999,offset=-3);defaulted=logs(appId='',endpointId='',outcome='',limit=0)
    emit('L09','pagination clamps and empty filters',clamped['limit']==200 and clamped['offset']==0 and defaulted['limit']==50 and defaulted['total']==len(allrows))
    for query in ('outcome=passed','limit=abc','offset=1.5','limit=2147483648','offset=bad'):
        req('GET',GLOBAL+'?'+query,status=400)
    emit('L09','invalid outcome and noninteger paging return400',True)
    old=req('GET',ep_path(live)+'/calls?limit=2&offset=1');expected=logs(appId=appId,endpointId=live['id'],limit=2,offset=1)
    emit('L10','per-endpoint legacy API keeps matching items and total',old['total']==expected['total'] and old['items']==expected['items'])

    # Verify qualified historical rows using synthetic records only, while Java is stopped.
    rt.stop_api(meta,kind)
    original=json.loads(rawfile.read_text())
    historical={'id':'legacy-confirmed-'+kind,'at':'2001-01-01T00:00:00+08:00','appId':appId,'appCode':code,'endpointId':live['id'],
                'endpointName':'历史接口名称','method':'POST','path':live['requestPath'],'revisionId':live['publishedRevisionId'],
                'clientAddress':'127.0.0.1','requestParams':sensitive,'outcome':'unknown','httpStatus':500,'durationMs':0,'test':False}
    disqualified=[]
    for label,changes in [('missing-endpoint',{'endpointId':None}),('missing-revision',{'revisionId':None}),('missing-app',{'appId':''}),('explicit-test',{'test':True}),('new-incomplete',{'source':'published','revisionId':''})]:
        disqualified.append({**historical,'id':label+'-'+kind,**changes})
    rawfile.write_text(json.dumps(original+[historical]+disqualified,ensure_ascii=False))
    before_hash=digest(rawfile)
    rt.start_api(meta,kind)
    visible=logs(limit=200);ids={r['id'] for r in visible['items']};historical_read=next(r for r in visible['items'] if r['id']==historical['id'])
    old=req('GET',ep_path(live)+'/calls?limit=200')
    emit('L10','qualified legacy row retained without revisionNumber',historical['id'] in ids and 'revisionNumber' not in historical_read and visible['total']==len(original)+1)
    emit('L10','unconfirmed/test/incomplete historical rows excluded',not any(r['id'] in ids for r in disqualified) and not any(r['id'] in {i['id'] for i in old['items']} for r in disqualified))
    emit('L12','old log read recursively redacts a returned copy',properly_masked(historical_read['requestParams']))
    emit('L10','queries and reload leave original historical file bytes unchanged',digest(rawfile)==before_hash)
    unknown=logs(outcome='unknown')
    emit('L09','unknown filter returns confirmed unknown history',unknown['total']==1 and unknown['items'][0]['id']==historical['id'])

    removed=publish(create('下线删除历史接口','/removed'))
    invoke(removed);kept=logs(endpointId=removed['id']);req('POST',ep_path(removed)+'/offline',{})
    before=total();status,_=req('POST',removed['requestPath'],{},status=None)
    emit('L05','new call after offline does not append',status>=400 and total()==before)
    emit('L11','offline does not hide historical calls',logs(endpointId=removed['id'])['items']==kept['items'])
    req('DELETE',ep_path(removed),status=204)
    emit('L11','deleted endpoint remains filterable from stored identity',logs(appId=appId,endpointId=removed['id'])['items']==kept['items'])
    abandoned=req('POST','/api/apps',{'name':'删除应用历史','code':'removed_'+kind})
    abandoned_ep=publish(create('删除应用前接口','/before-delete','GET',app=abandoned['id']),app=abandoned['id'])
    invoke(abandoned_ep);abandoned_rows=logs(appId=abandoned['id'])['items'];req('DELETE','/api/apps/'+abandoned['id'],status=204)
    emit('L11','deleted application historical calls remain globally visible',logs(appId=abandoned['id'])['items']==abandoned_rows)

    for reserved in ('/call-logs','/call-logs/query','/api/admin/call-logs'):
        body={'name':'保留路径拒绝','path':reserved,'pathMode':'custom','method':'GET','datasourceId':datasourceId,'sql':'SELECT 1 AS n','params':[]}
        req('POST','/api/apps/'+appId+'/endpoints',body,status=400)
    boundary=publish(create('保留路径边界接口','/call-logs-extra/query','GET','custom'))
    before=total();body=invoke(boundary)
    emit('L17','reserved trees rejected while call-logs-extra stays callable',body['rows'][0]['n']==1 and total()==before+1)

    if kind=='boot':
        # Real blocking SQL proves capture before offline/rename; no synthetic API mutation.
        inflight=publish(create('在途旧接口名称','/acceptance/calllogs/inflight','POST','custom',201,'SELECT pg_sleep(1.5), 9 AS independent_inflight_tag',timeout=5))
        old_revision=inflight['publishedRevisionId'];before=total()
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending=pool.submit(invoke,inflight)
            deadline=time.monotonic()+3
            while time.monotonic()<deadline:
                active=rt.sql(meta,kind,"SELECT count(*) FROM pg_stat_activity WHERE state='active' AND query LIKE '%independent_inflight_tag%' AND pid<>pg_backend_pid()")
                if active!='0':break
                time.sleep(.04)
            else:raise AssertionError('did not observe isolated business SQL running')
            req('POST',ep_path(inflight)+'/offline',{})
            current=req('GET',ep_path(inflight));current['name']='在途新接口名称';req('PUT',ep_path(inflight),current)
            response=pending.result(timeout=10)
        row=one_row(inflight)
        emit('L11','inflight offline/rename retains captured published identity',response['rows'][0]['independent_inflight_tag']==9 and total()==before+1 and row['endpointName']=='在途旧接口名称' and row['revisionId']==old_revision and row['path']==inflight['requestPath'])

    # Genuine concurrent HTTP requests in PG catalog mode, each with detached request snapshots.
    count=64 if kind=='boot' else 24
    before=logs(endpointId=live['id'])['total'];global_before=total()
    def concurrent_call(index):
        status,_=rt.request(entry,'POST',live['requestPath'],{'q':'parallel-'+str(index)})
        return status
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        statuses=list(pool.map(concurrent_call,range(count)))
    after=logs(endpointId=live['id'],limit=200)
    emit('L13','PG detached snapshots append concurrent calls without loss',all(s==200 for s in statuses) and after['total']==before+count and total()==global_before+count,{'requests':count,'endpointTotal':after['total']})
    ids_before=[r['id'] for r in logs(limit=200)['items']];rt.stop_api(meta,kind);rt.start_api(meta,kind)
    ids_after=[r['id'] for r in logs(limit=200)['items']]
    emit('L13','Java restart retains ordered log IDs from disk',ids_after==ids_before,{'persistedTotal':len(ids_after)})
    fixtures[kind]={'appId':appId,'endpointId':live['id'],'secondAppId':otherId,'secondEndpointId':second['id'],
                    'endpointIds':[live['id'],custom['id'],getter['id'],poster['id'],broken['id'],boundary['id']],
                    'boundaryRoute':{'path':boundary['requestPath'],'method':'GET','payload':None,'expectedStatus':200},
                    'total':total(),'apiport':entry['port'],'bootport':meta['entries']['boot']['port'],
                    'bootPort':meta['entries']['boot']['port'],'pgPort':meta['pgport']}
    (RUN/'http-fixtures.json').write_text(json.dumps(fixtures,ensure_ascii=False,indent=2))
    if kind=='boot':
        (RUN/'browser-fixture.json').write_text(json.dumps(fixtures[kind],ensure_ascii=False,indent=2))
        shared_path=RUN/'runtime.json'
        shared=json.loads(shared_path.read_text()) if shared_path.exists() else {}
        shared.update(fixtures[kind])
        shared.update(pgport=meta['pgport'],status='running',httpRuntimeState=str(rt.STATE))
        shared_path.write_text(json.dumps(shared,ensure_ascii=False,indent=2))

try:
    for kind in ('legacy','boot'):
        entry=meta['entries'][kind]
        run_entry()
    output={'status':'passed','checks':checks,'requestCount':len(requests),'requests':requests,
            'entries':{k:{'port':v['port'],'database':v['database']} for k,v in meta['entries'].items()},
            'coverage':['L04','L05','L06','L07','L08','L09','L10','L11','L12','L13','L17'],
            'limitations':['L17 SPA/Vite navigation belongs to the separate browser acceptance.',
                           'Historical older method attribution cannot be reconstructed beyond the frozen qualification policy.'],
            'runtimeRetainedForBrowser':True}
except BaseException as error:
    output={'status':'failed','checks':checks,'requestCount':len(requests),'requests':requests,
            'error':str(error),'traceback':traceback.format_exc()}
    (RUN/'http-results.json').write_text(json.dumps(output,ensure_ascii=False,indent=2))
    raise
else:
    (RUN/'http-results.json').write_text(json.dumps(output,ensure_ascii=False,indent=2))
    print(json.dumps({'status':'passed','checks':len(checks),'requests':len(requests),'fixtures':str(RUN/'browser-fixture.json')},ensure_ascii=False))
