import importlib.util
import json
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('kit', Path(__file__).with_name('kiritunnel.py'))
kit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(kit)


class KitTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.cfg = self.root / 'config.json'
        tempdir = tempfile.TemporaryDirectory
        staging = patch.object(kit.tempfile, "TemporaryDirectory",
                               side_effect=lambda prefix, dir: tempdir(prefix=prefix, dir=self.root))
        staging.start()
        self.addCleanup(staging.stop)

    def test_artifacts_match_three_abis(self):
        for arch in ('x86_64', 'aarch64', 'armv7l'):
            _, revision, ver = kit.asset(arch)
            self.assertEqual((revision, ver), ('CSQTT-WIRE-3', '2.5.3'))

    def test_modified_binary_rejected(self):
        old = kit.ASSETS
        shutil.copy(old/'csqtt.server-provenance.json', self.root)
        (self.root/'csqtt-linux-amd64').write_bytes(b'wrong')
        with patch.object(kit, 'ASSETS', self.root), self.assertRaises(ValueError):
            kit.asset('amd64')

    def test_bad_arch_rejected(self):
        with self.assertRaises(ValueError): kit.asset('mips')

    def test_init_private_unique_and_no_overwrite(self):
        kit.new_config(self.cfg)
        self.assertEqual(stat.S_IMODE(self.cfg.stat().st_mode), 0o600)
        cfg = kit.credentials(self.cfg)
        self.assertNotEqual(cfg['main_password'], cfg['web_password'])
        with self.assertRaises(FileExistsError): kit.new_config(self.cfg)
        self.assertEqual(cfg, kit.credentials(self.cfg))

    def test_wide_permissions_rejected(self):
        kit.new_config(self.cfg); self.cfg.chmod(0o644)
        with self.assertRaises(ValueError): kit.credentials(self.cfg)

    def test_symlink_rejected(self):
        kit.new_config(self.cfg); link = self.root/'link'; link.symlink_to(self.cfg)
        with self.assertRaises(OSError): kit.credentials(link)

    def test_commandlike_value_rejected(self):
        kit.new_config(self.cfg)
        data = kit.credentials(self.cfg); data['web_login'] = ';'
        self.cfg.write_text(json.dumps(data))
        with self.assertRaises(ValueError): kit.credentials(self.cfg)

    def test_plan_is_read_only_without_root_network_or_config(self):
        with patch.object(kit, 'installer', side_effect=AssertionError), patch('os.geteuid', return_value=1000):
            self.assertEqual(kit.main(['plan','--instance','side','--runtime','docker']), 0)
            self.assertFalse(self.cfg.exists())

    def test_apply_and_public_ip_required(self):
        with patch.object(kit, 'installer', side_effect=AssertionError), patch('os.geteuid', return_value=0):
            for args in (['install'], ['update'], ['install','--apply'], ['update','--apply']):
                with self.assertRaises(SystemExit): kit.main(args)

    def test_collision_rejected(self):
        for args in (['--peer-port','0'],['--web-port','80'],['--peer-port','22'],['--web-port','46000']):
            with self.assertRaises(SystemExit): kit.main(['plan',*args])

    def test_staged_installer_receives_only_local_files(self):
        kit.new_config(self.cfg)
        def local(stage, action, settings):
            self.assertEqual(action, 'install')
            self.assertEqual(stat.S_IMODE(stage.stat().st_mode), 0o700)
            self.assertEqual(sorted(x.name for x in stage.iterdir()), ['deploy.sh','overrides.json','server.bin','web.env'])
            self.assertEqual(settings['CSQTT_PUBLIC_IP'],'192.0.2.1')
            self.assertNotIn(kit.credentials(self.cfg)['web_password'],repr(settings))
            self.assertEqual(json.loads((stage/'overrides.json').read_text())['main_password'], kit.credentials(self.cfg)['main_password'])
            return 7
        with patch.object(kit,'installer',side_effect=local), patch('os.geteuid',return_value=0), patch.object(Path,'exists',return_value=False):
            self.assertEqual(kit.main(['install','--apply','--public-ip','192.0.2.1','--config',str(self.cfg)]),7)

    def test_update_does_not_replace_credentials(self):
        def local(stage, action, settings):
            self.assertEqual(sorted(p.name for p in stage.iterdir()), ['deploy.sh','server.bin'])
            return 0
        with patch.object(kit,'installer',side_effect=local), patch('os.geteuid',return_value=0), patch.object(Path,'is_file',return_value=True):
            self.assertEqual(kit.main(['update','--apply','--public-ip','192.0.2.1']),0)

    def test_health_lacks_tun_fails(self):
        def run(cmd,**kw):
            return subprocess.CompletedProcess(cmd, 1 if cmd[0]=='ip' else 0, stdout='ok')
        self.assertEqual(kit.health('main','systemd',46000,46002,run),1)

    def test_health_docker_all_checks_required(self):
        def run(cmd,**kw): return subprocess.CompletedProcess(cmd,0,stdout='true' if cmd[0]=='docker' else 'ok')
        self.assertEqual(kit.health('side','docker',46100,46102,run),0)

    def test_installer_contract(self):
        script=kit.ASSETS/'deploy.sh'
        subprocess.run(['bash','-n',str(script)],check=True)
        self.assertEqual(subprocess.run(['bash',str(script)],capture_output=True,check=False).returncode,2)

if __name__ == '__main__': unittest.main()
