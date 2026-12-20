import pathlib,sys,unittest,secrets
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[2]))
from e2e import oracle,draw

class Observations(unittest.TestCase):
    def test_independent(self):
        plan=draw.plan(17)
        self.assertEqual(len(plan),108)
        self.assertEqual(plan,draw.plan(17))
        self.assertNotEqual(plan,draw.plan(18))
        rows=[dict(key=r['key'],run=secrets.token_hex(32),trace=secrets.token_hex(32),owners=r['owners'],
                   result=r['result'],mode=r['mode'],source='client') for r in plan]
        self.assertTrue(oracle.compare(plan,rows))
        for mutant in (rows[:-1],rows+[rows[0]],[rows[0]|dict(source='console')]+rows[1:],
                       [rows[0]|dict(run=rows[1]['run'])]+rows[1:],
                       [rows[0]|dict(trace=rows[1]['trace'])]+rows[1:],
                       [rows[0]|dict(result='success')]+rows[1:]):
            self.assertRaises(ValueError,oracle.compare,plan,mutant)

    def test_chat(self):
        self.assertRaises(ValueError,oracle.private,'accepted run 101',['accepted run 101'])
        self.assertRaises(ValueError,oracle.private,'',['private'])

    def test_recorder_input(self):
        from tempfile import TemporaryDirectory
        with TemporaryDirectory() as d:
            folder=pathlib.Path(d)
            key=b'k'*32
            path=folder/'events-00000000-0000-0000-0000-000000000001.tsv'
            row='Decision\t1\t'+'1'*64+'\t'+'2'*64+'\tLifecycle\tadmission\taccept,reject\taccept\tNONE\t1\tfalse\n'
            for invalid in (row,row+'drops\t1\n',row+'drops\t0\nraw\n',row.replace('Decision','Unknown')+'drops\t0\n'):
                path.write_text(invalid)
                self.assertRaises(ValueError,oracle.read_events,path)
            path.write_text(row+'drops\t0\n')
            self.assertEqual(len(oracle.read_events(path)),1)
            link=folder/'link'
            link.symlink_to(path)
            self.assertRaises(ValueError,oracle.read_events,link)
            self.assertNotEqual(oracle.opaque(key,'00000000-0000-0000-0000-000000000001'),
                                oracle.opaque(b'x'*32,'00000000-0000-0000-0000-000000000001'))
