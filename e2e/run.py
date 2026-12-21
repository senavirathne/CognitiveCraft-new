import argparse,hashlib,json,os,re,shutil,socket,subprocess as sp,sys,tempfile,time,uuid
from pathlib import Path
from runtime import ROOT,SDK,clients
from launch import jar
sys.path.insert(0,str(ROOT))
from e2e import draw,oracle
def wait(read,seconds):
    deadline=time.monotonic()+seconds
    while time.monotonic()<deadline:
        result=read()
        if result:return result
        time.sleep(.2)
    raise TimeoutError('observation missing')
def local(kind,base,mode):
    if kind=='native':jar(kind)
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        port=sock.getsockname()[1]
    cmd=['python3','-c','from launch import launch; from pathlib import Path; launch(*__import__("sys").argv[1:2],Path(__import__("sys").argv[2]),__import__("sys").argv[3],int(__import__("sys").argv[4]))',kind,str(base),mode,str(port)]
    with (base/'server.log').open('w') as log:
        proc=sp.Popen(cmd,cwd=ROOT/'e2e',stdin=sp.PIPE,stdout=log,stderr=sp.STDOUT,text=True)
        try:
            if kind=='native':
                if proc.wait(timeout=240)!=0:raise ValueError('native execution')
                import xml.etree.ElementTree as xml
                cases=xml.parse(base/'native.xml').findall('.//testcase')
                if not cases or any(list(c) for c in cases):raise ValueError('native verdict')
            else:
                def ready():
                    if proc.poll() is not None:raise ValueError('server exited')
                    return 'Done (' in (base/'server.log').read_text(errors='replace')
                wait(ready,180)
                if kind=='timing':
                    def measured():
                        if proc.poll() is not None:raise ValueError('timing server exited')
                        return (base/'samples.ns').is_file()
                    wait(measured,120)
                proc.communicate('stop\n',timeout=60)
                if proc.returncode:raise ValueError('shutdown')
        finally:
            if proc.poll() is None:proc.kill();proc.wait()
def read(path):
    return path.read_text(errors='replace') if path.is_file() else ''
def owners(message):
    return re.findall(r'([A-Z][a-z]+)\[(?:SIMULATED|UNAVAILABLE)\]',message)
def measure(base):
    # The benchmark receives only compiled classes, JUnit and its own output directory.
    result=base/'cost'
    result.mkdir(mode=0o700)
    junit=SDK/'junit-platform-console-standalone-1.11.4.jar'
    main=ROOT/'core/build/classes/java/main'
    tests=ROOT/'core/build/classes/java/test'
    command=['docker','run','--rm','--network','none','--read-only','--cap-drop','ALL',
             '--security-opt','no-new-privileges','--tmpfs','/tmp','--memory','1g','--pids-limit','128',
             '--user',f'{os.getuid()}:{os.getgid()}','--workdir','/result',
             '-v',os.environ['JAVA_HOME']+':/jdk:ro','-v',f'{main}:/main:ro','-v',f'{tests}:/tests:ro',
             '-v',f'{junit}:/junit.jar:ro','-v',f'{result}:/result/build:rw',
             'cc-test','/jdk/bin/java','-XX:ActiveProcessorCount=2','-jar','/junit.jar','execute',
             '--class-path','/main:/tests','--select-method','cc.TelemetryTest#CT11Overhead','--fail-if-no-tests']
    sp.run(command,check=True,timeout=120,stdout=sp.DEVNULL,stderr=sp.DEVNULL)
    path=result/'telemetry-cost.json'
    if path.is_symlink() or not path.is_file() or path.stat().st_size>256:
        raise ValueError('invalid cost report')
    from ci.verify import parse
    return parse(path.read_bytes())

def hosted(base,plan,mode,extra=False):
    private=base/mode
    app=private/'app'
    for part in ['first','second','server','app/e2e','app/build','app/ci','app/fabric/build/libs']:
        (private/part).mkdir(parents=True,exist_ok=True)
    for name in ['e2e/launch.py','e2e/runtime.py','ci/requirements.json','fabric/build/libs/cognitivecraft.jar','build/client.jar']:
        shutil.copy(ROOT/name,app/name)
    if extra:shutil.copy(ROOT/'build/observer.jar',app/'build/observer.jar')
    shutil.copytree(SDK,app/'build/sdk',copy_function=os.link)
    env=os.environ|dict(CC_MODE=mode,CC_SERVER_KIND='observer' if extra else 'server',CC_UID=str(os.getuid()),CC_GID=str(os.getgid()),CC_DIR=str(private))
    def docker(*args):
        sp.run(['docker','compose','-f',ROOT/'e2e/compose.yml',*args],check=True,env=env,stdout=sp.DEVNULL)
    def lines(who):
        return read(private/who/'output').splitlines()
    def pause(who,level):
        # Vanilla adds 20 per chat message or command, removes one per tick and disconnects unprivileged
        # players at 200. Assuming 20 ticks a second, wait until the estimate is at most level.
        time.sleep(max(0.0,clear.get(who,0.0)-level/20-time.monotonic()))
    def send(who,command,expected):
        pause(who,100)
        clear[who]=max(clear.get(who,0.0),time.monotonic())+1
        start=len(lines(who))
        folder=private/who
        temp=folder/'pending'
        temp.write_text(str(uuid.uuid4())+' '+command)
        temp.replace(folder/'input')
        return wait(lambda:next((x for x in lines(who)[start:] if expected in x),None),30)
    def start():
        docker('up','-d','server')
        wait(lambda:'Done (' in read(private/'server/game/logs/latest.log'),180)
        docker('up','-d','first','second')
        for who in ('first','second'):wait(lambda:'CONNECTED' in lines(who),240)
    export=private/'server/telemetry'
    export.mkdir(mode=0o700)
    prior=set()
    secret=os.urandom(32)
    keyfile=export/'key.bin'
    with os.fdopen(os.open(keyfile,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'wb') as stream:
        stream.write(secret)
    observed={}
    identifiers=set()
    def observe(key,run,message):
        trace=re.search(r'trace=([0-9a-f-]{36})',message).group(1)
        if run in identifiers or trace in identifiers or run==trace or key in observed:
            raise ValueError('reused observation')
        identifiers.update([run,trace])
        observed[key]=oracle.opaque(secret,run),oracle.opaque(secret,trace),owners(message)
        return observed[key]
    rows=[]
    case_us={}
    clear={}
    try:
        start()
        if extra:
            from e2e.controls import exercise
            return exercise(private,mode,docker,send,lines,wait,observe)
        for r in plan:
            # Include client pacing and privacy observation in each wall-time measurement.
            started=time.monotonic_ns()
            accepted=send('first','/cc request '+r['operation']+' example:probe','accepted run ')
            run=accepted.split('accepted run ')[1].split()[0]
            message=wait(lambda:next((x for x in lines('first') if run in x and r['result'] in x),None),30)
            oracle.private(run,lines('second'))
            if not re.fullmatch(r'[0-9a-f-]{36}',run):raise ValueError('run')
            token,trace,stages=observe(r['key'],run,message)
            case_us[r['key']]=(time.monotonic_ns()-started)//1000
            rows.append(dict(key=r['key'],run=token,trace=trace,owners=stages,mode=mode,result=r['result'],source='client'))
        send('second','/cc status '+run,'run unavailable')
        send('first','ordinary message','ordinary message')
        ask=send('first','@cc test','accepted run ').split('accepted run ')[1].split()[0]
        result='done (simulated)' if mode=='simulation' else 'not available yet: Understanding'
        reply=wait(lambda:next((x for x in lines('first') if ask in x and result in x),None),15)
        if owners(reply)!=['Understanding']:raise ValueError('chat route')
        observe('chat/'+mode,ask,reply)
        if mode=='simulation':
            # A strategy run lasts about 28 ticks, so the cancel must follow without a pacing pause.
            pause('first',0)
            rid=send('first','/cc request strategy example:probe','accepted run ').split('accepted run ')[1].split()[0]
            cancelled=send('first','/cc cancel '+rid,'cancelled run '+rid)
            observe('cancel/'+mode,rid,cancelled)
        docker('down','-t','40')
        first=oracle.exported(export,prior)
        for who in ('first','second'):
            (private/who/'input').unlink(missing_ok=True)
            (private/who/'output').rename(private/who/'before')
        (private/'server/game/logs/latest.log').rename(private/'server/before.log')
        public=read(private/'second/before')
        if 'ordinary message' not in public:raise ValueError('public chat missing')
        oracle.private('@cc test',public.splitlines())
        start()
        restored=send('first','/cc status '+run,plan[-1]['result'])
        if run not in restored or oracle.opaque(secret,re.search(r'trace=([0-9a-f-]{36})',restored).group(1))!=trace:
            raise ValueError('restart mismatch')
        send('second','/cc status '+run,'run unavailable')
        oracle.compare(plan,rows)
        docker('down','-t','40')
        restarted=oracle.exported(export,prior)
        foreign=public.splitlines()+lines('second')
        for value in identifiers:oracle.private(value,foreign)
        return rows,oracle.join(observed,first,restarted),case_us
    except Exception:
        markers=['INITIALIZED','CONNECTED','accepted run','done (simulated)','not available yet','run unavailable',
                 'joined the game','Kicked for spamming',"Can't keep up",'not white-listed','not whitelisted','not on the whitelist','Disconnecting','lost connection','Connecting to','Setting user','Backend library',
                 'UnsatisfiedLinkError','OutOfMemoryError','ClassNotFoundException','ExceptionInInitializerError',
                 'NoClassDefFoundError','Failed to initialize','Could not initialize','Failed to connect','Connection refused',
                 'Authentication failed','UnknownHostException','connect timed out','display','Invalid session','failed to load',
                 'Shader compilation','GLFW error','Timed out','Resource reload','Failed to create window','Unknown command']
        for who in ['server','first','second']:
            log=sp.run(['docker','compose','-f',ROOT/'e2e/compose.yml','logs','--no-color',who],env=env,
                       capture_output=True,text=True,errors='replace').stdout
            log+='\n'+read(private/who/'output')
            print('probe',who,{m:log.count(m) for m in markers if m in log},flush=True)
            failures=re.findall(r'\b(?:java|org|net|com)\.[a-zA-Z0-9.]{1,90}(?:Exception|Error)\b',log)
            print('categories',sorted(set(failures))[:12],flush=True)
        raise
    finally:
        try:docker('down','-t','40')
        finally:keyfile.unlink(missing_ok=True)

if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--seed',type=int,default=17)
    p.add_argument('--mode',choices=['simulation','production'])
    p.add_argument('--case')
    p.add_argument('--quick',action='store_true')
    p.add_argument('--native',action='store_true')
    p.add_argument('--replay',type=Path)
    a=p.parse_args()
    plan=[r for r in draw.plan(a.seed) if (not a.case or r['case']==a.case) and (not a.mode or r['mode']==a.mode)]
    if not plan:raise ValueError('unknown member')
    if a.replay and json.loads(a.replay.read_bytes()) not in plan:raise ValueError('replay mismatch')
    base=Path(tempfile.mkdtemp(dir=ROOT/'build'))
    if a.native:
        from ci import measure
        if a.case or a.mode or a.replay or a.quick:raise ValueError('native requires both modes')
        tests,samples={},{}
        for mode in measure.MODES:
            folder=base/mode
            folder.mkdir()
            local('native',folder,mode)
            measure.xml_result(tests,folder/'native.xml',mode)
            # GameTestServer skips normal tick pacing. Time the release callback on a fresh dedicated host.
            timing=folder/'timing'
            timing.mkdir()
            started=time.monotonic_ns()
            local('timing',timing,mode)
            measure.record(tests,mode+'.timing',(time.monotonic_ns()-started)//1000)
            samples[mode]=[int(n) for n in (timing/'samples.ns').read_text().splitlines()]
        measure.write_report('native',tests,samples)
    elif a.quick:
        local('server',base,a.mode or 'simulation')
        print('isolated server check only')
    else:
        clients()
        jar('client')
        sp.run(['docker','build','-t','cc-test','-'],input=b'FROM ubuntu:24.04\nRUN apt-get update && apt-get install -y python3 xvfb libegl1 libgl1 libgl1-mesa-dri libxrandr2 libxfixes3 libxcursor1 libxkbcommon0 libxxf86vm1 libxinerama1 libpulse0 libdbus-1-3 libx11-6 libxext6 libxrender1 libxi6 libxtst6 libasound2t64 libfreetype6 fonts-dejavu-core\n',check=True)
        cost=None if a.case or a.mode or a.replay else measure(base)
        results=[]
        chains={}
        case_us={}
        for mode in sorted({r['mode'] for r in plan}):
            rows,observed,elapsed=hosted(base,[r for r in plan if r['mode']==mode],mode)
            results.extend(rows)
            chains.update(observed)
            case_us.update(elapsed)
        oracle.compare(plan,results)
        if cost is not None:
            coverage=oracle.audit(chains,results,cost)
            report=dict(version=1,drops=0,chains=chains,coverage=coverage,cost=cost,case_us=case_us)
            (ROOT/'build/telemetry.json').write_text(json.dumps(report,separators=(',',':')))
            jar('observer')
            controls={mode:hosted(base/'controls',[],mode,extra=True) for mode in ('production','simulation')}
            # Local rehearsals cannot provide the identity of a hosted evidence archive.
            envelope=dict(version=1,modes=controls,suite=os.getenv('GITHUB_WORKFLOW','local'),
                          sha=os.getenv('GITHUB_SHA','local'),run=int(os.getenv('GITHUB_RUN_ID','0')),
                          attempt=int(os.getenv('GITHUB_RUN_ATTEMPT','0')))
            (ROOT/'build/controls.json').write_text(json.dumps(envelope))
        (ROOT/'build/observations.json').write_text(json.dumps(results))
