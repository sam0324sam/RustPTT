//! Which device owns which name. A device is known by the random id its app sends at login
//! ([`DeviceId`]); a name another device already has gets `_2`, `_3`, ... The table is kept in
//! `<data_dir>/names.json`, so a device gets the same name back after a restart, and a name stays
//! reserved while its owner is offline. The rules here are pure; only [`NamesStore`] does I/O.
//!
//! The id is not a password: the server looks at it only after the password check. It is written
//! in full to `names.json` only; everything else shows [`DeviceId::short`].

use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use tracing::warn;
use unicode_normalization::UnicodeNormalization;

pub const NAMES_FILE: &str = "names.json";
/// Longest name in characters, the number included.
pub const MAX_NAME_LEN: usize = 100;
const DAY_MS: i64 = 86_400_000;
/// A name nobody used for this long is free again.
const KEEP_MS: i64 = 30 * DAY_MS;
/// `last_seen_ms` is refreshed when older than this, so names.json is not written at every login.
/// A name is therefore kept for 30 to 31 days.
const REFRESH_MS: i64 = DAY_MS;
/// Records kept at most; beyond this the device not seen for the longest time is forgotten.
const MAX_RECORDS: usize = 1000;

/// A device's random id: 32 hex characters, stored in lower case. `Debug` shows the short form.
#[derive(Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub struct DeviceId(String);

impl DeviceId {
    pub fn parse(s: &str) -> Option<Self> {
        (s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit())).then(|| Self(s.to_ascii_lowercase()))
    }

    /// The first 8 characters: enough to tell devices apart in logs, not enough to log in as one.
    pub fn short(&self) -> &str {
        &self.0[..8]
    }
}

impl std::fmt::Debug for DeviceId {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}…", self.short())
    }
}

impl TryFrom<String> for DeviceId {
    type Error = &'static str;
    fn try_from(s: String) -> Result<Self, Self::Error> {
        Self::parse(&s).ok_or("not a device id")
    }
}

impl From<DeviceId> for String {
    fn from(d: DeviceId) -> String {
        d.0
    }
}

/// Who sent something, as noted in location files, stored logs and the server log.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Who {
    /// The name the server gave.
    pub name: String,
    /// The name the device asked for (empty: none).
    pub requested: String,
    /// First 8 characters of the device id (empty: none, only SuperUser).
    pub device: String,
}

impl From<&str> for Who {
    fn from(name: &str) -> Self {
        Who { name: name.into(), ..Default::default() }
    }
}

impl From<&Who> for Who {
    fn from(w: &Who) -> Self {
        w.clone()
    }
}

/// `name="小明_2" requested="小明" device=1a2b3c4d`
impl std::fmt::Display for Who {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let device = if self.device.is_empty() { "-" } else { &self.device };
        write!(f, "name={:?} requested={:?} device={device}", self.name, self.requested)
    }
}

/// Two names with the same key count as the same name: case, full-width forms and invisible
/// characters make no difference. Names with different keys also differ in lower case (the
/// location store's key) and in their log directory. Empty when nothing visible is left.
pub fn name_key(name: &str) -> String {
    let visible: String = name
        .nfkc()
        .collect::<String>()
        .to_lowercase()
        .nfkc()
        .filter(|c| {
            !matches!(c, '\u{ad}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{fe00}'..='\u{fe0f}' | '\u{feff}')
        })
        .collect();
    let visible = visible.trim();
    if visible.is_empty() { String::new() } else { crate::logs::dir_name(visible) }
}

/// Whether `name` is SuperUser or meant to look like it: any case, width, accents, spaces,
/// punctuation, look-alike Greek and Cyrillic letters, or a number at the end. Such a login
/// needs the admin password, whatever else it carries.
pub fn is_superuser(name: &str) -> bool {
    let letters: String = name
        .nfkd()
        .collect::<String>()
        .to_lowercase()
        .nfkd()
        .filter(|c| c.is_alphanumeric())
        .map(|c| match c {
            'ѕ' | 'ꜱ' => 's',
            'υ' | 'ս' | 'ᴜ' => 'u',
            'р' | 'ρ' | 'ᴘ' => 'p',
            'е' | 'ε' | 'ᴇ' => 'e',
            'г' | 'ʀ' => 'r',
            c => c,
        })
        .collect();
    letters.trim_end_matches(|c: char| c.is_ascii_digit()) == "superuser"
}

fn default_name(role: u32) -> &'static str {
    if role == 2 { "手機" } else { "對講機" }
}

/// `base` for the first device, `base_2`, `base_3`, ... after it; `base` is cut so the whole
/// name fits in [`MAX_NAME_LEN`].
fn numbered(base: &str, n: u32) -> String {
    if n == 1 {
        return base.to_string();
    }
    let suffix = format!("_{n}");
    let cut: String = base.chars().take(MAX_NAME_LEN - suffix.len()).collect();
    cut + &suffix
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Record {
    /// The name this device has.
    pub name: String,
    /// The name it asked for (empty: none).
    pub requested: String,
    /// What `name` was made from: `requested`, or the default name when that is empty.
    base: String,
    device: DeviceId,
    pub last_seen_ms: i64,
}

impl Record {
    pub fn device(&self) -> &DeviceId {
        &self.device
    }
}

/// The table: at most one record per device, and no two with the same name.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Names {
    records: Vec<Record>,
}

#[derive(Serialize, Deserialize)]
struct NamesFile {
    version: u32,
    names: Vec<Record>,
}

impl Names {
    pub fn records(&self) -> &[Record] {
        &self.records
    }

    /// The name for `device`, which asks for `requested` (already trimmed and valid, maybe
    /// empty). `online_names` are the [`name_key`]s of everyone else online, `online` the devices
    /// online. Returns the name and whether the table changed enough to be saved.
    pub fn assign(
        &mut self,
        device: &DeviceId,
        requested: &str,
        role: u32,
        online_names: &HashSet<String>,
        online: &HashSet<DeviceId>,
        now_ms: i64,
    ) -> (String, bool) {
        let before = self.records.len();
        self.records.retain(|r| r.device == *device || online.contains(&r.device) || now_ms - r.last_seen_ms <= KEEP_MS);
        let expired = self.records.len() != before;

        let base = if name_key(requested).is_empty() { default_name(role) } else { requested };
        let base_key = name_key(base);
        if let Some(r) = self.records.iter_mut().find(|r| r.device == *device) {
            if name_key(&r.base) == base_key && !online_names.contains(&name_key(&r.name)) {
                let mut save = expired;
                if name_key(&r.name) == base_key && r.name != base {
                    r.name = base.to_string(); // only the spelling changed, such as upper case
                    save = true;
                }
                if r.requested != requested {
                    r.requested = requested.to_string();
                    r.base = base.to_string();
                    save = true;
                }
                if now_ms - r.last_seen_ms > REFRESH_MS {
                    r.last_seen_ms = now_ms;
                    save = true;
                }
                return (r.name.clone(), save);
            }
        }
        self.records.retain(|r| r.device != *device);
        let taken: HashSet<String> = self.records.iter().map(|r| name_key(&r.name)).collect();
        let name = (1..)
            .map(|n| numbered(base, n))
            .find(|name| {
                let key = name_key(name);
                !taken.contains(&key) && !online_names.contains(&key)
            })
            .expect("some number is free");
        if self.records.len() >= MAX_RECORDS {
            let oldest = (0..self.records.len())
                .filter(|&i| !online.contains(&self.records[i].device))
                .min_by_key(|&i| self.records[i].last_seen_ms);
            if let Some(i) = oldest {
                self.records.swap_remove(i);
            }
        }
        self.records.push(Record {
            name: name.clone(),
            requested: requested.to_string(),
            base: base.to_string(),
            device: device.clone(),
            last_seen_ms: now_ms,
        });
        (name, true)
    }

    /// Notes that `device` is (or was until now) online. Returns whether to save.
    pub fn seen(&mut self, device: &DeviceId, now_ms: i64) -> bool {
        match self.records.iter_mut().find(|r| r.device == *device) {
            Some(r) if now_ms - r.last_seen_ms > REFRESH_MS => {
                r.last_seen_ms = now_ms;
                true
            }
            _ => false,
        }
    }

    /// Forgets who has `name`, so the next device asking for it gets it.
    pub fn release(&mut self, name: &str) -> Option<Record> {
        let key = name_key(name);
        let i = self.records.iter().position(|r| name_key(&r.name) == key)?;
        Some(self.records.swap_remove(i))
    }

    fn parse(bytes: &[u8]) -> anyhow::Result<Self> {
        let file: NamesFile = serde_json::from_slice(bytes)?;
        anyhow::ensure!(file.version == 1, "unknown version {}", file.version);
        // A hand-edited file may repeat a device or a name: the first one counts.
        let (mut names, mut devices) = (HashSet::new(), HashSet::new());
        let mut records = file.names;
        records.retain(|r| {
            let key = name_key(&r.name);
            !key.is_empty() && !is_superuser(&r.name) && !devices.contains(&r.device) && names.insert(key) && devices.insert(r.device.clone())
        });
        Ok(Self { records })
    }

    /// Reads the table without changing anything on disk (for the command line).
    pub fn read(data_dir: &Path) -> anyhow::Result<Self> {
        match std::fs::read(data_dir.join(NAMES_FILE)) {
            Ok(bytes) => Self::parse(&bytes),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Self::default()),
            Err(e) => Err(e.into()),
        }
    }
}

/// Owns `names.json`.
pub struct NamesStore {
    path: PathBuf,
    /// Newest generation written; also serializes the writes (see `Store::save_generation`).
    written: std::sync::Mutex<u64>,
}

impl NamesStore {
    pub fn new(data_dir: &Path) -> Self {
        Self { path: data_dir.join(NAMES_FILE), written: std::sync::Mutex::new(0) }
    }

    /// Never fails: a file that cannot be used is set aside and everyone is numbered anew.
    pub fn load(&self, now_ms: i64) -> Names {
        let dir = self.path.parent().unwrap_or(Path::new("."));
        Names::read(dir).unwrap_or_else(|e| {
            let aside = dir.join(format!("{NAMES_FILE}.corrupt-{now_ms}"));
            let moved = std::fs::rename(&self.path, &aside);
            warn!(error = %format!("{e:#}"), to = %aside.display(), set_aside = moved.is_ok(), "names.json cannot be used; names are given out anew");
            Names::default()
        })
    }

    /// Blocking (fsync): call off the async workers. An older snapshot never replaces a newer one.
    pub fn save_generation(&self, generation: u64, names: &Names) -> anyhow::Result<()> {
        let mut last = self.written.lock().unwrap_or_else(|p| p.into_inner());
        if generation > *last {
            let file = NamesFile { version: 1, names: names.records.clone() };
            crate::state::write_atomic(&self.path, &serde_json::to_vec_pretty(&file)?)?;
            *last = generation;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const T: i64 = 1_797_566_400_000;

    fn id(n: u32) -> DeviceId {
        DeviceId::parse(&format!("{n:032x}")).unwrap()
    }

    /// `assign` with nobody else online.
    fn ask(n: &mut Names, device: u32, name: &str, now: i64) -> String {
        n.assign(&id(device), name, 1, &HashSet::new(), &HashSet::new(), now).0
    }

    #[test]
    fn device_id_is_exactly_32_hex_and_debug_hides_it() {
        let d = DeviceId::parse("ABCDEF0123456789abcdef0123456789").unwrap();
        assert_eq!((d.short(), format!("{d:?}").as_str()), ("abcdef01", "abcdef01…"));
        for bad in ["", "abc", "abcdef0123456789abcdef012345678", "abcdef0123456789abcdef01234567890", "gbcdef0123456789abcdef0123456789", "明明明明明明明明明明ab"] {
            assert!(DeviceId::parse(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn names_are_kept_for_thirty_days_then_freed() {
        let mut n = Names::default();
        assert_eq!(ask(&mut n, 1, "小明", T), "小明");
        assert_eq!(ask(&mut n, 2, "小明", T + 30 * DAY_MS), "小明_2");
        assert_eq!(ask(&mut n, 3, "小明", T + 32 * DAY_MS), "小明");
        assert_eq!(ask(&mut n, 1, "小明", T + 32 * DAY_MS), "小明_3", "came back too late");
        // The numbered one keeps its number although 小明 was free for a moment.
        assert_eq!(ask(&mut n, 2, "小明", T + 33 * DAY_MS), "小明_2");
    }

    #[test]
    fn an_online_device_never_expires() {
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        let (name, _) = n.assign(&id(2), "小明", 1, &HashSet::new(), &HashSet::from([id(1)]), T + 90 * DAY_MS);
        assert_eq!(name, "小明_2");
        assert!(n.seen(&id(1), T + 90 * DAY_MS));
        assert!(!n.seen(&id(1), T + 90 * DAY_MS + 1), "at most one write a day");
        assert!(!n.seen(&id(9), T), "an unknown device gets no record");
    }

    #[test]
    fn a_taken_number_is_skipped() {
        let mut n = Names::default();
        assert_eq!(ask(&mut n, 1, "小明_2", T), "小明_2");
        assert_eq!(ask(&mut n, 2, "小明", T), "小明");
        assert_eq!(ask(&mut n, 3, "小明", T), "小明_3");
        assert_eq!(ask(&mut n, 4, "小明_2", T), "小明_2_2");
    }

    #[test]
    fn case_width_and_invisible_characters_do_not_make_a_new_name() {
        let mut n = Names::default();
        assert_eq!(ask(&mut n, 1, "Alice", T), "Alice");
        assert_eq!(ask(&mut n, 2, "ALICE", T), "ALICE_2");
        assert_eq!(ask(&mut n, 3, "ａｌｉｃｅ", T), "ａｌｉｃｅ_3");
        assert_eq!(ask(&mut n, 4, "Al\u{200b}ice", T), "Al\u{200b}ice_4");
        assert_eq!(ask(&mut n, 5, "\u{200b}", T), "對講機", "nothing visible counts as empty");
        // Same log directory, so not the same name either.
        assert_eq!((ask(&mut n, 6, "a/b", T), ask(&mut n, 7, "a:b", T)), ("a/b".into(), "a:b_2".into()));
        // The same device changing only the spelling is renamed in place.
        assert_eq!(ask(&mut n, 1, "alice", T), "alice");
    }

    #[test]
    fn someone_online_without_a_record_still_blocks_the_name() {
        let mut n = Names::default();
        let (name, _) = n.assign(&id(1), "小明", 1, &HashSet::from([name_key("小明")]), &HashSet::new(), T);
        assert_eq!(name, "小明_2");
    }

    #[test]
    fn long_names_are_cut_to_fit_the_number() {
        let mut n = Names::default();
        let long = "x".repeat(MAX_NAME_LEN);
        for i in 1..=10 {
            assert_eq!(ask(&mut n, i, &long, T).chars().count(), MAX_NAME_LEN);
        }
        assert!(n.records().iter().any(|r| r.name.ends_with("x_10")));
    }

    #[test]
    fn a_full_table_forgets_the_longest_unseen_offline_device() {
        let mut n = Names::default();
        for i in 0..MAX_RECORDS as u32 {
            ask(&mut n, i + 1, &format!("n{i}"), T + i64::from(i));
        }
        let (name, _) = n.assign(&id(5000), "new", 1, &HashSet::new(), &HashSet::from([id(1)]), T + 5000);
        assert_eq!((name.as_str(), n.records().len()), ("new", MAX_RECORDS));
        assert!(n.records().iter().any(|r| r.device == id(1)), "online: kept although the oldest");
        assert!(!n.records().iter().any(|r| r.device == id(2)));
    }

    #[test]
    fn release_frees_exactly_that_name() {
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        ask(&mut n, 2, "小明", T);
        assert_eq!(n.release("小明").map(|r| r.device), Some(id(1)));
        assert_eq!(n.release("小明"), None);
        assert_eq!(ask(&mut n, 2, "小明", T), "小明_2", "keeps its number until released too");
        assert!(n.release("小明_2").is_some());
        assert_eq!(ask(&mut n, 2, "小明", T), "小明");
    }

    #[test]
    fn superuser_look_alikes_are_recognised_and_ordinary_names_are_not() {
        for s in ["superuser", " SUPERUSER ", "ＳｕｐｅｒＵｓｅｒ", "Super\u{200d}User", "super_user", "ЅuреrUѕеr", "SuperUser_2", "SuperUser__３", "ſuperuſer"] {
            assert!(is_superuser(s), "{s:?}");
        }
        for s in ["", "小明", "super", "user", "SuperUser小明", "supervisor", "2", "Superman"] {
            assert!(!is_superuser(s), "{s:?}");
        }
    }

    #[test]
    fn file_round_trip_and_repeated_entries() {
        let dir = tempfile::tempdir().unwrap();
        let store = NamesStore::new(dir.path());
        assert_eq!(store.load(T), Names::default());
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        ask(&mut n, 2, "", T);
        store.save_generation(2, &n).unwrap();
        store.save_generation(1, &Names::default()).unwrap();
        assert_eq!(store.load(T), n, "the older snapshot did not win");

        n.records.push(n.records[0].clone());
        n.records.push(Record { device: id(3), ..n.records[0].clone() });
        store.save_generation(3, &n).unwrap();
        assert_eq!(store.load(T).records().len(), 2);
    }

    #[cfg(unix)]
    #[test]
    fn names_file_is_private() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        NamesStore::new(dir.path()).save_generation(1, &Names::default()).unwrap();
        let mode = std::fs::metadata(dir.path().join(NAMES_FILE)).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
    }
}
