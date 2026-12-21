"""Additional observations in a fresh world. No IDs or player messages leave this harness."""
import hashlib
import re
import struct
import uuid

from e2e import oracle


def require(ok):
    if not ok:
        raise ValueError('client control mismatch')


def stored(path,mode,run,trace):
    # Observe the real journal independently before reconnect. A v1 terminal has no credited effects.
    if not path.is_file():
        return False
    require(not path.is_symlink() and 128 <= path.stat().st_size <= 65536)
    data=path.read_bytes()
    require(hashlib.sha256(data[:-32]).digest()==data[-32:])
    require(data[:4]==struct.pack('>I',1))
    principal=uuid.UUID(bytes=hashlib.md5(b'OfflinePlayer:ProbeA').digest(),version=3)
    require(data[20:36]==principal.bytes)
    label=mode.upper().encode()
    require(data[52:54+len(label)]==struct.pack('>H',len(label))+label)
    fields=54+len(label)
    rev=struct.unpack_from('>q',data,fields+16)[0]
    require(data[fields+24:fields+56]==uuid.UUID(run).bytes+uuid.UUID(trace).bytes)
    require(rev in (1,2))
    return rev==2


def exercise(private,mode,docker,send,lines,wait,observe):
    def witness(prefix):
        path=private/'server/witness'
        def received():
            if not path.is_file():
                return None
            return next((s for s in path.read_text().splitlines() if s.startswith(prefix)),None)
        return wait(received,60).split()

    def submit(command):
        text=send('first',command,'accepted run ')
        run=text.split('accepted run ')[1].split()[0]
        require(str(uuid.UUID(run))==run)
        return run

    def terminal(run,first,status=False):
        result='done (simulated)' if mode=='simulation' else 'not available yet: '+first
        prefix=result+' run '+run+' trace='
        if status:
            # Only the reply to this query may establish recovery.
            message=send('first','/cc status '+run,prefix)
            require(message.startswith(prefix))
        else:
            message=wait(lambda:next((x for x in lines('first') if x.startswith(prefix)),None),30)
        trace=re.search(r'trace=([0-9a-f-]{36})',message).group(1)
        return message,trace,result

    def suggestions(client,op):
        value=send(client,'!suggest /cc '+op+' ','SUGGEST ')
        require(value.startswith('SUGGEST '))
        return value[8:].split(',') if value[8:] else []

    out={}
    controls={}
    for phase in ('prefilled','empty'):
        witness('READY '+phase)
        run=submit('/cc request work example:task count=2')
        message,trace,result=terminal(run,'Domain')
        row=witness('INVENTORY '+phase+' ')
        require(row[2:4]==[run,trace] and len(row)==8)
        before,after,confirmed,receipts=map(int,row[4:])
        require(before==after==(2 if phase=='prefilled' else 0) and confirmed==receipts==0)
        token,link,owners=observe(phase,run,message)
        out[phase]=dict(run=token,trace=link,owners=owners,result=result,before=before,
                        after=after,confirmed=confirmed,receipts=receipts)
        controls[run]=trace

    witness('READY reconnect')
    run=submit('!leave /cc request strategy example:task')
    wait(lambda:'DISCONNECTED' in lines('first'),15)
    _,admitted,link=witness('ACTIVE_AT_LEAVE ')
    require(admitted==run)
    saved=private/'server/game/world/cognitivecraft'/mode/(run+'.run')
    wait(lambda:stored(saved,mode,run,link),30)
    docker('stop','-t','3','first')
    old=lines('first')
    require(sum(run in x for x in old)==1 and 'accepted run '+run in old)
    require(all(link not in x for x in old))
    (private/'first/input').unlink()
    (private/'first/output').rename(private/'first/expired')
    docker('up','-d','--force-recreate','--no-deps','first')
    wait(lambda:'CONNECTED' in lines('first'),240)
    _,current,trace=witness('RETURNED ')
    require((current,trace)==(run,link))
    require(all(run not in x and trace not in x for x in lines('first')))
    for verb in ('status','cancel'):
        require(not suggestions('second',verb))
        for target in (run,str(uuid.uuid4())):
            require(send('second','/cc '+verb+' '+target,'run unavailable')=='run unavailable')
    require(run in suggestions('first','status'))
    require(not suggestions('first','cancel'))
    require(all('trace=' not in x and (run not in x or x.startswith('SUGGEST ')) for x in lines('first')))
    message,recovered,result=terminal(run,'Understanding',status=True)
    require(recovered==trace and sum(trace in x for x in lines('first'))==1)
    returned=trace
    token,opaque,owners=observe('reconnect',run,message)
    controls[run]=trace
    out['reconnect']=dict(run=token,trace=opaque,owners=owners,result=result,active_at_leave=True,
                          old_replies=0,foreign_replies=0,foreign_suggestions=0,foreign_denials=4,
                          owner_suggestion=True,session_changed=True)

    for text in ('please tell @cc hello','@cc'):
        since=len(lines('second'))
        send('first',text,text)
        wait(lambda:any(x.endswith(' '+text) for x in lines('second')[since:]),15)
    since=len(lines('second'))
    chat={}
    for name,command in [('addressed_ids','@cc hello'),('direct_ids','/cc ask hello')]:
        run=submit(command)
        message,trace,_=terminal(run,'Understanding')
        token,opaque,owners=observe(command,run,message)
        require(owners==['Understanding'])
        chat[name]=[token,opaque]
        controls[run]=trace
    # sendChat supplies the trailing space directly, bypassing chat-screen trimming.
    require(send('first','@cc ','request rejected: REQUEST_INVALID')=='request rejected: REQUEST_INVALID')
    send('first','controls finished','controls finished')
    wait(lambda:any('controls finished' in x for x in lines('second')[since:]),15)
    foreign=lines('second')
    require(sum('run unavailable' in x for x in foreign)==4)
    require(sum('accepted run ' in x for x in lines('first'))==2)
    for row in foreign[since:]:
        require('@cc' not in row and 'REQUEST_INVALID' not in row)
    require(sum(returned in x for x in lines('first'))==1)
    public=foreign+(private/'server/game/logs/latest.log').read_text(errors='replace').splitlines()
    for marker in ('accepted run ','done (simulated)','not available yet:','request rejected:',
                   'cancelled run ','trace=','example:task'):
        oracle.private(marker,public)
    for key,value in controls.items():
        oracle.private(key,public)
        oracle.private(value,public)
        require(stored(saved.with_name(key+'.run'),mode,key,value))
    require(len(list(saved.parent.glob('*.run')))==len(controls)==5)
    out['chat']=dict(public=2,blank_rejected=1,blank_source='client',addressed=1,direct=1,**chat)
    return out
