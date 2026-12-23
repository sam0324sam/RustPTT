//! Log uploads from radios and phones (`RustpttLog`): `UPLOAD` handling, the periodic
//! `REQUEST` to clients that have logs to send, and pruning of the stored logs.

use super::*;

impl Server {
    /// `UPLOAD` from radios and phones: checked, stored off the async workers, then `ACK`ed
    /// (with the `request_id` it carried). Everything else, and stock clients, is ignored.
    pub(super) fn log_upload(&self, client: &Arc<Client>, m: mp::RustpttLog) {
        use mp::rustptt_log::Kind;
        let kind = m.kind.and_then(|k| Kind::try_from(k).ok()).unwrap_or(Kind::Unspecified);
        if kind != Kind::Upload {
            return;
        }
        let (who, role) = match self.world.lock().unwrap().user(client.session) {
            Some(u) => (u.who(), u.role),
            None => return,
        };
        if role != 1 && role != 2 {
            debug!(session = client.session, role, "RustpttLog from a stock client ignored");
            return;
        }
        let request_id = m.request_id.unwrap_or_default();
        let ack = move |error: Option<&str>| {
            frame(
                MsgType::RustpttLog,
                &mp::RustpttLog {
                    kind: Some(Kind::Ack as i32),
                    request_id: Some(request_id.clone()),
                    error: error.map(str::to_string),
                    ..Default::default()
                },
            )
        };
        let name = who.name.clone();
        let data = m.data.unwrap_or_default();
        let now = crate::loc_io::now_ms();
        if data.len() > logs::MAX_UPLOAD {
            warn!(%name, size = data.len(), "log upload refused: too large");
            client.send(ack(Some("too large")));
            return;
        }
        let allowed = self.log_rate.lock().unwrap_or_else(PoisonError::into_inner).try_acquire(&name, now);
        if !allowed {
            warn!(%name, "log upload refused: rate limited");
            client.send(ack(Some("rate limited")));
            return;
        }
        let reason = m.reason.unwrap_or_default();
        let data = match logs::with_header(&who, &data) {
            Ok(d) => d,
            Err(e) => {
                warn!(%name, "log header failed: {e}");
                data
            }
        };
        let dir = self.cfg.data_dir.clone();
        let client = client.clone();
        let (total, pruning, cap) = (self.log_total.clone(), self.log_pruning.clone(), self.cfg.log_max_total);
        tokio::spawn(async move {
            let n = data.len() as u64;
            if !logs::reserve(&dir, &total, &pruning, cap, n, now).await {
                warn!(%name, "log upload refused: storage full");
                client.send(ack(Some("storage full")));
                return;
            }
            match logs::save_log(&dir, &name, &reason, &data, now).await {
                Ok(path) => {
                    info!(path = %path.display(), size = data.len(), "log stored: {who}");
                    client.send(ack(None));
                }
                Err(e) => {
                    total.fetch_sub(n, Ordering::AcqRel);
                    warn!(%name, "log write failed: {e:#}");
                    client.send(ack(Some("write failed")));
                }
            }
        });
    }

    /// Called from the 1 s tick: sends queued log requests to people who are online (radios
    /// and phones) and deletes those request files. A round is skipped while the previous one
    /// is still running; world is only locked to collect the matching connections.
    pub fn log_tick(self: &Arc<Self>, now_ms: i64) {
        if self.log_requesting.swap(true, Ordering::AcqRel) {
            return;
        }
        let srv = self.clone();
        tokio::spawn(async move {
            srv.release_names(now_ms).await;
            srv.send_log_requests(now_ms).await;
            srv.log_requesting.store(false, Ordering::Release);
        });
    }

    /// `rustptt-server release-name`: forgets who has a name. The table belongs to the running
    /// server, so the command only leaves a request file. Someone online keeps the name until
    /// they leave or log in again.
    async fn release_names(&self, now_ms: i64) {
        for req in logs::pending_releases(&self.cfg.data_dir, now_ms).await {
            let released = {
                let mut w = self.world.lock().unwrap();
                let r = w.names.release(&req.name);
                if r.is_some() {
                    self.persist_names(&w);
                }
                r
            };
            match released {
                Some(r) => info!(requested = %r.requested, device = r.device().short(), "name released: {}", r.name),
                None => warn!("release-name: nobody has the name {}", req.name),
            }
            if let Err(e) = tokio::fs::remove_file(&req.path).await {
                warn!("names: removing {}: {e}", req.path.display());
            }
        }
    }

    async fn send_log_requests(&self, now_ms: i64) {
        let pending = logs::pending_requests(&self.cfg.data_dir, now_ms).await;
        for req in pending {
            let want = req.name.to_lowercase();
            let targets: Vec<Arc<Client>> = {
                let w = self.world.lock().unwrap();
                w.authed().filter(|(_, u)| matches!(u.role, 1 | 2) && u.name.to_lowercase() == want).map(|(c, _)| c.clone()).collect()
            };
            if targets.is_empty() {
                continue;
            }
            let f = frame(
                MsgType::RustpttLog,
                &mp::RustpttLog {
                    kind: Some(mp::rustptt_log::Kind::Request as i32),
                    reason: Some("remote".into()),
                    request_id: Some(req.request_id.clone()),
                    ..Default::default()
                },
            );
            for c in &targets {
                c.send(f.clone());
            }
            info!(name = %req.name, id = %req.request_id, to = targets.len(), "log requested");
            if let Err(e) = tokio::fs::remove_file(&req.path).await {
                warn!("logs: removing {}: {e}", req.path.display());
            }
        }
    }

    /// Hourly: drops logs past retention or over the size cap, off the async workers' critical path.
    pub fn log_prune(self: &Arc<Self>, now_ms: i64) {
        if self.log_pruning.swap(true, Ordering::AcqRel) {
            return;
        }
        let srv = self.clone();
        tokio::spawn(async move {
            let left = logs::prune_logs(&srv.cfg.data_dir, now_ms, srv.cfg.log_max_total).await;
            srv.log_total.store(left, Ordering::Release);
            srv.log_pruning.store(false, Ordering::Release);
        });
    }
}
