use crate::{error::Result, types::*, ConfidentialFfiError};
use kodera_rs::{confidential_records::*, confidential_room::*};
use std::sync::{
    atomic::{AtomicBool, AtomicU64, Ordering},
    Arc, Mutex,
};

/// Implementations must bound disk/network ingress before returning, remain synchronous,
/// and never re-enter a handle. Networking belongs outside the serialized executor.
#[uniffi::export(callback_interface)]
pub trait HostVaultCallback: Send + Sync {
    fn check_current(&self) -> Result<bool>;
    fn fetch_roster(&self) -> Result<Vec<FfiRosterEntry>>;
    fn fetch_feed_page(&self, after_sequence: u64) -> Result<FfiFeedPage>;
    fn pin_history(&self, pin: FfiHistoryPin) -> Result<()>;
    fn verify_history_pin(&self, pin: FfiHistoryPin, ack: FfiCasAcknowledgement) -> Result<bool>;
    fn compare_and_swap_initial_room(&self, req: FfiInitialRoomCasRequest)
        -> Result<FfiCasOutcome>;
    fn compare_and_swap_room(&self, req: FfiRoomCasRequest) -> Result<FfiCasOutcome>;
}

#[derive(Clone)]
pub(crate) struct CallbackHostBridge {
    pub(crate) callback: Arc<dyn HostVaultCallback>,
    pub(crate) closed: Arc<AtomicBool>,
    pub(crate) device_closed: Arc<AtomicBool>,
    after: Arc<AtomicU64>,
    pub(crate) last_pin: Arc<Mutex<Option<FfiHistoryPin>>>,
    pub(crate) last_room: Arc<Mutex<Option<FfiRoomCasRequest>>>,
    pub(crate) last_initial: Arc<Mutex<Option<FfiInitialRoomCasRequest>>>,
}
redacted_debug!(CallbackHostBridge);
impl CallbackHostBridge {
    pub(crate) fn new(
        callback: Arc<dyn HostVaultCallback>,
        closed: Arc<AtomicBool>,
        device_closed: Arc<AtomicBool>,
    ) -> Self {
        Self {
            callback,
            closed,
            device_closed,
            after: Arc::new(AtomicU64::new(0)),
            last_pin: Arc::new(Mutex::new(None)),
            last_room: Arc::new(Mutex::new(None)),
            last_initial: Arc::new(Mutex::new(None)),
        }
    }
    fn active(&self) -> Result<bool> {
        Ok(!self.closed.load(Ordering::Acquire) && !self.device_closed.load(Ordering::Acquire))
    }
    fn page(&self, after: u64) -> Result<FfiFeedPage> {
        let page = self.callback.fetch_feed_page(after)?;
        cap(page.envelopes.len(), ROOM_ROSTER_MAX_MEMBERS)?;
        cap(page.page_id.len(), 256)?;
        let mut size = page
            .page_id
            .len()
            .checked_add(32)
            .ok_or(ConfidentialFfiError::Capacity)?;
        for item in &page.envelopes {
            validate_envelope(item)?;
            size = size
                .checked_add(item.ciphertext.len())
                .and_then(|v| v.checked_add(item.id.len() + item.sender_device_id.len() + 32))
                .ok_or(ConfidentialFfiError::Capacity)?;
            cap(size, DISCOVERY_CONTAINER_MAX_BYTES)?;
        }
        if let Some(resolution) = &page.staged_commit {
            id(&resolution.id)?;
            key(&resolution.request_sha256)?;
            // Every outcome contains at most one fixed-size digest; validate before cloning.
            match &resolution.outcome {
                FfiStagedCommitOutcome::Unknown => {}
                FfiStagedCommitOutcome::Accepted { commit_sha256, .. } => {
                    key(commit_sha256)?;
                }
                FfiStagedCommitOutcome::Refused {
                    winning_commit_sha256,
                    ..
                } => {
                    key(winning_commit_sha256)?;
                }
            }
            size = size
                .checked_add(160)
                .ok_or(ConfidentialFfiError::Capacity)?;
        }
        cap(size, DISCOVERY_CONTAINER_MAX_BYTES)?;
        Ok(page)
    }
    pub(crate) fn remember_room(&self, req: FfiRoomCasRequest) -> Result<()> {
        self.after.store(req.cursor, Ordering::Release);
        *self
            .last_room
            .lock()
            .map_err(|_| ConfidentialFfiError::Quarantined)? = Some(req);
        Ok(())
    }
}
pub(crate) fn validate_envelope(item: &FfiFeedEnvelope) -> Result<()> {
    id(&item.id)?;
    id(&item.sender_device_id)?;
    cap(item.ciphertext.len(), ROOM_WIRE_MAX_BYTES)
}
pub(crate) fn validate_peers(peers: &[FfiPeerPackage]) -> Result<()> {
    cap(peers.len(), ROOM_ROSTER_MAX_MEMBERS)?;
    for p in peers {
        id(&p.device_id)?;
        key(&p.public_key)?;
        cap(p.key_package.len(), ROOM_KEY_PACKAGE_MAX_BYTES)?;
    }
    Ok(())
}
pub(crate) fn validate_sends(items: &[FfiPendingSend]) -> Result<()> {
    cap(items.len(), MAX_PENDING_SENDS_COUNT)?;
    let mut total = 0usize;
    for p in items {
        id(&p.id)?;
        cap(p.ciphertext.len(), MAX_PENDING_SEND_ITEM_BYTES)?;
        total = total
            .checked_add(p.ciphertext.len())
            .ok_or(ConfidentialFfiError::Capacity)?;
        cap(total, MAX_PENDING_SENDS_TOTAL_BYTES)?;
    }
    Ok(())
}
impl ConfidentialHostVault for CallbackHostBridge {
    fn check_current(&self) -> std::result::Result<bool, HostVaultError> {
        if !self.active()? {
            return Ok(false);
        }
        let current = self.callback.check_current()?;
        Ok(current && self.active()?)
    }
    fn current_roster(&self) -> std::result::Result<Vec<RoomRosterTarget>, HostVaultError> {
        let rows = self.callback.fetch_roster()?;
        cap(rows.len(), ROOM_ROSTER_MAX_MEMBERS)?;
        for row in &rows {
            id(&row.device_id)?;
            key(&row.public_key)?;
        }
        rows.into_iter()
            .map(TryInto::try_into)
            .collect::<Result<_>>()
            .map_err(Into::into)
    }
    fn current_feed_page(&self, after: u64) -> std::result::Result<RoomFeedPage, HostVaultError> {
        let page = self.page(after)?;
        self.after.store(after, Ordering::Release);
        Ok(RoomFeedPage {
            page_id: page.page_id,
            after: page.after,
            head: page.head,
            at_head: page.at_head,
            envelopes: page
                .envelopes
                .into_iter()
                .map(TryInto::try_into)
                .collect::<Result<_>>()?,
        })
    }
    fn staged_commit_outcome(
        &self,
        pending_id: &str,
        body: &[u8],
    ) -> std::result::Result<StagedCommitOutcome, HostVaultError> {
        let page = self.page(self.after.load(Ordering::Acquire))?;
        match page.staged_commit {
            Some(r)
                if r.id == pending_id && r.request_sha256.as_slice() == kodera_rs::sha256(body) =>
            {
                r.outcome.try_into().map_err(Into::into)
            }
            _ => Ok(StagedCommitOutcome::Unknown),
        }
    }
    fn compare_and_swap_initial_room(
        &self,
        req: &InitialRoomCasRequest,
    ) -> std::result::Result<CasOutcome, HostVaultError> {
        let outcome: CasOutcome = self
            .callback
            .compare_and_swap_initial_room(req.into())?
            .try_into()
            .map_err(|_| HostVaultError::CommittedDuringAbort)?;
        if outcome == CasOutcome::Committed(req.acknowledgement()) {
            self.remember_room((&req.room).into())?;
            *self
                .last_initial
                .lock()
                .map_err(|_| HostVaultError::CommittedDuringAbort)? = Some(req.into());
        }
        Ok(outcome)
    }
    fn compare_and_swap_room(
        &self,
        req: &RoomCasRequest,
    ) -> std::result::Result<CasOutcome, HostVaultError> {
        let outcome: CasOutcome = self
            .callback
            .compare_and_swap_room(req.into())?
            .try_into()
            .map_err(|_| HostVaultError::CommittedDuringAbort)?;
        if outcome == CasOutcome::Committed(req.acknowledgement()) {
            self.remember_room(req.into())?;
        }
        Ok(outcome)
    }
    fn pin_history(&self, pin: &HistoryPin) -> std::result::Result<bool, HostVaultError> {
        self.callback.pin_history(pin.into())?;
        Ok(true)
    }
    fn verify_history_pin(
        &self,
        pin: &HistoryPin,
        ack: &VaultCommitAck,
    ) -> std::result::Result<bool, HostVaultError> {
        let verified = self.callback.verify_history_pin(pin.into(), ack.into())?;
        if verified {
            *self
                .last_pin
                .lock()
                .map_err(|_| HostVaultError::CommittedDuringAbort)? = Some(pin.into());
        }
        Ok(verified)
    }
}
