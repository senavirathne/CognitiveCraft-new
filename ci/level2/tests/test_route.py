"""Exercise the versioned route with the unchanged hosted-evidence fixtures."""
import base64
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from ci import limits, verify
from ci.level2 import route
from ci.tests.test_controls import Hub


class Service(Hub):
    def __init__(self):
        super().__init__()
        settings = limits.spec()
        l1_branch = self.branch
        self.branch = 'trial/level2-fixture'
        self.approved = '4' * 40
        self.l1_commit = '5' * 40
        self.handoff = '6' * 40
        l1_tree = dict(self.trees[self.commits[self.sha]])
        self.commits.update({self.approved: '7' * 40, self.l1_commit: '8' * 40, self.handoff: '9' * 40})
        self.trees[self.commits[self.l1_commit]] = l1_tree
        current = self.trees[self.commits[self.sha]]
        groups = {name: list(paths) for name, paths in settings.items()}
        new_path = 'core/src/main/java/cc/contract/Successor.java'
        groups['contracts'].append(new_path)
        current[new_path] = ('100644', 'e' * 40)
        boundary = verify.canonical(groups)
        self.boundary = route.blob_id(boundary)
        self.boundary_raw = boundary
        current['ci/boundaries.json'] = ('100644', self.boundary)
        self.trees[self.commits[self.handoff]] = dict(current)
        paths = {name: {path: list(current[path]) for path in items} for name, items in groups.items()}
        paths['setup']['readme.md'] = list(current['readme.md'])
        overrides = {name: ['100644', 'f' * 40]
                     for name in (route.ADDED_SETUP | route.VERSIONED_SETUP) - {route.MANIFEST}}
        self.policy = dict(
            version=route.VERSION, phase='prepared', repository=verify.REPO, setup_base=self.main,
            setup_overrides=overrides,
            signed_level1=dict(ref=l1_branch, commit=self.l1_commit, tree=self.commits[self.l1_commit],
                               handoff=verify.HANDOFF),
            candidate=dict(ref=self.branch, commit=self.sha, tree=self.commits[self.sha]),
            contract_handoff=self.handoff, paths=paths, jar_sha256=self.JAR,
        )
        for runs in self.runs.values():
            for item in runs:
                if item['head_branch'] == l1_branch:
                    item['head_branch'] = self.branch
                item['workflow_id'] = 17
        self.trigger = self.mine('fast')[-1]
        self.live = self.approved
        self.reject_ancestry = set()
        self.install()

    def install(self):
        self.raw = verify.canonical(self.policy)
        projected = self.trees[self.commits[self.main]] | route.versions(self.policy['setup_overrides'])
        projected[route.MANIFEST] = ('100644', route.blob_id(self.raw))
        self.trees[self.commits[self.approved]] = projected
        return self.raw

    def get(self, path):
        if path == 'git/ref/heads/main':
            return {'object': {'sha': self.live}}
        if path == 'git/ref/heads/' + self.policy['signed_level1']['ref']:
            return {'object': {'sha': self.l1_commit}}
        if path == 'git/blobs/' + self.boundary:
            return {'sha': self.boundary, 'encoding': 'base64',
                    'content': base64.b64encode(self.boundary_raw).decode('ascii')}
        if path in self.reject_ancestry:
            return {'status': 'diverged'}
        if path.startswith('actions/runs/') and path.count('/') == 2:
            run_id = int(path.rsplit('/', 1)[1])
            return next(dict(r) for runs in self.runs.values() for r in runs if r['id'] == run_id)
        return super().get(path)

    def event(self):
        return {'repository': {'id': verify.REPO}, 'workflow_run': dict(self.trigger)}

    def inspect(self, event=None, raw=None):
        with patch.object(verify, 'get', self.get), patch.object(verify, 'download', self.download):
            return route.inspect(event or self.event(), self.approved, raw or self.raw)


class Route(unittest.TestCase):
    def setUp(self):
        self.service = Service()

    def test_exact_route_and_all_four_inherited_suites(self):
        status, result = self.service.inspect()
        self.assertEqual(status, 'inherited-suites-verified')
        self.assertEqual((result['candidate'], result['tree']), (
            self.service.sha, self.service.commits[self.service.sha]))
        self.assertEqual(result['manifest_sha256'], hashlib.sha256(self.service.raw).hexdigest())
        self.assertEqual(set(result['suites']), {'fast', 'native', 'e2e', 'gameplay'})
        self.assertEqual(len({suite['run'] for suite in result['suites'].values()}), 4)

    def test_unauthorized_setup_and_stale_manifest(self):
        service = self.service
        raw = verify.canonical(dict(service.policy, phase='qualification'))
        with self.assertRaisesRegex(ValueError, 'setup changed'):
            service.inspect(raw=raw)
        service.live = service.main
        with self.assertRaisesRegex(ValueError, 'unapproved trusted setup'):
            service.inspect()

    def test_setup_changes_outside_projection(self):
        service = self.service
        tree = service.trees[service.commits[service.approved]]
        tree['readme.md'] = ('100644', '0' * 40)
        with self.assertRaisesRegex(ValueError, 'setup changed'):
            service.inspect()

    def test_wrong_branch_yields_no_credit(self):
        self.service.trigger['head_branch'] = 'unapproved'
        self.assertEqual(self.service.inspect(), ('unrelated', None))

    def test_wrong_handoff_and_contract_bytes(self):
        service = self.service
        wrong = verify.canonical(dict(service.policy, contract_handoff=verify.HANDOFF))
        with self.assertRaisesRegex(ValueError, 'own route and contract handoff'):
            service.inspect(raw=wrong)
        service.reject_ancestry.add(f'compare/{service.handoff}...{service.sha}?per_page=1')
        with self.assertRaisesRegex(ValueError, 'wrong Level 2 contract ancestry'):
            service.inspect()
        service.reject_ancestry.clear()
        changed = next(iter(service.policy['paths']['contracts']))
        service.trees[service.commits[service.handoff]][changed] = ('100755', 'e' * 40)
        with self.assertRaisesRegex(ValueError, 'frozen Level 2 contracts'):
            service.inspect()

    def test_missing_frozen_path_cannot_be_reclassified(self):
        service = self.service
        removed = next(iter(service.policy['paths']['contracts']))
        service.policy['paths']['implementation'][removed] = service.policy['paths']['contracts'].pop(removed)
        service.install()
        with self.assertRaisesRegex(ValueError, 'independently frozen path inventory'):
            service.inspect()

    def test_wrong_candidate_and_setup_mode(self):
        service = self.service
        service.ref = '0' * 40
        with self.assertRaisesRegex(ValueError, 'pinned route moved'):
            service.inspect()
        service.ref = service.sha
        candidate = service.trees[service.commits[service.sha]]
        candidate['readme.md'] = ('100755', candidate['readme.md'][1])
        with self.assertRaisesRegex(ValueError, 'candidate tree or path inventory'):
            service.inspect()
        service.trigger['head_sha'] = '0' * 40
        for job in service.jobs[service.trigger['id']]:
            job['head_sha'] = '0' * 40
        with self.assertRaisesRegex(ValueError, 'different candidate'):
            service.inspect()

    def test_altered_evidence_or_missing_protected_tests(self):
        service = self.service
        run = service.mine('native')[-1]['id']
        item = service.artifacts[run][0]
        item['digest'] = 'sha256:' + '0' * 64
        with self.assertRaisesRegex(ValueError, 'invalid evidence'):
            service.inspect()
        evidence = verify.entries(service.zips[item['id']], verify.EVIDENCE['native'])
        tests = json.loads(evidence['tests.json'])
        tests['tests'].pop(next(iter(tests['tests'])))
        evidence['tests.json'] = verify.canonical(tests)
        service.pack(run, evidence)
        updated = service.artifacts[run][0]
        updated['digest'] = 'sha256:' + hashlib.sha256(service.zips[updated['id']]).hexdigest()
        with self.assertRaises(ValueError):
            service.inspect()

    def test_incomplete_suite_stays_pending(self):
        self.service.runs['gameplay'].clear()
        self.assertEqual(self.service.inspect(), ('pending', None))

    def test_legacy_candidate_can_use_the_new_setup(self):
        legacy = Hub()
        base = legacy.main
        approved = self.service.approved
        legacy.commits[approved] = self.service.commits[approved]
        legacy.trees[legacy.commits[approved]] = self.service.trees[self.service.commits[approved]]

        def get(path):
            if path == 'git/ref/heads/main':
                return {'object': {'sha': approved}}
            return legacy.get(path)

        with patch.object(route, 'local_manifest', return_value=self.service.raw), \
                patch.object(verify, 'get', get), patch.object(verify, 'download', legacy.download):
            before = verify.candidate(legacy.sha, base)
            after = verify.candidate(legacy.sha, approved)
        self.assertEqual(dict(before, verifier=approved), after)
        self.assertEqual(after['handoff'], verify.HANDOFF)

    def test_prepared_workflow_collects_no_live_evidence(self):
        service = self.service
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(GITHUB_OUTPUT=str(Path(tmp) / 'output'), RUNNER_TEMP=tmp)
            with patch.object(route, 'local_manifest', return_value=service.raw), \
                    patch.object(verify, 'guard', return_value=service.event()), \
                    patch.object(verify, 'get', side_effect=AssertionError('network access')):
                route.main([], env)
            self.assertEqual((Path(tmp) / 'output').read_text(), 'state=prepared\n')
            self.assertEqual(sorted(item.name for item in Path(tmp).iterdir()), ['output'])


    def test_qualification_workflow_separates_verification_from_signing(self):
        service = self.service
        service.policy['phase'] = 'qualification'
        service.install()
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            event = folder / 'event.json'
            output = folder / 'output'
            event.write_bytes(verify.canonical(service.event()))
            env = dict(GITHUB_EVENT_NAME='workflow_run', GITHUB_REF='refs/heads/main',
                       GITHUB_REPOSITORY_ID=str(verify.REPO), GITHUB_WORKFLOW_SHA=service.approved,
                       GITHUB_SHA=service.approved, GITHUB_EVENT_PATH=str(event),
                       GITHUB_OUTPUT=str(output), RUNNER_TEMP=tmp, GITHUB_RUN_ID='700', GITHUB_RUN_ATTEMPT='1')
            with patch.object(route, 'local_manifest', return_value=service.raw), \
                    patch.object(verify, 'get', service.get), patch.object(verify, 'download', service.download):
                route.main([], env)
            result = dict(line.split('=', 1) for line in output.read_text().splitlines())
            self.assertEqual(result['state'], 'inherited-suites-verified')
            generated = verify.parse(base64.b64decode(result['content']))
            self.assertEqual(generated['candidate'], service.sha)
            self.assertEqual(set(generated['suites']), set(verify.EVIDENCE))
            for suite in generated['suites'].values():
                self.assertEqual(set(suite), {'run', 'event', 'failures', 'evidence'})
            self.assertEqual(sorted(item.name for item in folder.iterdir()), ['event.json', 'output'])

            private = folder / 'synthetic-signer.pem'
            subprocess.run(['openssl', 'genpkey', '-algorithm', 'ed25519', '-out', private], check=True)
            public = subprocess.check_output(['openssl', 'pkey', '-in', private, '-pubout', '-outform', 'DER'])
            signing = dict(env, CONTENT=result['content'], VERDICT_KEY=private.read_text())
            allowed = {'git/ref/heads/main', 'git/ref/heads/' + service.branch, 'git/commits/' + service.sha}

            def signing_api(path):
                self.assertIn(path, allowed)
                return service.get(path)

            with patch.object(route, 'local_manifest', return_value=service.raw), \
                    patch.object(verify, 'get', signing_api), patch.object(verify, 'pinned', return_value=public), \
                    patch.object(verify, 'download', side_effect=AssertionError('signing downloaded evidence')):
                with self.assertRaisesRegex(ValueError, 'wrong hosted evidence scope'):
                    route.main(['--sign'], dict(signing, GITHUB_RUN_ATTEMPT='2'))
                route.main(['--sign'], signing)
            verdict = folder / 'level2-hosted-verdict'
            signed = verify.parse((verdict / 'verdict.json').read_bytes())
            self.assertEqual(dict(generated, key=hashlib.sha256(public).hexdigest()), signed)
            verify.check(signed, base64.b64decode((verdict / 'verdict.sig').read_bytes()), public)

    def test_prepared_route_refuses_signing(self):
        with patch.object(route, 'local_manifest', return_value=self.service.raw), \
                patch.object(verify, 'guard', return_value=self.service.event()), \
                patch.object(verify, 'get', side_effect=AssertionError('network access')):
            with self.assertRaisesRegex(ValueError, 'still in preparation'):
                route.main(['--sign'], {})


if __name__ == '__main__':
    unittest.main()
