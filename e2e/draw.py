import random
from ci.derive import cases,matrix
def plan(seed):
    rows=[]
    for item,mode in matrix(cases()):
        preview=mode=='simulation'
        owners=item['owners'] if preview else item['owners'][:1]
        rows.append(dict(key=f"{item['id']}/{mode}/{seed}/1",case=item['id'],mode=mode,
                         operation=item['operation'],owners=owners,
                         result='done (simulated)' if preview else 'not available yet: '+owners[0]))
    random.Random(seed).shuffle(rows)
    return rows
