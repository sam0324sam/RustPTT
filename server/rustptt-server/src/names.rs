//! Which device owns which name. A device is known by the random id its app sends at login
//! ([`DeviceId`]); a name another device already has gets `_2`, `_3`, ... The table is kept in
//! `<data_dir>/names.json`, so a device gets the same name back after a restart, and a name stays
//! reserved while its owner is offline. The rules here are pure; only [`NamesStore`] does I/O.
//!
//! The id is not a password: the server looks at it only after the password check. It is written
//! in full to `names.json` only; everything else shows [`DeviceId::short`].

use anyhow::Context;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use tracing::warn;
use unicode_normalization::UnicodeNormalization;

pub const NAMES_FILE: &str = "names.json";
/// Longest name in characters, the number included.
pub const MAX_NAME_LEN: usize = 100;
const DAY_MS: i64 = 86_400_000;
/// A name nobody used for this long is free again. One day more than promised, because
/// `last_seen_ms` may be up to [`REFRESH_MS`] old: a name is kept for 30 to 31 days.
const KEEP_MS: i64 = 31 * DAY_MS;
/// `last_seen_ms` is refreshed when older than this, so names.json is not written at every login.
const REFRESH_MS: i64 = DAY_MS;
/// Records kept at most; beyond this only an expired one makes room.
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

/// Given when a device asks for no name. The app shows and sends the same one.
const DEFAULT_NAME: &str = "User";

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
struct NamesFile<R> {
    version: u32,
    names: Vec<R>,
}

impl Names {
    pub fn records(&self) -> &[Record] {
        &self.records
    }

    pub fn has(&self, device: &DeviceId) -> bool {
        self.records.iter().any(|r| r.device == *device)
    }

    /// The name for `device`, which asks for `requested` (already trimmed and valid, maybe
    /// empty). `online_names` are the [`name_key`]s of everyone else online, `online` the devices
    /// online. Returns the name and whether the table changed enough to be saved.
    ///
    /// An expired record goes only when its name or its place is needed, so a clock that jumps
    /// ahead for a moment does not empty the table. A table full of reserved names takes no new
    /// record: the device gets a free name for this login only.
    pub fn assign(
        &mut self,
        device: &DeviceId,
        requested: &str,
        online_names: &HashSet<String>,
        online: &HashSet<DeviceId>,
        now_ms: i64,
    ) -> (String, bool) {
        let expired = |r: &Record| !online.contains(&r.device) && now_ms - r.last_seen_ms > KEEP_MS;

        let base = if name_key(requested).is_empty() { DEFAULT_NAME } else { requested };
        let base_key = name_key(base);
        if let Some(r) = self.records.iter_mut().find(|r| r.device == *device) {
            if name_key(&r.base) == base_key && !online_names.contains(&name_key(&r.name)) {
                let mut save = false;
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
        let before = self.records.len();
        self.records.retain(|r| r.device != *device);
        let taken: HashSet<String> = self.records.iter().filter(|r| !expired(r)).map(|r| name_key(&r.name)).collect();
        let free = |base: &str| {
            (1..)
                .map(|n| numbered(base, n))
                .find(|name| {
                    let key = name_key(name);
                    !taken.contains(&key) && !online_names.contains(&key)
                })
                .expect("some number is free")
        };
        let mut name = free(base);
        if is_superuser(&name) {
            name = free(DEFAULT_NAME); // cutting a long name left only the SuperUser part
        }
        let key = name_key(&name);
        self.records.retain(|r| name_key(&r.name) != key);
        if self.records.len() >= MAX_RECORDS {
            let oldest = (0..self.records.len())
                .filter(|&i| expired(&self.records[i]))
                .min_by_key(|&i| self.records[i].last_seen_ms);
            match oldest {
                Some(i) => drop(self.records.swap_remove(i)),
                None => return (name, self.records.len() != before),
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

    /// The table and how many entries were left out: damaged ones, and in a hand-edited file
    /// those that repeat a device or a name (the first one counts).
    fn parse(bytes: &[u8]) -> anyhow::Result<(Self, usize)> {
        let file: NamesFile<serde_json::Value> = serde_json::from_slice(bytes)?;
        anyhow::ensure!(file.version == 1, "unknown version {}", file.version);
        let total = file.names.len();
        let (mut names, mut devices) = (HashSet::new(), HashSet::new());
        let mut records: Vec<Record> = file.names.into_iter().filter_map(|v| serde_json::from_value(v).ok()).collect();
        records.retain(|r| {
            let key = name_key(&r.name);
            !key.is_empty() && !is_superuser(&r.name) && !devices.contains(&r.device) && names.insert(key) && devices.insert(r.device.clone())
        });
        let skipped = total - records.len();
        Ok((Self { records }, skipped))
    }

    /// Reads the table without changing anything on disk (for the command line).
    pub fn read(data_dir: &Path) -> anyhow::Result<Self> {
        match std::fs::read(data_dir.join(NAMES_FILE)) {
            Ok(bytes) => Ok(Self::parse(&bytes)?.0),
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

    /// The table at startup. Damaged entries are left out; a file damaged as a whole gives an
    /// empty table. Either way the original is copied to `names.json.corrupt-<now_ms>` first.
    ///
    /// Fails when the file is there but cannot be read, or the copy cannot be written: going on
    /// would give reserved names away and then overwrite the file.
    pub fn load(&self, now_ms: i64) -> anyhow::Result<Names> {
        let bytes = match std::fs::read(&self.path) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Names::default()),
            Err(e) => return Err(anyhow::Error::new(e).context(format!("cannot read {}", self.path.display()))),
        };
        let (names, problem) = match Names::parse(&bytes) {
            Ok((names, 0)) => return Ok(names),
            Ok((names, skipped)) => (names, format!("{skipped} unusable entries left out")),
            Err(e) => (Names::default(), format!("unusable, names are given out anew: {e:#}")),
        };
        let copy = self.path.with_file_name(format!("{NAMES_FILE}.corrupt-{now_ms}"));
        crate::state::write_atomic(&copy, &bytes).with_context(|| format!("cannot copy the damaged {NAMES_FILE}"))?;
        self.write(&names)?;
        warn!(kept = names.records.len(), original = %copy.display(), "{NAMES_FILE}: {problem}");
        Ok(names)
    }

    fn write(&self, names: &Names) -> anyhow::Result<()> {
        let file = NamesFile { version: 1, names: names.records.clone() };
        crate::state::write_atomic(&self.path, &serde_json::to_vec_pretty(&file)?)
    }

    /// Blocking (fsync): call off the async workers. An older snapshot never replaces a newer one.
    pub fn save_generation(&self, generation: u64, names: &Names) -> anyhow::Result<()> {
        let mut last = self.written.lock().unwrap_or_else(|p| p.into_inner());
        if generation > *last {
            self.write(names)?;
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
        n.assign(&id(device), name, &HashSet::new(), &HashSet::new(), now).0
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
        let (name, _) = n.assign(&id(2), "小明", &HashSet::new(), &HashSet::from([id(1)]), T + 90 * DAY_MS);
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
        assert_eq!(ask(&mut n, 5, "\u{200b}", T), "User", "nothing visible counts as empty");
        // Same log directory, so not the same name either.
        assert_eq!((ask(&mut n, 6, "a/b", T), ask(&mut n, 7, "a:b", T)), ("a/b".into(), "a:b_2".into()));
        // The same device changing only the spelling is renamed in place.
        assert_eq!(ask(&mut n, 1, "alice", T), "alice");
    }

    #[test]
    fn someone_online_without_a_record_still_blocks_the_name() {
        let mut n = Names::default();
        let (name, _) = n.assign(&id(1), "小明", &HashSet::from([name_key("小明")]), &HashSet::new(), T);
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
    fn a_full_table_never_pushes_out_a_reserved_name() {
        let mut n = Names::default();
        for i in 0..MAX_RECORDS as u32 {
            ask(&mut n, i + 1, &format!("n{i}"), T + i64::from(i));
        }
        let before = n.clone();
        // Newcomers get a free name but no record, however many there are.
        for i in 0..50 {
            let (name, save) = n.assign(&id(5000 + i), "n7", &HashSet::new(), &HashSet::new(), T + 5000);
            assert_eq!((name.as_str(), save), ("n7_2", false));
            assert!(!n.has(&id(5000 + i)));
        }
        assert_eq!(n, before);
        // A device with a record is served as before, a new name included.
        assert_eq!(ask(&mut n, 8, "n7", T + 5000), "n7");
        assert_eq!(ask(&mut n, 8, "other", T + 5000), "other");
        assert_eq!(n.records().len(), MAX_RECORDS);
        // An expired record makes room; one of a device online does not.
        let late = T + 40 * DAY_MS;
        let (name, save) = n.assign(&id(6000), "new", &HashSet::new(), &HashSet::from([id(1)]), late);
        assert_eq!((name.as_str(), save, n.records().len()), ("new", true, MAX_RECORDS));
        assert!(n.has(&id(6000)) && n.has(&id(1)) && !n.has(&id(2)));
    }

    #[test]
    fn a_clock_jump_alone_frees_nothing() {
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        ask(&mut n, 2, "小華", T + 60 * DAY_MS); // the clock was wrong for one login
        assert_eq!(ask(&mut n, 3, "小明", T + 1), "小明_2");
        assert_eq!(ask(&mut n, 1, "小明", T + 2), "小明");
    }

    #[test]
    fn a_name_is_kept_at_least_thirty_days_after_the_last_login() {
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        ask(&mut n, 1, "小明", T + DAY_MS); // not written: seen a day ago at most
        assert_eq!(ask(&mut n, 2, "小明", T + 31 * DAY_MS), "小明_2");
    }

    #[test]
    fn cutting_a_long_name_never_leaves_a_superuser_look_alike() {
        let mut n = Names::default();
        let tricky = format!("SuperUser{}x", "\u{200b}".repeat(90));
        assert!(!is_superuser(&tricky));
        assert_eq!(ask(&mut n, 1, &tricky, T), tricky);
        assert_eq!(ask(&mut n, 2, &tricky, T), "User");
        assert_eq!(ask(&mut n, 3, &tricky, T), "User_2");
        assert_eq!(ask(&mut n, 2, &tricky, T), "User", "and it keeps it");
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

    fn copies(dir: &Path) -> Vec<Vec<u8>> {
        let is_copy = |e: &std::fs::DirEntry| e.file_name().to_string_lossy().starts_with("names.json.corrupt-");
        std::fs::read_dir(dir).unwrap().flatten().filter(is_copy).map(|e| std::fs::read(e.path()).unwrap()).collect()
    }

    #[test]
    fn file_round_trip_and_repeated_entries() {
        let dir = tempfile::tempdir().unwrap();
        let store = NamesStore::new(dir.path());
        assert_eq!(store.load(T).unwrap(), Names::default());
        let mut n = Names::default();
        ask(&mut n, 1, "小明", T);
        ask(&mut n, 2, "", T);
        store.save_generation(2, &n).unwrap();
        store.save_generation(1, &Names::default()).unwrap();
        assert_eq!(store.load(T).unwrap(), n, "the older snapshot did not win");
        assert!(copies(dir.path()).is_empty());

        n.records.push(n.records[0].clone());
        n.records.push(Record { device: id(3), ..n.records[0].clone() });
        store.save_generation(3, &n).unwrap();
        assert_eq!(store.load(T).unwrap().records().len(), 2);
    }

    #[test]
    fn one_bad_entry_costs_only_itself_and_the_original_is_kept() {
        let dir = tempfile::tempdir().unwrap();
        let store = NamesStore::new(dir.path());
        let mut n = Names::default();
        for i in 1..=5 {
            ask(&mut n, i, "小明", T);
        }
        store.save_generation(1, &n).unwrap();
        let path = dir.path().join(NAMES_FILE);
        let text = std::fs::read_to_string(&path).unwrap().replace(&format!("{:032x}", 3), "typo");
        std::fs::write(&path, &text).unwrap();

        let mut got = store.load(T).unwrap();
        assert_eq!(got.records().len(), 4);
        assert_eq!(ask(&mut got, 5, "小明", T), "小明_5");
        assert_eq!(copies(dir.path()), [text.into_bytes()]);
        assert_eq!(store.load(T + 1).unwrap().records().len(), 4);
        assert_eq!(copies(dir.path()).len(), 1, "the cleaned table was written, so no copy at every start");
    }

    #[test]
    fn a_broken_file_is_copied_before_starting_empty() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join(NAMES_FILE), b"{broken").unwrap();
        assert_eq!(NamesStore::new(dir.path()).load(T).unwrap(), Names::default());
        assert_eq!(copies(dir.path()), [b"{broken".to_vec()]);
    }

    #[test]
    fn a_file_that_cannot_be_read_is_an_error_and_stays_untouched() {
        let dir = tempfile::tempdir().unwrap();
        // A directory in its place: reading fails with something else than "not found".
        std::fs::create_dir(dir.path().join(NAMES_FILE)).unwrap();
        assert!(NamesStore::new(dir.path()).load(T).is_err());
        assert!(dir.path().join(NAMES_FILE).is_dir() && copies(dir.path()).is_empty());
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
