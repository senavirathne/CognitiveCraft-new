import json,re,subprocess,hashlib,sys
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT))
from ci.derive import cases,matrix,read
def spec():
    return read('ci/boundaries.json')
def paths(actual,state):
    required={'readme.md'}
    for group,items in sorted(spec().items(),key=lambda v:['setup','contracts','implementation'].index(v[0])):
        required.update(items)
        if group==state:break
    if required!=actual:raise ValueError('unexpected paths '+str(sorted(actual^required)))
def source(path,text):
    if re.search(r'minecraft:[a-z_]+|System\.(?:out|err)\.print|Runtime\.getRuntime|java\.net\.|Thread\.sleep',text):
        raise ValueError('forbidden production input')
    owners=set('domain understanding knowledge resolver research coordination execution'.split())
    for name in owners:
        if '/'+name+'/' in path and any('cc.'+peer+'.' in text for peer in owners-{name}):
            raise ValueError('sibling dependency')
HANDOFF = '3905b1223f31c0ba08b645443c85bafda2e46a8b'

def frozen_contracts(root, head, contracts, *, commands=False):
    def git(*args):
        return subprocess.check_output(['git', *args], cwd=root)
    if subprocess.run(['git', 'merge-base', '--is-ancestor', HANDOFF, head], cwd=root).returncode:
        raise ValueError('missing contract handoff ancestor')
    frozen = set(git('diff', '--name-only', HANDOFF+'~2', HANDOFF).decode().splitlines())
    pin = HANDOFF
    if commands:
        frozen = command_contracts(git, frozen)
        pin = COMMAND_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing command ancestor')
        frozen = task_contracts(git, frozen)
        pin = TASK_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing task ancestor')
    if frozen != set(contracts) or len(contracts) != len(frozen):
        raise ValueError('contract manifest changed')
    if git('diff', '--no-ext-diff', '--name-only', pin, head, '--', *contracts):
        raise ValueError('committed contract changed')
    for path in contracts:
        file = root / path
        if file.is_symlink() or not file.is_file() or file.read_bytes() != git('show', pin+':'+path):
            raise ValueError('contract bytes changed: '+path)

SIGNED_PARENT = '140df71bfc48e45c154b1fe0d5776a7aaa5f789b'
COMMAND_HANDOFF = '6933254a772cb2c4a4883b1db09301685e321817'

def command_contracts(git, base):
    if git('show', '-s', '--format=%P', COMMAND_HANDOFF).decode().strip() != SIGNED_PARENT:
        raise ValueError('wrong contract parent')
    git('merge-base', '--is-ancestor', HANDOFF, SIGNED_PARENT)
    prefix = 'core/src/main/java/cc/'
    added = {prefix + child + '/Contract.java' for child in (
        'domain/sessionscope','domain/disclosure','domain/actorenrollment','knowledge/publicsurface')}
    changed = {prefix + 'contract/' + name + '.java' for name in ('Types','Ports','Outcomes')}
    delta = set(git('diff','--name-only',SIGNED_PARENT,COMMAND_HANDOFF).decode().splitlines())
    if delta != added | changed or git('diff','--name-only',HANDOFF,SIGNED_PARENT,'--',*base):
        raise ValueError('unexpected protected change')
    return base | added

TASK_PARENT = '2b771c87dd88dba6ec45c614b4b394b33560e82c'
TASK_HANDOFF = '9506a2a12c66c93dd493623248c3c6751535dad7'
TASK_CONTRACTS = ('core/src/main/java/cc/contract/Tasks.java',
                  'core/src/main/java/cc/domain/bootstrapauthority/Contract.java')
TASK_SOURCES = ('core/src/main/java/cc/adapter/TaskDirectory.java',
                'core/src/main/java/cc/domain/bootstrapauthority/Real.java')

def task_contracts(git, base):
    if git('show','-s','--format=%P',TASK_HANDOFF).decode().strip()!=TASK_PARENT:
        raise ValueError('wrong task contract parent')
    git('merge-base','--is-ancestor',COMMAND_HANDOFF,TASK_PARENT)
    if git('diff','--name-only',COMMAND_HANDOFF,TASK_PARENT,'--',*base):
        raise ValueError('predecessor contract changed')
    changes={'core/src/main/java/cc/'+name+'.java' for name in
             ('contract/Ports','contract/Types','execution/Execution')}
    if set(git('diff','--name-only',TASK_PARENT,TASK_HANDOFF).decode().splitlines())!=changes|set(TASK_CONTRACTS):
        raise ValueError('unexpected task contract change')
    return base|set(TASK_CONTRACTS)

def task_registry(root):
    def prior(path):
        return json.loads(subprocess.check_output(['git','show',TASK_PARENT+':'+path],cwd=root))
    inventory=prior('ci/boundaries.json')
    inventory['contracts'].extend(TASK_CONTRACTS)
    inventory['implementation'].extend(TASK_SOURCES)
    if spec()!=inventory:
        raise ValueError('task source inventory changed')
    registry=prior('config/registry.json')
    registry['task_bindings']=[
        dict(id='1.1.5',name='BootstrapAuthority',path=TASK_SOURCES[1],operation='authorize',binding='REAL'),
        dict(id='adapter.World',name='World',path='fabric/src/main/java/cc/FabricWorld.java',operation='observe',binding='REAL')]
    if read('config/registry.json')!=registry:
        raise ValueError('task binding changed')
    for entry in registry['task_bindings']:
        path=root/entry['path']
        if path.is_symlink() or not path.is_file() or not re.search(r'\b'+entry['operation']+r'\s*\(',path.read_text()):
            raise ValueError('missing task operation')

def command_registry(root):
    entries = read('config/registry.json')['command_bindings']
    expected = {
        '1.1': ('Domain','domain','scope'),
        '1.1.1': ('SessionScope','domain/sessionscope','current'),
        '1.1.2': ('Disclosure','domain/disclosure','metadata'),
        '1.1.4': ('ActorEnrollment','domain/actorenrollment','select'),
        '1.3': ('Knowledge','knowledge','lookup'),
        '1.3.1': ('PublicSurface','knowledge/publicsurface','read'),
    }
    if len(entries) != len(expected) or {item['id'] for item in entries} != set(expected):
        raise ValueError('command registration')
    for item in entries:
        name, folder, method = expected[item['id']]
        path = 'core/src/main/java/cc/'+folder+'/Real.java'
        if item != dict(id=item['id'],name=name,path=path,operation=method,binding='REAL') or not re.search(
                r'\b'+method+r'\s*\(', (root/path).read_text()):
            raise ValueError('command binding changed')
    if read('config/telemetry.json')['commands'] != {'version':2,'Composition.binding':['REAL'],
            'Lifecycle.terminal':['ANSWERED','REFUSED']}:
        raise ValueError('command schema')

def check():
    actual=set(subprocess.check_output(['git','ls-files'],text=True,cwd=ROOT).splitlines())
    state='implementation' if any(p in actual for p in spec()['implementation']) else 'contracts' if any(p in actual for p in spec()['contracts']) else 'setup'
    paths(actual,state)
    if state == 'implementation':
        frozen_contracts(ROOT, 'HEAD', spec()['contracts'], commands=True)
        command_registry(ROOT)
        task_registry(ROOT)
    for path in actual:
        if '/src/main/' in path:source(path,(ROOT/path).read_text())
    if state!='setup':
        for item in read('config/registry.json')['entries']:
            if item['kind']!='component':continue
            name=item['id']
            code=(ROOT/f'core/src/main/java/cc/{name.lower()}/{name}.java').read_text()
            if 'Continuation<' in code:code+=(ROOT/'core/src/main/java/cc/contract/Continuation.java').read_text()
            for method in item['operations']:
                if not re.search(r'\b'+method+r'\s*\(',code):raise ValueError('missing '+method)
    if hashlib.sha256((ROOT/'gradle/wrapper/gradle-wrapper.jar').read_bytes()).hexdigest()!=read('ci/requirements.json')['wrapper']:
        raise ValueError('wrapper changed')
    print(state,len(matrix(cases())),'planned rows, no verdict')
if __name__=='__main__':check()
