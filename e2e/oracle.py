import collections
import hashlib
import hmac
import json
import math
import re
import uuid
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
PREVIEW={('Resolver','Research'),('Research','Execution'),('Research','Coordination'),('Knowledge','Coordination')}
METHODS=dict(Domain='scope',Understanding='interpret',Knowledge='lookup',Resolver='resolve',
             Research='evaluate',Coordination='assign',Execution='execute')

def require(condition):
    if not condition:raise ValueError('invalid telemetry evidence')

def identifier(value):
    return isinstance(value,str) and re.fullmatch('[a-f0-9]{64}',value) is not None

def opaque(key,value):
    require(len(key)==32 and str(uuid.UUID(value))==value)
    return hmac.digest(key,value.encode('ascii'),'sha256').hex()

def private(message,foreign):
    if not message or any(message in line for line in foreign):
        raise ValueError('missing or leaked reply')

def compare(plan,rows):
    wanted={v['key']:v for v in plan}
    if not plan or len(wanted)!=len(plan) or len(rows)!=len(plan):
        raise ValueError('membership')
    seen=set()
    for row in rows:
        expected=wanted.pop(row.get('key'),None)
        if not expected or row.get('source')!='client':raise ValueError('unrecognized observation')
        for field in ['run','trace']:
            ident=row[field]
            if not identifier(ident) or ident in seen:raise ValueError('replay')
            seen.add(ident)
        if any(row[k]!=expected[k] for k in ('mode','result','owners')):raise ValueError('projection')
    return not wanted

def read_events(path):
    require(path.is_file() and not path.is_symlink() and path.stat().st_size<=1_000_000)
    with path.open('rb') as stream:
        raw=stream.read(1_000_001)
    require(len(raw)<=1_000_000 and raw.endswith(b'\ndrops\t0\n'))
    lines=raw.decode('ascii').split('\n')[:-2]
    require(0<len(lines)<=1500)
    records=[]
    for line in lines:
        fields=line.split('\t')
        require(len(fields)=={'Span':15,'Decision':11}.get(fields[0]) and fields[1]=='1')
        require(identifier(fields[2]) and identifier(fields[3]))
        records.append((fields[2],fields[3],[fields[0],*fields[4:]]))
    return records

def exported(folder,prior):
    require(folder.is_dir() and not folder.is_symlink())
    paths=set(folder.glob('events-*.tsv'))-prior
    require(len(paths)==1)
    path=paths.pop()
    prior.add(path)
    return read_events(path)

def join(observed,first,restarted):
    chains={}
    index={}
    for key,(run,trace,owners) in observed.items():
        require(run not in index)
        index[run]=key
        chains[key]=dict(run=run,trace=trace,events=[])
    for boot,records in enumerate((first,restarted)):
        for run,trace,event in records:
            require(run in index)
            chain=chains[index[run]]
            require(trace==chain['trace'])
            if boot:
                require('restore' not in chain)
                chain['restore']=event
            else:chain['events'].append(event)
    for key,chain in chains.items():
        require([e[3] for e in chain['events'] if e[0]=='Span']==observed[key][2])
    return chains

def audit(chains,rows,cost,seen=None):
    from e2e import draw
    plan={r['key']:r for r in draw.plan(17)}
    clients={r['key']:r for r in rows}
    require(len(clients)==len(rows)==108 and clients.keys()==plan.keys())
    for mode in ('production','simulation'):
        plan['chat/'+mode]=dict(mode=mode,owners=['Understanding'],operation='freeText')
    strategy=next(r for r in plan.values() if r['mode']=='simulation' and r['operation']=='strategy')
    plan['cancel/simulation']=strategy
    require(isinstance(chains,dict) and chains.keys()==plan.keys())
    require(isinstance(cost,dict) and set(cost)=={'ticks','on_ns','off_ns'})
    require(all(type(v) is int and 0<v<10**12 for v in cost.values()))
    require(cost['ticks']==3600 and cost['on_ns']-cost['off_ns']<cost['ticks']*1_000_000)
    schema=json.loads((ROOT/'config/telemetry.json').read_bytes())
    registry=json.loads((ROOT/'config/registry.json').read_bytes())
    declared={r['id']+'.'+point for r in registry['entries'] for point in r['decision_points']}
    counts=collections.Counter()
    edges=collections.Counter()
    if seen is None:seen=set()
    def fresh(item):
        require(identifier(item) and item not in seen)
        seen.add(item)
    for key,expected in plan.items():
        chain=chains[key]
        require(isinstance(chain,dict) and set(chain)=={'run','trace','events','restore'})
        run,trace=chain['run'],chain['trace']
        fresh(run)
        fresh(trace)
        if key in clients:
            require((run,trace)==(clients[key]['run'],clients[key]['trace']))
        mode=expected['mode']
        sim=mode=='simulation'
        flag=str(sim).lower()
        events=chain['events']
        require(isinstance(events,list) and 5<=len(events)<=20)
        todo=iter(events)
        def decision(name,selected,reason,restore=False):
            owner,point=name.split('.')
            data=chain['restore'] if restore else next(todo,None)
            require(data==['Decision',owner,point,','.join(schema['choices'][name]),selected,reason,'1',flag])
            counts[name]+=1
        decision('Lifecycle.admission','accept','NONE')
        decision('CognitiveCraft.operation',expected['operation'],'CHAT' if key.startswith('chat/') else 'COMMAND')
        decision('Composition.modeGuard',mode.upper(),'SERVER')
        cancel=key=='cancel/simulation'
        owners=expected['owners']
        if cancel:
            # Cancellation can arrive between any two stages, before completion.
            require(len(events)%2==0 and (len(events)-6)//2<len(owners))
            owners=owners[:(len(events)-6)//2]
        parent,previous=trace,None
        for owner in owners:
            binding='SIMULATED' if sim else 'UNAVAILABLE'
            decision('Composition.binding',binding,owner)
            span=next(todo,None)
            require(isinstance(span,list) and len(span)==12)
            fresh(span[1])
            preview=(previous,owner) in PREVIEW
            if preview:edges[previous+'>'+owner]+=1
            require(span[:8]==['Span',span[1],parent,owner,'1',binding,METHODS[owner],'0'])
            require(span[9:]==['ready' if sim else 'halt',flag,str(preview).lower()])
            duration=span[8]
            require(isinstance(duration,str) and len(duration)<=32 and re.fullmatch(r'[0-9]+(?:\.[0-9]+)?(?:E-?[0-9]+)?',duration))
            require(math.isfinite(float(duration)) and 0<float(duration)<60_000)
            previous,parent=owner,span[1]
        if cancel:decision('Lifecycle.cancel','cancel','CANCELLED')
        outcome='CANCELLED' if cancel else 'PREVIEW_COMPLETE' if sim else 'UNAVAILABLE'
        reason='CANCELLED' if cancel else 'NONE' if sim else 'UNSUPPORTED_RUNTIME'
        decision('Lifecycle.terminal',outcome,reason)
        decision('CognitiveCraft.finish','closed',outcome)
        require(list(todo)==[])
        decision('Lifecycle.recover','restore',outcome,True)
    require(set(edges)=={a+'>'+b for a,b in PREVIEW})
    require(set(counts)==set(schema['choices']) and set(counts)<=declared)
    return dict(counts=dict(counts),preview=dict(edges),unexercised=sorted(declared-set(counts)))
