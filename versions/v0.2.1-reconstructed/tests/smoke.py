import os, subprocess, tempfile, pathlib, json, urllib.request, re, time, sys, zipfile, threading, http.server
root=pathlib.Path(__file__).resolve().parents[1]
java=os.environ.get("JAVA_HOME","")+"/bin/java" if os.environ.get("JAVA_HOME") else "java"
with tempfile.TemporaryDirectory() as tmp:
 t=pathlib.Path(tmp); repo=t/'repo';repo.mkdir()
 def git(*args):return subprocess.check_output(['git','-C',str(repo),*args],stderr=subprocess.STDOUT).decode().strip()
 git('init');git('config','user.email','test@example.invalid');git('config','user.name','Test')
 old='<mapper namespace="demo.UserMapper"><sql id="cols">u.id,u.name</sql><select id="find">SELECT <include refid="cols"/> FROM users u JOIN dept d ON u.dept_id=d.id WHERE d.code=#{code}<if test="status != null"> AND u.status=#{status}</if></select></mapper>'
 (repo/'Mapper.xml').write_text(old);(repo/'UserController.java').write_text('class UserController { @GetMapping("/users") public Object list(String code){ return mapper.find(code); } }');git('add','.');git('commit','-m','baseline');before=git('rev-parse','HEAD')
 (repo/'Mapper.xml').write_text(old.replace('u.name','COALESCE(u.name,\'\') AS name'));(repo/'application.yml').write_text('demo: changed');git('add','.');git('commit','-m','migration');after=git('rev-parse','HEAD')
 urls=['jdbc:h2:'+str(t/'oracle'),'jdbc:h2:'+str(t/'gauss')]
 for url in urls:subprocess.check_call([java,'-cp',str(root/'lib/h2-2.2.224.jar'),'org.h2.tools.RunScript','-url',url,'-user','sa','-script',str(root/'tests/fixture/init.sql')])
 process=subprocess.Popen([java,'-Dmigration.data='+str(t/'data'),'-jar',str(root/'build/db-migration-tester.jar'),'--port=18765'],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
 base='http://127.0.0.1:18765'
 try:
  for i in range(40):
   try:html=urllib.request.urlopen(base).read().decode();break
   except Exception:time.sleep(.25)
  else:raise RuntimeError(process.stdout.read())
  token=re.search('name="app-token" content="([^"]+)',html).group(1)
  def call(path,data={},raw=False,headers=None):
   req=urllib.request.Request(base+'/api/'+path,data=data if isinstance(data,bytes) else json.dumps(data).encode(),headers={'X-App-Token':token,'Content-Type':'application/json',**(headers or {})})
   with urllib.request.urlopen(req,timeout=50) as r:
    x=r.read();return x if raw else json.loads(x)
  assert '迁移测试平台' in html
  driver=call('upload',(root/'lib/h2-2.2.224.jar').read_bytes(),headers={'X-Driver-Name':'h2.jar','X-Driver-Class':'org.h2.Driver','X-Trusted':'true'})['id']
  ss=[]
  for i,url in enumerate(urls):
   s=call('save',{'type':'sources','item':{'name':str(i),'driver':driver,'url':url,'user':'sa','password':'temporary'}})
   ss.append(s['sources'][-1]['id'])
   # H2 initial DB user is blank; explicitly reset encrypted value via DB init password correction below.
  # recreate source records with blank password
  for i,url in enumerate(urls):
   s=call('save',{'type':'sources','item':{'name':'test'+str(i),'driver':driver,'url':url,'user':'sa','password':''}})
   ss[i]=s['sources'][-1]['id']
   assert call('testConnection',{'id':ss[i]})['product']=='H2'
  assert len(call('discover',{'path':str(t)}))>=1
  assert len(call('commits',{'path':str(repo)}))==2
  def waitjob(job):
   for i in range(300):
    t=call('logs',{'id':job['id']})['task']
    if t['state']=='完成':return t
    assert t['state'] not in ['失败','保存失败'],t
    time.sleep(.1)
   raise Exception('任务超时')
  repoId=call('save',{'type':'repos','item':{'name':'demo','path':str(repo),'source':ss[0],'target':ss[1]}})['repos'][0]['id']
  job=call('start',{'type':'扫描','deep':True,'repos':[{'id':repoId,'before':before,'after':after}]})
  waitjob(job)
  scan=call('results',{'id':job['id']})
  assert len(scan['changes'])==2 and len(scan['cases'])==1,scan
  c=scan['cases'][0];assert 'COALESCE' in c['newScript'] and c['endpoints'],c
  c['params']={'code':'D001','status':0}
  rendered=call('render',c);assert rendered['oracle']['values']==['D001',0],rendered
  assert call('generate',c)['candidates']
  call('save',{'type':'cases','item':c})
  run=call('run',c);assert run['status']=='执行通过',run
  for sql,param in [
   ('SELECT u.id FROM users u JOIN dept d ON u.dept_id=d.id WHERE d.code=#{code} ORDER BY u.id','code'),
   ('SELECT d.code, SUM(u.status) AS total FROM users u JOIN dept d ON u.dept_id=d.id WHERE d.code=#{code} GROUP BY d.code ORDER BY d.code','code'),
   ("SELECT * FROM users WHERE name LIKE '%' || #{kw} || '%'",'kw')]:
   draft=dict(c,oldScript=sql,newScript=sql,params={})
   cand=call('generate',draft)['candidates'][0]
   assert cand['sampled'] and cand['params'][param] not in (1,None),cand
  dt='SELECT id FROM events WHERE event_date BETWEEN #{start} AND #{end}'
  candidate=call('generate',dict(c,oldScript=dt,newScript=dt,params={}))['candidates'][0]
  assert candidate['sampled'] and candidate['params']['start']['value']=='2025-01-31',candidate
  optional='<script>SELECT id FROM users WHERE 1=1 <if test="id != null">AND id=#{id}</if></script>'
  opts=call('generate',dict(c,oldScript=optional,newScript=optional,params={}))['candidates']
  assert opts[0]['params']['id'] in [10,20] and opts[1]['params']['id']==None,opts
  print('PASS: date range, dynamic branches, LIKE, JOIN, GROUP BY, ORDER BY')
  sql='SELECT id,name FROM users WHERE id=#{id}'
  case=dict(c,oldScript=sql,newScript=sql+' AND id <> 10',params={'id':10})
  retry=call('run',case)
  assert retry['status']=='待确认' and retry['retryStatus']=='执行通过',retry
  assert call('record',{'id':retry['retryId']})['params']['id']==20
  assert call('record',{'id':retry['id']})['status']=='待确认'
  reverse=call('run',dict(case,oldScript=case['newScript'],newScript=sql))
  assert reverse['status']=='待确认' and reverse['retryStatus']=='执行通过',reverse
  both=call('run',dict(case,params={'id':900}))
  assert both['status']=='待确认' and 'retryId' not in both
  print('PASS: Oracle-only result retained, retried with shared ID 20')
  al=call('run',dict(c,oldScript='SELECT id,name FROM users ORDER BY id',newScript='SELECT id,name FROM users WHERE id<>10 ORDER BY id',params={}))
  assert al['status']=='执行通过' and al['alignment']['diffs']==1 and al['alignment']['keys'].lower()=='id',al
  assert call('align',{'id':al['id'],'keys':'id,name'})['diffs']==1
  assert 'message' in call('align',{'id':al['id'],'keys':'unknown'})
  assert len(call('report/json',{'ids':[al['id']]}))==1
  call('import',{'items':[dict(c,id='v2',params={})]})
  waitjob(call('start',{'type':'参数','ids':['v2'],'max':3}))
  assert next(x for x in call('state')['cases'] if x['id']=='v2')['status']=='参数已就绪'
  waitjob(call('start',{'type':'执行','ids':['v2']}))
  print('PASS: candidate sampling, alignment, selective export and batch')
  cfg=call('mcp/settings',{'enabled':True})
  def rpc(method,params):
   req=urllib.request.Request(base+'/mcp',data=json.dumps({'jsonrpc':'2.0','id':1,'method':method,'params':params}).encode(),headers={'Authorization':'Bearer '+cfg['token'],'Content-Type':'application/json','Accept':'application/json, text/event-stream'})
   return json.loads(urllib.request.urlopen(req).read())['result']
  assert rpc('initialize',{'protocolVersion':'2025-11-25'})['serverInfo']['version']=='0.2.0'
  assert len(rpc('tools/list',{})['tools'])==13
  assert not rpc('tools/call',{'name':'run_select_tests','arguments':{'caseId':'v2'}})['isError']
  try:
   urllib.request.urlopen(urllib.request.Request(base+'/mcp',data=b'{}'))
   raise AssertionError('no auth')
  except urllib.error.HTTPError as err:assert err.code==401
  call('save',{'type':'cases','item':dict(c,id='write',oldScript='DELETE FROM users',newScript='DELETE FROM users')})
  assert rpc('tools/call',{'name':'run_select_tests','arguments':{'caseId':'write'}})['isError']
  assert not rpc('tools/call',{'name':'create_dml_task','arguments':{'caseId':'write'}})['isError']
  print('PASS: bearer token required, DML blocked, write request only')
  print('PASS: local MCP initialize, listing, read-only execution')
  c['oldScript']=c['newScript']='UPDATE users SET status=#{status} WHERE id=#{id}' 
  c['params']={'status':1,'id':10};c['confirmWrite']=True;c['commit']=False
  run=call('run',c);assert run['oracleAffected']==run['gaussAffected']==1 and not run['oracleCommitted'],run
  c['commit']=True;run=call('run',c);assert run['oracleCommitted'] and run['gaussCommitted'] and run['status']=='测试通过',run
  c['oldScript']=c['newScript']='INSERT INTO users (id,dept_id,name,status) VALUES (#{id},#{dept},#{name},#{status})'
  c['params']={'id':99,'dept':1,'name':'试验','status':0}
  run=call('run',c);assert run['status']=='测试通过' and run['oracleAffected']==1,run
  c['oldScript']=c['newScript']='DELETE FROM users WHERE id=#{id}'
  c['params']={'id':99}
  run=call('run',c);assert run['status']=='测试通过' and run['gaussAffected']==1,run
  c['oldScript']=c['newScript']='UPDATE users SET status=0'
  run=call('run',c);assert run['status']=='测试失败' and not run['oracleCommitted'],run
  c['oldScript']='UPDATE users SET status=#{status} WHERE id=#{id}'
  c['newScript']='UPDATE users SET nonexistent=#{status} WHERE id=#{id}'
  c['params']={'id':10,'status':0};c['confirmRisk']=True
  run=call('run',c);assert run['status']=='测试失败' and not run['oracleCommitted'],run
  class H(http.server.BaseHTTPRequestHandler):
   def do_GET(self):
    self.send_response(200);self.end_headers();self.wfile.write(b'{"data":123}')
   def log_message(self,*args):pass
  server=http.server.HTTPServer(('127.0.0.1',0),H);threading.Thread(target=server.serve_forever,daemon=True).start()
  url='http://127.0.0.1:'+str(server.server_port)
  a=call('save',{'type':'apis','item':{'method':'GET','path':'/test','oracleBase':url,'gaussBase':url,'caseId':c['id'],'headers':{}}})['apis'][-1]
  assert call('apiRun',{'id':a['id'],'side':'oracle','confirm':True})['status']=='等待另一环境'
  assert call('apiRun',{'id':a['id'],'side':'gauss','confirm':True})['status']=='响应一致'
  server.shutdown()
  for fmt,signature in [('xlsx',b'PK'),('pdf',b'%PDF'),('html',b'<!doctype'),('json',b'[')]:
   report=call('report/'+fmt,raw=True);assert report.startswith(signature),(fmt,report[:40]);
   if os.environ.get('TEST_REPORT_DIR'):pathlib.Path(os.environ['TEST_REPORT_DIR'], 'test-report.'+fmt).write_bytes(report)
  st=call('state');assert all('encrypted' not in x for x in st['sources'])
  assert 'temporary' not in (t/'data'/'state.json').read_text()
  print('PASS: Java runtime, UI static page, driver upload, JDBC connections, Git discovery/log/scan, include, interface candidate, dynamic render, candidate generation, SELECT compare, INSERT/UPDATE/DELETE rollback/commit, risky DML block, target failure rollback, HTTP independent calls, report exports, password storage')
 finally:
  process.terminate();process.wait(timeout=10)
