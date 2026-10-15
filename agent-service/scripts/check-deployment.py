#!/usr/bin/env python3
"""Static deployment checks; no containers, databases or application processes are started."""
from pathlib import Path
import subprocess
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]
DEPLOY = ROOT / 'deploy' / 'agent-service'

class DeploymentTest(unittest.TestCase):
    def test_database_and_service_have_no_host_port(self):
        doc = yaml.safe_load((DEPLOY / 'compose.yaml').read_text())
        self.assertNotIn('ports', doc['services']['db'])
        self.assertNotIn('ports', doc['services']['agent-service'])
        self.assertTrue(doc['networks']['database']['internal'])
        self.assertEqual(['database'], doc['services']['db']['networks'])
        self.assertIn('127.0.0.1', doc['services']['console']['ports'][0])

    def test_runtime_configuration_has_no_embedded_credentials(self):
        doc = yaml.safe_load((DEPLOY / 'compose.yaml').read_text())
        service = doc['services']['agent-service']['environment']
        for key in ('AGENT_ADMIN_USERNAME', 'AGENT_ADMIN_PASSWORD', 'AGENT_MASTER_KEY', 'AGENT_DB_PASSWORD'):
            self.assertIn(':?', service[key])
        self.assertIn('agent-service:18180', (DEPLOY / 'nginx.conf').read_text())
        self.assertIn('admin|health|v1', (DEPLOY / 'nginx.conf').read_text())
        self.assertIn('agent-service/.local', (DEPLOY / 'backend.Dockerfile.dockerignore').read_text())
        self.assertIn('agent-service/.local', (DEPLOY / 'console.Dockerfile.dockerignore').read_text())

    def test_shell_syntax(self):
        for path in (ROOT / 'agent-service' / 'scripts').glob('*.sh'):
            subprocess.run(['bash', '-n', str(path)], check=True)

    def test_local_script_does_not_use_broad_process_killing(self):
        script = (ROOT / 'agent-service/scripts/dev.sh').read_text()
        self.assertNotIn('pkill', script)
        self.assertNotIn('killall', script)
        self.assertIn('lstart=', script)
        self.assertIn('postmaster.pid', script)
        self.assertIn('chmod 600', script)
        self.assertIn('18180', script)
        self.assertIn('5180', script)
        self.assertIn('18432', script)

if __name__ == '__main__':
    unittest.main()
