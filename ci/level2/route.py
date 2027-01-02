"""Verify the prepared Level 2 route from a trusted setup checkout."""
import base64
import hashlib
import os
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from ci import verify as inherited


MANIFEST = 'ci/level2/manifest.json'
VERSION = 'cc-level2-route-1'
ADDED_SETUP = {
    MANIFEST, 'ci/level2/route.py', 'ci/level2/tests/test_route.py',
    '.github/workflows/verdict-level2.yml',
}
VERSIONED_SETUP = {'ci/limits.py', 'ci/verify.py'}
GROUPS = ('setup', 'contracts', 'implementation')
MODES = ('100644', '100755')
SHA = r'[a-f0-9]{40}'
DIGEST = r'[a-f0-9]{64}'
REF = r'[A-Za-z0-9][A-Za-z0-9_-]*(?:/[A-Za-z0-9][A-Za-z0-9_-]*)*'


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def matches(pattern, text):
    return isinstance(text, str) and re.fullmatch(pattern, text) is not None


def versions(raw):
    """Convert the manifest's mode and object-ID pairs to the tree API shape."""
    require(type(raw) is dict and raw, 'missing path inventory')
    result = {}
    for path, value in raw.items():
        require(matches(r'[A-Za-z0-9_./-]+', path) and
                not {'', '.', '..'}.intersection(path.split('/')), 'invalid manifest path')
        require(type(value) is list and len(value) == 2 and
                value[0] in MODES and matches(SHA, value[1]), 'invalid manifest tree entry')
        result[path] = tuple(value)
    return result


def manifest(raw):
    data = inherited.parse(raw)
    require(type(data) is dict and set(data) == {
        'version', 'phase', 'repository', 'setup_base', 'setup_overrides', 'signed_level1',
        'candidate', 'contract_handoff', 'paths', 'jar_sha256',
    }, 'invalid Level 2 manifest fields')
    require(data['version'] == VERSION and data['repository'] == inherited.REPO and
            data['phase'] in ('prepared', 'qualification'), 'different Level 2 scope')
    require(matches(SHA, data['setup_base']) and matches(SHA, data['contract_handoff']) and
            matches(DIGEST, data['jar_sha256']), 'invalid pinned revision or JAR')
    for key, fields in (('signed_level1', {'ref', 'commit', 'tree', 'handoff'}),
                        ('candidate', {'ref', 'commit', 'tree'})):
        entry = data[key]
        require(type(entry) is dict and set(entry) == fields, 'incomplete route identity')
        require(matches(REF, entry['ref']) and len(entry['ref']) <= 128 and entry['ref'] != 'main'
                and all(matches(SHA, entry[field]) for field in fields - {'ref'}), 'invalid route identity')
    parent, candidate = data['signed_level1'], data['candidate']
    require(parent['handoff'] == inherited.HANDOFF and data['contract_handoff'] != parent['handoff']
            and candidate['ref'] != parent['ref'] and candidate['commit'] != parent['commit'],
            'Level 2 requires its own route and contract handoff')
    require(set(versions(data['setup_overrides'])) == (ADDED_SETUP | VERSIONED_SETUP) - {MANIFEST},
            'incomplete or unexpected trusted setup changes')
    require(type(data['paths']) is dict and set(data['paths']) == set(GROUPS), 'missing inventory group')
    inventories = [versions(data['paths'][name]) for name in GROUPS]
    require(len(set().union(*inventories)) == sum(map(len, inventories)) and
            'readme.md' in inventories[0], 'overlapping or incomplete inventories')
    return data


def local_manifest():
    return (ROOT / MANIFEST).read_bytes()


def contains(before, after, get):
    result = get(f'compare/{before}...{after}?per_page=1')
    return result['status'] in ('ahead', 'identical')


def blob_id(raw):
    header = f'blob {len(raw)}\0'.encode('ascii')
    return hashlib.sha1(header + raw).hexdigest()


def level1_setup(approved, actual, get, tree, raw=None):
    """Project the signed Level 1 setup through the reviewed setup additions."""
    if raw is None:
        raw = local_manifest()
    data = manifest(raw)
    base = data['setup_base']
    require(get('git/ref/heads/main')['object']['sha'] == approved and
            contains(base, approved, get), 'unapproved trusted setup')
    _, old = tree(base)
    overrides = versions(data['setup_overrides'])
    require(VERSIONED_SETUP <= old.keys() and not ADDED_SETUP.intersection(old),
            'unexpected predecessor setup')
    projected = old | overrides
    projected[MANIFEST] = ('100644', blob_id(raw))
    require(actual == projected, 'trusted setup changed outside the approved projection')
    return old


def boundary_at(tree):
    mode, object_id = tree['ci/boundaries.json']
    blob = inherited.get('git/blobs/' + object_id)
    require(mode == '100644' and blob['encoding'] == 'base64' and blob['sha'] == object_id,
            'wrong boundary blob')
    raw = base64.b64decode(''.join(blob['content'].splitlines()), validate=True)
    require(blob_id(raw) == object_id, 'boundary blob bytes changed')
    policy = inherited.parse(raw)
    require(type(policy) is dict and set(policy) == set(GROUPS), 'wrong frozen boundary format')
    for paths in policy.values():
        require(type(paths) is list and all(type(path) is str for path in paths)
                and len(set(paths)) == len(paths), 'invalid frozen boundary inventory')
    return policy


def candidate_tree(data, approved, raw):
    _, current = inherited.tree(approved)
    original = level1_setup(approved, current, inherited.get, inherited.tree, raw)
    parent, candidate = data['signed_level1'], data['candidate']
    handoff = data['contract_handoff']
    require(inherited.approved_route() == (parent['ref'], parent['handoff']),
            'the protected Level 1 route changed')
    require(inherited.get('git/ref/heads/' + parent['ref'])['object']['sha'] == parent['commit'] and
            inherited.get('git/ref/heads/' + candidate['ref'])['object']['sha'] == candidate['commit'],
            'a pinned route moved')
    parent_tree, parent_paths = inherited.tree(parent['commit'])
    _, l1_contracts = inherited.tree(parent['handoff'])
    require(parent_tree == parent['tree'] and contains(parent['handoff'], parent['commit'], inherited.get),
            'signed Level 1 predecessor changed')
    l1_inventory = inherited.json_file('ci/boundaries.json')
    require(all(original.get(path) == parent_paths.get(path) and path in parent_paths
                for path in l1_inventory['setup'] + ['readme.md']) and
            all(l1_contracts.get(path) == parent_paths.get(path) and path in parent_paths
                for path in l1_inventory['contracts']), 'signed Level 1 setup or contracts changed')
    require(contains(parent['commit'], handoff, inherited.get) and
            contains(handoff, candidate['commit'], inherited.get), 'wrong Level 2 contract ancestry')
    _, frozen = inherited.tree(handoff)
    root, actual = inherited.tree(candidate['commit'])
    inventory = {group: versions(data['paths'][group]) for group in GROUPS}
    expected = inventory['setup'] | inventory['contracts'] | inventory['implementation']
    require(root == candidate['tree'] and actual == expected, 'candidate tree or path inventory changed')
    layout = boundary_at(actual)
    require(set(layout['setup']) | {'readme.md'} == inventory['setup'].keys() and
            set(layout['implementation']) == inventory['implementation'].keys() and
            set(layout['contracts']) == set(boundary_at(frozen)['contracts']) == inventory['contracts'].keys(),
            'independently frozen path inventory changed')
    require(all(frozen.get(path) == identity for path, identity in inventory['contracts'].items()),
            'frozen Level 2 contracts changed')
    return root


def inspect(event, approved, raw):
    data = manifest(raw)
    run = inherited.triggering_run(event)
    candidate = data['candidate']
    if run['head_branch'] != candidate['ref']:
        return 'unrelated', None
    require(run['head_sha'] == candidate['commit'], 'workflow ran against a different candidate')
    tree = candidate_tree(data, approved, raw)
    plan = inherited.json_file('ci/suites.json')
    require(set(plan['suites']) == set(inherited.EVIDENCE), 'hosted suite inventory changed')
    results = {}
    seen = set()
    for name, jobs in sorted(plan['suites'].items()):
        result = inherited.suite_on_route(candidate['ref'], name, candidate['commit'], jobs, seen)
        if result is None:
            return 'pending', None
        require(result['jar'] == data['jar_sha256'], 'hosted JAR differs from the qualified candidate')
        results[name] = result
    require(results['e2e']['evidence'] != results['gameplay']['evidence'] and
            results['e2e']['cases'].keys() == results['gameplay']['cases'].keys(),
            'client suites lack independent matching evidence')
    return 'inherited-suites-verified', {
        'version': VERSION, 'verifier': approved, 'ref': candidate['ref'], 'candidate': candidate['commit'],
        'tree': tree, 'contract_handoff': data['contract_handoff'],
        'manifest_sha256': hashlib.sha256(raw).hexdigest(), 'jar_sha256': data['jar_sha256'],
        'suites': {name: {key: result[key] for key in ('run', 'event', 'failures', 'evidence')}
                   for name, result in results.items()},
    }


def evaluate(event, env, raw):
    if manifest(raw)['phase'] == 'prepared':
        state, report = 'prepared', None
    else:
        state, report = inspect(event, env['GITHUB_SHA'], raw)
    with open(env['GITHUB_OUTPUT'], 'a', encoding='utf-8') as output:
        output.write(f'state={state}\n')
        if report is not None:
            report['verdict_run'] = inherited.verdict_run(env)
            payload = base64.b64encode(inherited.canonical(report)).decode('ascii')
            output.write(f'content={payload}\n')
    print(state)


def endorse(event, env, raw):
    """Bind the keyless job's hosted-suite report to this trusted signing attempt."""
    data = manifest(raw)
    require(data['phase'] == 'qualification', 'Level 2 route is still in preparation')
    content = inherited.parse(base64.b64decode(env['CONTENT'], validate=True))
    candidate = data['candidate']
    observed = event['workflow_run']
    expected = {
        'version': VERSION, 'verifier': env['GITHUB_SHA'], 'ref': candidate['ref'],
        'candidate': candidate['commit'], 'tree': candidate['tree'],
        'contract_handoff': data['contract_handoff'], 'jar_sha256': data['jar_sha256'],
        'manifest_sha256': hashlib.sha256(raw).hexdigest(), 'verdict_run': inherited.verdict_run(env),
    }
    require(type(content) is dict and set(content) == set(expected) | {'suites'} and
            all(content[key] == value for key, value in expected.items()), 'wrong hosted evidence scope')
    require(type(content['suites']) is dict and set(content['suites']) == set(inherited.EVIDENCE),
            'incomplete hosted evidence from the verify job')
    require(observed['head_branch'] == candidate['ref'] and observed['head_sha'] == candidate['commit'],
            'signing event points at a different candidate')
    require(inherited.get('git/ref/heads/main')['object']['sha'] == env['GITHUB_SHA'] and
            inherited.get('git/ref/heads/' + candidate['ref'])['object']['sha'] == candidate['commit'] and
            inherited.get('git/commits/' + candidate['commit'])['tree']['sha'] == candidate['tree'],
            'trusted setup or candidate moved before signing')
    public = inherited.pinned()
    key = env.get('VERDICT_KEY', '').encode()
    require(public is not None and key, 'protected verdict key unavailable')
    payload, signature = inherited.seal(content, key, public)
    folder = Path(env['RUNNER_TEMP']) / 'level2-hosted-verdict'
    folder.mkdir()
    (folder / 'verdict.json').write_bytes(inherited.canonical(payload))
    (folder / 'verdict.sig').write_text(base64.b64encode(signature).decode('ascii') + '\n', encoding='ascii')
    print('signed hosted verification', candidate['commit'])


def main(args, env):
    event = inherited.guard(env)
    raw = local_manifest()
    if args == ['--sign']:
        endorse(event, env, raw)
    else:
        require(not args, 'unknown Level 2 verifier command')
        evaluate(event, env, raw)


if __name__ == '__main__':
    main(sys.argv[1:], dict(os.environ))
