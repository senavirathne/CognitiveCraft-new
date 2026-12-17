import hashlib,hmac,io,json,os,re,stat,urllib.request,zipfile
from pathlib import Path

def need(ok):
    if not ok:raise ValueError('invalid evidence')
def unique(pairs):
    obj=dict(pairs)
    need(len(pairs)==len(obj))
    return obj
def unpack(raw):
    need(len(raw)<=4_000_000)
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        need(z.namelist()==['evidence.json'])
        f=z.infolist()[0]
        need(not stat.S_ISLNK(f.external_attr>>16) and f.file_size<=4_000_000)
        return json.loads(z.read(f),object_pairs_hook=unique)
def canonical(data):
    return json.dumps(data,sort_keys=True,separators=(',',':'),allow_nan=False).encode()
def test_mac(data,key):
    return hmac.digest(key,b'isolated-test-v1'+canonical(data),'sha256').hex()
def rehearse(data,frozen,key,signature,used):
    need(data==frozen and data['repo']==data['head_repo'] and data['done'] is True)
    need(hmac.compare_digest(test_mac(data,key),signature))
    identity=data['job'],data['attempt']
    need(identity not in used)
    used.add(identity)
    return 'synthetic'
def get(path):
    url='https://api.github.com/repos/senavirathne/CognitiveCraft-new/'+path
    req=urllib.request.Request(url,headers={'Authorization':'Bearer '+os.environ['GH_TOKEN']})
    with urllib.request.urlopen(req,timeout=20) as r:return json.load(r,object_pairs_hook=unique)
def inspect(event):
    run=event['workflow_run']
    need(event['repository']['id']==1500854954 and run['head_repository']['id']==1500854954)
    need(run['conclusion']=='success' and run['status']=='completed')
    need(run['event'] in ('push','workflow_dispatch'))
    sha=run['head_sha']
    need(re.fullmatch('[a-f0-9]{40}',sha))
    data=get('actions/runs/'+str(int(run['id'])))
    for k in ('head_sha','event','workflow_id','run_attempt','path','conclusion','head_branch'):
        need(data[k]==run[k])
    name=Path(data['path']).stem
    expected=json.loads(Path('ci/suites.json').read_text())['suites'][name]
    need(data['path']=='.github/workflows/'+name+'.yml')
    jobs=get('actions/runs/%d/attempts/%d/jobs'%(data['id'],data['run_attempt']))
    need(jobs['total_count']==len(expected) and sorted(j['name'] for j in jobs['jobs'])==sorted(expected))
    need(all(j['conclusion']=='success' and j['head_sha']==sha for j in jobs['jobs']))
    if data['head_branch']!='work/l1-03':
        return 'bootstrap'
    need(get('git/ref/heads/work/l1-03')['object']['sha']==sha)
    def tree(ref):
        t=get('git/trees/'+ref+'?recursive=1')
        need(not t['truncated'])
        return {p['path']:(p['mode'],p['sha']) for p in t['tree'] if p['type']!='tree'}
    approved=tree('main')
    candidate=tree(sha)
    paths=json.loads(Path('ci/boundaries.json').read_text())
    need(set(candidate)==set(paths['setup']+paths['contracts']+paths['implementation']+['readme.md']))
    need(all(approved[k]==candidate[k] for k in paths['setup']+['readme.md']))
    need(all(v[0] in ('100644','100755') for v in candidate.values()))
    raise SystemExit('Unsigned. A protected verifier identity and independently verified evidence are required.')
if __name__=='__main__':
    print(inspect(json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text())))
