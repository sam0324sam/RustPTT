"""Command line: `up SITE` builds everything for a site and installs the server."""
import argparse
import logging
import os
import subprocess
import sys
import time
from pathlib import Path

from . import config, deploy, ota_mirror, providers, store, watch
from .cloud import CloudError, cloud_env
from .deploy import wait_ping
from .notify import Notifier

log = logging.getLogger("rustptt_guard")

LOCK_WAIT = 600  # seconds `up` / `redeploy` wait for the watch to finish its round on the site


def _busy(name):
    return SystemExit(f"{name}: 監控（或另一個指令）正在處理這個站點，一直沒有結束；請等它完成再試")


def up(cfg, secrets, data_dir, cloud, notifier, *, run=subprocess.run, http_get=deploy.http_get,
       ping=deploy.udp_ping, sleep=time.sleep, lock_wait=LOCK_WAIT):
    site = Path(data_dir) / cfg.name
    if not (site / "state-seed.json").exists():
        raise SystemExit(f"{site / 'state-seed.json'} is missing: put the server state seed there first, then run up again")
    if not secrets.server_password:
        raise config.ConfigError("RUSTPTT_SERVER_PASSWORD is not set")
    if store.is_paused(data_dir, cfg.name):
        raise SystemExit(f"{cfg.name} 已暫停：up 不會解除暫停，請先執行 resume {cfg.name} 再 up")
    with store.site_lock(data_dir, cfg.name, lock_wait) as held:
        if not held:
            raise _busy(cfg.name)
        _up(cfg, secrets, data_dir, cloud, notifier, run, http_get, ping, sleep)


UP_STEPS = 5


def _up(cfg, secrets, data_dir, cloud, notifier, run, http_get, ping, sleep):
    """Every step is reported on Telegram as it starts (or ends), and so is a failure, with the step it stopped at.
    The last message carries the address the radios connect to. Never the server password."""
    site = Path(data_dir) / cfg.name
    provision = providers.module(cfg)
    started = time.time()
    st = store.load(data_dir, cfg.name)
    cfg = store.versioned(cfg, st)
    at = [0]

    def save():
        store.save(data_dir, cfg.name, st)

    def progress(n, text):
        at[0] = n
        log.info("%s: up %d/%d %s", cfg.name, n, UP_STEPS, text)
        notifier.send(f"up-{cfg.name}-{n}", f"RustPTT {cfg.name} 建置 {n}/{UP_STEPS}：{text}", dedupe_s=0)

    try:
        progress(1, f"開始，{providers.label(cfg)} {cfg.region} / {cfg.zone}，伺服器 {cfg.server_version}")
        keys = provision.ensure_keys(data_dir, cfg.name)
        provision.ensure_base(cloud, cfg, st, sleep=sleep)
        provision.write_known_hosts(keys, st.eip_ip)
        save()
        provision.ensure_keypair(cloud, cfg, keys)
        progress(2, f"網路、防火牆、固定 IP 就緒：{st.eip_ip}")
        if provision.adopt_instance(cloud, cfg, st):
            provision.ensure_image(cloud, cfg, st)  # pin the image for later rebuilds (a no-op once pinned)
            save()
            made = "沿用現有機器"
        else:
            provision.create_with_token(cloud, cfg, st, keys, save)
            if st.billing == "payg":
                notifier.send(f"payg-{cfg.name}", f"RustPTT {cfg.name} 搶佔式都開不成（無庫存或不支援），改開按量付費 {st.instance_type}")
            made = "機器已開"
        progress(3, f"{made} {st.instance_id}，{st.instance_type}（{_billing(st.billing)}），綁定 IP、等開機")
        provision.bind_and_start(cloud, st, sleep=sleep)
        progress(4, "機器運行中，安裝伺服器、還原身分")
        bundle = deploy.fetch_bundle(cfg.server_version, cfg.arch, site / "bundles", http_get=http_get)
        cache = providers.cache(cfg, cloud)
        deploy.install(cfg, st, data_dir, bundle, secrets.server_password, import_seed=True, run=run, sleep=sleep,
                       cache=cache)
        if not wait_ping(ping, st.eip_ip, cfg.port, sleep):
            raise deploy.DeployError(f"installed, but no UDP ping answer from {st.eip_ip}:{cfg.port}")
        st.deployed_instance_id, st.create_nonce = st.instance_id, ""  # the next rebuild gets a fresh ClientToken
        save()
        apk = ota_mirror.restore_quietly(cfg, st, data_dir, run=run, cache=cache)
        deploy.prune_cache(cache, cfg, data_dir, st, run)
    except Exception as e:
        notifier.send(f"up-{cfg.name}-failed", f"RustPTT {cfg.name} 建置失敗（第 {at[0]}/{UP_STEPS} 步）："
                      f"{type(e).__name__}: {str(e)[:200]}", dedupe_s=0)
        raise
    notifier.send("up-done", f"RustPTT {cfg.name} 建置 {UP_STEPS}/{UP_STEPS} 完成 ✅\n"
                  f"對講機連線位址：{st.eip_ip}:{cfg.port}\n"
                  f"{st.instance_type}（{_billing(st.billing)}），{providers.label(cfg)}，耗時 {int(time.time() - started)} 秒"
                  + (f"\nAPK 已補回 {apk}" if apk else ""), dedupe_s=0)


def _billing(b):
    return {"spot": "搶佔式／競價", "payg": "按量付費"}.get(b, b or "-")


def redeploy(cfg, secrets, data_dir, *, run=subprocess.run, http_get=deploy.http_get, ping=deploy.udp_ping,
             sleep=time.sleep, lock_wait=LOCK_WAIT, cloud=None):
    """Install the current version (the config's, or the one `upgrade` set) over the running server. The state stays as it is (no seed import)."""
    with store.site_lock(data_dir, cfg.name, lock_wait) as held:
        if not held:
            raise _busy(cfg.name)
        _redeploy(cfg, secrets, data_dir, run, http_get, ping, sleep, cloud)


def _installed_site(cfg, secrets, data_dir, command):
    """The state of a site whose server is up and not being rebuilt; refuses otherwise. Pins the host key for ssh."""
    st = store.load(data_dir, cfg.name)
    provision = providers.module(cfg)
    if not st.eip_ip:
        raise SystemExit(f"{cfg.name}: no server yet, run up first")
    if st.instance_id != st.deployed_instance_id:
        raise SystemExit(f"{cfg.name}: 監控正在重建（實例 {st.instance_id} 還沒部署完），請等 watch 完成再 {command}")
    if not secrets.server_password:
        raise config.ConfigError("RUSTPTT_SERVER_PASSWORD is not set")
    provision.write_known_hosts(provision.ensure_keys(data_dir, cfg.name), st.eip_ip)
    return st


def _redeploy(cfg, secrets, data_dir, run, http_get, ping, sleep, cloud=None):
    st = _installed_site(cfg, secrets, data_dir, "redeploy")
    cfg = store.versioned(cfg, st)
    bundle = deploy.fetch_bundle(cfg.server_version, cfg.arch, Path(data_dir) / cfg.name / "bundles", http_get=http_get)
    deploy.install(cfg, st, data_dir, bundle, secrets.server_password, import_seed=False, run=run, sleep=sleep,
                   cache=providers.cache(cfg, cloud) if cloud else None)  # a new version lands in the cache too
    if not wait_ping(ping, st.eip_ip, cfg.port, sleep):
        raise deploy.DeployError(f"installed, but no UDP ping answer from {st.eip_ip}:{cfg.port}")


def upgrade(cfg, secrets, data_dir, version, *, notifier, run=subprocess.run, http_get=deploy.http_get,
            ping=deploy.udp_ping, sleep=time.sleep, lock_wait=LOCK_WAIT, cloud=None):
    """Move the running server to `version` (None: the newest release) and keep that version for later rebuilds.
    When it does not come up, the version that ran before is put back. The state stays as it is (no seed import)."""
    version = version and deploy.parse_version(version)
    with store.site_lock(data_dir, cfg.name, lock_wait) as held:
        if not held:
            raise _busy(cfg.name)
        st = _installed_site(cfg, secrets, data_dir, "upgrade")
        _change_version(cfg, st, secrets, data_dir, version, "更新", notifier, run, http_get, ping, sleep, cloud)


def rollback(cfg, secrets, data_dir, *, notifier, run=subprocess.run, http_get=deploy.http_get,
             ping=deploy.udp_ping, sleep=time.sleep, lock_wait=LOCK_WAIT, cloud=None):
    """Undo the last `upgrade` (or `rollback`). It installs the version before again rather than calling
    `install.sh --rollback`: a machine rebuilt since then has no .prev copy, and after a failed upgrade .prev is the
    same version that runs."""
    with store.site_lock(data_dir, cfg.name, lock_wait) as held:
        if not held:
            raise _busy(cfg.name)
        st = _installed_site(cfg, secrets, data_dir, "rollback")
        if not (store.upgraded(cfg, st) and st.previous_version):
            raise SystemExit(f"{cfg.name}: 沒有可以退回的更新紀錄；請直接指定版本：upgrade {cfg.name} <版本>")
        _change_version(cfg, st, secrets, data_dir, st.previous_version, "退版", notifier, run, http_get, ping, sleep,
                        cloud)


def _change_version(conf, st, secrets, data_dir, version, what, notifier, run, http_get, ping, sleep, cloud):
    """The outcome is judged by the version that runs and answers afterwards, not by how install.sh ended: the ssh
    connection can be lost while install.sh goes on, and install.sh puts the old version back by itself."""
    name = conf.name

    def tell(text):
        log.info("%s: %s", name, text)
        notifier.send(f"version-{name}", f"RustPTT {name} {text}", dedupe_s=0)

    def fail(text):
        tell(f"{what}失敗 ❌：{text}")
        raise deploy.DeployError(text)

    def running():
        return deploy.running_version(conf, st, data_dir, run=run, sleep=sleep)

    def answers():
        # install.sh has seen it answer on the machine itself; every try here is time nobody can talk (40 s at most)
        return wait_ping(ping, st.eip_ip, conf.port, sleep, tries=10)

    def fetch(v):
        return deploy.fetch_bundle(v, conf.arch, Path(data_dir) / name / "bundles", http_get=http_get)

    def install(bundle, keep_version=None):
        deploy.install(conf, st, data_dir, bundle, secrets.server_password, import_seed=False, run=run, sleep=sleep,
                       cache=cache, keep_version=keep_version)

    def record():
        st.previous_version = old if old != version else st.previous_version
        st.server_version, st.conf_version = version, conf.server_version
        store.save(data_dir, name, st)

    wanted = store.versioned(conf, st).server_version
    try:
        version = version or deploy.latest_version(http_get)
        old = running()
        if old == version:
            old = wanted
            record()
            tell(f"已經是 {version}，沒有重新安裝，語音沒有中斷")
            return
        old = old or wanted  # nothing runs: go back to what should have
        bundle = fetch(version)
    except (deploy.DeployError, OSError, ValueError) as e:
        fail(f"{str(e)[:200]}\n伺服器沒有更動")
    tell(f"{what}開始：{old} → {version}。傳檔時照常通話，換版時會斷線幾秒，對講機會自己連回來")
    cache = providers.cache(conf, cloud) if cloud else None
    why = f"{version} 裝好了，但從 NAS 收不到回應"
    try:
        install(bundle, keep_version=old)
    except (deploy.DeployError, OSError, subprocess.SubprocessError) as e:
        why = _reason(e)
    try:
        now = running()
        ok = answers()
        if ok and now == version:
            record()
            deploy.prune_cache(cache, store.versioned(conf, st), data_dir, st, run)
            tell(f"{what}完成 ✅ 目前是 {version}\n要退回 {old}：rollback {name}")
            return
        if not (ok and now == old):  # install.sh has not put the old version back: do it here
            log.warning("%s: %s; putting %s back", name, why, old)
            install(fetch(old))
            now = running()
            ok = answers()
    except (deploy.DeployError, OSError, ValueError, subprocess.SubprocessError) as e:
        fail(f"{why}\n退回 {old} 也沒有成功，需要人工處理：{_reason(e)}")
    if ok and now == old:
        fail(f"{why}\n已退回 {old}，可以照常通話")
    fail(f"{why}\n退回 {old} 後仍收不到回應，需要人工處理")


def _reason(e):
    # a TimeoutExpired spells out the whole ssh command line: its name is enough
    lines = str(e).split("\n") if isinstance(e, (deploy.DeployError, OSError)) else []
    return next((ln.strip()[-200:] for ln in reversed(lines) if ln.strip()), type(e).__name__)


def status_line(cloud, cfg, st, data_dir) -> str:
    provision = providers.module(cfg)
    try:
        items = provision.list_instances(cloud, cfg)
        inst = provision.pick(items, st)["Status"] if items else "none"
        if len(items) > 1:
            inst += f"(+{len(items) - 1} extra)"
    except CloudError as e:
        inst = f"unknown({type(e).__name__})"
    paused = "paused" if store.is_paused(data_dir, cfg.name) else "active"
    return (f"{cfg.name}: {paused} instance={inst} eip={st.eip_ip or '-'} type={st.instance_type or '-'} "
            f"billing={st.billing or '-'} version={store.versioned(cfg, st).server_version}"
            + (f" rollback={st.previous_version}" if store.upgraded(cfg, st) and st.previous_version else ""))


def main(argv=None):
    ap = argparse.ArgumentParser(prog="rustptt_guard")
    sub = ap.add_subparsers(dest="cmd", required=True)
    for cmd, h in (("up", "build the VPS and install the server"), ("pause", "stop the watch loop acting on a site"),
                   ("resume", "let the watch loop act on a site again"),
                   ("redeploy", "install the current server version again over the running one"),
                   ("rollback", "go back to the server version before the last upgrade")):
        sub.add_parser(cmd, help=h).add_argument("site")
    p = sub.add_parser("upgrade", help="move the running server to another version; the old one is put back if it fails")
    p.add_argument("site")
    p.add_argument("version", nargs="?", help="such as 0.1.9; the newest server release if left out")
    sub.add_parser("watch", help="check every site every 30 seconds and rebuild what is missing")
    sub.add_parser("status", help="one line per site")
    a = ap.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    config_dir = os.environ.get("GUARD_CONFIG_DIR", "/config/sites")
    data_dir = os.environ.get("GUARD_DATA_DIR", "/data")
    try:
        if a.cmd in ("pause", "resume"):
            config.load_site(config_dir, a.site)  # refuse a typo
            store.set_paused(data_dir, a.site, a.cmd == "pause")
            print(f"{a.site}: {'paused' if a.cmd == 'pause' else 'resumed'}")
            return
        secrets = config.load_secrets(os.environ)
        if a.cmd == "watch":
            watch.run(config_dir, data_dir, env=os.environ)
            return
        if a.cmd == "status":
            for conf in sorted(Path(config_dir).glob("*.conf")):
                try:
                    cfg = config.load_site(config_dir, conf.stem)
                    print(status_line(providers.client(cfg, cloud_env(os.environ)), cfg, store.load(data_dir, cfg.name),
                                      data_dir))
                except config.ConfigError as e:
                    print(f"{conf.stem}: bad config: {e}")
            return
        cfg = config.load_site(config_dir, a.site)
        cloud = providers.client(cfg, cloud_env(os.environ))
        if a.cmd == "redeploy":
            redeploy(cfg, secrets, data_dir, cloud=cloud)
            return
        notifier = Notifier(secrets.telegram_token, secrets.telegram_chat_id, data_dir)
        if a.cmd == "upgrade":
            upgrade(cfg, secrets, data_dir, a.version, notifier=notifier, cloud=cloud)
            return
        if a.cmd == "rollback":
            rollback(cfg, secrets, data_dir, notifier=notifier, cloud=cloud)
            return
        up(cfg, secrets, data_dir, cloud, notifier)
    except (config.ConfigError, deploy.DeployError, CloudError, TimeoutError) as e:
        sys.exit(f"error: {e}")


if __name__ == "__main__":
    main()
