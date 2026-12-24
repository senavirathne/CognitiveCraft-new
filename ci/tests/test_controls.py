import copy, io, json, pathlib, secrets, sys, unittest, urllib.parse, zipfile
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[2]))
from ci import derive, limits, verify

class Controls(unittest.TestCase):
    def test_members(self):
        rows=derive.cases()
        self.assertEqual(len(derive.matrix(rows)),108)
        for data in [rows[:-1], rows+[rows[0]],list(reversed(rows))]:
            self.assertRaises(ValueError,derive.matrix,data)
        data=copy.deepcopy(rows)
        next(r for r in data if r['pair'])['pair'].pop()
        self.assertRaises(ValueError,derive.matrix,data)

    def test_identity(self):
        key=secrets.token_bytes(32)
        d=dict(repo=1,head_repo=1,sha='a'*40,tree='b'*40,workflow='fast',event='push',
               attempt=1,job=10,done=True,artifact='d'*64,protected='e'*64)
        sig=verify.test_mac(d,key)
        self.assertEqual('synthetic',verify.rehearse(d,d,key,sig,set()))
        self.assertRaises(ValueError,verify.rehearse,d,d,key,'forged',set())
        self.assertRaises(ValueError,verify.rehearse,d,d,key,sig,{(10,1)})
        for field,bad in dict(head_repo=2,sha='b'*40,done=False,summary='success',attempt=2,protected='c'*64).items():
            mutant=d|{field:bad}
            self.assertRaises(ValueError,verify.rehearse,mutant,d,key,verify.test_mac(mutant,key),set())

    def test_archive(self):
        for name,raw in [('../a','{}'),('evidence.json','{"a":1,"a":2}'),('b','{}')]:
            buf=io.BytesIO()
            with zipfile.ZipFile(buf,'w') as z:z.writestr(name,raw)
            self.assertRaises(ValueError,verify.unpack,buf.getvalue())

    def test_boundary(self):
        spec=limits.spec()
        paths=set(spec['setup'])|{'readme.md'}
        limits.paths(paths,'setup')
        for path in ('core/src/main/java/cc/domain/deeper/Test.java','data/key','README.md'):
            self.assertRaises(ValueError,limits.paths,paths|{path},'setup')
        self.assertRaises(ValueError,limits.paths,paths-{'build.gradle'},'setup')
        self.assertRaises(ValueError,limits.source,'core/src/main/java/cc/domain/A.java','import cc.knowledge.Knowledge;')
        self.assertRaises(ValueError,limits.source,'fabric/src/main/resources/test.json','minecraft:stone')
        self.assertRaises(ValueError,limits.source,'core/src/main/java/A.java','System.out.println(rawChat);')

    def test_frozen_contracts(self):
        import subprocess
        import tempfile
        from unittest.mock import patch

        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            def git(*args):
                return subprocess.check_output(['git', *args], cwd=root, text=True).strip()
            git('init', '--quiet')
            def save(name):
                git('add', '.')
                git('-c', 'user.email=fixture@example.invalid', '-c', 'user.name=fixture',
                    '-c', 'commit.gpgsign=false', 'commit', '-qm', name)
                return git('rev-parse', 'HEAD')
            (root / 'base').write_text('setup')
            base = save('base')
            (root / 'api').write_text('declarations')
            save('api')
            (root / 'test').write_text('assertions')
            handoff = save('red')
            (root / 'product').write_text('implementation')
            save('product')
            paths = ['api', 'test']
            with patch.object(limits, 'HANDOFF', handoff):
                limits.frozen_contracts(root, 'HEAD', paths)
                with self.assertRaisesRegex(ValueError, 'ancestor'):
                    limits.frozen_contracts(root, base, paths)
                with self.assertRaisesRegex(ValueError, 'manifest'):
                    limits.frozen_contracts(root, 'HEAD', paths[:1])
                for path in paths:
                    target = root / path
                    before = target.read_bytes()
                    target.write_bytes(before + b' changed')
                    with self.assertRaisesRegex(ValueError, 'bytes changed'):
                        limits.frozen_contracts(root, 'HEAD', paths)
                    target.write_bytes(before)
                (root / 'test').write_text('weaker')
                save('edited assertion')
                with self.assertRaisesRegex(ValueError, 'committed contract changed'):
                    limits.frozen_contracts(root, 'HEAD', paths)

def example(rows):
    from e2e import draw,oracle
    planned={r['key']:r for r in draw.plan(17)}
    chains={}
    choices='work,organize,teach,address,identity,catalog,plan,history,share,strategy,freeText'
    methods=dict(Domain='scope',Understanding='interpret',Knowledge='lookup',Resolver='resolve',
                 Research='evaluate',Coordination='assign',Execution='execute')
    def add(key,mode,owners,operation,run,trace,form='COMMAND',cancel=False):
        sim=mode=='simulation'
        flag=str(sim).lower()
        events=[]
        def decision(component,point,options,value,reason):
            return ['Decision',component,point,options,value,reason,'1',flag]
        events.append(decision('Lifecycle','admission','accept,reject','accept','NONE'))
        events.append(decision('CognitiveCraft','operation',choices,operation,form))
        events.append(decision('Composition','modeGuard','PRODUCTION,SIMULATION',mode.upper(),'SERVER'))
        previous=None
        parent=trace
        for owner in owners:
            preview=(previous,owner) in [('Resolver','Research'),('Research','Execution'),
                                         ('Research','Coordination'),('Knowledge','Coordination')]
            span=secrets.token_hex(32)
            binding='SIMULATED' if sim else 'UNAVAILABLE'
            events.append(decision('Composition','binding','UNAVAILABLE,SIMULATED',binding,owner))
            events.append(['Span',span,parent,owner,'1',binding,methods[owner],'0','0.005',
                           'ready' if sim else 'halt',flag,str(preview).lower()])
            previous,parent=owner,span
        if cancel:events.append(decision('Lifecycle','cancel','cancel,keep','cancel','CANCELLED'))
        outcome='CANCELLED' if cancel else 'PREVIEW_COMPLETE' if sim else 'UNAVAILABLE'
        reason='CANCELLED' if cancel else 'NONE' if sim else 'UNSUPPORTED_RUNTIME'
        events.append(decision('Lifecycle','terminal','PREVIEW_COMPLETE,UNAVAILABLE,CANCELLED,INTERRUPTED,FAILED',outcome,reason))
        events.append(decision('CognitiveCraft','finish','closed,fenced','closed',outcome))
        restore=decision('Lifecycle','recover','restore,interrupt','restore',outcome)
        chains[key]=dict(run=run,trace=trace,events=events,restore=restore)
    for row in rows:
        add(row['key'],row['mode'],row['owners'],planned[row['key']]['operation'],row['run'],row['trace'])
    for mode in ('simulation','production'):
        add('chat/'+mode,mode,['Understanding'],'freeText',secrets.token_hex(32),secrets.token_hex(32),'CHAT')
    add('cancel/simulation','simulation',[],'strategy',secrets.token_hex(32),secrets.token_hex(32),cancel=True)
    cost=dict(ticks=3600,on_ns=100000000,off_ns=20000000)
    return dict(version=1,chains=chains,cost=cost,drops=0,coverage=oracle.audit(chains,rows,cost),
                case_us={r['key']:100 for r in rows})

def client_example(sha,name,run):
    def ids():
        return [secrets.token_hex(32),secrets.token_hex(32)]
    def mode(sim):
        def row(route):
            run,trace=ids()
            owners=route.split()
            return dict(run=run,trace=trace,owners=owners if sim else owners[:1],
                        result='done (simulated)' if sim else 'not available yet: '+owners[0])
        def inventory(stock):
            return dict(row('Domain Knowledge Resolver Coordination Execution'),
                        before=stock,after=stock,confirmed=0,receipts=0)
        return dict(prefilled=inventory(2),empty=inventory(0),
                    reconnect=dict(row('Understanding Domain Knowledge Resolver Research Coordination Execution'),
                        active_at_leave=True,old_replies=0,foreign_replies=0,foreign_suggestions=0,
                        foreign_denials=4,owner_suggestion=True,session_changed=True),
                    chat=dict(public=2,blank_rejected=1,blank_source='client',addressed=1,direct=1,
                        addressed_ids=ids(),direct_ids=ids()))
    return dict(version=1,sha=sha,suite=name,run=run,attempt=1,
                modes=dict(production=mode(False),simulation=mode(True)))

class Hub:
    """A fake GitHub API holding one complete candidate."""
    JAR='f'*64
    def __init__(self):
        from e2e import draw
        import uuid
        # Read the expected input independently of the verifier under test.
        settings=json.loads((verify.ROOT/'ci/requirements.json').read_text())
        self.branch=settings.get('candidate_route',{}).get('ref','claude/tender-johnson-cstoom')
        self.sha,self.main='c'*40,'a'*40
        spec=limits.spec()
        names=sorted(spec['setup']+spec['contracts']+spec['implementation']+['readme.md'])
        files={p:('100644','%040x'%i) for i,p in enumerate(names)}
        # Commits point at trees. Like GitHub, git/trees/<commit> answers with the commit's own SHA.
        self.commits={self.main:'1'*40,verify.HANDOFF:'2'*40,self.sha:'3'*40}
        self.trees={'1'*40:{p:files[p] for p in spec['setup']+['readme.md']},
                    '2'*40:{p:files[p] for p in spec['contracts']},'3'*40:dict(files)}
        self.ref,self.status='c'*40,'ahead'
        self.runs,self.jobs,self.artifacts,self.zips,self.deleted={},{},{},{},{}
        self.loose,self.truncated,self.stuck,self.skew,self.echo=set(),False,False,{},None
        suites=json.loads((pathlib.Path(verify.ROOT)/'ci/suites.json').read_text())['suites']
        for i,(name,jobs) in enumerate(sorted(suites.items())):
            run=100+i
            # Another branch's run, which the listing filters must keep out.
            self.runs[name]=[dict(self.run(run-50,name),head_sha='b'*40,head_branch='main'),self.run(run,name)]
            self.jobs[run]=[dict(id=run*10+j,name=n,conclusion='success',head_sha=self.sha,run_id=run,
                                 started_at='2026-12-18T00:00:00Z',completed_at='2026-12-18T00:01:00Z')
                            for j,n in enumerate(jobs)]
            if name in verify.EVIDENCE:
                content={'jar.sha256':(self.JAR+'  fabric/build/libs/cognitivecraft.jar\n').encode()}
                if name in ('fast','native'):
                    from ci import measure
                    tests={k:['passed',1200] for k in measure.expected(name)}
                    samples={} if name=='fast' else {'simulation':[300]*600,'production':[202]*600}
                    content['tests.json']=json.dumps(dict(sha=self.sha,run=run,attempt=1,suite=name,
                                                          tests=tests,samples=samples)).encode()
                else:
                    rows=[dict(key=r['key'],run=secrets.token_hex(32),trace=secrets.token_hex(32),owners=r['owners'],
                               mode=r['mode'],result=r['result'],source='client') for r in sorted(draw.plan(17),key=lambda item:item['mode'])]
                    content['controls.json']=verify.canonical(client_example(self.sha,name,run))
                    content['observations.json']=json.dumps(rows).encode()
                    content['telemetry.json']=json.dumps(example(rows)).encode()
                self.pack(run,content)
    def run(self,run,name,conclusion='success'):
        return dict(id=run,head_sha=self.sha,head_branch=self.branch,path='.github/workflows/%s.yml'%name,
                    event='push' if name=='fast' else 'workflow_dispatch',repository={'id':verify.REPO},
                    head_repository={'id':verify.REPO},status='completed',conclusion=conclusion,run_attempt=1)
    def pack(self,run,content):
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w') as z:
            for name,raw in content.items():z.writestr(name,raw)
        self.zips[5000+run]=buf.getvalue()
        self.artifacts[run]=[dict(id=5000+run,name='evidence-1',expired=False,size_in_bytes=len(buf.getvalue()),
                                  workflow_run=dict(id=run,head_sha=self.sha,repository_id=verify.REPO,
                                                    head_repository_id=verify.REPO))]
    def rows(self,name):
        return json.loads(verify.entries(self.zips[5000+self.mine(name)[0]['id']],verify.EVIDENCE[name])['observations.json'])
    def mine(self,name):
        return [r for r in self.runs[name] if r['head_branch']==self.branch]
    def get(self,path):
        if path=='git/ref/heads/'+self.branch:return {'object':{'sha':self.ref}}
        if path.startswith('compare/'):return {'status':self.status}
        if path.startswith('git/commits/'):return {'tree':{'sha':self.commits[path.split('/')[2]]}}
        if path.startswith('git/trees/'):
            sha=path.split('/')[2].split('?')[0]
            entries=self.trees[self.commits.get(sha,sha)]
            return {'sha':self.echo or sha,'truncated':self.truncated,
                    'tree':[dict(path=p,mode=m,sha=s,type='blob') for p,(m,s) in entries.items()]}
        parts=path.split('?')[0].split('/')
        if parts[:2]==['actions','workflows']:
            query={k:v[0] for k,v in urllib.parse.parse_qs(path.partition('?')[2]).items()}
            numbered=[dict(r,run_number=n+1) for n,r in enumerate(sorted(self.runs[parts[2][:-4]],key=lambda r:r['id']))]
            runs=[r for r in numbered if r['run_number'] not in self.deleted.get(parts[2][:-4],())
                  and (parts[2][:-4] in self.loose or r['head_branch']==query.get('branch',r['head_branch'])
                       and r['head_sha']==query.get('head_sha',r['head_sha']))]
            size,page=int(query.get('per_page',30)),int(query.get('page',1))
            if page>60:raise AssertionError('unbounded paging')
            if self.stuck:return {'total_count':10**6,'workflow_runs':runs}
            count=len(runs)+(self.skew.get('runs',0) if 'branch' in query else 0)
            return {'total_count':count,'workflow_runs':runs[(page-1)*size:page*size]}
        if parts[-1]=='jobs':
            items=self.jobs[int(parts[2])]
            return {'total_count':len(items)+self.skew.get('jobs',0),'jobs':items}
        if parts[-1]=='artifacts':
            items=self.artifacts.get(int(parts[2]),[])
            return {'total_count':len(items)+self.skew.get('artifacts',0),'artifacts':items}
        raise AssertionError(path)
    def download(self,artifact):
        return self.zips[artifact]
    def verify(self):
        from unittest.mock import patch
        with patch.object(verify,'get',self.get),patch.object(verify,'download',self.download):
            return verify.candidate(self.sha,self.main)

class Verdict(unittest.TestCase):
    def test_client_controls(self):
        hub=Hub()
        qualified=hub.verify()['suites']
        for name in ('e2e','gameplay'):
            self.assertEqual(qualified[name]['controls']['modes']['simulation']['prefilled']['before'],2)
            self.assertEqual(qualified[name]['controls']['modes']['production']['reconnect']['foreign_denials'],4)
        run=hub.mine('gameplay')[0]['id']
        files=verify.entries(hub.zips[5000+run],verify.EVIDENCE['gameplay'])
        original=verify.parse(files['controls.json'])
        other=qualified['e2e']['controls']['modes']['production']
        for label,fault in dict(
            missing=lambda c,m:m.pop('empty'),
            credited=lambda c,m:m['prefilled'].update(confirmed=1),
            receipt=lambda c,m:m['empty'].update(receipts=1),
            moved=lambda c,m:m['empty'].update(after=2),
            swapped=lambda c,m:m['prefilled'].update(before=0,after=0),
            same_session=lambda c,m:m['reconnect'].update(session_changed=False),
            not_held=lambda c,m:m['reconnect'].update(active_at_leave=False),
            obsolete=lambda c,m:m['reconnect'].update(old_replies=1),
            foreign=lambda c,m:m['reconnect'].update(foreign_replies=1),
            suggestions=lambda c,m:m['reconnect'].update(foreign_suggestions=1),
            missing_denial=lambda c,m:m['reconnect'].update(foreign_denials=3),
            no_positive=lambda c,m:m['reconnect'].update(owner_suggestion=False),
            wrong_type=lambda c,m:m['reconnect'].update(owner_suggestion=1),
            wrong_route=lambda c,m:m['empty'].update(owners=['Execution']),
            replay=lambda c,m:m['prefilled'].update(run=other['prefilled']['run']),
            reused=lambda c,m:m['empty'].update(trace=m['reconnect']['run']),
            matrix=lambda c,m:m['prefilled'].update(trace=hub.rows('gameplay')[0]['trace']),
            raw=lambda c,m:m['empty'].update(text='canary'),
            chat=lambda c,m:m['chat'].update(public=1),
            direct=lambda c,m:m['chat'].update(direct_ids=m['chat']['addressed_ids']),
            blank=lambda c,m:m['chat'].update(blank_rejected=0),
            source=lambda c,m:m['chat'].update(blank_source='envelope'),
            suite=lambda c,m:c.update(suite='e2e'),
            other_run=lambda c,m:c.update(run=run+1),
            same_tree=lambda c,m:c.update(sha='1'*40),
            retry=lambda c,m:c.update(attempt=2),
            mode=lambda c,m:c['modes'].pop('production')
        ).items():
            with self.subTest(label):
                bad=copy.deepcopy(original)
                fault(bad,bad['modes']['simulation'])
                files['controls.json']=verify.canonical(bad)
                hub.pack(run,files)
                self.assertRaises(ValueError,hub.verify)
        del files['controls.json']
        hub.pack(run,files)
        self.assertRaises(ValueError,hub.verify)

    def test_strategy_links(self):
        hub=Hub()
        rows=hub.rows('e2e')
        report=example(rows)
        key=next(r['key'] for r in rows if len(r['owners'])==7)
        def spans(data):
            return [e for e in data['chains'][key]['events'] if e[0]=='Span']
        self.assertEqual([e[6] for e in spans(report)],
                         ['interpret','scope','lookup','resolve','evaluate','assign','execute'])
        verify.telemetry(report,rows)
        for stage,index,wrong in [(4,6,'research'),(5,6,'coordinate'),(5,2,spans(report)[3][1])]:
            with self.subTest(stage=stage,field=index):
                bad=copy.deepcopy(report)
                spans(bad)[stage][index]=wrong
                self.assertRaises(ValueError,verify.telemetry,bad,rows)

    def test_client_order(self):
        hub=Hub()
        rows=hub.rows('e2e')
        self.assertEqual(len(verify.observations(rows)),108)
        rows[0],rows[1]=rows[1],rows[0]
        self.assertRaises(ValueError,verify.observations,rows)

    def test_complete(self):
        hub=Hub()
        content=hub.verify()
        self.assertEqual((content['commit'],content['jar'],content['ref']),(hub.sha,Hub.JAR,hub.branch))
        self.assertEqual(content['tree'],hub.commits[hub.sha])
        self.assertEqual(sorted(content['suites']),['e2e','fast','gameplay','native'])
        self.assertEqual(len(content['suites']['e2e']['cases']),108)
        self.assertEqual(content,hub.verify())
    def test_required_reports(self):
        h=Hub()
        suites=h.verify()['suites']
        self.assertEqual(len(suites['native']['tests']),8)
        self.assertEqual(suites['native']['ticks']['simulation']['p99'],300)
        self.assertIn('cc.RecoveryTest.CT06Files(Path)',suites['fast']['tests'])
        self.assertIn('test_controls.Verdict.test_required_reports',suites['fast']['tests'])
        self.assertIn('test_harness.Observations.test_chat',suites['fast']['tests'])
        from ci import measure
        tag='<testcase name="method" classname="a" time="0.002">{}</testcase>'
        for child in ('<skipped/>','<failure/>','<error/>','<system-out>unsafe</system-out>'):
            data=io.StringIO('<testsuite>'+tag.format(child)+'</testsuite>')
            self.assertRaises(ValueError,measure.xml_result,{},data)
        data=io.StringIO('<testsuite>'+tag.format('')*2+'</testsuite>')
        self.assertRaises(ValueError,measure.xml_result,{},data)

        cases=['<testcase classname="minecraft:empty" name="minecraft:always_pass" time="0.0"/>']
        cases.extend(f'<testcase classname="fabric-gametest-api-v1:empty" name="cc_tests:shell_game_tests_{name}" time="0.013"/>'
                     for name in ('refused','registered'))
        def parse(rows):
            data=io.StringIO('<testsuite><testsuite>'+''.join(rows)+'</testsuite></testsuite>')
            tests={}
            measure.xml_result(tests,data,'simulation')
            return tests
        self.assertEqual(parse(cases)['simulation.registered'],['passed',13000])
        for bad in [cases[1:],cases+[cases[0]],cases[:-1]+[cases[-1].replace('registered','unknown')],
                    [c.replace('minecraft:empty','other') for c in cases],
                    [c.replace('0.013','NaN') for c in cases]]:
            self.assertRaises(ValueError,parse,bad)

    def test_test_evidence_rejections(self):
        def changed(name,edit):
            hub=Hub()
            run=hub.mine(name)[0]['id']
            files=verify.entries(hub.zips[5000+run],verify.EVIDENCE[name])
            data=json.loads(files['tests.json'])
            edit(data)
            files['tests.json']=json.dumps(data).encode()
            hub.pack(run,files)
            return hub
        def sample(n):
            return [100000000]*200+[n]*400
        for name in ('native','fast'):
            for edit in [lambda d:d.update(attempt=True), lambda d:d.update(sha='b'*40),
                         lambda d:d.update(run=0),lambda d:d.update(suite='other'),
                         lambda d:d.update(free_text='canary'),lambda d:d['tests'].popitem(),
                         lambda d:d['tests'].update(extra=['passed',1]),
                         lambda d:next(iter(d['tests'].values())).__setitem__(0,'skipped'),
                         lambda d:next(iter(d['tests'].values())).__setitem__(1,-1),
                         lambda d:next(iter(d['tests'].values())).__setitem__(1,True)]:
                self.assertRaises(ValueError,changed(name,edit).verify)
        for ticks in [sample(0),sample(-1),sample(True),sample(100.1),sample(1)[1:],sample(1)+[2],
                      sample(2000000),sample(1)[:-5]+[10000000]*5]:
            self.assertRaises(ValueError,changed('native',lambda d:d['samples'].update(production=ticks)).verify)
        self.assertRaises(ValueError,changed('native',lambda d:d['samples'].pop('production')).verify)
        self.assertRaises(ValueError,changed('native',lambda d:d['samples'].update(production=d['samples']['simulation'])).verify)
        self.assertRaises(ValueError,changed('fast',lambda d:d.update(samples={'production':[1]})).verify)
        ok=changed('native',lambda d:d['samples'].update(production=sample(1999999))).verify()
        self.assertEqual(ok['suites']['native']['ticks']['production']['mean'],1999999)

    def test_paging(self):
        def crowd(h):
            h.runs['fast'].extend(dict(h.run(1000+i,'fast'),head_sha='b'*40,head_branch='main') for i in range(150))
            return h
        self.assertEqual(crowd(Hub()).verify()['suites']['fast']['run'],101)
        hub=crowd(Hub());hub.deleted.update(fast={140})
        self.assertRaises(ValueError,hub.verify)
    def test_pending(self):
        for change in [lambda h:h.runs['e2e'].clear(),
                       lambda h:h.mine('e2e')[0].update(status='in_progress'),
                       lambda h:h.runs['e2e'].append(dict(h.run(999,'e2e'),status='queued',conclusion=None))]:
            hub=Hub();change(hub)
            self.assertIsNone(hub.verify())
    def test_retry(self):
        for conclusion in ['failure','cancelled','timed_out']:
            hub=Hub();hub.runs['e2e'].insert(0,hub.run(90,'e2e',conclusion))
            self.assertEqual(hub.verify()['suites']['e2e']['failures'],[90])
    def test_rejections(self):
        def tree(h,path,value):h.trees[h.commits[h.sha]][path]=value
        spec=limits.spec()
        def rows(h,name,edit):
            data=h.rows(name)
            telemetry=json.dumps(example(data)).encode()
            edit(data)
            h.pack(h.mine(name)[0]['id'],{'jar.sha256':(Hub.JAR+'  fabric/build/libs/cognitivecraft.jar\n').encode(),
                                         'observations.json':json.dumps(data).encode(),'telemetry.json':telemetry,
                                         'controls.json':verify.canonical(client_example(h.sha,name,h.mine(name)[0]['id']))})
        def change_jar(h, value):
            run=h.mine('native')[0]['id']
            files=verify.entries(h.zips[5000+run],verify.EVIDENCE['native'])
            h.pack(run,dict(files,**{'jar.sha256':value.encode()}))
        def replay(h):
            h.zips[5000+h.mine('gameplay')[0]['id']]=h.zips[5000+h.mine('e2e')[0]['id']]
        def duplicate(d):
            d[-1]=dict(d[0],run=d[-1]['run'],trace=d[-1]['trace'])
        def share(h):
            first={r['key']:r['run'] for r in h.rows('e2e')}
            rows(h,'gameplay',lambda d:[r.update(run=first[r['key']]) for r in d])
        mutations=dict(
            stale_head=lambda h:setattr(h,'ref','d'*40),
            handoff_not_ancestor=lambda h:setattr(h,'status','diverged'),
            added_input=lambda h:tree(h,'ci/extra.py',('100644','e'*40)),
            missing_input=lambda h:h.trees[h.commits[h.sha]].pop(spec['implementation'][0]),
            setup_drift=lambda h:tree(h,'e2e/run.py',('100644','e'*40)),
            contract_drift=lambda h:tree(h,spec['contracts'][0],('100644','e'*40)),
            symlink=lambda h:tree(h,spec['implementation'][0],('120000',h.trees[h.commits[h.sha]][spec['implementation'][0]][1])),
            truncated_tree=lambda h:setattr(h,'truncated',True),
            other_tree=lambda h:setattr(h,'echo','4'*40),
            fork=lambda h:h.mine('e2e')[0]['head_repository'].update(id=2),
            other_repository=lambda h:h.mine('e2e')[0]['repository'].update(id=2),
            unfiltered=lambda h:h.loose.add('e2e'),
            unfiltered_sha=lambda h:(h.loose.add('e2e'),h.runs['e2e'][0].update(head_branch=h.branch)),
            unfiltered_branch=lambda h:(h.loose.add('e2e'),h.runs['e2e'][0].update(head_sha=h.sha)),
            unbounded_paging=lambda h:setattr(h,'stuck',True),
            runs_count=lambda h:h.skew.update(runs=1),
            jobs_count=lambda h:h.skew.update(jobs=1),
            artifacts_count=lambda h:h.skew.update(artifacts=1),
            deleted_run=lambda h:h.deleted.update(e2e={1}),
            deleted_failure=lambda h:(h.runs['native'].append(h.run(90,'native','failure')),h.deleted.update(native={2})),
            other_workflow=lambda h:h.mine('fast')[0].update(path='.github/workflows/other.yml'),
            other_trigger=lambda h:h.mine('e2e')[0].update(event='pull_request_target'),
            failed=lambda h:h.mine('gameplay')[0].update(conclusion='failure'),
            rerun=lambda h:h.mine('native')[0].update(run_attempt=2),
            earlier_rerun=lambda h:h.runs['native'].insert(0,dict(h.run(90,'native','failure'),run_attempt=2)),
            cancelled=lambda h:h.mine('gameplay')[0].update(conclusion='cancelled'),
            hidden_failure=lambda h:h.runs['e2e'].extend([h.run(90,'e2e','cancelled'),h.run(91,'e2e','failure')]),
            second_retry=lambda h:h.runs['e2e'].extend([h.run(90,'e2e','failure'),h.run(91,'e2e','timed_out')]),
            later_failure=lambda h:h.runs['fast'].append(h.run(999,'fast','failure')),
            failed_job=lambda h:h.jobs[h.mine('fast')[0]['id']][0].update(conclusion='skipped'),
            job_sha=lambda h:h.jobs[h.mine('fast')[0]['id']][1].update(head_sha='d'*40),
            job_run=lambda h:h.jobs[h.mine('fast')[0]['id']][0].update(run_id=1),
            missing_job=lambda h:h.jobs[h.mine('fast')[0]['id']].pop(),
            renamed_job=lambda h:h.jobs[h.mine('native')[0]['id']][0].update(name='other'),
            no_artifact=lambda h:h.artifacts.pop(h.mine('native')[0]['id']),
            two_artifacts=lambda h:h.artifacts[h.mine('e2e')[0]['id']].append(dict(h.artifacts[h.mine('e2e')[0]['id']][0])),
            artifact_name=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0].update(name='evidence-2'),
            artifact_expired=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0].update(expired=True),
            artifact_size=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0].update(size_in_bytes=verify.LIMIT+1),
            artifact_origin=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0]['workflow_run'].update(id=1),
            artifact_origin_sha=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0]['workflow_run'].update(head_sha='d'*40),
            artifact_origin_repository=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0]['workflow_run'].update(repository_id=2),
            artifact_origin_fork=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0]['workflow_run'].update(head_repository_id=2),
            artifact_digest=lambda h:h.artifacts[h.mine('e2e')[0]['id']][0].update(digest='sha256:'+'0'*64),
            extra_entry=lambda h:h.pack(h.mine('native')[0]['id'],{'jar.sha256':b'x','other':b'y'}),
            jar_format=lambda h:change_jar(h,Hub.JAR+' cognitivecraft.jar\n'),
            jar_mismatch=lambda h:change_jar(h,'e'*64+'  fabric/build/libs/cognitivecraft.jar\n'),
            replayed_evidence=replay,
            shared_runs=share,
            missing_member=lambda h:rows(h,'e2e',lambda d:d.pop()),
            missing_member_both=lambda h:[rows(h,name,lambda d:d.pop()) for name in ('e2e','gameplay')],
            duplicate_member=lambda h:rows(h,'e2e',duplicate),
            duplicate_member_both=lambda h:[rows(h,name,duplicate) for name in ('e2e','gameplay')],
            unknown_member=lambda h:rows(h,'e2e',lambda d:d[0].update(key='unknown')),
            list_member=lambda h:rows(h,'e2e',lambda d:d.__setitem__(0,sorted(verify.FIELDS))),
            numeric_run=lambda h:rows(h,'e2e',lambda d:d[0].update(run=1)),
            undeclared_field=lambda h:rows(h,'e2e',lambda d:d[0].update(note='x')),
            wrong_owners=lambda h:rows(h,'e2e',lambda d:d[0].update(owners=d[0]['owners'][:-1] or ['Research'])),
            wrong_mode=lambda h:rows(h,'gameplay',lambda d:d[0].update(mode='simulation' if d[0]['mode']=='production' else 'production')),
            fabricated_success=lambda h:rows(h,'e2e',lambda d:d[0].update(result='done')),
            duplicate_run=lambda h:rows(h,'e2e',lambda d:d[1].update(run=d[0]['run'])),
            loose_uuid=lambda h:rows(h,'e2e',lambda d:d[0].update(trace=d[0]['trace'].upper())),
            server_source=lambda h:rows(h,'e2e',lambda d:d[0].update(source='server')),
        )
        for label,change in mutations.items():
            with self.subTest(label):
                hub=Hub();change(hub)
                self.assertRaises(ValueError,hub.verify)
    def test_telemetry(self):
        hub=Hub()
        rows=hub.rows('e2e')
        report=example(rows)
        coverage=report['coverage']
        self.assertEqual(len(coverage['counts']),8)
        self.assertEqual(len(coverage['unexercised']),38)
        self.assertIn('Research.admission',coverage['unexercised'])
        self.assertIn('Lifecycle.admission',coverage['counts'])
        self.assertEqual(len(coverage['preview']),4)
        self.assertEqual(len(report['chains']),111)
        sample=next(r['key'] for r in rows if r['mode']=='simulation' and len(r['owners'])>2)
        def setfield(i,j,value):
            return lambda t,c:c['events'][i].__setitem__(j,value)
        for name,fault in dict(
            hidden=lambda t,c:t.update(note='chat'),
            drop=lambda t,c:t.update(drops=1),
            bad_version=lambda t,c:t.update(version=True),
            duplicate_run=lambda t,c:c.update(run=t['chains']['chat/simulation']['run']),
            trace=lambda t,c:c.update(trace='a'*64),
            no_recovery=lambda t,c:c.pop('restore'),
            replay=lambda t,c:c['events'].append(c['events'][0]),
            hidden_stage=lambda t,c:c.update(extra='anything'),
            skipped_chat=lambda t,c:t['chains'].pop('chat/production'),
            skipped_cancel=lambda t,c:t['chains']['cancel/simulation']['events'].pop(-3),
            cost=lambda t,c:t['cost'].update(on_ns=3620000000),
            tiny=lambda t,c:t['cost'].update(ticks=1),
            no_coverage=lambda t,c:t['coverage']['unexercised'].pop(),
            counts=lambda t,c:t['coverage']['counts'].update(forged=1),
            timing=setfield(4,8,'NaN'),bad_link=setfield(6,2,'b'*64),
            repeated_span=lambda t,c:c['events'][6].__setitem__(1,c['events'][4][1]),
            raw_id=setfield(4,1,'00000000-0000-0000-0000-000000000001'),
            free_text=setfield(1,5,'unexpected text'),wrong_guard=setfield(2,5,'DRIVER'),
            choices=setfield(1,3,'work'),wrong_mode=setfield(4,10,'false'),
            missing_time=lambda t,c:t['case_us'].pop(sample),
            invalid_time=lambda t,c:t['case_us'].update({sample:False}),
            uncovered_time=lambda t,c:t['case_us'].update(extra=123),
            missing_method=setfield(4,6,'none'),wrong_preview=setfield(4,11,'true'),
            hidden_option=setfield(1,4,'unknown'),unversioned=setfield(1,6,'0'),
            stale_terminal=setfield(-2,4,'REAL_COMPLETE')).items():
            with self.subTest(name):
                changed=copy.deepcopy(report)
                fault(changed,changed['chains'][sample])
                self.assertRaises(ValueError,verify.telemetry,changed,rows)
        run=hub.mine('e2e')[0]['id']
        archived=verify.entries(hub.zips[5000+run],verify.EVIDENCE['e2e'])
        archived['telemetry.json']=b'{}'
        hub.pack(run,archived)
        self.assertRaises(ValueError,hub.verify)
        del archived['telemetry.json']
        hub.pack(run,archived)
        self.assertRaises(ValueError,hub.verify)

    def test_replayed_control(self):
        for key in ('chat/simulation','cancel/simulation'):
            with self.subTest(key):
                hub=Hub()
                def evidence(name):
                    run=hub.mine(name)[0]['id']
                    files=verify.entries(hub.zips[5000+run],verify.EVIDENCE[name])
                    return run,files,json.loads(files['telemetry.json'])
                run,files,game=evidence('gameplay')
                game['chains'][key]=evidence('e2e')[2]['chains'][key]
                files['telemetry.json']=json.dumps(game).encode()
                hub.pack(run,files)
                self.assertRaises(ValueError,hub.verify)

    def test_seed(self):
        from unittest.mock import patch
        real=verify.json_file
        def json_file(path):
            data=real(path)
            return dict(data,seed=[18]) if path=='ci/suites.json' else data
        with patch.object(verify,'json_file',json_file):
            self.assertRaises(ValueError,Hub().verify)
    def test_signature(self):
        import base64,subprocess,tempfile
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as folder:
            def key(name):
                path=pathlib.Path(folder,name)
                subprocess.run(['openssl','genpkey','-algorithm','ed25519','-out',str(path)],check=True,capture_output=True)
                public=subprocess.run(['openssl','pkey','-in',str(path),'-pubout','-outform','DER'],check=True,capture_output=True).stdout
                return path.read_bytes(),public
            mine,pin=key('mine.pem')
            other,foreign=key('other.pem')
        content=dict(version=verify.VERSION,commit='c'*40)
        sealed,signature=verify.seal(content,mine,pin)
        self.assertEqual(sealed['key'],verify.hashlib.sha256(pin).hexdigest())
        verify.check(sealed,signature,pin)
        self.assertRaises(ValueError,verify.check,dict(sealed,commit='d'*40),signature,pin)
        self.assertRaises(ValueError,verify.check,sealed,signature,foreign)
        self.assertRaises(ValueError,verify.check,sealed,bytes(64),pin)
        self.assertRaises(ValueError,verify.seal,content,other,pin)
        replayed,_=verify.seal(dict(content,commit='e'*40),mine,pin)
        self.assertRaises(ValueError,verify.check,replayed,signature,pin)
        for value,expected in [(None,None),(base64.b64encode(pin).decode(),pin)]:
            with patch.object(verify,'json_file',lambda path:{} if value is None else {'verdict':value}):
                self.assertEqual(verify.pinned(),expected)
        for bad in [base64.b64encode(pin[:-1]).decode(),'not base64',base64.b64encode(b'\0'*44).decode()]:
            with patch.object(verify,'json_file',lambda path:{'verdict':bad}):
                self.assertRaises(ValueError,verify.pinned)
    def test_event(self):
        from unittest.mock import patch
        hub=Hub()
        foreign='setup/x' if hub.branch!='setup/x' else 'setup/y'
        run=dict(id=100,head_sha=hub.sha,event='push',workflow_id=7,run_attempt=1,path='.github/workflows/e2e.yml',
                 conclusion='success',status='completed',head_branch=foreign,repository={'id':verify.REPO},
                 head_repository={'id':verify.REPO})
        event={'repository':{'id':verify.REPO},'workflow_run':run}
        api,listing={},{}
        def get(path):
            if path=='actions/runs/100':return dict(run,**api)
            if path=='git/ref/heads/main':return {'object':{'sha':hub.main}}
            if path=='actions/runs/100/attempts/1/jobs':
                jobs=[dict(name='matrix',conclusion='success',head_sha=run['head_sha'])]
                return dict({'total_count':len(jobs),'jobs':jobs},**listing)
            return hub.get(path)
        with patch.object(verify,'get',get),patch.object(verify,'download',hub.download):
            self.assertEqual(verify.inspect(event,hub.main),('bootstrap',None))
            run['head_branch']=hub.branch
            state,content=verify.inspect(event,hub.main)
            self.assertEqual((state,content['commit']),('ready',hub.sha))
            for change in [{'conclusion':'failure'},{'status':'in_progress'},{'event':'pull_request'},{'head_repository':{'id':2}},
                           {'repository':{'id':2}},{'head_sha':'x'*40},{'path':'.github/workflows/e2e.yaml'}]:
                with self.subTest(change):
                    original=dict(run);run.update(change)
                    self.assertRaises(ValueError,verify.inspect,event,hub.main)
                    run.clear();run.update(original)
            with self.subTest('event repository'):
                event['repository']={'id':2}
                self.assertRaises(ValueError,verify.inspect,event,hub.main)
                event['repository']={'id':verify.REPO}
            for change in [{'head_sha':'d'*40},{'event':'workflow_dispatch'},{'workflow_id':8},{'run_attempt':2},
                           {'path':'.github/workflows/fast.yml'},{'conclusion':'failure'},{'head_branch':foreign}]:
                with self.subTest(api=change):
                    api.update(change)
                    self.assertRaises(ValueError,verify.inspect,event,hub.main)
                    api.clear()
            run['head_branch']=foreign
            jobs=lambda **job:[dict(dict(name='matrix',conclusion='success',head_sha=hub.sha),**job)]
            for change in [{'total_count':2},{'jobs':jobs(name='other')},{'jobs':jobs()*2},
                           {'jobs':jobs(conclusion='skipped')},{'jobs':jobs(head_sha='d'*40)}]:
                with self.subTest(jobs=change):
                    listing.update(change)
                    self.assertRaises(ValueError,verify.inspect,event,hub.main)
                    listing.clear()
            with self.subTest('sha format'):
                original=dict(run);run.update(head_sha='C'*40)
                self.assertRaises(ValueError,verify.inspect,event,hub.main)
                run.clear();run.update(original)
            self.assertEqual(verify.inspect(event,hub.main),('bootstrap',None))
            run['head_branch']=hub.branch
            hub.runs['e2e'].clear()
            self.assertEqual(verify.inspect(event,hub.main),('pending',None))
            self.assertRaises(ValueError,verify.inspect,event,'b'*40)
    def test_entries(self):
        import stat as modes
        from unittest.mock import patch
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w') as z:
            link=zipfile.ZipInfo('jar.sha256');link.external_attr=(modes.S_IFLNK|0o777)<<16
            z.writestr(link,'/etc/passwd')
        self.assertRaises(ValueError,verify.entries,buf.getvalue(),['jar.sha256'])
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w') as z:z.writestr('jar.sha256','x'*64)
        verify.entries(buf.getvalue(),['jar.sha256'])
        with patch.object(verify,'LIMIT',16):
            self.assertRaises(ValueError,verify.entries,buf.getvalue(),['jar.sha256'])
        buf=io.BytesIO()
        # The archive fits, but its entry inflates past the limit.
        with zipfile.ZipFile(buf,'w',zipfile.ZIP_DEFLATED) as z:z.writestr('jar.sha256','x'*4096)
        with patch.object(verify,'LIMIT',1024):
            self.assertRaises(ValueError,verify.entries,buf.getvalue(),['jar.sha256'])
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,'w') as z:z.writestr('jar.sha256','x')
        # Each entry fits, but the archive does not.
        with patch.object(verify,'LIMIT',len(buf.getvalue())-1):
            self.assertRaises(ValueError,verify.entries,buf.getvalue(),['jar.sha256'])
        self.assertRaises(ValueError,verify.parse,b'{"a":NaN}')
        self.assertRaises(ValueError,verify.parse,b'\xff')

class Fetch(unittest.TestCase):
    """HTTP handling, with the network replaced by recorders."""
    def network(self,answer):
        import http.client,urllib.error
        from unittest.mock import patch
        sent,opened=[],[]
        class Opener:
            def __init__(self,handlers):self.direct=verify.Direct in handlers
            def open(self,request,timeout):
                sent.append(request)
                code,location,body=answer(request.full_url)
                if 300<=code<400 and self.direct:
                    headers=http.client.HTTPMessage();headers['Location']=location
                    raise urllib.error.HTTPError(request.full_url,code,'Redirect',headers,None)
                if 300<=code<400:
                    # urllib's default handler follows with every header, the token included.
                    return self.open(urllib.request.Request(location,headers=dict(request.header_items())),timeout)
                return io.BytesIO(body)
        def urlopen(target,timeout):
            opened.append(target)
            return io.BytesIO(answer(target if isinstance(target,str) else target.full_url)[2])
        patches=[patch.object(verify.urllib.request,'build_opener',lambda *handlers:Opener(handlers)),
                 patch.object(verify.urllib.request,'urlopen',urlopen),patch.dict('os.environ',GH_TOKEN='secret')]
        for p in patches:p.start();self.addCleanup(p.stop)
        return sent,opened
    def test_get_refuses_redirects(self):
        sent,opened=self.network(lambda url:(302,'https://elsewhere.example/x',b'{}'))
        self.assertRaises(Exception,verify.get,'actions/runs/1')
        self.assertEqual(opened,[])
        self.assertEqual([r.full_url for r in sent],[verify.API+'actions/runs/1'])
        self.assertEqual(sent[0].get_header('Authorization'),'Bearer secret')
    def test_get_limits_size(self):
        from unittest.mock import patch
        # A truncated read of this body is still valid JSON, so only the size guard refuses it.
        self.network(lambda url:(200,None,b'1'*64))
        with patch.object(verify,'LIMIT',16):self.assertRaises(ValueError,verify.get,'actions/runs/1')
    def test_download_drops_token(self):
        sent,opened=self.network(lambda url:(302,'https://objects.example/zip',b'zip') if 'api.github.com' in url else (200,None,b'zip'))
        self.assertEqual(verify.download(7),b'zip')
        self.assertEqual(sent[0].full_url,verify.API+'actions/artifacts/7/zip')
        self.assertEqual(opened,['https://objects.example/zip'])
        self.assertEqual(len(sent),1)
    def test_download_rejections(self):
        from unittest.mock import patch
        for label,answer in [('plain http',lambda url:(302,'http://objects.example/zip',b'zip')),
                             ('no redirect',lambda url:(200,None,b'zip')),
                             ('other redirect',lambda url:(301,'https://objects.example/zip',b'zip'))]:
            with self.subTest(label):
                self.network(answer)
                self.assertRaises(ValueError,verify.download,7)
        self.network(lambda url:(302,'https://objects.example/zip',b'z'*32) if 'api.github.com' in url else (200,None,b'z'*32))
        with patch.object(verify,'LIMIT',16):self.assertRaises(ValueError,verify.download,7)

class Jobs(unittest.TestCase):
    """The keyless verify job hands canonical content to the signing job, which holds the key."""
    def setUp(self):
        import contextlib,shutil,subprocess,tempfile
        from unittest.mock import patch
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.folder=pathlib.Path(tempfile.mkdtemp());self.addCleanup(shutil.rmtree,self.folder)
        key=self.folder/'key.pem'
        subprocess.run(['openssl','genpkey','-algorithm','ed25519','-out',str(key)],check=True,capture_output=True)
        self.key=key.read_bytes()
        self.pin=subprocess.run(['openssl','pkey','-in',str(key),'-pubout','-outform','DER'],check=True,capture_output=True).stdout
        self.hub=hub=Hub()
        self.run=dict(id=100,head_sha=hub.sha,event='workflow_dispatch',workflow_id=7,run_attempt=1,path='.github/workflows/e2e.yml',
                      conclusion='success',status='completed',head_branch=hub.branch,repository={'id':verify.REPO},
                      head_repository={'id':verify.REPO})
        (self.folder/'event.json').write_text(json.dumps({'repository':{'id':verify.REPO},'workflow_run':self.run}))
        self.main_sha=hub.main
        def get(path):
            if path=='actions/runs/100':return dict(self.run)
            if path=='git/ref/heads/main':return {'object':{'sha':self.main_sha}}
            return hub.get(path)
        self.get=get
        for p in [patch.object(verify,'get',lambda path:self.get(path)),patch.object(verify,'download',hub.download),
                  patch.object(verify,'pinned',lambda:self.pin)]:
            p.start();self.addCleanup(p.stop)
        self.env=dict(GITHUB_EVENT_NAME='workflow_run',GITHUB_REF='refs/heads/main',GITHUB_REPOSITORY_ID=str(verify.REPO),
                      GITHUB_SHA=hub.main,GITHUB_WORKFLOW_SHA=hub.main,GITHUB_EVENT_PATH=str(self.folder/'event.json'),
                      GITHUB_RUN_ID='900',GITHUB_RUN_ATTEMPT='1',
                      GITHUB_OUTPUT=str(self.folder/'output'),RUNNER_TEMP=str(self.folder))
    def outputs(self):
        lines=(self.folder/'output').read_text().splitlines()
        return dict(line.split('=',1) for line in lines)
    def content(self):
        verify.main([],self.env)
        return self.outputs()['content']
    def test_guards(self):
        for change in [dict(GITHUB_EVENT_NAME='push'),dict(GITHUB_REF='refs/heads/other'),dict(GITHUB_REPOSITORY_ID='2'),
                       dict(GITHUB_WORKFLOW_SHA='b'*40)]:
            with self.subTest(change):
                self.assertRaises(ValueError,verify.main,[],dict(self.env,**change))
        self.assertRaises(ValueError,verify.main,['--other'],self.env)
    def test_ready(self):
        import base64
        content=verify.parse(base64.b64decode(self.content()))
        self.assertEqual(self.outputs()['state'],'ready')
        self.assertEqual((content['commit'],content['tree']),(self.hub.sha,self.hub.commits[self.hub.sha]))
        self.assertEqual(content['limits'],verify.LIMITS)
        self.assertEqual(content['verdict_run'],{'id':900,'attempt':1})
    def test_pending(self):
        self.hub.runs['gameplay'].clear()
        verify.main([],self.env)
        self.assertEqual(self.outputs(),{'state':'pending'})
    def test_unpinned(self):
        self.pin=None
        self.assertRaises(SystemExit,verify.main,[],self.env)
        self.assertFalse((self.folder/'output').exists())
    def test_sign(self):
        import base64
        env=dict(self.env,CONTENT=self.content(),VERDICT_KEY=self.key.decode())
        from unittest.mock import patch
        # The signing job parses no candidate evidence: it reads only refs and the commit.
        allowed=('git/ref/heads/main','git/ref/heads/'+self.hub.branch,'git/commits/'+self.hub.sha)
        get=self.get
        self.get=lambda path:get(path) if path in allowed else self.fail(path)
        with patch.object(verify,'download',lambda artifact:self.fail(artifact)):
            verify.main(['--sign'],env)
        signed=(self.folder/'verdict/verdict.json').read_bytes()
        content=verify.parse(signed)
        self.assertEqual(signed,verify.canonical(content))
        self.assertEqual(content['key'],verify.hashlib.sha256(self.pin).hexdigest())
        verify.check(content,base64.b64decode((self.folder/'verdict/verdict.sig').read_text()),self.pin)
    def test_sign_rejections(self):
        import base64
        good=verify.parse(base64.b64decode(self.content()))
        def encoded(**change):return base64.b64encode(verify.canonical(dict(good,**change))).decode()
        env=dict(self.env,VERDICT_KEY=self.key.decode())
        for label,content in [('commit',encoded(commit='d'*40)),('version',encoded(version='cc-verdict-0')),
                              ('repository',encoded(repository=2)),('verifier',encoded(verifier='b'*40)),
                              ('ref',encoded(ref='main')),('handoff',encoded(handoff='d'*40)),('limits',encoded(limits=[])),
                              ('tree',encoded(tree='5'*40)),('extra field',encoded(note='x')),
                              ('other verify run',encoded(verdict_run={'id':901,'attempt':1})),
                              ('not base64',good['commit']+'!')]:
            with self.subTest(label):
                self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=content))
        # A re-run of only the signing job reuses the earlier attempt's content.
        self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=encoded(),GITHUB_RUN_ATTEMPT='2'))
        self.main_sha='b'*40
        self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=encoded()))
        self.main_sha=self.hub.main
        self.hub.ref='d'*40
        self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=encoded()))
        self.hub.ref=self.hub.sha
        self.assertRaises(SystemExit,verify.main,['--sign'],dict(env,CONTENT=encoded(),VERDICT_KEY=''))
        self.pin=None
        self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=encoded()))


    def test_sign_configured_route(self):
        import base64
        from unittest.mock import patch
        previous=self.hub.branch
        route='integration/l1-v21' if previous!='integration/l1-v21' else 'integration/next'
        original=verify.json_file
        fetch=self.hub.get
        def configured(path):
            data=original(path)
            if path=='ci/requirements.json':
                return dict(data,candidate_route=dict(ref=route,handoff=verify.HANDOFF))
            return data
        def get(path):
            if path=='git/ref/heads/'+route:
                return {'object':{'sha':self.hub.ref}}
            return fetch(path)
        with patch.object(verify,'json_file',side_effect=configured),patch.object(self.hub,'get',side_effect=get):
            # A run from the previous route cannot make a successor job ready.
            verify.main([],self.env)
            self.assertNotEqual(self.outputs()['state'],'ready')
            for runs in self.hub.runs.values():
                for run in runs:
                    if run['head_branch']==previous:
                        run['head_branch']=route
            self.run['head_branch']=route
            (self.folder/'event.json').write_text(json.dumps({'repository':{'id':verify.REPO},'workflow_run':self.run}))
            encoded=self.content()
            self.assertEqual(self.outputs()['state'],'ready')
            good=verify.parse(base64.b64decode(encoded))
            self.assertEqual(good['ref'],route)
            env=dict(self.env,CONTENT=encoded,VERDICT_KEY=self.key.decode())
            # Same SHA on a different triggering branch must never be endorsed.
            stale=dict(workflow_run=dict(self.run,head_branch=verify.CANDIDATE))
            self.assertRaises(ValueError,verify.endorse,stale,env)
            self.assertFalse((self.folder/'verdict').exists())
            for change in ({'ref':verify.CANDIDATE},{'ref':previous},{'handoff':'d'*40}):
                wrong=base64.b64encode(verify.canonical(dict(good,**change))).decode()
                self.assertRaises(ValueError,verify.main,['--sign'],dict(env,CONTENT=wrong))
            with patch.object(verify,'download',lambda artifact:self.fail(artifact)):
                verify.main(['--sign'],env)
            verdict=verify.parse((self.folder/'verdict/verdict.json').read_bytes())
            self.assertEqual(verdict['ref'],route)
            verify.check(verdict,base64.b64decode((self.folder/'verdict/verdict.sig').read_text()),self.pin)


class CandidateRoute(unittest.TestCase):
    def test_legacy_and_approved_route(self):
        from unittest.mock import patch
        with patch.object(verify,'json_file',return_value={}):
            self.assertEqual(verify.approved_route(),(verify.CANDIDATE,verify.HANDOFF))
        self.assertEqual(verify.approved_route(),(Hub().branch,verify.HANDOFF))
        with patch.object(verify,'json_file',return_value={'candidate_route':{
                'ref':'integration/l1-v21','handoff':verify.HANDOFF}}):
            self.assertEqual(verify.approved_route(),('integration/l1-v21',verify.HANDOFF))

        # Exercise the real requirements loader on disk for both approved configurations.
        import tempfile,shutil
        with tempfile.TemporaryDirectory() as directory:
            root=pathlib.Path(directory)
            (root/'ci').mkdir()
            for name in ('suites.json','boundaries.json'):
                shutil.copyfile(verify.ROOT/'ci'/name,root/'ci'/name)
            for expected,config in [
                ('claude/tender-johnson-cstoom',{}),
                ('integration/l1-v21',{'candidate_route':dict(ref='integration/l1-v21',handoff=verify.HANDOFF)})
            ]:
                with self.subTest(expected=expected),patch.object(verify,'ROOT',root),patch.object(sys,'path',sys.path.copy()):
                    (root/'ci/requirements.json').write_text(json.dumps(config))
                    self.assertEqual(verify.approved_route(),(expected,verify.HANDOFF))
                    self.assertEqual(Hub().verify()['ref'],expected)

    def test_reject_malformed_and_unfrozen_route(self):
        from unittest.mock import patch
        for route in (None, {}, {'ref':'main','handoff':verify.HANDOFF},
                      {'ref':'integration/../main','handoff':verify.HANDOFF},
                      {'ref':'integration/l1-v21','handoff':'b'*40},
                      {'ref':'integration/l1-v21','handoff':verify.HANDOFF,'extra':True}):
            with self.subTest(route=route),patch.object(verify,'json_file',return_value={'candidate_route':route}):
                self.assertRaises(ValueError,verify.approved_route)

    def test_scoped_candidate_requires_matching_route_and_suites(self):
        from unittest.mock import patch
        hub=Hub()
        previous=hub.branch
        route='integration/l1-v21' if previous!='integration/l1-v21' else 'integration/next'
        original=verify.json_file
        fetch=hub.get
        def configured(path):
            data=original(path)
            if path=='ci/requirements.json':
                return dict(data,candidate_route=dict(ref=route,handoff=verify.HANDOFF))
            return data
        def get(path):
            if path=='git/ref/heads/'+route:
                return {'object':{'sha':hub.ref}}
            return fetch(path)
        with patch.object(verify,'json_file',side_effect=configured),patch.object(hub,'get',side_effect=get):
            self.assertIsNone(hub.verify()) # The old branch's suites cannot qualify this branch.
            for runs in hub.runs.values():
                for run in runs:
                    if run['head_branch']==previous:
                        run['head_branch']=route
            result=hub.verify()
            self.assertEqual((result['ref'],result['handoff']),(route,verify.HANDOFF))
            hub.ref='b'*40
            self.assertRaises(ValueError,hub.verify)
