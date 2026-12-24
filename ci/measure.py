"""Collect only declared test identifiers, outcomes, durations and server tick samples."""
from decimal import Decimal
import json
import os
from pathlib import Path
import statistics
import time
import unittest
from xml.etree import ElementTree


# The verifier uses this inventory from the approved tree, never from an uploaded report.
FAST = frozenset("""
cc.BindingsTest.CT08()
cc.BindingsTest.CT08Graph()
cc.BindingsTest.CT09()
cc.BindingsTest.CT09Operations()
cc.ChannelTest.CT12()
cc.ChannelTest.CT13()
cc.ChannelTest.CT14()
cc.ChannelTest.CT15()
cc.CompositionTest.CT10()
cc.CompositionTest.CT10FakeRoutes()
cc.CompositionTest.CT10Faults()
cc.CompositionTest.CT10PairedConsumer()
cc.IngressTest.CT01()
cc.IngressTest.CT02()
cc.IngressTest.CT02Bounds()
cc.LifecycleTest.CT03()
cc.LifecycleTest.CT03PublicationCuts()
cc.LifecycleTest.CT05()
cc.LifecycleTest.CT05Cleanup()
cc.LifecycleTest.CT05Stale()
cc.LimitsTest.CT16()
cc.LimitsTest.CT16FairProgress()
cc.OutcomesTest.CT07()
cc.OutcomesTest.CT07Blockers()
cc.RecoveryTest.CT06()
cc.RecoveryTest.CT06AllOwnersRecover()
cc.RecoveryTest.CT06Corruption(Path)
cc.RecoveryTest.CT06CursorAndProcess(Path)
cc.RecoveryTest.CT06Files(Path)
cc.RecoveryTest.CT06LostTerminalAck()
cc.RecoveryTest.CT06PublicationAcrossProcesses(Path)
cc.RecoveryTest.CT06RejectedStartKeepsHistory()
cc.RecoveryTest.CT06ReserveHistoryBeforeWrite()
cc.RecoveryTest.CT06WriteStates()
cc.ScopeTest.CT04()
cc.ScopeTest.CT04Recovery()
cc.TelemetryTest.CT11()
cc.TelemetryTest.CT11Backpressure()
cc.TelemetryTest.CT11Cancel()
cc.TelemetryTest.CT11Durability()
cc.TelemetryTest.CT11Guard()
cc.TelemetryTest.CT11Overflow()
cc.TelemetryTest.CT11Overhead()
cc.TelemetryTest.CT11Private()
cc.TelemetryTest.CT11Recovery()
cc.TelemetryTest.CT11Refusal()
cc.TelemetryTest.CT11Replay()
cc.TelemetryTest.CT11Schema()
test_controls.CandidateRoute.test_legacy_and_approved_route
test_controls.CandidateRoute.test_reject_malformed_and_unfrozen_route
test_controls.CandidateRoute.test_scoped_candidate_requires_matching_route_and_suites
test_controls.Controls.test_archive
test_controls.Controls.test_boundary
test_controls.Controls.test_frozen_contracts
test_controls.Controls.test_identity
test_controls.Controls.test_members
test_controls.Fetch.test_download_drops_token
test_controls.Fetch.test_download_rejections
test_controls.Fetch.test_get_limits_size
test_controls.Fetch.test_get_refuses_redirects
test_controls.Jobs.test_guards
test_controls.Jobs.test_pending
test_controls.Jobs.test_ready
test_controls.Jobs.test_sign
test_controls.Jobs.test_sign_rejections
test_controls.Jobs.test_sign_configured_route
test_controls.Jobs.test_unpinned
test_controls.Verdict.test_client_controls
test_controls.Verdict.test_client_order
test_controls.Verdict.test_complete
test_controls.Verdict.test_entries
test_controls.Verdict.test_event
test_controls.Verdict.test_paging
test_controls.Verdict.test_pending
test_controls.Verdict.test_rejections
test_controls.Verdict.test_replayed_control
test_controls.Verdict.test_required_reports
test_controls.Verdict.test_retry
test_controls.Verdict.test_seed
test_controls.Verdict.test_signature
test_controls.Verdict.test_strategy_links
test_controls.Verdict.test_telemetry
test_controls.Verdict.test_test_evidence_rejections
test_harness.Observations.test_chat
test_harness.Observations.test_independent
test_harness.Observations.test_recorder_input
""".split())
MODES = ('production', 'simulation')
NATIVE_CASES = {
    ('minecraft:empty', 'minecraft:always_pass'): 'minecraft:always_pass',
    **{('fabric-gametest-api-v1:empty', 'cc_tests:shell_game_tests_'+test): test
       for test in ('registered', 'refused')},
}
NATIVE = frozenset(f'{mode}.{test}' for mode in MODES for test in (*NATIVE_CASES.values(), 'timing'))
WARMUP = 200
COUNT = 400


def expected(suite):
    if suite == 'setup':
        return {name for name in FAST if not name.startswith('cc.')}
    return {'fast': FAST, 'native': NATIVE}[suite]


def sample(ticks):
    values = sorted(ticks[WARMUP:])
    if len(values) < 100:
        raise ValueError('insufficient ticks')
    return dict(mean=statistics.mean(values), p99=values[(99*len(values)-1)//100], maximum=max(values))


def require(condition):
    if not condition:
        raise ValueError('incomplete test or server timing evidence')


def validate(data, suite, sha, run, attempt):
    require(type(data) is dict and set(data) == {'sha','run','attempt','suite','tests','samples'})
    require(data['sha'] == sha and data['suite'] == suite)
    for key, value in (('run', run), ('attempt', attempt)):
        require(type(data[key]) is int and data[key] == value)
    tests = data['tests']
    require(type(tests) is dict and set(tests) == expected(suite))
    for row in tests.values():
        require(type(row) is list and len(row) == 2 and row[0] == 'passed')
        require(type(row[1]) is int and 0 <= row[1] <= 45*60*1_000_000)
    samples = data['samples']
    require(type(samples) is dict and set(samples) == (set(MODES) if suite == 'native' else set()))
    if suite == 'native':
        require(samples['production'] != samples['simulation'])
    ticks = {}
    for mode, values in samples.items():
        require(type(values) is list and len(values) == WARMUP + COUNT)
        require(all(type(n) is int and 0 < n <= 240_000_000_000 for n in values))
        stats = sample(values)
        require(stats['mean'] < 2_000_000 and stats['p99'] < 10_000_000)
        ticks[mode] = dict(stats, unit='ns', excluded=WARMUP, measured=COUNT)
    return dict(tests=tests, duration_unit='us', ticks=ticks)


def record(tests, name, us):
    require(name not in tests)
    tests[name] = ['passed', us]


def xml_result(tests, path, mode=None):
    root = ElementTree.parse(path)
    cases = root.findall('.//testcase')
    require(cases and not any(root.findall('.//'+tag) for tag in ('failure','error','skipped')))
    for case in cases:
        require(not list(case))
        name = case.attrib['name']
        if mode is None:
            name = case.attrib['classname'] + '.' + name
        else:
            key = (case.attrib['classname'], name)
            require(mode in MODES and key in NATIVE_CASES)
            name = mode + '.' + NATIVE_CASES[key]
        duration = Decimal(case.attrib['time'])
        require(duration.is_finite() and 0 <= duration <= 45*60)
        record(tests, name, int(duration * 1_000_000))
    if mode is not None:
        require(len(cases) == len(NATIVE_CASES))


def write_report(suite, tests, samples):
    sha = os.environ['GITHUB_SHA']
    run = int(os.environ['GITHUB_RUN_ID'])
    attempt = int(os.environ['GITHUB_RUN_ATTEMPT'])
    data = dict(sha=sha, run=run, attempt=attempt, suite=suite, tests=tests, samples=samples)
    validate(data, suite, sha, run, attempt)
    Path('build/tests.json').write_text(json.dumps(data, sort_keys=True))


def fast():
    tests = {}
    implementation = Path('core/src/main/java/cc/Root.java').is_file()
    for project in (('core','fabric') if implementation else ()):
        files = sorted(Path(project,'build/test-results/test').glob('TEST-*.xml'))
        require(files)
        for path in files:
            xml_result(tests, path)

    class Timed(unittest.TextTestResult):
        def startTest(self, case):
            super().startTest(case)
            self.started = time.monotonic_ns()

        def addSuccess(self, case):
            record(tests, case.id(), (time.monotonic_ns()-self.started)//1000)
            super().addSuccess(case)

    for folder in ('ci/tests','e2e/tests'):
        result = unittest.TextTestRunner(resultclass=Timed).run(unittest.TestLoader().discover(folder))
        require(result.wasSuccessful() and not result.skipped and not result.expectedFailures)
    write_report('fast' if implementation else 'setup', tests, {})


if __name__ == '__main__':
    fast()
