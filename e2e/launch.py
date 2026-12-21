import argparse,json,os,shutil,subprocess,uuid,zipfile
from pathlib import Path
from runtime import ROOT,SDK,common,server_cp

def jar(kind):
    client=kind=='client'
    observer=kind=='observer'
    folder=ROOT/'build'/kind
    folder.mkdir(exist_ok=True,parents=True)
    src=ROOT/('e2e/client/ClientDriver.java' if client else
              'e2e/client/HostObserver.java' if observer else 'fabric/src/gameTest/java/cc/ShellGameTests.java')
    cp=[SDK/'client26.jar'] if client else [ROOT/'fabric/build/libs/cognitivecraft.jar']
    cp+=common()+[SDK/'gametest.jar',*sorted((SDK/'lib').glob('*.jar'))]
    subprocess.run(['javac','-proc:none','-cp',os.pathsep.join(map(str,cp)),'-d',folder,src],check=True)
    if client:
        (folder/'fabric.mod.json').write_text(json.dumps(dict(schemaVersion=1,id='cc_driver',version='1.0.0',environment='client',entrypoints=dict(client=['cc.client.ClientDriver']))))
    elif observer:
        (folder/'fabric.mod.json').write_text(json.dumps(dict(schemaVersion=1,id='cc_observer',version='1.0.0',environment='server',entrypoints=dict(server=['cc.HostObserver']))))
    else:shutil.copy(ROOT/'fabric/src/gameTest/resources/fabric.mod.json',folder)
    subprocess.run(['jar','cf',ROOT/f'build/{kind}.jar','-C',folder,'.'],check=True)

def launch(kind,base,mode,port=25565,player='ProbeA'):
    game=base/'game'
    game.mkdir(parents=True,exist_ok=True)
    mods=game/'mods'
    mods.mkdir(exist_ok=True)
    shutil.copy(SDK/'fabric-api.jar',mods)
    java=['java','-XX:ActiveProcessorCount=2']
    if kind=='client':
        shutil.copy(ROOT/'build/client.jar',mods)
        os.environ['DISPLAY']=':97'
        display=subprocess.Popen(['Xvfb',':97','-ac','-screen','0','800x600x24','-nolisten','tcp','+extension','GLX','+render','-noreset'])
        import time
        deadline=time.monotonic()+10
        while not Path('/tmp/.X11-unix/X97').exists():
            if display.poll() is not None or time.monotonic()>deadline:raise RuntimeError('display')
            time.sleep(.05)
        java.extend(['-Djava.library.path='+str(SDK/'natives'),'-Dorg.lwjgl.librarypath='+str(SDK/'natives')])
        cp=[SDK/'client26.jar',*sorted((SDK/'client').glob('*.jar')),*common()]
        (game/'options.txt').write_text('renderDistance:3\nmaxFps:24\nguiScale:2\nenableVsync:false\nfullscreen:false\nsoundCategory_master:0.0\nonboardAccessibility:false\n')
        ident=uuid.UUID(bytes=__import__('hashlib').md5(('OfflinePlayer:'+player).encode()).digest(),version=3)
        index=json.loads((SDK/'version.json').read_text())['assetIndex']['id']
        args=['-Xmx640m','-cp',os.pathsep.join(map(str,cp)),'net.fabricmc.loader.impl.launch.knot.KnotClient','--quickPlayMultiplayer',os.environ['CC_ADDRESS'],'--username',player,'--uuid',ident.hex,'--accessToken','0','--version','26.3','--gameDir',str(game),'--assetsDir',str(SDK/'assets'),'--assetIndex',index,'--width','640','--height','480']
    else:
        shutil.copy(ROOT/'fabric/build/libs/cognitivecraft.jar',mods)
        (game/'eula.txt').write_text('eula=true\n')
        if os.environ.get('CC_ISOLATED')=='1':
            if kind=='server':
                java.append('-Dcc.telemetry='+str(base/'telemetry'))
            elif kind=='observer':
                shutil.copy(ROOT/'build/observer.jar',mods)
                java.append('-Dcc.observations='+str(base/'witness'))
            profiles=[]
            for name in ('ProbeA','ProbeB'):
                raw=__import__('hashlib').md5(('OfflinePlayer:'+name).encode()).digest()
                profiles.append(dict(name=name,uuid=str(uuid.UUID(bytes=raw,version=3))))
            (game/'whitelist.json').write_text(json.dumps(profiles))
        ip='0.0.0.0' if os.environ.get('CC_ISOLATED')=='1' else '127.0.0.1'
        (game/'server.properties').write_text(f'server-ip={ip}\nserver-port={port}\nonline-mode=false\nwhite-list=true\nenforce-secure-profile=false\nspawn-protection=0\nview-distance=3\nsimulation-distance=3\ngenerate-structures=false\nlevel-type=minecraft:flat\ndifficulty=peaceful\nmax-players=2\n')
        if kind in ('native','timing'):
            for item in (SDK/'gametest.jar',ROOT/'build/native.jar'):shutil.copy(item,mods)
        if kind=='timing':
            with (game/'server.properties').open('a') as f:f.write('pause-when-empty-seconds=-1\n')
            java.append('-Dcc.samples='+str(base/'samples.ns'))
        if kind=='native':
            java+=['-Dfabric-api.gametest','-Dfabric-api.gametest.report-file='+str(base/'native.xml')]
        args=['-Xmx1536m','-Dcc.mode='+mode,'-Dcc.ticks=20' if kind=='observer' else '-Dcc.ticks=4','-cp',os.pathsep.join(map(str,server_cp())),'net.fabricmc.loader.impl.launch.knot.KnotServer','nogui']
    os.chdir(game)
    os.execvp('java',java+args)

if __name__=='__main__':
    launch(os.environ['CC_KIND'],Path('/run/cc'),os.environ['CC_MODE'],player=os.environ.get('CC_PLAYER','ProbeA'))
