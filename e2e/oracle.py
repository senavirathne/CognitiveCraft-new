import uuid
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
            ident=uuid.UUID(row[field])
            if ident in seen:raise ValueError('replay')
            seen.add(ident)
        if any(row[k]!=expected[k] for k in ('mode','result','owners')):raise ValueError('projection')
    return not wanted
