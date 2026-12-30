import concurrent.futures,hashlib,json,os,shutil,subprocess,sys,zipfile
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
SDK=ROOT/'build/sdk'
LOCK=json.loads((ROOT/'ci/requirements.json').read_text())
def obtain(name,url,expected,algo='sha256'):
    p=SDK/name
    p.parent.mkdir(exist_ok=True,parents=True)
    def valid():
        return p.is_file() and hashlib.new(algo,p.read_bytes()).hexdigest()==expected
    if not valid():
        subprocess.run(['curl','-fsSL','--max-time','180',url,'-o',str(p)],check=True)
    if not valid():raise ValueError(name)
    return p
def pool(args):
    with concurrent.futures.ThreadPoolExecutor(8) as exe:
        list(exe.map(lambda a:obtain(*a),args))
def prepare():
    pool([(k,*v) for k,v in LOCK['downloads'].items()])
    for jar,parts in [('server26.jar',['versions','libraries']),('fabric-api.jar',['jars'])]:
        with zipfile.ZipFile(SDK/jar) as z:
            for entry in z.namelist():
                if entry.endswith('.jar') and entry.split('/')[1] in parts:
                    p=SDK/'lib'/Path(entry).name
                    p.parent.mkdir(exist_ok=True)
                    p.write_bytes(z.read(entry))
def client_asset_hashes(index):
    # Headless verification uses visual assets and fonts, with audio disabled.
    audio_suffixes = {'.aac', '.aif', '.aiff', '.flac', '.m4a', '.mid', '.midi',
                      '.mp3', '.oga', '.ogg', '.opus', '.wav', '.wma'}
    required = set()
    audio = set()
    for name, entry in index['objects'].items():
        resource = Path(name.lower())
        if {'music', 'sounds'}.intersection(resource.parts[:-1]) or resource.suffix in audio_suffixes:
            audio.add(entry['hash'])
        else:
            required.add(entry['hash'])
    return sorted(required - audio)
def clients():
    h=LOCK['version_sha1']
    meta=json.loads(obtain('version.json',f'https://piston-meta.mojang.com/v1/packages/{h}/26.3.json',h,'sha1').read_bytes())
    shared=[]
    for item in meta['libraries']:
        if 'rules' in item and not any(r['action']=='allow' and r.get('os',{}).get('name','linux')=='linux' and r.get('os',{}).get('arch','x86_64') in ('x86_64','amd64') for r in item['rules']):continue
        obj=item['downloads'].get('artifact')
        if obj:shared.append(('client/'+Path(obj['path']).name,obj['url'],obj['sha1'],'sha1'))
    c=meta['downloads']['client']
    pool(shared+[('client26.jar',c['url'],c['sha1'],'sha1')])
    idx=meta['assetIndex']
    asset=json.loads(obtain('assets/indexes/'+idx['id']+'.json',idx['url'],idx['sha1'],'sha1').read_bytes())
    hashes=client_asset_hashes(asset)
    pool([('assets/objects/'+h[:2]+'/'+h,'https://resources.download.minecraft.net/'+h[:2]+'/'+h,h,'sha1') for h in hashes])
    native=SDK/'natives'
    native.mkdir(exist_ok=True)
    for lib in (SDK/'client').glob('*natives-linux*.jar'):
        with zipfile.ZipFile(lib) as z:
            for name in z.namelist():
                if '.so' in Path(name).name:
                    (native/Path(name).name).write_bytes(z.read(name))
    return idx['id']
def common():
    return [SDK/k for k in LOCK['downloads'] if k.startswith(('asm-','sponge-','fabric-loader'))]
def server_cp():
    return common()+[p for p in (SDK/'lib').glob('*.jar') if not p.name.startswith('fabric-')]
if __name__=='__main__':
    prepare()
    if '--clients' in sys.argv:clients()
