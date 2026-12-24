"""Integration test: migrate, scan, cancel, restart, resume without rewriting checkpoints."""
import os, json, pathlib, re, subprocess, tempfile, time, urllib.request
root = pathlib.Path(__file__).resolve().parents[1]
java = str(pathlib.Path(os.environ['JAVA_HOME'])/'bin/java') if 'JAVA_HOME' in os.environ else 'java'
base = 'http://127.0.0.1:18767'
def call(action, **data):
    req = urllib.request.Request(base+'/api/'+action, data=json.dumps(data).encode(),
        headers={'Content-Type':'application/json','X-App-Token':token})
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.load(resp)
def boot():
    global proc, token
    proc = subprocess.Popen([java, '-Xmx256m', '-Dmigration.data='+str(data),
        '-jar',str(root/'build/db-migration-tester.jar'),'--port=18767'],stdout=subprocess.DEVNULL)
    for _ in range(100):
        try:
            html = urllib.request.urlopen(base, timeout=1).read().decode()
            token = re.search('name="app-token" content="([^"]+)',html).group(1)
            return
        except OSError:
            time.sleep(.1)
    raise RuntimeError('Startup failed')
def wait_for(check):
    for _ in range(2000):
        task = call('logs',id=uid)['task']
        if check(task):
            return task
        assert task['state'] not in ['完成','失败','保存失败'],task
        time.sleep(.02)
    raise TimeoutError
def stop():
    proc.terminate()
    proc.wait(timeout=10)
with tempfile.TemporaryDirectory() as tmp:
    data = pathlib.Path(tmp)/'data'
    repo = pathlib.Path(tmp)/'repo'
    data.mkdir()
    repo.mkdir()
    def git(*args):
        return subprocess.check_output(['git','-C',str(repo),*args],stderr=subprocess.STDOUT).decode().strip()
    git('init')
    git('config','user.name','Test')
    git('config','user.email','test@example.invalid')
    commits = []
    for v in range(2):
        for i in range(16):
            sql = ''.join('<select id="find%d">SELECT id, %d AS v FROM users WHERE id=#{id}</select>'%(j,v) for j in range(40))
            (repo/('Mapper%02d.xml'%i)).write_text('<mapper namespace="demo.M%d">%s</mapper>'%(i,sql))
        git('add','.')
        git('commit','-m',str(v))
        commits.append(git('rev-parse','HEAD'))
    legacy = {'repos':[dict(id='r',path=str(repo),name='large')],'cases':[dict(id='old')],'sources':[],'drivers':[]}
    (data/'state.json').write_text(json.dumps(legacy))
    try:
        boot()
        s=call('state')
        assert s['repos']==legacy['repos'] and not s['cases']
        assert json.loads(next(data.glob('state-v01-*.bak')).read_text())==legacy
        uid=call('start',type='扫描',repos=[dict(id='r',before=commits[0],after=commits[1])])['id']
        wait_for(lambda t:t['count']>0)
        ts=time.monotonic()
        call('state')
        elapsed=time.monotonic()-ts
        call('stop',id=uid)
        task=wait_for(lambda t:t['state']=='已中止')
        assert 0<task['count']<16,task
        checkpoint={p:p.stat().st_mtime_ns for p in (data/'tasks'/uid).glob('*.json')}
        original=call('results',id=uid)['cases']
        assert len(original)==40*len(checkpoint)
        print('PASS: v0.1 backup, /state %.3fs during scan, cancelled at %d/16'%(elapsed,task['count']))
        stop()
        boot()
        ts=time.monotonic()
        call('resume',id=uid)
        task=wait_for(lambda t:t['state']=='完成')
        secs=time.monotonic()-ts
        items=call('results',id=uid)['cases']
        assert len(items)==640==task['found'] and task['count']==16
        assert len(set(c['id'] for c in items))==640
        call('import',scanId=uid,ids=[c['id'] for c in items])
        assert len(call('state')['cases'])==640
        assert original==items[:len(original)]
        assert all(p.stat().st_mtime_ns==stamp for p,stamp in checkpoint.items())
        print('PASS: restart + resume %.3fs, 16 files x 40 statements, 640 results, previous checkpoints unchanged'%secs)
    finally:
        stop()
