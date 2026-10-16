#!/usr/bin/env python3
"""Exercise a copied dev.sh with fake executables; no ports, services or signals.

Every process-control command, including Bash's kill builtin, is replaced. The
only real child processes are these short-lived test executables and Bash.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name('dev.sh')
FAKE = r'''
import json, os, pathlib, sys
root = pathlib.Path(os.environ['FAKE_ROOT'])
state = root / 'agent-service/.local/dev'
pgdata = state / 'pgdata'
mode = os.environ.get('FAKE_MODE', '')
name = pathlib.Path(sys.argv[0]).name
args = sys.argv[1:]
def log(event):
    with (root / 'events').open('a') as f:
        f.write(event + '\n')
def process(pid):
    for kind in ('service', 'console'):
        record = state / (kind + '.pid')
        if record.exists() and record.read_text().splitlines()[0] == pid:
            return kind
    return 'database' if pid == '42001' else 'new'
if name == 'fake-kill':
    signal, pid = args
    kind = process(pid)
    dead = root / ('dead-' + pid)
    if signal == '-0':
        sys.exit(1 if dead.exists() else 0)
    assert signal == '-TERM', args
    log('stop:' + kind)
    dead.touch()
elif name == 'ps':
    pid, field = args[1], args[3]
    kind = process(pid)
    if field == 'lstart=':
        changed = mode == 'identity_changed' and kind == 'service' and (root / 'http_failed').exists()
        print('different-start' if changed else 'mock-start')
    elif field == 'comm=':
        print({'service': 'java', 'console': 'node', 'database': 'postgres'}[kind])
    elif field == 'args=':
        print({'service': str(state / 'service.jar'),
               'console': str(root / 'agent-console/node_modules/vite/bin/vite.js'),
               'database': str(pgdata)}[kind])
    else:
        raise AssertionError(args)
elif name == 'pg_ctl':
    if '--version' in args:
        print('pg_ctl (PostgreSQL) 16.4')
    elif args[-1] == 'start':
        log('start:database')
        (pgdata / 'postmaster.pid').write_text('42001\n' + str(pgdata) + '\n0\n18432\n')
    elif args[-1] == 'stop':
        log('stop:database')
        (root / 'dead-42001').touch()
        (pgdata / 'postmaster.pid').unlink()
    else:
        raise AssertionError(args)
elif name == 'initdb':
    pgdata.mkdir()
    (pgdata / 'PG_VERSION').write_text('16\n')
elif name == 'psql':
    sys.stdin.read()
    sys.exit(23 if mode == 'init_error' else 0)
elif name == 'java':
    if args == ['-version']:
        print('openjdk version "17.0.1"' if mode == 'bad_java' else 'openjdk version "21.0.1"')
    else:
        log('start:service')
elif name == 'mvn':
    if mode == 'build_error':
        sys.exit(24)
    target = root / 'agent-service/target'
    target.mkdir(exist_ok=True)
    (target / 'agent-service-0.1.0-SNAPSHOT.jar').touch()
elif name == 'curl':
    if ':5180/' in args[-1] and mode in ('console_timeout', 'identity_changed', 'owner_changed'):
        (root / 'http_failed').touch()
        if mode == 'owner_changed':
            (state / 'owner').write_text('/another/checkout\n')
        sys.exit(22)
elif name == 'node':
    log('start:console')
elif name == 'openssl':
    print('AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=')
elif name == 'python3':
    sys.stdin.read()
    if mode == 'occupied_port':
        sys.exit('Required loopback port is occupied; no existing process was stopped.')
elif name not in ('npm', 'pg_dump', 'sleep'):
    raise AssertionError((name, args))
'''


class DevScriptTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='shared-agent-dev-fake-')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.state = self.root / 'agent-service/.local/dev'
        scripts = self.root / 'agent-service/scripts'
        scripts.mkdir(parents=True)
        self.script = scripts / 'dev.sh'
        shutil.copyfile(SCRIPT, self.script)
        self.bin = self.root / 'bin'
        self.bin.mkdir()
        for command in ('fake-kill', 'ps', 'pg_ctl', 'initdb', 'psql', 'pg_dump',
                        'java', 'mvn', 'node', 'npm', 'curl', 'openssl', 'python3', 'sleep'):
            stub = self.bin / command
            stub.write_text('#!' + sys.executable + '\n' + FAKE)
            stub.chmod(0o700)
        vite = self.root / 'agent-console/node_modules/vite/bin/vite.js'
        vite.parent.mkdir(parents=True)
        vite.touch()
        env_file = self.root / 'bash-env'
        env_file.write_text('kill() { "$FAKE_ROOT/bin/fake-kill" "$@"; }\n')
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith(('AGENT_', 'BASH_FUNC_', 'FAKE_'))}
        self.env.update(PATH=str(self.bin) + os.pathsep + os.defpath,
                        BASH_ENV=str(env_file), FAKE_ROOT=str(self.root),
                        AGENT_JAVA_HOME=str(self.root), AGENT_PG_BIN=str(self.bin),
                        AGENT_MVN=str(self.bin / 'mvn'), AGENT_ADMIN_USERNAME='test-admin',
                        AGENT_ADMIN_PASSWORD='only-a-fake-test-password')

    def existing(self, database=False, service=False, console=False):
        self.state.mkdir(parents=True, exist_ok=True)
        (self.state / 'owner').write_text(str(self.root) + '\n')
        for secret in ('master.key', 'database.password', 'database-admin.password'):
            (self.state / secret).write_text('fake-secret\n')
        if database:
            pgdata = self.state / 'pgdata'
            pgdata.mkdir()
            (pgdata / 'PG_VERSION').write_text('16\n')
            (pgdata / 'postmaster.pid').write_text('42001\n' + str(pgdata) + '\n0\n18432\n')
            (self.state / 'database-initialized').touch()
        for name, enabled, pid in (('service', service, 42002), ('console', console, 42003)):
            if enabled:
                (self.state / (name + '.pid')).write_text(str(pid) + '\nmock-start\n')

    def run_fake(self, mode='', action='start'):
        self.env['FAKE_MODE'] = mode
        result = subprocess.run(['bash', str(self.script), action], env=self.env,
                                text=True, capture_output=True, timeout=30)
        events = self.root / 'events'
        stopped = [line for line in events.read_text().splitlines() if line.startswith('stop:')] if events.exists() else []
        return result, stopped

    def test_local_mode_starts_without_password_or_standalone_console(self):
        self.env.pop('AGENT_ADMIN_PASSWORD')
        self.env.pop('AGENT_ADMIN_USERNAME')
        self.env['AGENT_ADMIN_MODE'] = 'local-single-user'
        self.env['AGENT_SKIP_CONSOLE'] = '1'
        self.env['AGENT_PUBLIC_ORIGIN'] = 'http://127.0.0.1:5173'
        result, stopped = self.run_fake()
        self.assertEqual(0, result.returncode, result.stderr)
        events = (self.root / 'events').read_text()
        self.assertIn('start:service', events)
        self.assertNotIn('start:console', events)
        self.assertEqual([], stopped)

    def test_missing_admin_password_reports_actionable_error_before_start(self):
        self.env.pop('AGENT_ADMIN_PASSWORD')
        result, stopped = self.run_fake()
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Supply AGENT_ADMIN_USERNAME and AGENT_ADMIN_PASSWORD', result.stderr)
        self.assertNotIn('unbound variable', result.stderr)
        self.assertFalse(self.state.exists())
        self.assertEqual([], stopped)

    def test_explicit_failure_rolls_back_new_database(self):
        result, stopped = self.run_fake('bad_java')
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('Java 21 is required.', result.stderr)
        self.assertEqual(['stop:database'], stopped)

    def test_build_failure_rolls_back_database_and_preserves_exit_status(self):
        result, stopped = self.run_fake('build_error')
        self.assertEqual(24, result.returncode, result.stderr)
        self.assertEqual(['stop:database'], stopped)

    def test_console_timeout_rolls_back_only_new_console(self):
        self.existing(database=True, service=True)
        result, stopped = self.run_fake('console_timeout')
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertEqual(['stop:console'], stopped)
        self.assertTrue((self.state / 'service.pid').exists())
        self.assertTrue((self.state / 'pgdata/postmaster.pid').exists())

    def test_success_keeps_preexisting_services_running(self):
        self.existing(database=True, service=True, console=True)
        result, stopped = self.run_fake()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], stopped)

    def test_changed_pid_is_never_signalled_and_other_new_resources_are_cleaned(self):
        result, stopped = self.run_fake('identity_changed')
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('PID identity changed; no signal was sent.', result.stderr)
        self.assertEqual(['stop:console', 'stop:database'], stopped)

    def test_changed_owner_blocks_all_rollback_signals(self):
        result, stopped = self.run_fake('owner_changed')
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('Development state belongs to another checkout.', result.stderr)
        self.assertEqual([], stopped)

    def test_occupied_port_is_not_reused_or_stopped(self):
        result, stopped = self.run_fake('occupied_port')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Required loopback port is occupied', result.stderr)
        self.assertEqual([], stopped)

    def test_init_failure_rolls_back_only_database_started_by_this_call(self):
        result, stopped = self.run_fake('init_error', 'init')
        self.assertEqual(23, result.returncode, result.stderr)
        self.assertEqual(['stop:database'], stopped)


if __name__ == '__main__':
    unittest.main()
