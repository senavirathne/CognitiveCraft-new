import pathlib,sys,unittest,uuid
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parents[2]))
from e2e import oracle,draw

class Observations(unittest.TestCase):
    def test_independent(self):
        plan=draw.plan(17)
        self.assertEqual(len(plan),108)
        self.assertEqual(plan,draw.plan(17))
        self.assertNotEqual(plan,draw.plan(18))
        rows=[dict(key=r['key'],run=str(uuid.uuid4()),trace=str(uuid.uuid4()),owners=r['owners'],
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
