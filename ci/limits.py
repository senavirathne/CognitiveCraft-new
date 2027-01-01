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

LEARNING_PARENT = "4b0709ba4cbd1908e1ad808ca2f929928c34bbb0"
LEARNED_EXECUTION_PARENT = "87cbaa18bc010f2c29aaeb2e8f5916153ea543b3"
LEARNED_MOTION_PARENT = "a7d11dfccbeb134b61183234ce51911429d0f883"
LEARNED_TRIAL_PARENT = "c8dac3e08b4a24c63eb61dc6496cd279ca27ebf8"
LEARNED_ARTIFACT_PARENT = "5a340391a342b231b1efd969fff7b5ed7e3b6bba"
LEARNED_CUSTODY_PARENT = "8c629af51fdcdc1182c5711fa26d134e667c0e5a"
LEARNING_ADAPTER = "fabric/src/main/java/cc/FabricModelTransport.java"
LEARNING_ADAPTER_SHA256 = "0d516a77cc5c316b0e571727b8037b6ab1abd9c5291fd727cda865fafc960378"
LEARNING_ADAPTER_IMPORTS = (
    "import java.net.Proxy;",
    "import java.net.ProxySelector;",
    "import java.net.SocketAddress;",
    "import java.net.URI;",
    "import java.net.http.HttpClient;",
    "import java.net.http.HttpRequest;",
    "import java.net.http.HttpResponse;",
)

def current_source(path,text):
    if path == LEARNING_ADAPTER:
        if hashlib.sha256(text.encode()).hexdigest() != LEARNING_ADAPTER_SHA256:
            raise ValueError('unreviewed learning transport')
        for declaration in LEARNING_ADAPTER_IMPORTS:
            if text.count(declaration+'\n') != 1:
                raise ValueError('unexpected learning import')
            text=text.replace(declaration+'\n','',1)
    source(path,text)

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
        frozen = lookup_contracts(git, frozen)
        pin = LOOKUP_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing lookup ancestor')
        check_reply_contract(git, frozen)
        pin = REPLY_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing reply ancestor')
        frozen = observation_contracts(git, frozen)
        pin = OBSERVATION_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing observation ancestor')
        frozen = source_contracts(git, frozen)
        pin = SOURCE_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing source ancestor')
        frozen = motion_contracts(git, frozen)
        pin = MOTION_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing movement ancestor')
        stop_contracts(git, frozen)
        pin = STOP_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing stop confirmation ancestor')
        frozen = harvest_contracts(git, frozen)
        pin = HARVEST_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing harvest ancestor')
        frozen = pickup_contracts(git, frozen)
        pin = PICKUP_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing pickup ancestor')
        frozen = inventory_contracts(git, frozen)
        pin = INVENTORY_HANDOFF
        if subprocess.run(['git','merge-base','--is-ancestor',pin,head],cwd=root).returncode:
            raise ValueError('missing inventory ancestor')
        frozen = deposit_contracts(git, frozen)
        pin = DEPOSIT_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        frozen = custody_completion_contracts(git, frozen)
        pin = CUSTODY_COMPLETION_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        frozen = bounded_program_contracts(git, frozen)
        pin = BOUNDED_PROGRAM_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        frozen = delivery_prefix_contracts(git, frozen)
        pin = DELIVERY_PREFIX_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        delivery_substeps_contracts(git, frozen)
        pin = DELIVERY_SUBSTEPS_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        delivery_recovery_contracts(git, frozen)
        pin = DELIVERY_RECOVERY_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        delivery_live_contracts(git, frozen)
        pin = DELIVERY_LIVE_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        delivery_live_clock_contract(git, frozen)
        pin = DELIVERY_CLOCK_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        learned_live_terminal_contract(git, frozen)
        pin = LEARNED_LIVE_TERMINAL_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
        learned_recovery_contract(git, frozen)
        pin = LEARNED_RECOVERY_HANDOFF
        git('merge-base','--is-ancestor',pin,head)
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


LOOKUP_PARENT = '481990935a808933440126546a905ba93bad18d1'
LOOKUP_HANDOFF = '516dbd7ad2e4c4e6754f5cb00fd8a52e97f084bc'
LOOKUP_CONTRACTS = ('core/src/main/java/cc/contract/Lookup.java',
 'core/src/main/java/cc/knowledge/artifactstore/Contract.java',
 'core/src/main/java/cc/knowledge/exactlookup/Contract.java',
 'core/src/main/java/cc/knowledge/inventoryfence/Contract.java',
 'core/src/main/java/cc/knowledge/compatibilitycheck/Contract.java',
 'core/src/main/java/cc/resolver/candidatefacts/Contract.java',
 'core/src/main/java/cc/resolver/pinchoice/Contract.java',
 'core/src/main/java/cc/resolver/routedecision/Contract.java')
LOOKUP_SOURCES = ('core/src/main/java/cc/resolver/Real.java',
 'core/src/main/java/cc/knowledge/artifactstore/Real.java',
 'core/src/main/java/cc/knowledge/exactlookup/Real.java',
 'core/src/main/java/cc/knowledge/inventoryfence/Real.java',
 'core/src/main/java/cc/knowledge/compatibilitycheck/Real.java',
 'core/src/main/java/cc/resolver/candidatefacts/Real.java',
 'core/src/main/java/cc/resolver/pinchoice/Real.java',
 'core/src/main/java/cc/resolver/routedecision/Real.java')
LOOKUP_OWNERS = (('1.3', 'Knowledge', 'lookup'),
 ('1.4', 'Resolver', 'resolve'),
 ('1.3.4', 'ArtifactStore', 'read'),
 ('1.3.5', 'ExactLookup', 'lookup'),
 ('1.3.2', 'InventoryFence', 'inspect'),
 ('1.3.6', 'CompatibilityCheck', 'check'),
 ('1.4.1', 'CandidateFacts', 'assess'),
 ('1.4.2', 'PinChoice', 'select'),
 ('1.4.3', 'RouteDecision', 'decide'))

def lookup_contracts(git, base):
    if git('show','-s','--format=%P',LOOKUP_HANDOFF).decode().strip()!=LOOKUP_PARENT:
        raise ValueError('wrong lookup contract parent')
    git('merge-base','--is-ancestor',TASK_HANDOFF,LOOKUP_PARENT)
    if git('diff','--name-only',TASK_HANDOFF,LOOKUP_PARENT,'--',*base):
        raise ValueError('previous task contract changed')
    changes={'core/src/main/java/cc/'+name+'.java' for name in
             ('contract/Types','knowledge/Knowledge','resolver/Resolver')}
    if set(git('diff','--name-only',LOOKUP_PARENT,LOOKUP_HANDOFF).decode().splitlines())!=changes|set(LOOKUP_CONTRACTS):
        raise ValueError('unexpected lookup contract change')
    return base|set(LOOKUP_CONTRACTS)

REPLY_PARENT = 'f468910edf98610ff533e6f0140503ef8a23ece2'
REPLY_HANDOFF = '9a35b4ceaa35e08160a52bbeb1a720f5d34fa5ee'

def check_reply_contract(git, base):
    if git('show','-s','--format=%P',REPLY_HANDOFF).decode().strip()!=REPLY_PARENT:
        raise ValueError('wrong reply contract parent')
    git('merge-base','--is-ancestor',LOOKUP_HANDOFF,REPLY_PARENT)
    if git('diff','--name-only',LOOKUP_HANDOFF,REPLY_PARENT,'--',*base):
        raise ValueError('previous lookup contract changed')
    path = 'core/src/main/java/cc/contract/Types.java'
    if git('diff','--name-only',REPLY_PARENT,REPLY_HANDOFF).decode().splitlines()!=[path]:
        raise ValueError('unexpected reply contract change')

OBSERVATION_PARENT = '00ae3a1b45e8de411478deb8ab2734afb98f79f3'
OBSERVATION_HANDOFF = 'f2dc05d7ffc0e7afc1a683ee0fd9f518de0004f6'
OBSERVATION_CONTRACTS = (
    'core/src/main/java/cc/contract/Cells.java',
    'core/src/main/java/cc/execution/irinterpreter/Contract.java',
    'core/src/main/java/cc/coordination/directassignment/Contract.java',
    'core/src/main/java/cc/research/irvalidation/Contract.java',
    'core/src/main/java/cc/research/admissiondecision/Contract.java',
)
OBSERVATION_SOURCES = (
    'core/src/main/java/cc/adapter/CellCodec.java',
    'core/src/main/java/cc/execution/irinterpreter/Real.java',
    'core/src/main/java/cc/coordination/directassignment/Real.java',
    'core/src/main/java/cc/research/irvalidation/Real.java',
    'core/src/main/java/cc/research/admissiondecision/Real.java',
)
OBSERVATION_BINDINGS = (
    ('1.7.4', 'IRInterpreter', 'core/src/main/java/cc/execution/irinterpreter/Real.java', 'execute'),
    ('1.6.4', 'DirectAssignment', 'core/src/main/java/cc/coordination/directassignment/Real.java', 'claim'),
    ('1.5.4', 'IRValidation', 'core/src/main/java/cc/research/irvalidation/Real.java', 'validate'),
    ('1.5.5', 'AdmissionDecision', 'core/src/main/java/cc/research/admissiondecision/Real.java', 'assess'),
    ('adapter.World', 'World', 'fabric/src/main/java/cc/FabricWorld.java', 'cell'),
    ('1.3.4', 'ArtifactStore', 'core/src/main/java/cc/knowledge/artifactstore/Real.java', 'method'),
    ('1.3', 'Knowledge', 'core/src/main/java/cc/knowledge/Real.java', 'publish'),
)

def observation_contracts(git, base):
    if git('show','-s','--format=%P',OBSERVATION_HANDOFF).decode().strip()!=OBSERVATION_PARENT:
        raise ValueError('wrong observation contract parent')
    git('merge-base','--is-ancestor',REPLY_HANDOFF,OBSERVATION_PARENT)
    if git('diff','--name-only',REPLY_HANDOFF,OBSERVATION_PARENT,'--',*base):
        raise ValueError('previous reply contract changed')
    changed={'core/src/main/java/cc/'+name+'.java' for name in
             ('contract/Types','contract/Ports','contract/Tasks','knowledge/artifactstore/Contract')}
    if set(git('diff','--name-only',OBSERVATION_PARENT,OBSERVATION_HANDOFF).decode().splitlines())!=changed|set(OBSERVATION_CONTRACTS):
        raise ValueError('unexpected observation contract change')
    return base|set(OBSERVATION_CONTRACTS)

SOURCE_PARENT = 'f7e7f1fa72205596ab6faa03283eb0c580e7f714'
SOURCE_HANDOFF = 'aa97f9383b2cdeacd44d2f31db87a6b5e565bbea'
SOURCE_CONTRACTS = ('core/src/main/java/cc/execution/targetlookup/Contract.java',)
SOURCE_SOURCES = ('core/src/main/java/cc/execution/targetlookup/Real.java',)
SOURCE_BINDINGS = (('1.7.6', 'TargetLookup', 'core/src/main/java/cc/execution/targetlookup/Real.java', 'select'), ('adapter.World', 'World', 'fabric/src/main/java/cc/FabricWorld.java', 'sources'))

def source_contracts(git, base):
    if git('show','-s','--format=%P',SOURCE_HANDOFF).decode().strip()!=SOURCE_PARENT:
        raise ValueError('wrong source contract parent')
    git('merge-base','--is-ancestor',OBSERVATION_HANDOFF,SOURCE_PARENT)
    if git('diff','--name-only',OBSERVATION_HANDOFF,SOURCE_PARENT,'--',*base):
        raise ValueError('previous observation contract changed')
    changed={'core/src/main/java/cc/contract/'+name+'.java' for name in ('Cells','Ports')}
    if set(git('diff','--name-only',SOURCE_PARENT,SOURCE_HANDOFF).decode().splitlines())!=changed|set(SOURCE_CONTRACTS):
        raise ValueError('unexpected source contract change')
    return base|set(SOURCE_CONTRACTS)

MOTION_PARENT = '0e5e45ad577e1415f80a09d22e364af250e23878'
MOTION_HANDOFF = '5ea8f55629e399758359bff4854dd858f7f391a8'
MOTION_CONTRACTS = ('core/src/main/java/cc/execution/movement/Contract.java',)
MOTION_SOURCES = ('core/src/main/java/cc/execution/movement/Real.java', 'core/src/main/java/cc/adapter/MotionCodec.java', 'fabric/src/main/java/cc/FabricMovement.java')
MOTION_BINDINGS = (('1.7.7', 'Movement', 'core/src/main/java/cc/execution/movement/Real.java', 'advance'), ('adapter.World', 'World', 'fabric/src/main/java/cc/FabricMovement.java', 'start'))

def motion_contracts(git, base):
    if git('show','-s','--format=%P',MOTION_HANDOFF).decode().strip()!=MOTION_PARENT:
        raise ValueError('wrong movement contract parent')
    git('merge-base','--is-ancestor',SOURCE_HANDOFF,MOTION_PARENT)
    if git('diff','--name-only',SOURCE_HANDOFF,MOTION_PARENT,'--',*base):
        raise ValueError('previous source contract changed')
    changed={'core/src/main/java/cc/contract/'+name+'.java' for name in ('Cells','Ports','Types')}
    if set(git('diff','--name-only',MOTION_PARENT,MOTION_HANDOFF).decode().splitlines())!=changed|set(MOTION_CONTRACTS):
        raise ValueError('unexpected movement contract change')
    return base|set(MOTION_CONTRACTS)

STOP_PARENT = '38fcd787a0fec4b39c9d0900dff8c310f8f567b3'
STOP_HANDOFF = '782a17c1f30f6fab9608888a01619dccd3e998d7'

def stop_contracts(git, frozen):
    if git('show','-s','--format=%P',STOP_HANDOFF).decode().strip()!=STOP_PARENT:
        raise ValueError('wrong stop confirmation parent')
    git('merge-base','--is-ancestor',MOTION_HANDOFF,STOP_PARENT)
    if git('diff','--name-only',MOTION_HANDOFF,STOP_PARENT,'--',*frozen):
        raise ValueError('previous motion contract changed')
    if git('diff','--name-only',STOP_PARENT,STOP_HANDOFF).decode().splitlines()!=list(MOTION_CONTRACTS):
        raise ValueError('unexpected stop confirmation contract change')

HARVEST_PARENT = 'f9077a1717dda6f96d13094d7b36e4663a5cf1f4'
HARVEST_HANDOFF = 'c31e7ac4fa274afb11c402598ad18947a3b349b2'
HARVEST_CONTRACTS = ('core/src/main/java/cc/execution/harvest/Contract.java',)
HARVEST_SOURCES = ('core/src/main/java/cc/execution/harvest/Real.java', 'core/src/main/java/cc/adapter/HarvestCodec.java', 'fabric/src/main/java/cc/FabricHarvest.java')
HARVEST_BINDINGS = (('1.7.8', 'Harvest', HARVEST_SOURCES[0], 'execute'), ('adapter.World', 'World', HARVEST_SOURCES[2], 'perform'))

def harvest_contracts(git, base):
    if git('show','-s','--format=%P',HARVEST_HANDOFF).decode().strip()!=HARVEST_PARENT:
        raise ValueError('wrong harvest contract parent')
    git('merge-base','--is-ancestor',STOP_HANDOFF,HARVEST_PARENT)
    if git('diff','--name-only',STOP_HANDOFF,HARVEST_PARENT,'--',*base):
        raise ValueError('previous stop contract changed')
    changed={'core/src/main/java/cc/contract/'+name+'.java' for name in ('Cells','Ports','Types')}
    if set(git('diff','--name-only',HARVEST_PARENT,HARVEST_HANDOFF).decode().splitlines())!=changed|set(HARVEST_CONTRACTS):
        raise ValueError('unexpected harvest contract change')
    return base|set(HARVEST_CONTRACTS)

PICKUP_PARENT = 'd1fe089a323ffc777fdd21ca37208d8b7cddd9da'
PICKUP_HANDOFF = 'c208d3a34b829db278b7c31048a06d06904c98fe'
PICKUP_CONTRACTS = ('core/src/main/java/cc/execution/pickup/Contract.java', 'core/src/main/java/cc/execution/inventoryread/Contract.java',
    'core/src/main/java/cc/execution/custodyledger/Contract.java')
PICKUP_SOURCES = ('core/src/main/java/cc/execution/pickup/Real.java', 'core/src/main/java/cc/adapter/PickupCodec.java', 'fabric/src/main/java/cc/FabricPickup.java',
    'core/src/main/java/cc/execution/inventoryread/Real.java','core/src/main/java/cc/execution/custodyledger/Real.java')
PICKUP_BINDINGS = (('1.7.9', 'Pickup', PICKUP_SOURCES[0], 'advance'),
    ('1.7.10', 'InventoryRead', PICKUP_SOURCES[3], 'gained'), ('1.7.12', 'CustodyLedger', PICKUP_SOURCES[4], 'observe'),
    ('adapter.World', 'World', PICKUP_SOURCES[2], 'perform'))

def pickup_contracts(git, base):
    if git('show','-s','--format=%P',PICKUP_HANDOFF).decode().strip()!=PICKUP_PARENT:
        raise ValueError('wrong pickup contract parent')
    git('merge-base','--is-ancestor',HARVEST_HANDOFF,PICKUP_PARENT)
    if git('diff','--name-only',HARVEST_HANDOFF,PICKUP_PARENT,'--',*base):
        raise ValueError('previous harvest contract changed')
    changed={'core/src/main/java/cc/contract/'+name+'.java' for name in ('Cells','Ports','Types')}
    changed.add('core/src/main/java/cc/execution/harvest/Contract.java')
    if set(git('diff','--name-only',PICKUP_PARENT,PICKUP_HANDOFF).decode().splitlines())!=changed|set(PICKUP_CONTRACTS):
        raise ValueError('unexpected pickup contract change')
    return base|set(PICKUP_CONTRACTS)

INVENTORY_PARENT = 'ba72e6ad80fcb1fb5e36bedd0e134a78dda01146'
INVENTORY_HANDOFF = '2acf6b7873122f50785f37887e362e60fe96bb20'
INVENTORY_CONTRACT_CHANGES = {
    'core/src/main/java/cc/contract/Cells.java',
    'core/src/main/java/cc/contract/Ports.java',
    'core/src/main/java/cc/contract/Types.java',
    'core/src/main/java/cc/execution/irinterpreter/Contract.java',
    'core/src/main/java/cc/execution/inventoryread/Contract.java',
}
INVENTORY_SOURCES = (
    'core/src/main/java/cc/adapter/InventoryCodec.java',
    'fabric/src/main/java/cc/FabricInventoryRead.java',
)
INVENTORY_BINDINGS = (
    ('1.7.10', 'InventoryRead', 'core/src/main/java/cc/execution/inventoryread/Real.java', 'read'),
    ('1.7.4', 'IRInterpreter', 'core/src/main/java/cc/execution/irinterpreter/Real.java', 'readInventory'),
    ('adapter.World', 'World', INVENTORY_SOURCES[1], 'bind'),
)

def inventory_contracts(git, base):
    if git('show','-s','--format=%P',INVENTORY_HANDOFF).decode().strip()!=INVENTORY_PARENT:
        raise ValueError('wrong inventory contract parent')
    git('merge-base','--is-ancestor',PICKUP_HANDOFF,INVENTORY_PARENT)
    if git('diff','--name-only',PICKUP_HANDOFF,INVENTORY_PARENT,'--',*sorted(base)):
        raise ValueError('previous pickup contract changed')
    changed=set(git('diff','--name-only',INVENTORY_PARENT,INVENTORY_HANDOFF).decode().splitlines())
    if changed!=INVENTORY_CONTRACT_CHANGES or not changed<=base:
        raise ValueError('unexpected inventory contract change')
    return base

DEPOSIT_PARENT = 'e947b2920c278633b55959aa2f7fa7798656814b'
DEPOSIT_HANDOFF = 'cbb1b6b76c4e6d043ae60c700483ac6a286c96be'
DEPOSIT_CONTRACT = 'core/src/main/java/cc/execution/deposit/Contract.java'
DEPOSIT_CONTRACT_CHANGES = {
    'core/src/main/java/cc/contract/Cells.java',
    'core/src/main/java/cc/contract/Ports.java',
    'core/src/main/java/cc/contract/Types.java',
    'core/src/main/java/cc/execution/harvest/Contract.java',
}
DEPOSIT_SOURCES = (
    'core/src/main/java/cc/execution/deposit/Real.java',
    'core/src/main/java/cc/adapter/DepositCodec.java',
    'fabric/src/main/java/cc/FabricDeposit.java',
)
DEPOSIT_BINDINGS = (
    ('1.7.11', 'Deposit', DEPOSIT_SOURCES[0], 'execute'),
    ('adapter.World', 'World', DEPOSIT_SOURCES[2], 'perform'),
)

def deposit_contracts(git, base):
    if git('show','-s','--format=%P',DEPOSIT_HANDOFF).decode().strip()!=DEPOSIT_PARENT:
        raise ValueError('wrong deposit contract parent')
    git('merge-base','--is-ancestor',INVENTORY_HANDOFF,DEPOSIT_PARENT)
    if git('diff','--name-only',INVENTORY_HANDOFF,DEPOSIT_PARENT,'--',*sorted(base)):
        raise ValueError('previous inventory contract changed')
    changed=set(git('diff','--name-only',DEPOSIT_PARENT,DEPOSIT_HANDOFF).decode().splitlines())
    if not DEPOSIT_CONTRACT_CHANGES<=base or changed!=DEPOSIT_CONTRACT_CHANGES|{DEPOSIT_CONTRACT}:
        raise ValueError('unexpected deposit contract change')
    return base|{DEPOSIT_CONTRACT}

CUSTODY_COMPLETION_PARENT = '46395bdd240746e38bbb9e975ce0d7d6532bd853'
CUSTODY_COMPLETION_HANDOFF = 'a2726bcfb31015889f938bdba83f5eee135dc877'
CUSTODY_COMPLETION_CONTRACT = 'core/src/main/java/cc/execution/custodyledger/Contract.java'
CUSTODY_COMPLETION_SOURCE = 'core/src/main/java/cc/execution/custodyledger/Real.java'

def custody_completion_contracts(git, base):
    if git('show','-s','--format=%P',CUSTODY_COMPLETION_HANDOFF).decode().strip() != CUSTODY_COMPLETION_PARENT:
        raise ValueError('wrong custody completion contract parent')
    git('merge-base','--is-ancestor',DEPOSIT_HANDOFF,CUSTODY_COMPLETION_PARENT)
    if git('diff','--name-only', DEPOSIT_HANDOFF,CUSTODY_COMPLETION_PARENT,'--',*sorted(base)):
        raise ValueError('previous deposit contract changed')
    changed = set(git('diff','--name-only',CUSTODY_COMPLETION_PARENT,CUSTODY_COMPLETION_HANDOFF).decode().splitlines())
    if changed != {CUSTODY_COMPLETION_CONTRACT} or not changed <= base:
        raise ValueError('unexpected custody completion contract change')
    return base

BOUNDED_PROGRAM_PARENT = '3937469e3a67105249a86ddd79dd16f297002351'
BOUNDED_PROGRAM_HANDOFF = '0060fd81798bd7a06b852722eac697f14c532b03'
BOUNDED_PROGRAM_CONTRACT = 'core/src/main/java/cc/contract/Cells.java'

def bounded_program_contracts(git, base):
    if git('show','-s','--format=%P',BOUNDED_PROGRAM_HANDOFF).decode().strip() != BOUNDED_PROGRAM_PARENT:
        raise ValueError('wrong bounded program contract parent')
    git('merge-base','--is-ancestor',CUSTODY_COMPLETION_HANDOFF,BOUNDED_PROGRAM_PARENT)
    if git('diff','--name-only',CUSTODY_COMPLETION_HANDOFF,BOUNDED_PROGRAM_PARENT,'--',*sorted(base)):
        raise ValueError('previous custody completion contract changed')
    changed = set(git('diff','--name-only',BOUNDED_PROGRAM_PARENT,BOUNDED_PROGRAM_HANDOFF).decode().splitlines())
    if changed != {BOUNDED_PROGRAM_CONTRACT} or not changed <= base:
        raise ValueError('unexpected bounded program contract change')
    return base

DELIVERY_PREFIX_PARENT = '4501548e6412afd4ed000a296e619622130c4db5'
DELIVERY_PREFIX_HANDOFF = '31cdddaaf95b046ee119c6873a86521e3190afd4'
DELIVERY_PREFIX_CONTRACT = 'core/src/main/java/cc/contract/DeliveryProgress.java'
DELIVERY_PREFIX_CODEC = 'core/src/main/java/cc/adapter/DeliveryJournal.java'

def delivery_prefix_contracts(git, base):
    if git('show','-s','--format=%P',DELIVERY_PREFIX_HANDOFF).decode().strip() != DELIVERY_PREFIX_PARENT:
        raise ValueError('wrong delivery prefix contract parent')
    git('merge-base','--is-ancestor',BOUNDED_PROGRAM_HANDOFF,DELIVERY_PREFIX_PARENT)
    if git('diff','--name-only',BOUNDED_PROGRAM_HANDOFF,DELIVERY_PREFIX_PARENT,'--',*sorted(base)):
        raise ValueError('previous bounded delivery contract changed')
    changed = set(git('diff','--name-only',DELIVERY_PREFIX_PARENT,DELIVERY_PREFIX_HANDOFF).decode().splitlines())
    if changed != {DELIVERY_PREFIX_CONTRACT} or changed & base:
        raise ValueError('unexpected delivery prefix contract change')
    return base|changed

DELIVERY_SUBSTEPS_PARENT = 'cf37526fff417235bb816a92b8935ff0febcf366'
DELIVERY_SUBSTEPS_HANDOFF = '44a97244f24e82a258c1acde33f2825b7f527b27'

def delivery_substeps_contracts(git, base):
    if git('show','-s','--format=%P',DELIVERY_SUBSTEPS_HANDOFF).decode().strip() != DELIVERY_SUBSTEPS_PARENT:
        raise ValueError('wrong later delivery contract parent')
    git('merge-base','--is-ancestor',DELIVERY_PREFIX_HANDOFF,DELIVERY_SUBSTEPS_PARENT)
    if git('diff','--name-only',DELIVERY_PREFIX_HANDOFF,DELIVERY_SUBSTEPS_PARENT,'--',*sorted(base)):
        raise ValueError('previous delivery prefix contract changed')
    changed = set(git('diff','--name-only',DELIVERY_SUBSTEPS_PARENT,DELIVERY_SUBSTEPS_HANDOFF).decode().splitlines())
    if changed != {DELIVERY_PREFIX_CONTRACT} or not changed <= base:
        raise ValueError('unexpected later delivery contract change')

DELIVERY_RECOVERY_PARENT = 'd0f3df79632938159415f8eadd5208d95a60cd42'
DELIVERY_RECOVERY_HANDOFF = '4848c708ee8abcc43580e5cd3b0b1823355462ec'

def delivery_recovery_contracts(git, base):
    if git('show','-s','--format=%P',DELIVERY_RECOVERY_HANDOFF).decode().strip() != DELIVERY_RECOVERY_PARENT:
        raise ValueError('wrong recovered delivery contract parent')
    git('merge-base','--is-ancestor',DELIVERY_SUBSTEPS_HANDOFF,DELIVERY_RECOVERY_PARENT)
    if git('diff','--name-only',DELIVERY_SUBSTEPS_HANDOFF,DELIVERY_RECOVERY_PARENT,'--',*sorted(base)):
        raise ValueError('previous later delivery contract changed')
    changed = set(git('diff','--name-only',DELIVERY_RECOVERY_PARENT,DELIVERY_RECOVERY_HANDOFF).decode().splitlines())
    if changed != {DELIVERY_PREFIX_CONTRACT,'core/src/main/java/cc/contract/Types.java'} or not changed <= base:
        raise ValueError('unexpected recovered delivery contract change')

DELIVERY_LIVE_PARENT = 'deff8daa79db261931e2ef5549f9b5d8a21fbab5'
DELIVERY_LIVE_HANDOFF = 'bf58aaf5822e2cbfd25f971e42fdbe21e87de409'

def delivery_live_contracts(git, base):
    parent = git('show', '-s', '--format=%P', DELIVERY_LIVE_HANDOFF).decode().strip()
    if parent != DELIVERY_LIVE_PARENT:
        raise ValueError('wrong live delivery contract parent')
    git('merge-base', '--is-ancestor', DELIVERY_RECOVERY_HANDOFF, DELIVERY_LIVE_PARENT)
    if git('diff', '--name-only', DELIVERY_RECOVERY_HANDOFF, DELIVERY_LIVE_PARENT, '--', *sorted(base)):
        raise ValueError('previous recovery contract changed')
    approved = {DELIVERY_PREFIX_CONTRACT, 'core/src/main/java/cc/contract/Types.java'}
    changed = set(git('diff', '--name-only', DELIVERY_LIVE_PARENT, DELIVERY_LIVE_HANDOFF).decode().splitlines())
    if changed != approved or not changed <= base:
        raise ValueError('unexpected live delivery contract change')

DELIVERY_CLOCK_PARENT = 'e7a77fcb960bfc860a65fe8ecc205f6cee1128f3'
DELIVERY_CLOCK_HANDOFF = 'b9cdcc6dbd8940a0e5dfe0dac225dac04a207cb5'

def delivery_live_clock_contract(git, base):
    parent = git('show', '-s', '--format=%P', DELIVERY_CLOCK_HANDOFF).decode().strip()
    if parent != DELIVERY_CLOCK_PARENT:
        raise ValueError('wrong live clock contract parent')
    git('merge-base', '--is-ancestor', DELIVERY_LIVE_HANDOFF, DELIVERY_CLOCK_PARENT)
    if git('diff', '--name-only', DELIVERY_LIVE_HANDOFF, DELIVERY_CLOCK_PARENT, '--', *sorted(base)):
        raise ValueError('previous live delivery contract changed')
    approved = {'core/src/main/java/cc/contract/Types.java'}
    changed = set(git('diff', '--name-only', DELIVERY_CLOCK_PARENT, DELIVERY_CLOCK_HANDOFF).decode().splitlines())
    if changed != approved or not changed <= base:
        raise ValueError('unexpected live clock contract change')

LEARNED_LIVE_TERMINAL_PARENT = '43e6f96c8acb22814b8da94bedc2a5ba6819537b'
LEARNED_LIVE_TERMINAL_HANDOFF = 'ba89d58c4d9476e511d667ec91a2172e08f35715'

def learned_live_terminal_contract(git, base):
    parent = git('show', '-s', '--format=%P', LEARNED_LIVE_TERMINAL_HANDOFF).decode().strip()
    if parent != LEARNED_LIVE_TERMINAL_PARENT:
        raise ValueError('wrong learned live terminal contract parent')
    git('merge-base', '--is-ancestor', DELIVERY_CLOCK_HANDOFF, parent)
    if git('diff', '--name-only', DELIVERY_CLOCK_HANDOFF, parent, '--', *sorted(base)):
        raise ValueError('previous live clock contract changed')
    approved = {DELIVERY_PREFIX_CONTRACT}
    changed = set(git('diff', '--name-only', parent, LEARNED_LIVE_TERMINAL_HANDOFF).decode().splitlines())
    if changed != approved or not changed <= base:
        raise ValueError('unexpected learned live terminal contract change')


LEARNED_RECOVERY_PARENT = '628881a99c852c103c7a361d9e8ceb32058db993'
LEARNED_RECOVERY_HANDOFF = '22f4d42352dcf9a507e4444a408176c004540205'

def learned_recovery_contract(git, base):
    parent = git('show', '-s', '--format=%P', LEARNED_RECOVERY_HANDOFF).decode().strip()
    if parent != LEARNED_RECOVERY_PARENT:
        raise ValueError('wrong learned recovery contract parent')
    git('merge-base', '--is-ancestor', LEARNED_LIVE_TERMINAL_HANDOFF, parent)
    if git('diff', '--name-only', LEARNED_LIVE_TERMINAL_HANDOFF, parent, '--', *sorted(base)):
        raise ValueError('previous learned live terminal contract changed')
    changed = set(git('diff', '--name-only', parent, LEARNED_RECOVERY_HANDOFF).decode().splitlines())
    if changed != {DELIVERY_PREFIX_CONTRACT} or not changed <= base:
        raise ValueError('unexpected learned recovery contract change')


def task_registry(root):
    def prior(path):
        return json.loads(subprocess.check_output(['git','show',TASK_PARENT+':'+path],cwd=root))
    inventory=prior('ci/boundaries.json')
    inventory['contracts'].extend(TASK_CONTRACTS)
    inventory['implementation'].extend(TASK_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',LOOKUP_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong task predecessor inventory')
    inventory['contracts'].extend(LOOKUP_CONTRACTS)
    inventory['implementation'].extend(LOOKUP_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',OBSERVATION_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong lookup predecessor inventory')
    inventory['contracts'].extend(OBSERVATION_CONTRACTS)
    inventory['implementation'].extend(OBSERVATION_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',SOURCE_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong observation predecessor inventory')
    inventory['contracts'].extend(SOURCE_CONTRACTS)
    inventory['implementation'].extend(SOURCE_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',MOTION_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong source predecessor inventory')
    inventory['contracts'].extend(MOTION_CONTRACTS)
    inventory['implementation'].extend(MOTION_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',HARVEST_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong harvest predecessor inventory')
    inventory['contracts'].extend(HARVEST_CONTRACTS)
    inventory['implementation'].extend(HARVEST_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',PICKUP_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong pickup predecessor inventory')
    inventory['contracts'].extend(PICKUP_CONTRACTS)
    inventory['implementation'].extend(PICKUP_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',INVENTORY_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong inventory predecessor source inventory')
    inventory['implementation'].extend(INVENTORY_SOURCES)
    if inventory!=json.loads(subprocess.check_output(['git','show',DEPOSIT_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong deposit predecessor source inventory')
    inventory['contracts'].append(DEPOSIT_CONTRACT)
    inventory['implementation'].extend(DEPOSIT_SOURCES)
    if inventory!=json.loads(subprocess.check_output(
            ['git','show',DELIVERY_PREFIX_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong delivery prefix predecessor source inventory')
    inventory['contracts'].append(DELIVERY_PREFIX_CONTRACT)
    inventory['implementation'].append(DELIVERY_PREFIX_CODEC)
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNING_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learning predecessor source inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/contract/Learning.java',
        'core/src/main/java/cc/research/generationrequest/Contract.java',
        'core/src/main/java/cc/research/generationrequest/Real.java',
        'core/src/main/java/cc/research/providers/LocalModel.java',
        LEARNING_ADAPTER,
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNED_EXECUTION_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learned execution predecessor source inventory')
    inventory['implementation'].append('core/src/main/java/cc/research/generationrequest/OrderedCursor.java')
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNED_MOTION_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learned motion predecessor source inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/execution/movement/Motion.java',
        'core/src/main/java/cc/execution/movement/Learned.java',
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNED_TRIAL_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learned trial predecessor source inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/contract/LearnedTrial.java',
        'core/src/main/java/cc/adapter/LearnedTrialJournal.java',
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNED_ARTIFACT_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learned artifact predecessor source inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/contract/LearnedArtifact.java',
        'core/src/main/java/cc/knowledge/artifactstore/LearnedCatalog.java',
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show',LEARNED_CUSTODY_PARENT+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong learned custody predecessor source inventory')
    inventory['implementation'].append('core/src/main/java/cc/execution/deposit/LearnedDeposit.java')
    if inventory != json.loads(subprocess.check_output(
            ['git','show','ba1cf482dca8201699d79554898ae4003dc09f44:ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong ordinary learned work predecessor source inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/contract/LearnedExecution.java',
        'core/src/main/java/cc/contract/LearnedWork.java',
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show','918343cbb14bfeecdf3a2fbc07c86537546cec5e:ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong native final waypoint predecessor source inventory')
    inventory['implementation'].extend((
        'fabric/src/main/java/cc/FabricPathArrival.java',
        'fabric/src/main/java/cc/mixin/PathArrivalMixin.java',
        'fabric/src/main/resources/cognitivecraft.mixins.json',
    ))
    if inventory != json.loads(subprocess.check_output(
            ['git','show','dec93be0980fbd82c6000996b3b61e0f07183feb:ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong paired source predecessor inventory')
    inventory['implementation'].append('core/src/main/java/cc/execution/deposit/BatchDeposit.java')
    if inventory != json.loads(subprocess.check_output(
            ['git','show','3a61203087ae0b570e11312dfc32c3b81deb22d6:ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong batch custody predecessor inventory')
    inventory['implementation'].append('core/src/main/java/cc/execution/movement/BatchRoute.java')
    if inventory != json.loads(subprocess.check_output(
            ['git','show','57a9ee5833928a7492613cfc7cd316dbdb55b75a:ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong native pickup reservation predecessor inventory')
    inventory['implementation'].extend((
        'fabric/src/main/java/cc/FabricPickupReservation.java',
        'fabric/src/main/java/cc/mixin/VillagerPickupMixin.java',
    ))
    inspection_parent = '7f4efcd17092979872758db7fee0980fe7247ebe'
    if inventory != json.loads(subprocess.check_output(
            ['git','show',inspection_parent+':ci/boundaries.json'],cwd=root)):
        raise ValueError('wrong inspection predecessor inventory')
    inventory['implementation'].extend((
        'core/src/main/java/cc/Preview.java',
        'core/src/main/java/cc/understanding/Real.java',
        'core/src/main/java/cc/research/Real.java',
        'core/src/main/java/cc/coordination/Real.java',
        'core/src/main/java/cc/execution/Real.java',
    ))
    if spec()!=inventory:
        raise ValueError('task source inventory changed')
    registry=prior('config/registry.json')
    registry['task_bindings']=[
        dict(id='1.1.5',name='BootstrapAuthority',path=TASK_SOURCES[1],operation='authorize',binding='REAL'),
        dict(id='adapter.World',name='World',path='fabric/src/main/java/cc/FabricWorld.java',operation='observe',binding='REAL')]
    if registry!=json.loads(subprocess.check_output(['git','show',LOOKUP_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong task predecessor bindings')
    sources=('core/src/main/java/cc/knowledge/Real.java',*LOOKUP_SOURCES)
    registry['lookup_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for path,(id,name,operation) in zip(sources,LOOKUP_OWNERS,strict=True)]
    if registry!=json.loads(subprocess.check_output(['git','show',OBSERVATION_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong lookup predecessor bindings')
    registry['observation_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in OBSERVATION_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',SOURCE_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong observation predecessor bindings')
    registry['source_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in SOURCE_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',MOTION_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong source predecessor bindings')
    registry['motion_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in MOTION_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',HARVEST_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong harvest predecessor bindings')
    registry['harvest_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in HARVEST_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',PICKUP_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong pickup predecessor bindings')
    registry['pickup_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in PICKUP_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',INVENTORY_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong inventory predecessor bindings')
    registry['inventory_read_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in INVENTORY_BINDINGS]
    if registry!=json.loads(subprocess.check_output(['git','show',DEPOSIT_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong deposit predecessor bindings')
    registry['deposit_bindings']=[dict(id=id,name=name,path=path,operation=operation,binding='REAL')
        for id,name,path,operation in DEPOSIT_BINDINGS]
    if registry != json.loads(subprocess.check_output(
            ['git','show',CUSTODY_COMPLETION_PARENT+':config/registry.json'],cwd=root)):
        raise ValueError('wrong custody completion predecessor bindings')
    registry['custody_completion_bindings'] = [
        dict(id='1.7.12', name='CustodyLedger', path=CUSTODY_COMPLETION_SOURCE, operation='completion', binding='REAL')]
    if registry != json.loads(subprocess.check_output(
            ['git','show',inspection_parent+':config/registry.json'],cwd=root)):
        raise ValueError('wrong inspection predecessor bindings')
    inspections = (
        ('1.1', 'Domain', 'core/src/main/java/cc/domain/Real.java', 'scope', 'REAL', 'REAL'),
        ('1.1.3', 'CitizenPolicy', 'core/src/main/java/cc/domain/Real.java', 'scopeCitizen', 'SIMULATED', 'UNAVAILABLE'),
        ('1.2', 'Understanding', 'core/src/main/java/cc/understanding/Real.java', 'interpret', 'REAL', 'REAL'),
        ('1.2.3', 'LanguageService', 'core/src/main/java/cc/understanding/Real.java', 'propose', 'SIMULATED', 'UNAVAILABLE'),
        ('1.3', 'Knowledge', 'core/src/main/java/cc/knowledge/Real.java', 'lookup', 'REAL', 'REAL'),
        ('1.3.3', 'Repository', 'core/src/main/java/cc/knowledge/Real.java', 'lookup', 'SIMULATED', 'UNAVAILABLE'),
        ('1.3.3', 'Repository', 'core/src/main/java/cc/knowledge/Real.java', 'publish', 'SIMULATED', 'UNAVAILABLE'),
        ('1.4', 'Resolver', 'core/src/main/java/cc/resolver/Real.java', 'resolve', 'REAL', 'REAL'),
        ('1.5', 'Research', 'core/src/main/java/cc/research/Real.java', 'evaluate', 'REAL', 'REAL'),
        ('1.5.3', 'Experiments', 'core/src/main/java/cc/research/Real.java', 'study', 'SIMULATED', 'UNAVAILABLE'),
        ('1.6', 'Coordination', 'core/src/main/java/cc/coordination/Real.java', 'assign', 'REAL', 'REAL'),
        ('1.6.3', 'JobService', 'core/src/main/java/cc/coordination/Real.java', 'coordinate', 'SIMULATED', 'UNAVAILABLE'),
        ('1.7', 'Execution', 'core/src/main/java/cc/execution/Real.java', 'execute', 'REAL', 'REAL'),
        ('1.7.3', 'Runtime', 'core/src/main/java/cc/execution/Real.java', 'perform', 'SIMULATED', 'UNAVAILABLE'),
    )
    registry['inspection_bindings'] = [
        dict(id=i, name=n, path=p, operation=op, binding=sim, production=live)
        for i,n,p,op,sim,live in inspections]
    if read('config/registry.json')!=registry:
        raise ValueError('task binding changed')
    groups=('task_bindings','lookup_bindings','observation_bindings','source_bindings',
            'motion_bindings','harvest_bindings','pickup_bindings','inventory_read_bindings','deposit_bindings',
            'custody_completion_bindings','inspection_bindings')
    for entry in (entry for group in groups for entry in registry[group]):
        path=root/entry['path']
        if path.is_symlink() or not path.is_file() or not re.search(r'\b'+entry['operation']+r'\s*\(',path.read_text()):
            raise ValueError('missing task operation')

    for entry in registry['lookup_bindings'][:2]:
        body=(root/entry['path']).read_text()
        if not re.search(r'\b'+entry['operation']+r'\(Context context,\s*Lookup\.',body):
            raise ValueError('missing lookup receiver')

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
        if '/src/main/' in path:current_source(path,(ROOT/path).read_text())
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
