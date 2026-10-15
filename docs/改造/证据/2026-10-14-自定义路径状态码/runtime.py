import json,os,pathlib,socket,subprocess,time,urllib.request,sys,signal
root=pathlib.Path('/Users/yangyikang/lp/lingye');run=pathlib.Path('/tmp/lingye-custom-route-status-acceptance-20261014');pg='/opt/homebrew/opt/postgresql@16/bin/'
def port():
 with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]
def command(args):
 r=subprocess.run(args,capture_output=True,text=True,env={**os.environ,'LC_ALL':'C'})
 if r.returncode:raise RuntimeError(r.stdout+r.stderr)
def request(method,path,body=None,expected=200):
 import urllib.error
 data=None if body is None else json.dumps(body).encode()
 req=urllib.request.Request(f"http://127.0.0.1:{meta['apiport']}"+path,data,{'Content-Type':'application/json'},method=method)
 try:
  with urllib.request.urlopen(req,timeout=15) as r:status=r.status;result=json.load(r)
 except urllib.error.HTTPError as e:status=e.code;result=json.load(e)
 assert status==expected,(status,result)
 return result
def start_api():
 env={**os.environ,'LC_ALL':'C','LINGYE_DATA':str(run/'catalog'),'LINGYE_PORT':str(meta['apiport']),'LINGYE_CATALOG_MODE':'postgres','LINGYE_META_URL':f"jdbc:postgresql://127.0.0.1:{meta['pgport']}/postgres",'LINGYE_META_USER':'lingye','LINGYE_META_PASSWORD':'fixture-password'}
 cp=str(run/'server-build/target/classes')+':'+(root/'scripts/run/classpath.txt').read_text().strip()
 with (run/'backend.log').open('ab') as log:proc=subprocess.Popen(['java','-cp',cp,'com.lingye.server.Main'],cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
 meta['api_pid']=proc.pid;meta['api_start']=subprocess.check_output(['ps','-p',str(proc.pid),'-o','lstart='],text=True).strip();save()
 for _ in range(80):
  try:request('GET','/api/apps');return
  except Exception:time.sleep(.1)
 raise RuntimeError('isolated backend did not start')
def save():(run/'runtime.json').write_text(json.dumps(meta,indent=2))
def stop_proc(kind,expected):
 pid=meta.get(kind+'_pid')
 if not pid:return
 try:
  args=subprocess.check_output(['ps','-p',str(pid),'-o','args='],text=True)
  start=subprocess.check_output(['ps','-p',str(pid),'-o','lstart='],text=True).strip()
 except subprocess.CalledProcessError:return
 assert expected in args and start==meta[kind+'_start'],('process identity mismatch',pid)
 os.killpg(pid,signal.SIGTERM)
 for _ in range(40):
  if subprocess.run(['kill','-0',str(pid)],capture_output=True).returncode:break
  time.sleep(.1)
 else:raise RuntimeError(f'{kind} process did not exit')
cmd=sys.argv[1]
if cmd=='start':
 assert not (run/'runtime.json').exists(),'Do not start a duplicate runtime'
 meta={'run':str(run),'pgport':port(),'apiport':port(),'webport':port(),'status':'starting'};save()
 command([pg+'initdb','-D',str(run/'pg'),'--username=lingye','--auth-local=trust','--auth-host=trust','--encoding=UTF8','--locale=C'])
 command([pg+'pg_ctl','-D',str(run/'pg'),'-l',str(run/'pg.log'),'-w','-o',f"-p {meta['pgport']} -k {run} -c listen_addresses=127.0.0.1",'start'])
 start_api()
 with (run/'frontend.log').open('wb') as log:
  proc=subprocess.Popen(['node','node_modules/vite/bin/vite.js','--host','127.0.0.1','--port',str(meta['webport']),'--strictPort'],cwd=root/'frontend',env={**os.environ,'LINGYE_API_TARGET':f"http://127.0.0.1:{meta['apiport']}"},stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
 meta['web_pid']=proc.pid;meta['web_start']=subprocess.check_output(['ps','-p',str(proc.pid),'-o','lstart='],text=True).strip();save()
 for _ in range(50):
  try:urllib.request.urlopen(f"http://127.0.0.1:{meta['webport']}",timeout=1);break
  except OSError:time.sleep(.1)
 else:raise RuntimeError('isolated frontend did not start')
 source={'name':'自定义路径验收隔离库','dbType':'postgresql','host':'127.0.0.1','port':meta['pgport'],'database':'postgres','schema':'public','username':'lingye','password':'fixture-password','options':''}
 request('POST','/api/datasources/test-connection',source);ds=request('POST','/api/datasources',source)
 app=request('POST','/api/apps',{'name':'自定义路径状态码验收','code':'custom_route_acceptance'})
 meta.update(appId=app['id'],datasourceId=ds['id'],status='running');save();print(json.dumps(meta))
else:
 meta=json.loads((run/'runtime.json').read_text())
 if cmd=='restart':stop_proc('api','com.lingye.server.Main');start_api();print('isolated backend restarted',meta['api_pid'])
 elif cmd=='stop':
  stop_proc('web','node_modules/vite/bin/vite.js');stop_proc('api','com.lingye.server.Main')
  command([pg+'pg_ctl','-D',str(run/'pg'),'-w','-m','fast','stop'])
  meta['status']='stopped';save();print('isolated backend, frontend and PG stopped')
