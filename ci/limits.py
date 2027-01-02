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

def frozen_contracts(root, head, contracts):
    def git(*args):
        return subprocess.check_output(['git', *args], cwd=root)
    if subprocess.run(['git', 'merge-base', '--is-ancestor', HANDOFF, head], cwd=root).returncode:
        raise ValueError('missing contract handoff ancestor')
    frozen = set(git('diff', '--name-only', HANDOFF+'~2', HANDOFF).decode().splitlines())
    if frozen != set(contracts) or len(contracts) != len(frozen):
        raise ValueError('contract manifest changed')
    if git('diff', '--no-ext-diff', '--name-only', HANDOFF, head, '--', *contracts):
        raise ValueError('committed contract changed')
    for path in contracts:
        file = root / path
        if file.is_symlink() or not file.is_file() or file.read_bytes() != git('show', HANDOFF+':'+path):
            raise ValueError('contract bytes changed: '+path)


def check():
    actual=set(subprocess.check_output(['git','ls-files'],text=True,cwd=ROOT).splitlines())
    state='implementation' if any(p in actual for p in spec()['implementation']) else 'contracts' if any(p in actual for p in spec()['contracts']) else 'setup'
    if state == 'setup' and 'ci/level2/manifest.json' in actual:
        from ci.level2.route import ADDED_SETUP
        if not ADDED_SETUP <= actual:
            raise ValueError('incomplete Level 2 setup')
        paths(actual - ADDED_SETUP, state)
    else:
        paths(actual,state)
    if state == 'implementation':
        frozen_contracts(ROOT, 'HEAD', spec()['contracts'])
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
