import json,pathlib,importlib.util
r=pathlib.Path(__file__).resolve().parent
sp=importlib.util.spec_from_file_location('runtime',r/'runtime-http.py');rt=importlib.util.module_from_spec(sp);sp.loader.exec_module(rt)
m=rt.load();all_results=[];fixture={}
for kind,e in m['entries'].items():
 def call(method,path,body=None,expected=200):
  status,data=rt.request(e,method,path,body)
  assert status==expected,(kind,method,path,status,data)
  return data
 def count(ep):
  return int(rt.sql(m,kind,"SELECT count(*) FROM ly_endpoint_revision WHERE endpoint_id='"+ep+"'"))
 def check(label,expected):
  n=count(ep);assert n==expected,(kind,label,n,expected);results.append({'action':label,'snapshots':n})
 results=[]
 apps=call('GET','/api/apps');app=next((a['id'] for a in apps if a['code']=='snapshot'),None)
 if app:call('DELETE','/api/apps/'+app,expected=204)
 app=call('POST','/api/apps',{'name':'快照验收','code':'snapshot'})['id']
 source={'name':'隔离PG','dbType':'postgresql','host':'127.0.0.1','port':m['pgport'],'database':e['database'],'schema':'public','username':'lingye','password':'fixture-only-pass'}
 source['name']+='-'+str(len(call('GET','/api/datasources')))
 assert call('POST','/api/datasources/test-connection',source)['ok']
 ds=call('POST','/api/datasources',source)['id']
 body={'name':'发布快照验收','method':'POST','path':'/snapshot/query','pathMode':'custom','successHttpStatus':201,'datasourceId':ds,'sql':'SELECT 1 AS n','params':[]}
 base='/api/apps/'+app+'/endpoints'
 created=call('POST',base,body);ep=created['id'];path=base+'/'+ep;check('create',0)
 for i in range(2,12):
  edit=call('GET',path);edit['sql']='SELECT '+str(i)+' AS n';call('PUT',path,edit)
 check('save10',0)
 assert not call('POST',path+'/publish',{'expectedRevisionId':created['revisionId']},409).get('ok',False)
 assert not call('POST',path+'/publish',{'expectedRevisionId':call('GET',path)['revisionId']})['ok'];check('blockedPublish',0)
 assert call('POST',path+'/test',{})['outcome']=='passed';check('test',0)
 first=call('GET',path);assert call('POST',path+'/publish',{'expectedRevisionId':first['revisionId']})['ok'];check('publish',1)
 assert call('POST',path+'/publish',{'expectedRevisionId':first['revisionId']})['ok'];check('repeatPublish',1)
 live=call('POST','/snapshot/query',{},201);assert live['rows'][0]['n']==11
 edit=call('GET',path);edit['sql']='SELECT 99 AS n';draft=call('PUT',path,edit);check('editAfterPublish',1)
 assert call('POST','/snapshot/query',{},201)['rows'][0]['n']==11
 call('POST',path+'/rollback',{'revisionId':draft['revisionId']},404)
 rolled=call('POST',path+'/rollback',{'revisionId':first['revisionId']});assert rolled['testStatus']=='untested';check('rollback',1)
 assert call('POST','/snapshot/query',{},201)['rows'][0]['n']==11
 assert call('POST',path+'/test',{})['outcome']=='passed'
 assert call('POST',path+'/publish',{'expectedRevisionId':rolled['revisionId']})['ok'];check('republishNewDraft',2)
 clash={**body,'name':'冲突快照','sql':'SELECT 44 AS n'}
 other=call('POST',base,clash);otherPath=base+'/'+other['id'];assert call('POST',otherPath+'/test',{})['outcome']=='passed'
 call('POST',otherPath+'/publish',{'expectedRevisionId':other['revisionId']},409);assert count(other['id'])==0
 results.append({'action':'routeConflict','snapshots':0})
 before=call('GET',path)
 rt.stop_api(m,kind);rt.start_api(m,kind);after=call('GET',path)
 for field in ['sql','revisionId','revisionNumber','publishedRevisionId','testStatus','publishedContract']:assert before[field]==after[field],field
 check('restart',2)
 rt.sql(m,kind,'CREATE SCHEMA IF NOT EXISTS acceptance_source')
 source['schema']='acceptance_source'
 assert call('POST','/api/datasources/test-connection',source)['ok']
 call('PUT','/api/datasources/'+ds,source)
 changed=call('GET',path);assert changed['revisionId']!=after['revisionId'];assert changed['publishedRevisionId']==after['publishedRevisionId'];assert changed['testStatus']=='untested'
 check('sourceChange',2)
 assert call('POST','/snapshot/query',{},201)['rows'][0]['n']==11
 assert call('POST',path+'/test',{})['outcome']=='passed'
 assert call('POST',path+'/publish',{'expectedRevisionId':changed['revisionId']})['ok'];check('publishChangedSource',3)
 assert call('POST',path+'/publish',{'expectedRevisionId':changed['revisionId']})['ok'];check('repeatChangedSourcePublish',3)
 after=call('GET',path)
 assert int(rt.sql(m,kind,"SELECT count(*) FROM ly_endpoint_draft_state WHERE endpoint_id='"+ep+"'"))==1
 fixture[kind]={'app':app,'ep':ep,'other':other['id'],'firstRevisionId':first['revisionId'],'path':path,'detail':after}
 all_results.append({'entry':kind,'checks':results,'draftRows':1})
(r/'http-results.json').write_text(json.dumps(all_results,ensure_ascii=False,indent=2));(r/'browser-fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
print(json.dumps(all_results,ensure_ascii=False))
