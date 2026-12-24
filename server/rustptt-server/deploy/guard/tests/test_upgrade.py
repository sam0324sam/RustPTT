import hashlib
import json
import os
import re
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest import mock

from rustptt_guard import cli, deploy, store, watch
from rustptt_guard.config import Secrets, SiteConfig
from fake_aliyun import make_api

PW = "hunter2-PASSWORD"


def bundle_name(version):
    return f"rustptt-server-{version}-linux-x86_64.tar.gz"


def github(*versions, broken=()):
    """GitHub's answers for these server releases; the ones in `broken` have a wrong digest."""
    out = {}
    for v in versions:
        data = f"bundle {v}".encode()
        url = f"https://dl.example/{v}"
        digest = "0" * 64 if v in broken else hashlib.sha256(data).hexdigest()
        out[url] = data
        out[deploy.release_url(v)] = json.dumps({"assets": [
            {"name": bundle_name(v), "digest": f"sha256:{digest}", "browser_download_url": url}]}).encode()
    return out


class Vps:
    """The server's side of ssh: which version runs there, which bundles it holds, and install.sh, which puts the
    old version back when the new one (`bad`) does not come up. `lost` cuts the connection during that version's
    install.sh, which goes on to the end on its own."""
    def __init__(self, running, *, bad=(), deaf=(), lost=(), unreachable=False):
        self.running, self.bad, self.deaf, self.lost, self.unreachable = running, bad, deaf, lost, unreachable
        self.files, self.uploaded, self.installs, self.calls = {}, [], [], []

    def __call__(self, argv, **kw):
        cmd = argv[-1]
        self.calls.append(" ".join(argv))
        rc, out, err = 0, "", ""
        if self.unreachable:
            return CompletedProcess(argv, 255, "", "ssh: connect timed out")
        sha = re.match(r"echo (\w+)' '\S+/(\S+) \|", cmd)
        put = re.match(r"cat >> \S+/(\S+)$", cmd)
        if sha:
            rc = 0 if hashlib.sha256(self.files.get(sha.group(2), b"")).hexdigest() == sha.group(1) else 1
        elif put:
            self.files[put.group(1)] = kw["input"]
            self.uploaded.append(put.group(1))
        elif "./install.sh" in cmd:
            version = re.search(r"rustptt-server-([\d.]+)-linux", cmd).group(1)
            self.installs.append((version, "--state" in cmd))
            if version in self.bad:
                rc, err = 1, f"journal line\nupgrade failed; rolled back to the previous version {PW}"
            else:
                self.running = version
            if version in self.lost:
                rc, err = 255, "client_loop: send disconnect"
        elif "--version" in cmd:
            rc, out = (0, f"rustptt-server {self.running}\n") if self.running else (1, "")
        elif cmd.startswith("find "):
            keep = re.findall(r"! -name (\S+)", cmd)
            self.files = {n: d for n, d in self.files.items() if n in keep}
        return CompletedProcess(argv, rc, out, err)

    def ping(self, host, port):
        return bool(self.running) and self.running not in self.deaf


class UpgradeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.data = Path(self.tmp.name) / "data"
        (self.data / "s1").mkdir(parents=True)
        (self.data / "s1" / "state-seed.json").write_text("{}")
        store.save(self.data, "s1", store.SiteState(eip_ip="203.0.113.7", instance_id="i-1", deployed_instance_id="i-1"))
        self.conf_version = "0.1.8"
        self.sent = []

        class N:
            def send(s, key, text, dedupe_s=1800):
                self.sent.append(text)
        self.notifier = N()

    def cfg(self):
        return SiteConfig(name="s1", region="cn-x", zone="cn-x-a", server_version=self.conf_version)

    def call(self, fn, vps, *args, web=None):
        fn(self.cfg(), Secrets("k", "s", PW), self.data, *args, notifier=self.notifier, run=vps, ping=vps.ping,
           http_get=(web or github("0.1.8", "0.1.9", "0.2.0")).__getitem__, sleep=lambda s: None)

    def upgrade(self, vps, version=None, **kw):
        self.call(cli.upgrade, vps, version, **kw)

    def rollback(self, vps, **kw):
        self.call(cli.rollback, vps, **kw)

    def wanted(self):
        """The version the next rebuild (and `redeploy`) installs."""
        return store.versioned(self.cfg(), store.load(self.data, "s1")).server_version

    def test_upgrade_installs_the_version_and_remembers_it(self):
        vps = Vps("0.1.8")
        self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.running, "0.1.9")
        self.assertEqual(vps.installs, [("0.1.9", False)])  # the state on the server is kept: no seed import
        self.assertEqual(self.wanted(), "0.1.9")
        self.assertEqual(len(self.sent), 2)
        self.assertIn("0.1.8 → 0.1.9", self.sent[0])
        self.assertIn("✅", self.sent[1])
        self.assertIn("rollback s1", self.sent[1])

    def test_a_rebuild_after_an_upgrade_installs_the_upgraded_version(self):
        self.upgrade(Vps("0.1.8"), "0.1.9")
        api = make_api(self.tmp.name)
        cfg = SiteConfig(name="s1", region="cn-x", zone="cn-x-a", server_version="0.1.8", spot_types=["t1"])
        vps, st = Vps(""), store.load(self.data, "s1")
        for _ in range(3):  # the instance is gone: missing-1, created, deployed
            last = watch.step(api, cfg, st, Secrets("k", "s", PW), self.notifier, self.data, sleep=lambda s: None,
                              run=vps, http_get=github("0.1.8", "0.1.9").__getitem__, ping=vps.ping)
        self.assertEqual(last, "deployed")
        self.assertEqual(vps.installs, [("0.1.9", True)])
        self.assertEqual(self.wanted(), "0.1.9")

    def test_editing_the_config_later_wins_over_an_upgrade(self):
        self.upgrade(Vps("0.1.8"), "0.1.9")
        self.conf_version = "0.2.0"
        self.assertEqual(self.wanted(), "0.2.0")

    def test_status_shows_the_upgraded_version_and_the_way_back(self):
        self.upgrade(Vps("0.1.8"), "0.1.9")
        line = cli.status_line(make_api(self.tmp.name), self.cfg(), store.load(self.data, "s1"), self.data)
        self.assertIn("version=0.1.9", line)
        self.assertIn("rollback=0.1.8", line)

    def test_a_version_that_does_not_come_up_leaves_the_old_one_running(self):
        vps = Vps("0.1.8", bad=["0.1.9"])
        with self.assertRaises(deploy.DeployError) as e:
            self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.running, "0.1.8")
        self.assertEqual(vps.installs, [("0.1.9", False)])  # install.sh went back by itself: no second restart
        self.assertEqual(self.wanted(), "0.1.8")
        self.assertIn("0.1.8", self.sent[-1])
        self.assertIn("失敗", self.sent[-1])
        self.assertIn("失敗 ❌：upgrade failed; rolled back", self.sent[-1])  # the last line, not the whole journal
        self.assertNotIn(PW, self.sent[-1] + str(e.exception))

    def test_a_version_that_cannot_be_reached_from_outside_is_replaced_by_the_old_one(self):
        vps = Vps("0.1.8", deaf=["0.1.9"])
        with self.assertRaises(deploy.DeployError):
            self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.running, "0.1.8")
        self.assertEqual([v for v, _ in vps.installs], ["0.1.9", "0.1.8"])
        self.assertEqual(self.wanted(), "0.1.8")
        self.assertIn("已退回 0.1.8", self.sent[-1])

    def test_when_going_back_fails_too_it_says_so(self):
        vps = Vps("0.1.8", deaf=["0.1.8", "0.1.9"])
        with self.assertRaises(deploy.DeployError):
            self.upgrade(vps, "0.1.9")
        self.assertIn("需要人工處理", self.sent[-1])

    def test_a_connection_lost_during_the_install_is_judged_by_what_runs(self):
        vps = Vps("0.1.8", lost=["0.1.9"])
        self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.installs, [("0.1.9", False)])
        self.assertEqual(self.wanted(), "0.1.9")
        self.assertIn("✅", self.sent[-1])

    def test_a_bad_download_never_touches_the_server(self):
        vps = Vps("0.1.8")
        with self.assertRaises(deploy.DeployError):
            self.upgrade(vps, "0.1.9", web=github("0.1.9", broken=["0.1.9"]))
        self.assertEqual(vps.installs, [])
        self.assertIn("沒有更動", self.sent[-1])

    def test_an_unknown_version_never_touches_the_server(self):
        def not_found(url):
            raise OSError("HTTP Error 404: Not Found")
        vps = Vps("0.1.8")
        with self.assertRaises(deploy.DeployError):
            cli.upgrade(self.cfg(), Secrets("k", "s", PW), self.data, "9.9.9", notifier=self.notifier, run=vps,
                        ping=vps.ping, http_get=not_found, sleep=lambda s: None)
        self.assertEqual(vps.installs, [])
        self.assertIn("沒有更動", self.sent[-1])

    def test_an_unreachable_server_is_reported_and_nothing_is_recorded(self):
        vps = Vps("0.1.8", unreachable=True)
        with self.assertRaises(deploy.DeployError):
            self.upgrade(vps, "0.1.9")
        self.assertEqual(self.wanted(), "0.1.8")
        self.assertIn("沒有更動", self.sent[-1])

    def test_the_version_already_running_is_not_installed_again(self):
        vps = Vps("0.1.9")  # e.g. the last run was cut off after the install, before it was recorded
        self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.installs, [])
        self.assertEqual(self.wanted(), "0.1.9")

    def test_a_version_is_checked_before_it_is_used(self):
        for bad in ("latest", "0.1", "../0.1.9", "0.1.9;reboot"):
            vps = Vps("0.1.8")
            with self.assertRaises(deploy.DeployError):
                self.upgrade(vps, bad)
            self.assertEqual(vps.calls, [])
        vps = Vps("0.1.8")
        self.upgrade(vps, "server-v0.1.9")  # the tag name as it stands on the release page
        self.assertEqual(vps.running, "0.1.9")

    def test_without_a_version_it_takes_the_newest_server_release(self):
        web = github("0.1.9", "0.1.10")
        web[deploy.RELEASES_URL] = json.dumps([
            {"tag_name": "v2.4.0"}, {"tag_name": "dev-latest", "prerelease": True}, {"tag_name": "server-v0.1.9"},
            {"tag_name": "server-v0.1.10"}, {"tag_name": "server-v0.3.0", "draft": True},
            {"tag_name": "server-v0.4.0", "prerelease": True}]).encode()
        vps = Vps("0.1.9")
        self.upgrade(vps, web=web)
        self.assertEqual(vps.running, "0.1.10")

    def test_rollback_returns_to_the_version_before_and_back_again(self):
        vps = Vps("0.1.8")
        vps.files[bundle_name("0.1.8")] = b"bundle 0.1.8"
        self.upgrade(vps, "0.1.9")
        self.rollback(vps)
        self.assertEqual((vps.running, self.wanted()), ("0.1.8", "0.1.8"))
        self.assertEqual(vps.uploaded, [bundle_name("0.1.9")])  # the old bundle was still on the server
        self.rollback(vps)
        self.assertEqual((vps.running, self.wanted()), ("0.1.9", "0.1.9"))

    def test_rollback_works_on_a_machine_rebuilt_since_the_upgrade(self):
        self.upgrade(Vps("0.1.8"), "0.1.9")
        vps = Vps("0.1.9")  # a new machine: no .prev binary and no old bundle on it
        self.rollback(vps)
        self.assertEqual(vps.running, "0.1.8")

    def test_rollback_without_an_upgrade_to_undo_is_refused(self):
        vps = Vps("0.1.8")
        with self.assertRaises(SystemExit):
            self.rollback(vps)
        self.upgrade(vps, "0.1.9")
        self.conf_version = "0.2.0"  # the version was changed by hand since: the record is out of date
        calls = len(vps.calls)
        with self.assertRaises(SystemExit) as e:
            self.rollback(vps)
        self.assertIn("upgrade s1", str(e.exception))
        self.assertEqual(len(vps.calls), calls)

    def test_upgrade_refuses_while_a_rebuild_is_unfinished_or_the_site_is_busy(self):
        vps = Vps("0.1.8")
        with store.site_lock(self.data, "s1"):
            with self.assertRaises(SystemExit):
                cli.upgrade(self.cfg(), Secrets("k", "s", PW), self.data, "0.1.9", notifier=self.notifier, run=vps,
                            http_get=github("0.1.9").__getitem__, ping=vps.ping, sleep=lambda s: None, lock_wait=0)
        store.save(self.data, "s1", store.SiteState(eip_ip="203.0.113.7", instance_id="i-2", deployed_instance_id="i-1"))
        with self.assertRaises(SystemExit):
            self.upgrade(vps, "0.1.9")
        self.assertEqual(vps.calls, [])

    def test_the_command_line(self):
        conf = Path(self.tmp.name) / "conf"
        conf.mkdir()
        (conf / "s1.conf").write_text("[site]\nregion = cn-x\nzone = z\nserver_version = 0.1.8\n")
        env = {"GUARD_CONFIG_DIR": str(conf), "GUARD_DATA_DIR": str(self.data), "RUSTPTT_SERVER_PASSWORD": PW,
               "ALIBABA_CLOUD_ACCESS_KEY_ID": "kid", "ALIBABA_CLOUD_ACCESS_KEY_SECRET": "ksecret"}
        with mock.patch.dict(os.environ, env), mock.patch.object(cli, "upgrade") as up, \
                mock.patch.object(cli, "rollback") as back:
            cli.main(["upgrade", "s1", "0.1.9"])
            cli.main(["upgrade", "s1"])
            cli.main(["rollback", "s1"])
        self.assertEqual([c.args[3] for c in up.call_args_list], ["0.1.9", None])
        self.assertEqual(back.call_args.args[0].name, "s1")


if __name__ == "__main__":
    unittest.main()
