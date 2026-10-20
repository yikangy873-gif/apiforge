#!/usr/bin/env python3
# Isolated file-catalog acceptance; only a temporary loopback echo server is called.
import os,json,tempfile,subprocess,threading,time,urllib.request,urllib.error
from http.server import BaseHTTPRequestHandler,HTTPServer
from pathlib import Path
root=Path(__file__).resolve().parents[2];calls=[]
class Echo(BaseHTTPRequestHandler):
 def do_PUT(self):
  data=json.loads(self.rfile.read(int(self.headers['Content-Length'])));calls.append(data)
  out=json.dumps({'received':data},ensure_ascii=False).encode();self.send_response(200);self.send_header('Content-Type','application/json');self.end_headers();self.wfile.write(out)
 def log_message(self,*a):pass
remote=HTTPServer(('127.0.0.1',0),Echo);threading.Thread(target=remote.serve_forever,daemon=True).start()
origin=f'http://127.0.0.1:{remote.server_port}'
import socket
s=socket.socket();s.bind(('127.0.0.1',0));port=s.getsockname()[1];s.close()
def req(method,path,data=None):
 body=None if data is None else json.dumps(data).encode()
 q=urllib.request.Request(f'http://127.0.0.1:{port}'+path,data=body,method=method,headers={'Content-Type':'application/json'})
 try:
  with urllib.request.urlopen(q,timeout=10) as r:return json.loads(r.read() or 'null')
 except urllib.error.HTTPError as e:return json.loads(e.read())
with tempfile.TemporaryDirectory(prefix='lingye-http-qa-') as tmp:
 env=os.environ.copy();env.update(LINGYE_DATA=tmp,LINGYE_PORT=str(port),LINGYE_CATALOG_MODE='file',LINGYE_ROUTE_CACHE_MODE='local',LINGYE_GROOVY_HTTP_ALLOWED_ORIGINS=origin)
 cp=os.environ.get('LINGYE_CLASSES_DIR',str(root/'server/target/classes'))+':'+(root/'scripts/run/classpath.txt').read_text().strip()
 with open(tmp+'/server.log','w') as log:
  proc=subprocess.Popen(['java','-cp',cp,'com.lingye.server.Main'],env=env,stdout=log,stderr=log)
  try:
   for _ in range(50):
    try:req('GET','/api/apps');break
    except Exception:time.sleep(.2)
   created=req('POST','/api/apps',{'name':'HTTP_acceptance','code':'httpqa'});app=created['id'];base=f'/api/apps/{app}/endpoints'
   for method in ['PUT','DELETE']:
    script="def sent = [text: request.body.text]; def r = http.request([method: 'PUT', url: '"+origin+"/echo', body: sent]); return [remote: r.body.received, local: rows, ok: r.status == 200]"
    ep=req('POST',base,{'name':method,'path':'/'+method.lower(),'method':method,'sql':'','responseScript':script});p=base+'/'+ep['id'];payload={'text':'中文 " quote \\ slash\nnewline'}
    denied=req('POST',p+'/test',{'payload':payload});assert denied.get('code')=='EXTERNAL_CALL_CONFIRMATION_REQUIRED',denied
    result=req('POST',p+'/test',{'payload':payload,'allowExternalCalls':True});assert result.get('outcome')=='passed',result
    current=req('GET',p);published=req('POST',p+'/publish',{'rowVersion':current['rowVersion'],'expectedRevisionId':current['revisionId']});assert published.get('ok'),published
    actual=req(method,'/api/open/httpqa/'+method.lower(),payload);assert actual['remote']==payload,actual
    current=req('GET',p);revision=current['revisionId']
    hist=req('POST',p+'/revisions/'+revision+'/test',{'payload':payload,'allowExternalCalls':True});assert hist.get('outcome')=='passed',hist
   class_script = "import java.time.format.DateTimeFormatter\nclass Handler { Object invoke(Map params, String currentEnv) { return [data: params, environment: currentEnv] } }"
   for method in ['GET', 'POST', 'PUT', 'DELETE']:
    suffix = '/class-' + method.lower()
    ep=req('POST',base,{'name':'class-'+method,'path':suffix,'method':method,'sql':'','responseScript':class_script})
    p=base+'/'+ep['id'];payload={'text':'query'} if method=='GET' else {'nested':{'text':'中文 " quote \nnewline'}}
    mixed=req('POST',p+'/test',{'payload':payload,'sql':'SELECT 1','responseScript':class_script})
    assert mixed.get('outcome')!='passed',mixed
    result=req('POST',p+'/test',{'payload':payload});assert result.get('outcome')=='passed',result
    current=req('GET',p);published=req('POST',p+'/publish',{'rowVersion':current['rowVersion'],'expectedRevisionId':current['revisionId']});assert published.get('ok'),published
    actual=req(method,'/api/open/httpqa'+suffix+('?text=query' if method=='GET' else ''),None if method=='GET' else payload)
    assert actual['data']==payload,actual
    hist=req('POST',p+'/revisions/'+current['revisionId']+'/test',{'payload':payload});assert hist.get('outcome')=='passed',hist
   assert len(calls)==6,len(calls)
   print(json.dumps({'methods':['PUT','DELETE'],'save_test_publish_http_history':'passed','special_characters':'passed','consent_denial':'passed','outbound_calls':len(calls),'business_class_methods':['GET','POST','PUT','DELETE'],'business_class_lifecycle':'passed','isolated':True}))
  finally:proc.terminate();proc.wait(timeout=15)
remote.shutdown();remote.server_close()
