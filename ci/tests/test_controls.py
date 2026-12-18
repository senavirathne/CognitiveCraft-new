import copy, io, json, pathlib, secrets, sys, unittest, zipfile
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[2]))
from ci import derive, limits, verify

class Controls(unittest.TestCase):
    def test_members(self):
        rows=derive.cases()
        self.assertEqual(len(derive.matrix(rows)),108)
        for data in [rows[:-1], rows+[rows[0]],list(reversed(rows))]:
            self.assertRaises(ValueError,derive.matrix,data)
        data=copy.deepcopy(rows)
        next(r for r in data if r['pair'])['pair'].pop()
        self.assertRaises(ValueError,derive.matrix,data)

    def test_identity(self):
        key=secrets.token_bytes(32)
        d=dict(repo=1,head_repo=1,sha='a'*40,tree='b'*40,workflow='fast',event='push',
               attempt=1,job=10,done=True,artifact='d'*64,protected='e'*64)
        sig=verify.test_mac(d,key)
        self.assertEqual('synthetic',verify.rehearse(d,d,key,sig,set()))
        self.assertRaises(ValueError,verify.rehearse,d,d,key,'forged',set())
        self.assertRaises(ValueError,verify.rehearse,d,d,key,sig,{(10,1)})
        for field,bad in dict(head_repo=2,sha='b'*40,done=False,summary='success',attempt=2,protected='c'*64).items():
            mutant=d|{field:bad}
            self.assertRaises(ValueError,verify.rehearse,mutant,d,key,verify.test_mac(mutant,key),set())

    def test_archive(self):
        for name,raw in [('../a','{}'),('evidence.json','{"a":1,"a":2}'),('b','{}')]:
            buf=io.BytesIO()
            with zipfile.ZipFile(buf,'w') as z:z.writestr(name,raw)
            self.assertRaises(ValueError,verify.unpack,buf.getvalue())

    def test_boundary(self):
        spec=limits.spec()
        paths=set(spec['setup'])|{'readme.md'}
        limits.paths(paths,'setup')
        for path in ('core/src/main/java/cc/domain/deeper/Test.java','data/key','README.md'):
            self.assertRaises(ValueError,limits.paths,paths|{path},'setup')
        self.assertRaises(ValueError,limits.paths,paths-{'build.gradle'},'setup')
        self.assertRaises(ValueError,limits.source,'core/src/main/java/cc/domain/A.java','import cc.knowledge.Knowledge;')
        self.assertRaises(ValueError,limits.source,'fabric/src/main/resources/test.json','minecraft:stone')
        self.assertRaises(ValueError,limits.source,'core/src/main/java/A.java','System.out.println(rawChat);')

    def test_frozen_contracts(self):
        import subprocess
        import tempfile
        from unittest.mock import patch

        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            def git(*args):
                return subprocess.check_output(['git', *args], cwd=root, text=True).strip()
            git('init', '--quiet')
            def save(name):
                git('add', '.')
                git('-c', 'user.email=fixture@example.invalid', '-c', 'user.name=fixture',
                    '-c', 'commit.gpgsign=false', 'commit', '-qm', name)
                return git('rev-parse', 'HEAD')
            (root / 'base').write_text('setup')
            base = save('base')
            (root / 'api').write_text('declarations')
            save('api')
            (root / 'test').write_text('assertions')
            handoff = save('red')
            (root / 'product').write_text('implementation')
            save('product')
            paths = ['api', 'test']
            with patch.object(limits, 'HANDOFF', handoff):
                limits.frozen_contracts(root, 'HEAD', paths)
                with self.assertRaisesRegex(ValueError, 'ancestor'):
                    limits.frozen_contracts(root, base, paths)
                with self.assertRaisesRegex(ValueError, 'manifest'):
                    limits.frozen_contracts(root, 'HEAD', paths[:1])
                for path in paths:
                    target = root / path
                    before = target.read_bytes()
                    target.write_bytes(before + b' changed')
                    with self.assertRaisesRegex(ValueError, 'bytes changed'):
                        limits.frozen_contracts(root, 'HEAD', paths)
                    target.write_bytes(before)
                (root / 'test').write_text('weaker')
                save('edited assertion')
                with self.assertRaisesRegex(ValueError, 'committed contract changed'):
                    limits.frozen_contracts(root, 'HEAD', paths)
