import base64,hashlib,hmac,io,json,os,re,stat,subprocess,sys,tempfile,urllib.error,urllib.parse,urllib.request,uuid,zipfile
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
REPO=1500854954
API='https://api.github.com/repos/senavirathne/CognitiveCraft-new/'
CANDIDATE='claude/tender-johnson-cstoom'
HANDOFF='3905b1223f31c0ba08b645443c85bafda2e46a8b'
VERSION='cc-verdict-1'
ED25519=bytes.fromhex('302a300506032b6570032100')
EVIDENCE={'fast':['jar.sha256','tests.json'],'native':['jar.sha256','tests.json'],'e2e':['jar.sha256','observations.json','telemetry.json','controls.json'],'gameplay':['jar.sha256','observations.json','telemetry.json','controls.json']}
FIELDS={'key','run','trace','owners','mode','result','source'}
LIMIT=4_000_000
# What a verdict does not prove. It is part of the signed content.
LIMITS=['fast and native run candidate code in the job that reports their result',
        'a deleted newest run cannot be seen',
        'the verdict covers the runs listed when the verify job ran',
        'retries are counted per commit, not per tree',
        'the signing job trusts the verify job and parses no evidence']
CONTENT_FIELDS={'version','repository','ref','commit','tree','handoff','verifier','manifest','blobs','jar','cohort',
                'suites','limits','verdict_run'}

def need(ok):
    if not ok:raise ValueError('invalid evidence')
def unique(pairs):
    obj=dict(pairs)
    need(len(pairs)==len(obj))
    return obj
def parse(raw):
    def constant(name):raise ValueError('invalid evidence')
    return json.loads(raw.decode('utf-8'),object_pairs_hook=unique,parse_constant=constant)
def entries(raw,names):
    need(len(raw)<=LIMIT)
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        need(sorted(z.namelist())==sorted(names))
        for f in z.infolist():
            need(not stat.S_ISLNK(f.external_attr>>16) and not f.is_dir() and f.file_size<=LIMIT)
        return {f.filename:z.read(f) for f in z.infolist()}
def unpack(raw):
    return parse(entries(raw,['evidence.json'])['evidence.json'])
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

def request(url):
    return urllib.request.Request(url,headers={'Authorization':'Bearer '+os.environ['GH_TOKEN'],
                                               'Accept':'application/vnd.github+json'})
class Direct(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):return None
def get(path):
    # Never follow a redirect with the token, which would send it to another host.
    with urllib.request.build_opener(Direct).open(request(API+path),timeout=20) as r:raw=r.read(LIMIT+1)
    need(len(raw)<=LIMIT)
    return parse(raw)
def download(artifact):
    # The archive lives behind a signed redirect. Follow it without the API token.
    try:
        urllib.request.build_opener(Direct).open(request(API+'actions/artifacts/%d/zip'%artifact),timeout=20).close()
        location=None
    except urllib.error.HTTPError as e:
        location=e.headers.get('Location') if e.code==302 else None
    need(location and urllib.parse.urlsplit(location).scheme=='https')
    with urllib.request.urlopen(location,timeout=60) as r:raw=r.read(LIMIT+1)
    need(len(raw)<=LIMIT)
    return raw
def tree(commit):
    # git/trees/<commit> echoes the commit SHA, so resolve the tree through the commit first.
    root=get('git/commits/'+commit)['tree']['sha']
    t=get('git/trees/%s?recursive=1'%root)
    need(t['sha']==root and not t['truncated'])
    return root,{p['path']:(p['mode'],p['sha']) for p in t['tree'] if p['type']!='tree'}
def json_file(path):
    return json.loads((ROOT/path).read_text())

def observations(rows):
    sys.path.insert(0,str(ROOT))
    from e2e import draw
    need(json_file('ci/suites.json')['seed']==[17])
    plan={r['key']:r for r in draw.plan(17)}
    need(isinstance(rows,list) and len(rows)==len(plan))
    # The runner groups the seeded draw by mode and preserves order within each group.
    need([r.get('key') if type(r) is dict else None for r in rows]==
         [r['key'] for r in sorted(plan.values(),key=lambda item:item['mode'])])
    cases,seen={},set()
    for row in rows:
        need(isinstance(row,dict) and set(row)==FIELDS and row['source']=='client')
        expected=plan.get(row['key'])
        need(expected is not None and row['key'] not in cases)
        need(all(row[k]==expected[k] for k in ('mode','result','owners')))
        for k in ('run','trace'):
            need(isinstance(row[k],str) and re.fullmatch(r'[a-f0-9]{64}',row[k]) and row[k] not in seen)
            seen.add(row[k])
        cases[row['key']]=[row['run'],row['trace']]
    return cases
def telemetry(report,rows,seen=None):
    from e2e import oracle
    need(isinstance(report,dict) and set(report)=={'version','drops','chains','coverage','cost','case_us'})
    need(type(report['version']) is int and report['version']==1)
    need(type(report['drops']) is int and report['drops']==0)
    times=report['case_us']
    need(type(times) is dict and set(times)=={row['key'] for row in rows})
    need(all(type(us) is int and 0 < us <= 45*60*1_000_000 for us in times.values()))
    actual=oracle.audit(report['chains'],rows,report['cost'],seen)
    need(canonical(report['coverage'])==canonical(actual))
    return dict(coverage=actual,cost=report['cost'],case_us=times,chains=len(report['chains']),drops=0)

def client_controls(data,name,sha,run,attempt,seen):
    """Compare the separate host and client observations with fixed, independent expectations."""
    from e2e.oracle import identifier
    def exact(obj,fields):
        need(type(obj) is dict and set(obj)==set(fields.split()))
    def identities(pair):
        need(type(pair) is list and len(pair)==2)
        for item in pair:
            need(identifier(item) and item not in seen)
            seen.add(item)

    exact(data,'version suite sha run attempt modes')
    need(canonical({k:v for k,v in data.items() if k!='modes'})==
         canonical(dict(version=1,suite=name,sha=sha,run=run,attempt=attempt)))
    exact(data['modes'],'production simulation')
    for mode,observations in data['modes'].items():
        exact(observations,'prefilled empty reconnect chat')
        for label in ('prefilled','empty','reconnect'):
            item=observations[label]
            need(type(item) is dict)
            identities([item.get('run'),item.get('trace')])
            if label=='reconnect':
                owners=['Understanding','Domain','Knowledge','Resolver','Research','Coordination','Execution']
                expected=dict(active_at_leave=True,old_replies=0,foreign_replies=0,foreign_suggestions=0,
                              foreign_denials=4,owner_suggestion=True,session_changed=True)
            else:
                owners=['Domain','Knowledge','Resolver','Coordination','Execution']
                stock=2 if label=='prefilled' else 0
                expected=dict(before=stock,after=stock,confirmed=0,receipts=0)
            if mode=='production':
                owners=owners[:1]
            result='done (simulated)' if mode=='simulation' else 'not available yet: '+owners[0]
            expected.update(run=item['run'],trace=item['trace'],owners=owners,result=result)
            need(canonical(item)==canonical(expected))
        chat=observations['chat']
        need(type(chat) is dict)
        for field in ('addressed_ids','direct_ids'):
            identities(chat.get(field))
        need(chat.get('blank_source')=='client')
        counts={k:v for k,v in chat.items() if k not in ('addressed_ids','direct_ids','blank_source')}
        need(canonical(counts)==canonical(dict(public=2,blank_rejected=1,addressed=1,direct=1)))
    return data

def approved_route():
    settings=json_file('ci/requirements.json')
    need(type(settings) is dict)
    if 'candidate_route' not in settings:
        return CANDIDATE,HANDOFF
    route=settings['candidate_route']
    need(isinstance(route,dict) and set(route)=={'ref','handoff'})
    ref,handoff=route['ref'],route['handoff']
    need(isinstance(ref,str) and len(ref)<=128 and ref!='main' and
         re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_-]*(?:/[A-Za-z0-9][A-Za-z0-9_-]*)*',ref))
    # The existing frozen contract guard remains authoritative. Version it separately.
    need(isinstance(handoff,str) and handoff==HANDOFF)
    return ref,handoff

def numbered(name):
    # Deleting a run needs no more permission than cancelling one, so every run number must still be listed.
    # This cannot see a deleted newest run.
    numbers,page=[],1
    while True:
        listed=get('actions/workflows/%s.yml/runs?per_page=100&page=%d'%(name,page))
        numbers+=[r['run_number'] for r in listed['workflow_runs']]
        if len(numbers)>=listed['total_count'] or not listed['workflow_runs']:break
        page+=1
        need(page<=50)
    need(sorted(numbers)==list(range(1,listed['total_count']+1)))
def suite(name,sha,jobs,seen):
    route,_=approved_route()
    return suite_on_route(route,name,sha,jobs,seen)

def suite_on_route(route,name,sha,jobs,seen):
    path='.github/workflows/%s.yml'%name
    numbered(name)
    listed=get('actions/workflows/%s.yml/runs?branch=%s&head_sha=%s&per_page=100'%(name,urllib.parse.quote(route,safe=''),sha))
    runs=listed['workflow_runs']
    need(listed['total_count']==len(runs)<=100)
    for r in runs:
        need(r['head_sha']==sha and r['head_branch']==route and r['path']==path and r['event'] in ('push','workflow_dispatch'))
        need(r['repository']['id']==REPO and r['head_repository']['id']==REPO)
    if not runs or any(r['status']!='completed' for r in runs):return None
    # One run is one attempt. Cancelled runs count, so a failure cannot be hidden. R04 allows one retry.
    last=max(runs,key=lambda r:r['id'])
    failures=sorted(r['id'] for r in runs if r['conclusion']!='success')
    need(all(r['run_attempt']==1 for r in runs) and last['conclusion']=='success' and len(failures)<=1)
    found=get('actions/runs/%d/attempts/1/jobs?per_page=100'%last['id'])
    need(found['total_count']==len(found['jobs'])==len(jobs) and sorted(j['name'] for j in found['jobs'])==sorted(jobs))
    need(all(j['conclusion']=='success' and j['head_sha']==sha and j['run_id']==last['id'] for j in found['jobs']))
    result=dict(run=last['id'],event=last['event'],failures=failures,
                jobs=sorted([j['name'],j['id'],j['started_at'],j['completed_at']] for j in found['jobs']))
    if name in EVIDENCE:
        listed=get('actions/runs/%d/artifacts?per_page=100'%last['id'])
        need(listed['total_count']==len(listed['artifacts'])==1)
        item=listed['artifacts'][0]
        need(item['name']=='evidence-1' and item['expired'] is False and item['size_in_bytes']<=LIMIT)
        origin=item['workflow_run']
        need(origin['id']==last['id'] and origin['head_sha']==sha and origin['repository_id']==origin['head_repository_id']==REPO)
        raw=download(item['id'])
        digest=hashlib.sha256(raw).hexdigest()
        need(item.get('digest') in (None,'sha256:'+digest))
        files=entries(raw,EVIDENCE[name])
        jar=re.fullmatch(rb'([0-9a-f]{64})  fabric/build/libs/cognitivecraft\.jar\n',files['jar.sha256'])
        need(jar)
        result.update(evidence=digest,jar=jar.group(1).decode())
        if name in ('fast','native'):
            sys.path.insert(0,str(ROOT))
            from ci import measure
            result.update(measure.validate(parse(files['tests.json']),name,sha,last['id'],last['run_attempt']))
        if 'observations.json' in files:
            rows=parse(files['observations.json'])
            result['cases']=observations(rows)
            result['telemetry']=telemetry(parse(files['telemetry.json']),rows,seen)
            result['controls']=client_controls(parse(files['controls.json']),name,sha,
                                                last['id'],last['run_attempt'],seen)
    return result
def candidate(sha,approved):
    route,handoff=approved_route()
    need(get('git/ref/heads/'+route)['object']['sha']==sha)
    need(get('compare/%s...%s?per_page=1'%(handoff,sha))['status'] in ('ahead','identical'))
    spec=json_file('ci/boundaries.json')
    _,main=tree(approved)
    if 'ci/level2/manifest.json' in main:
        sys.path.insert(0,str(ROOT))
        from ci.level2 import route as level2
        main=level2.level1_setup(approved,main,get,tree)
    _,frozen=tree(handoff)
    root,files=tree(sha)
    need(set(files)==set(spec['setup']+spec['contracts']+spec['implementation']+['readme.md']))
    need(all(main.get(p)==files[p] for p in spec['setup']+['readme.md']))
    need(all(frozen.get(p)==files[p] for p in spec['contracts']))
    need(all(mode in ('100644','100755') for mode,_ in files.values()))
    suites=json_file('ci/suites.json')
    results={}
    seen=set()
    for name,jobs in sorted(suites['suites'].items()):
        results[name]=suite(name,sha,jobs,seen)
        if results[name] is None:return None
    jars={results[name]['jar'] for name in EVIDENCE}
    need(len(jars)==1 and results['e2e']['evidence']!=results['gameplay']['evidence'])
    need(results['e2e']['cases'].keys()==results['gameplay']['cases'].keys())
    return dict(version=VERSION,repository=REPO,ref=route,commit=sha,tree=root,handoff=handoff,verifier=approved,
                manifest=hashlib.sha256(canonical({p:b for p,(_,b) in files.items()})).hexdigest(),
                blobs={p:files[p][1] for p in sorted(files) if p.split('/')[0] in ('.github','ci','e2e')},
                jar=jars.pop(),cohort={k:suites[k] for k in ('caseHash','count','modes','repetition','seed','version')},
                suites=results,limits=LIMITS)
def triggering_run(event):
    run=event['workflow_run']
    need(event['repository']['id']==REPO and run['repository']['id']==REPO and run['head_repository']['id']==REPO)
    need(run['conclusion']=='success' and run['status']=='completed')
    need(run['event'] in ('push','workflow_dispatch'))
    sha=run['head_sha']
    need(re.fullmatch('[a-f0-9]{40}',sha))
    data=get('actions/runs/'+str(int(run['id'])))
    for k in ('head_sha','event','workflow_id','run_attempt','path','conclusion','head_branch'):
        need(data[k]==run[k])
    name=Path(data['path']).stem
    expected=json_file('ci/suites.json')['suites'][name]
    need(data['path']=='.github/workflows/'+name+'.yml')
    jobs=get('actions/runs/%d/attempts/%d/jobs'%(data['id'],data['run_attempt']))
    need(jobs['total_count']==len(expected) and sorted(j['name'] for j in jobs['jobs'])==sorted(expected))
    need(all(j['conclusion']=='success' and j['head_sha']==sha for j in jobs['jobs']))
    return data

def inspect(event,approved):
    data=triggering_run(event)
    route,_=approved_route()
    if data['head_branch']!=route:
        return 'bootstrap',None
    need(get('git/ref/heads/main')['object']['sha']==approved)
    content=candidate(data['head_sha'],approved)
    return ('pending',None) if content is None else ('ready',content)

def pinned():
    value=json_file('ci/requirements.json').get('verdict')
    if value is None:return None
    der=base64.b64decode(value,validate=True)
    need(len(der)==44 and der.startswith(ED25519))
    return der
def openssl(*args):
    return subprocess.run(['openssl',*args],capture_output=True,timeout=30)
def sign(content,key):
    with tempfile.TemporaryDirectory() as folder:
        secret,message=Path(folder,'key.pem'),Path(folder,'content')
        with os.fdopen(os.open(secret,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'wb') as f:f.write(key)
        message.write_bytes(canonical(content))
        return openssl('pkeyutl','-sign','-inkey',str(secret),'-rawin','-in',str(message)).stdout
def check(content,signature,public):
    with tempfile.TemporaryDirectory() as folder:
        key,message,proof=Path(folder,'key.der'),Path(folder,'content'),Path(folder,'signature')
        key.write_bytes(public);message.write_bytes(canonical(content));proof.write_bytes(signature)
        verified=openssl('pkeyutl','-verify','-pubin','-keyform','DER','-inkey',str(key),'-rawin',
                         '-in',str(message),'-sigfile',str(proof))
    need(verified.returncode==0)
def seal(content,key,public):
    content=dict(content,key=hashlib.sha256(public).hexdigest())
    signature=sign(content,key)
    # A signature that verifies against the pin was made by the pinned key.
    check(content,signature,public)
    return content,signature

def guard(env):
    need(env['GITHUB_EVENT_NAME']=='workflow_run' and env['GITHUB_REF']=='refs/heads/main')
    need(env['GITHUB_REPOSITORY_ID']==str(REPO) and env['GITHUB_WORKFLOW_SHA']==env['GITHUB_SHA'])
    return json.loads(Path(env['GITHUB_EVENT_PATH']).read_text())
def verdict_run(env):
    # A re-run of only the signing job is a new attempt that reuses the verify job's old output.
    return {'id':int(env['GITHUB_RUN_ID']),'attempt':int(env['GITHUB_RUN_ATTEMPT'])}
def evaluate(event,env):
    # Holds no key. Hands the canonical content to the signing job.
    state,content=inspect(event,env['GITHUB_SHA'])
    if content is not None:content=dict(content,verdict_run=verdict_run(env))
    if state=='ready' and pinned() is None:
        raise SystemExit('Unsigned. The evidence verified, but no verdict key is pinned.')
    with open(env['GITHUB_OUTPUT'],'a') as f:
        f.write('state=%s\n'%state)
        if content is not None:f.write('content=%s\n'%base64.b64encode(canonical(content)).decode())
    print(state)
def endorse(event,env):
    # Holds the key, so it parses no evidence: only the verify job's content, refs and the commit.
    content=parse(base64.b64decode(env['CONTENT'],validate=True))
    need(set(content)==CONTENT_FIELDS and content['verdict_run']==verdict_run(env))
    route,handoff=approved_route()
    need(content['version']==VERSION and content['repository']==REPO and content['ref']==route)
    need(event['workflow_run']['head_branch']==route)
    need(content['handoff']==handoff and content['limits']==LIMITS)
    need(content['commit']==event['workflow_run']['head_sha'] and content['verifier']==env['GITHUB_SHA'])
    need(get('git/ref/heads/main')['object']['sha']==env['GITHUB_SHA'])
    need(get('git/ref/heads/'+route)['object']['sha']==content['commit'])
    need(get('git/commits/'+content['commit'])['tree']['sha']==content['tree'])
    public=pinned()
    need(public is not None)
    key=env.get('VERDICT_KEY','').encode()
    if not key:raise SystemExit('Unsigned. The verdict environment holds no key.')
    content,signature=seal(content,key,public)
    folder=Path(env['RUNNER_TEMP'],'verdict')
    folder.mkdir()
    (folder/'verdict.json').write_bytes(canonical(content))
    (folder/'verdict.sig').write_text(base64.b64encode(signature).decode()+'\n')
    print('signed',content['commit'],content['key'],hashlib.sha256(canonical(content)).hexdigest())
def main(args,env):
    event=guard(env)
    if args==['--sign']:endorse(event,env)
    else:
        need(not args)
        evaluate(event,env)

if __name__=='__main__':main(sys.argv[1:],dict(os.environ))
