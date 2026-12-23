//! The binary's own command line: informational flags answer and exit without ever
//! starting a server or writing server state.
use std::process::{Command, Output, Stdio};
use std::time::{Duration, Instant};

/// Runs the binary in an empty data dir; one that is still running after 10 s (it started a
/// server) is killed, so the test fails instead of hanging.
fn run(args: &[&str]) -> (Output, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let mut child = Command::new(env!("CARGO_BIN_EXE_rustptt-server"))
        .args(args)
        .current_dir(dir.path())
        .env("RUSTPTT_DATA_DIR", dir.path())
        .env("MUMBLE_CONFIG_PORT", "0")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    let start = Instant::now();
    while child.try_wait().unwrap().is_none() {
        if start.elapsed() > Duration::from_secs(10) {
            child.kill().unwrap();
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    (child.wait_with_output().unwrap(), dir)
}

fn is_empty(dir: &tempfile::TempDir) -> bool {
    std::fs::read_dir(dir.path()).unwrap().next().is_none()
}

#[test]
fn version_prints_the_crate_version_and_starts_nothing() {
    for flag in ["--version", "-V"] {
        let (out, dir) = run(&[flag]);
        assert!(out.status.success(), "{flag}: {out:?}");
        assert_eq!(String::from_utf8_lossy(&out.stdout), format!("rustptt-server {}\n", env!("CARGO_PKG_VERSION")));
        assert!(is_empty(&dir), "{flag} wrote server state");
    }
}

#[test]
fn help_prints_usage_and_starts_nothing() {
    let (out, dir) = run(&["--help"]);
    assert!(out.status.success(), "{out:?}");
    assert!(String::from_utf8_lossy(&out.stdout).contains("request-log <name>"));
    assert!(is_empty(&dir));
}

#[test]
fn names_lists_short_ids_only_and_release_name_queues_a_request() {
    let dir = tempfile::tempdir().unwrap();
    let id = "1a2b3c4d5e6f708192a3b4c5d6e7f809";
    let file = format!(r#"{{"version":1,"names":[{{"name":"小明_2","requested":"小明","base":"小明","device":"{id}","last_seen_ms":1797566400000}}]}}"#);
    std::fs::write(dir.path().join("names.json"), &file).unwrap();
    let run = |args: &[&str]| Command::new(env!("CARGO_BIN_EXE_rustptt-server")).args(args).env("RUSTPTT_DATA_DIR", dir.path()).output().unwrap();

    let out = run(&["names"]);
    let text = String::from_utf8_lossy(&out.stdout).into_owned();
    assert!(out.status.success() && text.contains("小明_2\t小明\t1a2b3c4d\t2026-12-18"), "{out:?}");
    assert!(!text.contains(&id[..9]), "the full id is not shown");

    assert_eq!(run(&["release-name"]).status.code(), Some(2));
    assert!(run(&["release-name", "小明", "小明_2"]).status.success());
    assert_eq!(std::fs::read_dir(dir.path().join("requests")).unwrap().count(), 2);
    assert_eq!(std::fs::read_to_string(dir.path().join("names.json")).unwrap(), file, "only the server writes the table");
}

#[test]
fn an_unknown_argument_is_refused_without_starting_the_server() {
    let (out, dir) = run(&["--verison"]);
    assert_eq!(out.status.code(), Some(2), "{out:?}");
    assert!(String::from_utf8_lossy(&out.stderr).contains("unknown argument: --verison"));
    assert!(is_empty(&dir), "an unknown argument wrote server state");
}
