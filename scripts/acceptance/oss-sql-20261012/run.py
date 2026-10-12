"""Local acceptance; creates a fresh isolated database and visible Lingye examples.
Credentials are read from the existing local pgdemo/.pgpass; never persisted here.
Run from repository root: python3 scripts/acceptance/oss-sql-20261012/run.py
"""
import datetime,json,os,pathlib,re,subprocess,urllib.request,urllib.error
ROOT=pathlib.Path(__file__).resolve().parents[3]
HERE=pathlib.Path(__file__).resolve().parent
STAMP=datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8))).strftime('%Y%m%d_%H%M%S')
DB='lingye_oss_test_'+STAMP
BASE='http://127.0.0.1:18080'
PG=os.environ.get('LINGYE_PG_BIN','/opt/homebrew/opt/postgresql@16/bin')
line=next(x for x in (ROOT/'pgdemo/.pgpass').read_text().splitlines() if x and not x.startswith('#'))
host,port,old_db,user,password=line.split(':',4)
assert port=='16332'
env=dict(os.environ,PGPASSWORD=password,LC_ALL='C')
def psql(sql,db=DB):
 r=subprocess.run([PG+'/psql','-X','-v','ON_ERROR_STOP=1','-h','127.0.0.1','-p',port,'-U',user,'-d',db,'-At'],input=sql,text=True,capture_output=True,env=env)
 if r.returncode: raise RuntimeError(r.stderr)
 return r.stdout.strip()
def lit(x): return "'"+str(x).replace("'","''")+"'"
def api(method,path,body=None):
 req=urllib.request.Request(BASE+path,data=None if body is None else json.dumps(body).encode(),headers={'Content-Type':'application/json'},method=method)
 try:
  with urllib.request.urlopen(req,timeout=30) as r:return json.load(r)
 except urllib.error.HTTPError as e:raise RuntimeError(f'{method} {path}: {e.code} {e.read().decode()}')
cols=['title','reason','business_system_code','business_system_name','business_system_level','approval_account_type','sensitive_perm_require','high_perm_account','biz_system_belong','liaison_staff_names','liaison_staff_ids','liaison_emp_nos','direct_leader_staff_id','direct_leader_staff_name','direct_leader_emp_no','system_leader_staff_id','system_leader_staff_name','system_leader_emp_no','packager_staff_id','packager_staff_name','packager_emp_no','auditor_staff_id','auditor_staff_name','auditor_emp_no']
psql('CREATE DATABASE '+DB+';',old_db if old_db!='*' else 'postgres')
psql('CREATE TABLE account_order_info(order_id bigint PRIMARY KEY,create_time timestamp NOT NULL,account_items jsonb NOT NULL,'+','.join(c+' text' for c in cols)+''');
CREATE TABLE app_flow_order(order_id bigint PRIMARY KEY,order_code text,order_state text);
CREATE TABLE unicom_change_operation_order(order_id numeric PRIMARY KEY,order_code text,order_title text,order_creator text,contact_phone text,company text,department text,major text,start_time timestamp,end_time timestamp,operation_content text,attachments text,"system" text);
CREATE TABLE account_role(id numeric PRIMARY KEY,business_system_code text,business_system_name text,role_name text,role_desc text,role_permissions jsonb,role_permission_names jsonb,staff_id bigint,staff_name text,staff_phone text,state text,update_time timestamp);
INSERT INTO account_role VALUES(1,'SYS_A','演示系统','原角色','原描述','["read"]','["读取"]',10,'原维护人','000','enabled','2026-01-01');
''')
def acct(emp,system='SYS_A',asset='server',name='测试甲'):
 return dict(name=name,staffId='101',mssEmpNo=emp,accountName='test_'+emp,personnelId='P'+emp,permissionLevel='read',businessSystemCode=system,assetType=asset,ticketType='register',permissionFrom='2026-01-01 00:00:00',permissionTo='2026-02-01 00:00:00')
def order(id,date,items,state='10F',system='SYS_A'):
 values={c:c+'示例' for c in cols};values.update(title='申请单'+str(id),reason='合成测试数据',business_system_code=system,business_system_name='演示系统'+system)
 psql('INSERT INTO account_order_info VALUES('+','.join([str(id),lit(date),lit(json.dumps(items,ensure_ascii=False))+'::jsonb']+[lit(values[c]) for c in cols])+');INSERT INTO app_flow_order VALUES('+str(id)+','+lit('ORDER-'+str(id))+','+lit(state)+');')
order(1,'2026-01-01',[acct('E001')]);order(2,'2026-02-01',[dict(acct('E001'),permissionLevel='admin'),acct('E002',name='测试乙')])
order(3,'2026-03-01',[acct('E001','SYS_B')],system='SYS_B')
resource=dict(ticketType='4a_manage',a4Action='add',resourceIp='192.0.2.10',resourceUrl='https://example.invalid',resourceName='测试资源',resourcePort='443',resourceType='server',socOwnerName='测试甲',dataAssetCode='DA001',socRecordName='登记甲',socRegistered=True,socOwnerAccount='owner_test',emergencyChannel='test',dataPermissionNames=['读取','写入'],name='测试甲',mssEmpNo='E001',accountName='test_E001')
order(10,'2026-04-01',[resource]);order(11,'2026-05-01',[dict(resource,resourceIp='192.0.2.11',name='测试乙',mssEmpNo='E002',accountName='test_E002',socRegistered=False)])
order(12,'2026-06-01',[resource],state='DRAFT')
source=dict(name='oss_test_'+STAMP,dbType='postgresql',host='127.0.0.1',port=int(port),database=DB,schema='public',username=user,password=password)
assert api('POST','/api/datasources/test-connection',source)['ok']
sources=api('GET','/api/datasources')
ds=next((x['id'] for x in sources if x['name']==source['name']),None) or api('POST','/api/datasources',source)['id']
code='oss_test_'+STAMP
apps=api('GET','/api/apps')
app=next((x['id'] for x in apps if x['code']==code),None) or api('POST','/api/apps',dict(name='oss_test_'+STAMP,code=code))['id']
base='/api/apps/'+app
configs=json.loads((HERE/'configs.json').read_text())
payloads={1001122:dict(staffId=9001,staffName='测试申请人',mssEmpNo='APPLICANT',accountItems=[dict(mssEmpNo='E001',assetType='server',businessSystemCode='SYS_A',postponeDays=30),dict(mssEmpNo='E002',assetType='server',businessSystemCode='SYS_A',postponeDays=7)]),1001120:dict(keyword=''),1001013:dict(Start_info_orderId=9001,orderCode='CHANGE-9001',orderTitle='隔离测试变更',orderCreator='测试人',contactPhone='000-TEST',company='测试公司',department='测试部门',major='软件',startTime='2026-10-12 10:00:00',endTime='2026-10-12 11:00:00',operationContent="验收内容 ' 引号与 :参数样式",attachment='[{"name":"test.txt"}]',system='TEST_SYSTEM'),1001113:dict(businessSystemCode=None,businessSystemName=None,roleName='新角色',roleDesc=None,rolePermissions=['read','write'],rolePermissionNames=['读取','写入'],staffId=9001,staffName='测试维护人',staffPhone='000-TEST',state='enabled',id=1)}
checks=[];results={};endpoints={}
def check(name,condition):
 assert condition,name
 checks.append(name);print('PASS',name,flush=True)
def test(id,payload):
 r=api('POST',endpoints[id]+'/test',dict(payload=payload));results.setdefault(str(id),[]).append(r);return r
original=configs[0]
names=original['params']
prepared=re.sub(r"'(?:''|[^'])*'|(?<!:):([A-Za-z_]\w*)",lambda m:'$'+str(names.index(m[1])+1) if m[1] else m[0],original['sql'])
values=payloads[1001122]
args=[lit(json.dumps(values[n],ensure_ascii=False))+'::jsonb' if n=='accountItems' else str(values[n]) if n=='staffId' else lit(values[n]) for n in names]
raw=psql('BEGIN; PREPARE oss_original(bigint,text,text,jsonb) AS '+prepared+' EXECUTE oss_original('+','.join(args)+'); ROLLBACK;')
check('original 1001122 executes unchanged in PostgreSQL with prepared parameters','APPLICANT' in raw and 'extend' in raw)
results['1001122_original_postgres']=raw
for c in configs:
 id=c['id'];params=[]
 for name in c['params']:
  typ='jsonb' if name in ['accountItems','rolePermissions','rolePermissionNames'] else 'integer' if name in ['staffId','Start_info_orderId','id'] else 'string'
  params.append(dict(sourceKey=name,name=name,type=typ,required=True,nullable=payloads[id].get(name) is None))
 config=dict(name='sql_'+str(id),path='/sql-'+str(id),method='POST',datasourceId=ds,sql=c['sql'],params=params,responseEncoding='structured',responseShape='object' if id==1001122 else 'rows',maxReturnRows=100,maxAffectedRows=1,timeoutSec=5,jsonExample=json.dumps(payloads[id],ensure_ascii=False,indent=2))
 try: ep=api('POST',base+'/endpoints',config)['id']
 except RuntimeError as e:
  if id!=1001122 or '星号' not in str(e): raise
  check('original 1001122 wildcard is rejected by platform policy',True)
  results['1001122_original_rejection']=str(e)
  config['sql']=c['sql'].replace('a.*', ', '.join('a.'+n for n in ['order_id','create_time','account_items']+cols))
  ep=api('POST',base+'/endpoints',config)['id']
 endpoints[id]=base+'/endpoints/'+ep
 r=test(id,payloads[id]);check(str(id)+(' explicit-column SQL test passes' if id==1001122 else ' original SQL test passes'),r['outcome']=='passed');check(str(id)+' test transaction rolls back',r['rolledBack'] and not r['committed'])
 if id==1001122:
  row=r['result']['rows'][0];items=row['accountitems'];check('extend selects latest matching records',len(items)==2 and next(x for x in items if x['mssEmpNo']=='E001')['permissionLevel']=='admin')
  check('nested JSON retains objects and arrays',isinstance(row['itemsbytickettype']['extend'],list))
  check('postpone days computed',all((datetime.datetime.fromisoformat(x['permissionTo'])-datetime.datetime.fromisoformat(x['permissionFrom'])).days==dict(E001=30,E002=7)[x['mssEmpNo']] for x in items))
 if id==1001120:
  rows=r['result']['rows'];check('ledger completed rows only, total and order',len(rows)==2 and all(x['total']==2 for x in rows) and rows[0]['orderid']==11)
  check('JSON array and boolean types preserved',isinstance(rows[0]['datapermissionnames'],list) and rows[0]['socregistered'] is False)
 if id==1001013:check('insert test leaves table empty',psql('SELECT count(*) FROM unicom_change_operation_order')=='0')
 if id==1001113:check('update test preserves original row',psql('SELECT role_name FROM account_role WHERE id=1')=='原角色')
 check(str(id)+' publication succeeds',api('POST',endpoints[id]+'/publish',{})['ok'])
 formal=api('POST','/api/open/'+code+'/sql-'+str(id),payloads[id]);results[str(id)+'_formal']=formal
 if id==1001013:check('formal insert commits exactly one row',psql("SELECT count(*) FROM unicom_change_operation_order WHERE order_id=9001 AND operation_content="+lit(payloads[id]['operationContent']))=='1')
 if id==1001113:check('formal update commits, COALESCE keeps null fields',psql("SELECT role_name || '|' || role_desc || '|' || business_system_code FROM account_role WHERE id=1")=='新角色|原描述|SYS_A')
# Boundaries and observed business semantics, without altering the supplied SQL.
r=test(1001122,dict(payloads[1001122],accountItems=[]));check('empty account list returns zero rows',r['outcome']=='passed' and r['result']['rows']==[])
r=test(1001122,dict(payloads[1001122],accountItems=[dict(mssEmpNo='NONE',assetType='server',businessSystemCode='SYS_A',postponeDays=1)]));check('unmatched account returns zero rows',r['outcome']=='passed' and r['result']['rows']==[])
mixed=[dict(mssEmpNo='E001',assetType='server',businessSystemCode=sys,postponeDays=1) for sys in ['SYS_A','SYS_B']]
r=test(1001122,dict(payloads[1001122],accountItems=mixed));check('observed DISTINCT ON employee collapses different systems',len(r['result']['rows'][0]['accountitems'])==1)
for kw,n in [('测试甲',1),('E002',1),('test_E001',1),('no-match',0),("' OR 1=1 --",0)]:
 r=test(1001120,dict(keyword=kw));check('keyword '+kw,r['outcome']=='passed' and len(r['result']['rows'])==n)
r=test(1001120,dict(keyword='测试甲'));check('observed ticketList includes DRAFT related order',len(r['result']['rows'][0]['ticketlist'])==2)
r=test(1001113,dict(payloads[1001113],id=999));check('missing update id affects zero rows',r['outcome']=='passed' and r['statements'][0]['affectedRows']==0)
r=test(1001013,payloads[1001013]);check('duplicate primary key fails and rolls back',r['outcome']=='failed' and r['rolledBack']);check('duplicate failure preserves committed row',psql('SELECT count(*) FROM unicom_change_operation_order')=='1')
# Restore positive test records for convenient UI inspection; insert uses a new test-only id.
for id in endpoints:test(id,dict(payloads[id],Start_info_orderId=9002) if id==1001013 else payloads[id])
report=dict(database=DB,appId=app,appUrl='http://127.0.0.1:5173/apps/'+app,sourceId=ds,endpoints=endpoints,checks=checks,results=results)
out=ROOT/'scripts/run'/('oss-sql-results-'+STAMP+'.json');out.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(report=str(out),appUrl=report['appUrl'],checks=len(checks),database=DB),ensure_ascii=False))
