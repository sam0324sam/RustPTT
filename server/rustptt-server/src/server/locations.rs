//! Location sharing (`RustpttLocation` and the fixes carried by heartbeats): ingest, phone
//! subscriptions, snapshots and coalesced `UPDATE`s.

use super::*;

/// At most one location `UPDATE` per member per this interval; more are merged and sent later.
const UPDATE_INTERVAL: Duration = Duration::from_secs(1);
/// Each `SNAPSHOT` batch encodes to at most this many bytes.
const SNAPSHOT_MAX_BYTES: usize = 256 * 1024;

impl Server {
    /// Stores the fixes and health carried by a heartbeat, queues them for disk and pushes them
    /// to subscribed phones. Returns the ack for the Ping reply.
    pub(super) fn ingest_location(&self, client: &Arc<Client>, m: &mp::Ping) -> Option<u64> {
        let who = self.world.lock().unwrap().user(client.session)?.who();
        let now = crate::loc_io::now_ms();
        let (ingest, member) = {
            let mut store = self.locations();
            let mut ingest = store.ingest(&who.name, &m.rustptt_fixes, m.rustptt_health.as_ref(), now);
            store.note_device(&who);
            let member = if ingest.changed {
                store.member(&who.name, client.session).map(|mut mm| {
                    mm.track = std::mem::take(&mut ingest.today);
                    mm
                })
            } else {
                None
            };
            (ingest, member)
        }; // locations released before anything below takes world
        self.loc_writer.append(&who, &ingest.accepted);
        if ingest.changed {
            self.loc_writer.mark_dirty();
            if let Some(member) = member {
                self.publish(member);
            }
        }
        ingest.ack
    }

    /// A phone's map request: `SUBSCRIBE`, `UNSUBSCRIBE` or `LOCATE_NOW`. Anything else, and any
    /// of these from a connection that is not a phone (role 2), is ignored.
    pub(super) fn location_request(&self, client: &Arc<Client>, m: mp::RustpttLocation) {
        use mp::rustptt_location::Kind;
        let kind = m.kind.and_then(|k| Kind::try_from(k).ok()).unwrap_or(Kind::Unspecified);
        if !matches!(kind, Kind::Subscribe | Kind::Unsubscribe | Kind::LocateNow) {
            debug!(session = client.session, kind = m.kind, "RustpttLocation kind ignored");
            return;
        }
        // Role gate, the subscription flag and who to send to, in one world scope.
        let (online, reporters) = {
            let mut w = self.world.lock().unwrap();
            let Some(u) = w.user_mut(client.session) else { return };
            if u.role != 2 {
                debug!(session = client.session, role = u.role, ?kind, "RustpttLocation from a non-phone ignored");
                return;
            }
            match kind {
                Kind::Subscribe => {
                    // Subscribed before the snapshot is read, so a point stored meanwhile is in
                    // the snapshot or pushed as an UPDATE. That UPDATE can reach the phone
                    // before the snapshot (the snapshot is sent on the bulk path after the locks
                    // are released).
                    u.subscribed = true;
                    let online: HashMap<String, u32> =
                        w.authed().map(|(c, u)| (u.name.to_lowercase(), c.session)).collect();
                    (Some(online), Vec::new())
                }
                Kind::Unsubscribe => {
                    u.subscribed = false;
                    client.abort_snapshot();
                    return;
                }
                _ => {
                    let reporters: Vec<Arc<Client>> =
                        w.authed().filter(|(_, u)| matches!(u.role, 1 | 2)).map(|(c, _)| c.clone()).collect();
                    (None, reporters)
                }
            }
        }; // world released

        if let Some(online) = online {
            let members = self.locations().members(&online, m.since_ms());
            let sent: Vec<(String, u32)> = members.iter().map(|m| (m.name().to_string(), m.session())).collect();
            let chunks = crate::location::snapshot_chunks(members, SNAPSHOT_MAX_BYTES);
            debug!(session = client.session, batches = chunks.len(), "location snapshot");
            let frames: Vec<Bytes> = chunks.iter().map(|chunk| frame(MsgType::RustpttLocation, chunk)).collect();
            // On the bulk path: a large snapshot waits for the phone to read instead of filling
            // the control queue. A newer SUBSCRIBE replaces a snapshot still being sent (aborted
            // before the new one starts, so an old batch cannot follow the new reconcile).
            client.abort_snapshot();
            let (c, world, locations) = (client.clone(), self.world.clone(), self.locations.clone());
            let task = tokio::spawn(async move {
                for f in frames {
                    if !c.send_wait(f).await {
                        return;
                    }
                }
                reconcile_snapshot(&world, &locations, &c, &sent);
            });
            client.set_snapshot_task(task.abort_handle());
            return;
        }

        {
            let mut last = self.last_locate_now.lock().unwrap_or_else(PoisonError::into_inner);
            let now = Instant::now();
            if last.is_some_and(|t| now.duration_since(t) < self.cfg.locate_now_cooldown) {
                debug!(session = client.session, "LOCATE_NOW inside the cooldown ignored");
                return;
            }
            *last = Some(now);
        }
        info!(session = client.session, reporters = reporters.len(), "locate now");
        let f = frame(
            MsgType::RustpttLocation,
            &mp::RustpttLocation { kind: Some(Kind::ReportNow as i32), ..Default::default() },
        );
        for c in &reporters {
            c.send(f.clone());
        }
    }

    /// Connections subscribed to location updates.
    fn subscribers(&self) -> Vec<Arc<Client>> {
        let w = self.world.lock().unwrap();
        w.authed().filter(|(_, u)| u.subscribed).map(|(c, _)| c.clone()).collect()
    }

    /// Pushes one member's new state to every subscribed phone, at most once a second per
    /// member; anything sooner is merged and sent by `location_tick`. Must not be called while
    /// holding the locations lock (it takes world).
    pub fn publish(&self, member: mp::RustpttMember) {
        let targets = self.subscribers();
        if targets.is_empty() {
            return;
        }
        let key = member.name().to_lowercase();
        let now = Instant::now();
        {
            let mut p = self.pending_updates();
            if let Some(pending) = p.pending.get_mut(&key) {
                merge_update(pending, member);
                return;
            }
            if p.last_sent.get(&key).is_some_and(|t| now.duration_since(*t) < UPDATE_INTERVAL) {
                p.pending.insert(key, member);
                return;
            }
            p.last_sent.insert(key, now);
        }
        send_update(&targets, member);
    }

    /// Once a second: roll the location day and send merged updates that are due.
    pub fn location_tick(&self, now_ms: i64) {
        self.locations().roll_day(now_ms);
        let now = Instant::now();
        let due: Vec<mp::RustpttMember> = {
            let mut p = self.pending_updates();
            let PendingUpdates { last_sent, pending } = &mut *p;
            let keys: Vec<String> = pending
                .keys()
                .filter(|k| last_sent.get(*k).is_none_or(|t| now.duration_since(*t) >= UPDATE_INTERVAL))
                .cloned()
                .collect();
            let due = keys
                .into_iter()
                .filter_map(|k| {
                    let m = pending.remove(&k)?;
                    last_sent.insert(k, now);
                    Some(m)
                })
                .collect();
            last_sent.retain(|k, t| pending.contains_key(k) || now.duration_since(*t) < UPDATE_INTERVAL);
            due
        };
        if due.is_empty() {
            return;
        }
        let targets = self.subscribers();
        for m in due {
            send_update(&targets, m);
        }
    }
}

/// Location `UPDATE` coalescing state, keyed by lowercase member name.
#[derive(Default)]
pub(super) struct PendingUpdates {
    /// When each member's last `UPDATE` went out.
    last_sent: HashMap<String, Instant>,
    /// Updates waiting for their member's interval to pass.
    pending: HashMap<String, mp::RustpttMember>,
}

/// Folds a newer update into a pending one: new points appended (deduplicated by seq and
/// time), and the newest name, session, last seen and health.
fn merge_update(into: &mut mp::RustpttMember, newer: mp::RustpttMember) {
    let seen: HashSet<(u64, i64)> = into.track.iter().map(|f| (f.seq(), f.time_ms())).collect();
    into.track.extend(newer.track.into_iter().filter(|f| !seen.contains(&(f.seq(), f.time_ms()))));
    into.track.sort_by_key(|f| f.time_ms());
    if newer.name.is_some() {
        into.name = newer.name;
    }
    if newer.session.is_some() {
        into.session = newer.session;
    }
    if newer.last_seen_ms.is_some() {
        into.last_seen_ms = newer.last_seen_ms;
    }
    if newer.health.is_some() {
        into.health = newer.health;
    }
}

/// Runs right after a snapshot's last batch is queued. Control `UPDATE`s overtake queued bulk
/// batches, so a login or logout during the drain may have reached the phone before the batch
/// that still names the old session. For every member whose session differs from the one in
/// the snapshot (`sent`: name, session), queue `member(name, current session)` behind the last
/// batch. The client queue is one FIFO, so these arrive after every batch. Done under `world`
/// (with the non-blocking `send`), so a later login or logout publishes its own `UPDATE` after
/// these.
fn reconcile_snapshot(world: &Mutex<World>, locations: &Mutex<LocationStore>, client: &Arc<Client>, sent: &[(String, u32)]) {
    let w = world.lock().unwrap();
    let online: HashMap<String, u32> = w.authed().map(|(c, u)| (u.name.to_lowercase(), c.session)).collect();
    let changed: Vec<(&str, u32)> = sent
        .iter()
        .filter_map(|(name, then)| {
            let now = online.get(&name.to_lowercase()).copied().unwrap_or(0);
            (now != *then).then_some((name.as_str(), now))
        })
        .collect();
    if changed.is_empty() {
        return;
    }
    // Lock order world -> locations.
    let members: Vec<mp::RustpttMember> = {
        let locs = locations.lock().unwrap_or_else(PoisonError::into_inner);
        changed.iter().filter_map(|(name, session)| locs.member(name, *session)).collect()
    };
    debug!(session = client.session, members = members.len(), "location snapshot reconciled");
    for m in members {
        send_update(std::slice::from_ref(client), m);
    }
    drop(w);
}

fn send_update(targets: &[Arc<Client>], member: mp::RustpttMember) {
    let f = frame(
        MsgType::RustpttLocation,
        &mp::RustpttLocation {
            kind: Some(mp::rustptt_location::Kind::Update as i32),
            members: vec![member],
            ..Default::default()
        },
    );
    for c in targets {
        c.send(f.clone());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fix(seq: u64, t: i64) -> mp::RustpttFix {
        mp::RustpttFix { seq: Some(seq), time_ms: Some(t), ..Default::default() }
    }

    #[test]
    fn merged_update_dedups_points_and_keeps_the_newest_state() {
        let health = |b| Some(mp::RustpttHealth { battery_pct: Some(b), ..Default::default() });
        let mut into = mp::RustpttMember {
            name: Some("hiyoko".into()),
            session: Some(3),
            last_seen_ms: Some(1_000),
            track: vec![fix(1, 100), fix(2, 200)],
            health: health(80),
        };
        let newer = mp::RustpttMember {
            name: Some("Hiyoko".into()),
            session: Some(4),
            last_seen_ms: Some(2_000),
            track: vec![fix(2, 200), fix(3, 300)],
            health: None,
        };
        merge_update(&mut into, newer);
        let pts: Vec<(u64, i64)> = into.track.iter().map(|f| (f.seq(), f.time_ms())).collect();
        assert_eq!(pts, vec![(1, 100), (2, 200), (3, 300)]);
        assert_eq!((into.name(), into.session(), into.last_seen_ms()), ("Hiyoko", 4, 2_000));
        assert_eq!(into.health, health(80)); // no newer health: keep the last one
    }
}
