import hashlib,json
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
def read(path):
    return json.loads((ROOT/path).read_bytes())
def cases():
    return read('e2e/scenarios.json')
def matrix(rows):
    spec=read('ci/suites.json')
    raw=json.dumps(rows,sort_keys=True,separators=(',',':')).encode()
    if hashlib.sha256(raw).hexdigest()!=spec['caseHash'] or len({r['id'] for r in rows})!=54:
        raise ValueError('scenario drift')
    return [(r,m) for r in rows for m in spec['modes']]
