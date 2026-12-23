//! Device-id login: the same device keeps its name, another device with the same name gets a
//! number, SuperUser needs its own password, and the full id never leaves the server.

mod common;

use common::*;
use mp::reject::RejectType;
use rustptt_server::proto::{mp, MsgType};
use rustptt_server::{logs, names, RunningServer};
use std::path::Path;
use std::time::Duration;

const X: &str = "aaaaaaaa11111111aaaaaaaa11111111";
const Y: &str = "bbbbbbbb22222222bbbbbbbb22222222";
const Z: &str = "cccccccc33333333cccccccc33333333";

async fn try_login(srv: &RunningServer, name: &str, pw: &str, role: u32, id: Option<&str>) -> Result<TestClient, mp::Reject> {
    let mut c = connect_tls(srv.addr, &Identity::new()).await;
    c.login_device(name, pw, role, id).await.map(|_| c)
}

async fn login(srv: &RunningServer, name: &str, id: &str) -> TestClient {
    try_login(srv, name, "", 1, Some(id)).await.expect("login ok")
}

async fn rejected(srv: &RunningServer, name: &str, pw: &str, id: Option<&str>, want: RejectType) -> String {
    let rej = try_login(srv, name, pw, 1, id).await.err().unwrap_or_else(|| panic!("{name:?} must be refused"));
    assert_eq!(rej.r#type, Some(want as i32), "{name:?}: {rej:?}");
    rej.reason.unwrap_or_default()
}

async fn stop(srv: RunningServer) {
    srv.shutdown.cancel();
    let _ = srv.join.await;
}

fn now_ms() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64
}

#[tokio::test]
async fn same_device_replaces_its_old_connection_and_keeps_its_name() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let mut first = login(&srv, "小明", X).await;
    let second = login(&srv, "小明", Y).await;
    assert_eq!((first.assigned_name(), second.assigned_name()), ("小明".into(), "小明_2".into()));

    // The numbered device reconnects while its old connection is still there.
    let mut second = second;
    let again = login(&srv, "小明", Y).await;
    assert_eq!(again.assigned_name(), "小明_2");
    let kicked: mp::UserRemove = second.expect_msg(MsgType::UserRemove).await;
    assert_eq!(kicked.session, second.session);
    assert!(kicked.reason.is_some_and(|r| !r.is_empty()));
    assert!(second.expect_closed().await);

    // The other device was never touched.
    let gone: mp::UserRemove = first.expect_msg(MsgType::UserRemove).await;
    assert_eq!(gone.session, second.session);
    first.expect_none(MsgType::UserRemove, Duration::from_millis(200)).await;
    stop(srv).await;
}

#[tokio::test]
async fn same_device_with_a_new_name_replaces_itself_and_frees_the_old_name() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let mut old = login(&srv, "小明", X).await;
    let renamed = login(&srv, "小華", X).await;
    assert_eq!(renamed.assigned_name(), "小華");
    assert!(old.expect_closed().await);
    assert_eq!(login(&srv, "小明", Y).await.assigned_name(), "小明");
    stop(srv).await;
}

#[tokio::test]
async fn an_offline_owner_keeps_the_name_across_a_restart() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    drop(login(&srv, "小明", X).await);
    assert_eq!(login(&srv, "小明", Y).await.assigned_name(), "小明_2");
    stop(srv).await;

    // Other order after the restart: the names stay, and the free name is not given away.
    let srv = start(test_config(dir.path())).await;
    assert_eq!(login(&srv, "小明", Y).await.assigned_name(), "小明_2");
    assert_eq!(login(&srv, "小明", Z).await.assigned_name(), "小明_3");
    assert_eq!(login(&srv, "小明", X).await.assigned_name(), "小明");
    stop(srv).await;
}

#[tokio::test]
async fn empty_names_become_user_on_radios_and_phones() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    assert_eq!(login(&srv, "", X).await.assigned_name(), "User");
    assert_eq!(login(&srv, "  ", Y).await.assigned_name(), "User_2");
    let phone = try_login(&srv, "", "", 2, Some(Z)).await.unwrap();
    assert_eq!(phone.assigned_name(), "User_3");
    // The app sends the default itself; that is the same name.
    assert_eq!(login(&srv, "User", Y).await.assigned_name(), "User_2");
    stop(srv).await;
}

#[tokio::test]
async fn names_that_could_not_be_saved_are_saved_at_shutdown() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let path = dir.path().join(names::NAMES_FILE);
    std::fs::create_dir(&path).unwrap(); // in the way: the rename onto it fails
    login(&srv, "小明", X).await;
    login(&srv, "小明", Y).await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    std::fs::remove_dir(&path).unwrap();
    stop(srv).await;
    assert_eq!(names::Names::read(dir.path()).unwrap().records().len(), 2);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn simultaneous_logins_get_different_names() {
    let dir = tempfile::tempdir().unwrap();
    let mut cfg = test_config(dir.path());
    cfg.max_preauth_per_ip = 100;
    let srv = std::sync::Arc::new(start(cfg).await);
    let tasks: Vec<_> = (1..=12u32)
        .map(|i| {
            let srv = srv.clone();
            tokio::spawn(async move { login(&srv, "小明", &format!("{i:032x}")).await })
        })
        .collect();
    let mut clients = Vec::new();
    for t in tasks {
        clients.push(t.await.unwrap());
    }
    let mut got: Vec<String> = clients.iter().map(TestClient::assigned_name).collect();
    got.sort();
    let mut want: Vec<String> = (2..=12).map(|n| format!("小明_{n}")).chain(["小明".to_string()]).collect();
    want.sort();
    assert_eq!(got, want);
    srv.shutdown.cancel();
}

#[tokio::test]
async fn a_corrupt_names_file_never_stops_the_server() {
    let dir = tempfile::tempdir().unwrap();
    std::fs::write(dir.path().join(names::NAMES_FILE), b"{broken").unwrap();
    let srv = start(test_config(dir.path())).await;
    assert_eq!(login(&srv, "小明", X).await.assigned_name(), "小明");
    stop(srv).await;
    let kept = std::fs::read_dir(dir.path()).unwrap().flatten().any(|e| e.file_name().to_string_lossy().starts_with("names.json.corrupt-"));
    assert!(kept, "the unreadable file is set aside, not lost");
    let srv = start(test_config(dir.path())).await;
    assert_eq!(login(&srv, "小明", Y).await.assigned_name(), "小明_2", "a good file was written again");
    stop(srv).await;
}

#[tokio::test]
async fn a_hundred_characters_is_the_limit_with_the_number_included() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let long = "明".repeat(100);
    assert_eq!(login(&srv, &long, X).await.assigned_name(), long);
    assert_eq!(login(&srv, &long, Y).await.assigned_name(), format!("{}_2", "明".repeat(98)));
    rejected(&srv, &"明".repeat(101), "", Some(Z), RejectType::InvalidUsername).await;
    stop(srv).await;
}

#[tokio::test]
async fn a_missing_or_malformed_id_is_refused_with_the_reason() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    for bad in [None, Some(""), Some("abc"), Some(&X[1..]), Some("zaaaaaaa11111111aaaaaaaa11111111")] {
        let reason = rejected(&srv, "小明", "", bad, RejectType::WrongVersion).await;
        assert!(reason.contains("請更新 App"), "{bad:?}: {reason}");
    }
    // Not a failed password: any number of old apps behind one address never bans it.
    for _ in 0..10 {
        rejected(&srv, "小明", "", None, RejectType::WrongVersion).await;
    }
    assert_eq!(login(&srv, "小明", X).await.assigned_name(), "小明");
    stop(srv).await;
}

#[tokio::test]
async fn a_wrong_password_neither_kicks_nor_records_a_known_device() {
    let dir = tempfile::tempdir().unwrap();
    let mut cfg = test_config(dir.path());
    cfg.server_password = Some("5566".into());
    let srv = start(cfg).await;
    let mut online = try_login(&srv, "小明", "5566", 1, Some(X)).await.unwrap();
    rejected(&srv, "小明", "bad", Some(X), RejectType::WrongServerPw).await;
    rejected(&srv, "小華", "bad", Some(Y), RejectType::WrongServerPw).await;
    // The password is looked at first: a guesser learns nothing about the id rule.
    rejected(&srv, "小明", "bad", None, RejectType::WrongServerPw).await;
    online.expect_none(MsgType::UserRemove, Duration::from_millis(300)).await;
    let other = try_login(&srv, "小華", "5566", 1, Some(Z)).await.unwrap();
    assert_eq!(other.assigned_name(), "小華", "the refused login reserved nothing");
    stop(srv).await;
}

#[tokio::test]
async fn no_spelling_of_superuser_gets_past_the_admin_password() {
    let dir = tempfile::tempdir().unwrap();
    let mut cfg = test_config(dir.path());
    cfg.server_password = Some("5566".into());
    cfg.auth_fail_limit = 1000;
    let srv = start(cfg).await;
    let spellings = [
        "SuperUser", "superuser", "SUPERUSER", "  SuperUser  ", "\u{3000}SuperUser", "ＳｕｐｅｒＵｓｅｒ",
        "ⓢⓤⓟⓔⓡⓤⓢⓔⓡ", "Super\u{200b}User", "Super User", "Süpérüser", "ЅuреrUѕеr", "SuperUser_2", "ＳuperUser＿２",
    ];
    for name in spellings {
        // The server password, a blank one and a device id are all no substitute.
        for pw in ["5566", "", " ", "su-secret "] {
            rejected(&srv, name, pw, Some(X), RejectType::WrongUserPw).await;
        }
        let su = try_login(&srv, name, SU_PASSWORD, 0, None).await.unwrap_or_else(|e| panic!("{name:?}: {e:?}"));
        assert_eq!(su.assigned_name(), "SuperUser", "{name:?}");
    }
    assert!(!dir.path().join(names::NAMES_FILE).exists(), "SuperUser takes no record");
    stop(srv).await;
}

#[tokio::test]
async fn superuser_is_refused_when_no_admin_password_is_set() {
    let dir = tempfile::tempdir().unwrap();
    for unset in [None, Some(String::new())] {
        let mut cfg = test_config(dir.path());
        cfg.superuser_password = unset;
        let srv = start(cfg).await;
        rejected(&srv, "SuperUser", "", Some(X), RejectType::WrongUserPw).await;
        rejected(&srv, "SuperUser", SU_PASSWORD, None, RejectType::WrongUserPw).await;
        stop(srv).await;
    }
}

#[tokio::test]
async fn superuser_and_users_with_the_same_id_leave_each_other_alone() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let mut user = login(&srv, "小明", X).await;
    let mut su = try_login(&srv, "SuperUser", SU_PASSWORD, 1, Some(X)).await.unwrap();
    user.expect_none(MsgType::UserRemove, Duration::from_millis(200)).await;
    let _user = login(&srv, "小明", X).await;
    let gone: mp::UserRemove = su.expect_msg(MsgType::UserRemove).await;
    assert_eq!(gone.session, user.session);
    // A newer SuperUser replaces the older one.
    let _su2 = try_login(&srv, "superuser", SU_PASSWORD, 0, None).await.unwrap();
    assert!(su.expect_closed().await);
    stop(srv).await;
}

#[tokio::test]
async fn other_users_never_receive_any_part_of_the_id() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let mut phone = try_login(&srv, "Phone", "", 2, Some(Y)).await.unwrap();
    phone
        .send(
            MsgType::RustpttLocation,
            &mp::RustpttLocation { kind: Some(mp::rustptt_location::Kind::Subscribe as i32), ..Default::default() },
        )
        .await;
    let mut radio = login(&srv, "小明", X).await;
    radio.send(MsgType::Ping, &ping_with_fix(1)).await;
    radio.expect(MsgType::Ping).await;
    let mut late = login(&srv, "Late", Z).await;
    late.login.clone().into_iter().for_each(|(t, b)| assert_clean(t, &b));
    drop(radio);
    let mut seen = 0;
    while let Ok(Some((t, b))) = tokio::time::timeout(Duration::from_millis(500), phone.recv()).await {
        assert_clean(t, &b);
        seen += 1;
    }
    assert!(seen >= 3, "join, location and leave were looked at: {seen}");
    late.expect_none(MsgType::Reject, Duration::from_millis(1)).await;
    stop(srv).await;
}

fn assert_clean(t: MsgType, body: &[u8]) {
    let short = &X.as_bytes()[..8];
    assert!(!body.windows(8).any(|w| w == short), "{t:?} carries the device id");
}

fn ping_with_fix(seq: u64) -> mp::Ping {
    mp::Ping {
        timestamp: Some(seq),
        rustptt_fixes: vec![mp::RustpttFix {
            seq: Some(seq),
            time_ms: Some(now_ms()),
            lat_e7: Some(409_600_000),
            lon_e7: Some(1_154_500_000),
            ..Default::default()
        }],
        ..Default::default()
    }
}

#[tokio::test]
async fn location_files_say_which_device_reported() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let _first = login(&srv, "小明", X).await;
    let mut radio = login(&srv, "小明", Y).await;
    radio.send(MsgType::Ping, &ping_with_fix(1)).await;
    radio.expect(MsgType::Ping).await;
    stop(srv).await;

    let loc = dir.path().join("locations");
    let day = std::fs::read_dir(&loc).unwrap().flatten().map(|e| e.path()).find(|p| p.extension().is_some_and(|x| x == "jsonl")).unwrap();
    let row: serde_json::Value = serde_json::from_str(std::fs::read_to_string(day).unwrap().lines().next().unwrap()).unwrap();
    let latest: serde_json::Value = serde_json::from_slice(&std::fs::read(loc.join("latest.json")).unwrap()).unwrap();
    for v in [&row, &latest["members"][0]] {
        assert_eq!((v["name"].as_str(), v["requested"].as_str(), v["device"].as_str()), (Some("小明_2"), Some("小明"), Some("bbbbbbbb")));
    }
}

fn find_log(dir: &Path) -> Option<std::path::PathBuf> {
    std::fs::read_dir(dir).ok()?.flatten().map(|e| e.path()).find_map(|p| if p.is_dir() { find_log(&p) } else { Some(p) })
}

#[tokio::test]
async fn an_uploaded_log_starts_with_who_sent_it() {
    use std::io::{Read, Write};
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    let _first = login(&srv, "", X).await;
    let mut radio = login(&srv, "", Y).await;
    let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
    gz.write_all("=== MUMLA DIAGNOSTIC LOG ===\n".as_bytes()).unwrap();
    let up = mp::RustpttLog {
        kind: Some(mp::rustptt_log::Kind::Upload as i32),
        reason: Some("manual".into()),
        data: Some(gz.finish().unwrap()),
        ..Default::default()
    };
    radio.send(MsgType::RustpttLog, &up).await;
    let ack: mp::RustpttLog = radio.expect_msg(MsgType::RustpttLog).await;
    assert_eq!(ack.error, None);
    stop(srv).await;
    let file = std::fs::File::open(find_log(&dir.path().join("logs").join("user_2")).expect("stored")).unwrap();
    let mut text = String::new();
    flate2::read::MultiGzDecoder::new(file).read_to_string(&mut text).unwrap();
    let mut lines = text.lines();
    assert_eq!(lines.next(), Some("# RustPTT-Server name=\"User_2\" requested=\"\" device=bbbbbbbb"));
    assert_eq!(lines.next(), Some("=== MUMLA DIAGNOSTIC LOG ==="));
}

#[tokio::test]
async fn a_released_name_goes_to_the_new_device() {
    let dir = tempfile::tempdir().unwrap();
    let srv = start(test_config(dir.path())).await;
    drop(login(&srv, "小明", X).await);
    let new = login(&srv, "小明", Y).await;
    assert_eq!(new.assigned_name(), "小明_2");
    for name in ["小明", "小明_2"] {
        let (_, path) = logs::write_release(dir.path(), name, now_ms()).unwrap();
        for _ in 0..60 {
            if !path.exists() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert!(!path.exists(), "{name} handled by the running server");
    }
    assert_eq!(login(&srv, "小明", Y).await.assigned_name(), "小明");
    stop(srv).await;
}
