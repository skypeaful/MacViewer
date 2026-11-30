//! RelayCommandConnection.swift + the command-channel parts of
//! UltraViewerRelaySession / UltraViewerHostSession: functions3.ultraviewer.net:443,
//! registration (`3:` reply), lookup (`8:` reply) and the 30 s keepalive. OWNER: net.
//!
//! Outgoing commands are 3DES-encrypted with the server cipher inside a
//! `01 00` system envelope; server replies arrive as plain `01` system payloads.

use crate::messages::{self, LookupReply, PeerInfo, Registration, RegistrationReply};
use crate::tls::{self, FrameReader, FrameWriter};
use crate::wire::{command_keepalive_envelope, decode_envelope, system_envelope, CommandCipher, Envelope, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use std::fmt;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

pub const COMMAND_HOST: &str = "functions3.ultraviewer.net";
pub const COMMAND_PORT: u16 = 443;
/// Deadline for the `3:` and `8:` replies (Swift armDeadline).
pub const REPLY_TIMEOUT: Duration = Duration::from_secs(20);
/// Human-readable description of command 60. The Android adapter also reads
/// the structured marker appended by `VerificationRequired::fmt`.
pub const VERIFICATION_REQUIRED: &str = "UltraViewer is asking for a security check. Complete it to continue.";
pub const VERIFICATION_MARKER: &str = "UV_SECURITY_CHECK:";

/// The challenge fields from UltraViewer command 60. They are not a CAPTCHA
/// answer; they are passed to UltraViewer's official verification page.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VerificationRequired {
    pub esc: String,
    pub extra: String,
}

impl VerificationRequired {
    fn from_command(payload: &[u8]) -> Option<Self> {
        if payload != b"60" && !payload.starts_with(b"60:") {
            return None;
        }
        let text = String::from_utf8_lossy(payload);
        let mut fields = text.split(':');
        let _ = fields.next();
        Some(Self {
            esc: fields.next().unwrap_or_default().to_string(),
            extra: fields.next().unwrap_or_default().to_string(),
        })
    }
}

impl fmt::Display for VerificationRequired {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{}\n{}{}:{}",
            VERIFICATION_REQUIRED,
            VERIFICATION_MARKER,
            URL_SAFE_NO_PAD.encode(self.esc.as_bytes()),
            URL_SAFE_NO_PAD.encode(self.extra.as_bytes())
        )
    }
}

impl std::error::Error for VerificationRequired {}

/// How long one ID server gets to answer the registration.
pub const SERVER_REPLY_TIMEOUT: Duration = Duration::from_secs(6);
/// Command-channel keepalive interval (30 s avoids ~70 s server/NAT drops).
pub const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(30);
/// Keepalive interval while waiting for the user to solve command 60.
pub const CAPTCHA_KEEPALIVE_INTERVAL: Duration = Duration::from_secs(30);
/// Maximum time to keep an unresolved command-60 connection open.
pub const CAPTCHA_WAIT_TIMEOUT: Duration = Duration::from_secs(300);

struct PendingVerification {
    reader: FrameReader,
    sender: CommandSender,
    stop_keepalive: Arc<AtomicBool>,
    expires_at: Instant,
}

impl PendingVerification {
    fn close(self) {
        self.stop_keepalive.store(true, Ordering::Relaxed);
        self.sender.shutdown();
    }
}

static PENDING_VERIFICATION: Mutex<Option<PendingVerification>> = Mutex::new(None);

fn take_pending() -> Option<PendingVerification> {
    let mut guard = PENDING_VERIFICATION.lock().unwrap_or_else(|e| e.into_inner());
    guard.take()
}

fn park_pending(reader: FrameReader, sender: CommandSender) {
    let stop = Arc::new(AtomicBool::new(false));
    let keepalive_stop = Arc::clone(&stop);
    let keepalive_sender = sender.clone();
    let deadline = Instant::now() + CAPTCHA_WAIT_TIMEOUT;
    thread::spawn(move || {
        let tick = Duration::from_millis(250);
        let mut next = Instant::now() + CAPTCHA_KEEPALIVE_INTERVAL;
        while !keepalive_stop.load(Ordering::Relaxed) && !keepalive_sender.is_closed() {
            if Instant::now() >= deadline {
                keepalive_sender.shutdown();
                return;
            }
            thread::sleep(tick);
            if keepalive_stop.load(Ordering::Relaxed) {
                return;
            }
            if Instant::now() >= next {
                if keepalive_sender.keepalive().is_err() {
                    keepalive_sender.shutdown();
                    return;
                }
                next = Instant::now() + CAPTCHA_KEEPALIVE_INTERVAL;
            }
        }
    });

    let pending = PendingVerification {
        reader,
        sender,
        stop_keepalive: stop,
        expires_at: deadline,
    };
    let old = {
        let mut guard = PENDING_VERIFICATION.lock().unwrap_or_else(|e| e.into_inner());
        guard.replace(pending)
    };
    if let Some(old) = old {
        old.close();
    }
}

/// Closes any command connection being kept alive for a pending security check
/// (optional: can be called from JNI when the user cancels the dialog).
pub fn clear_pending_verification() {
    if let Some(pending) = take_pending() {
        pending.close();
    }
}

/// Receiving half of the registered command channel (one thread owns it).
pub struct CommandConnection {
    reader: FrameReader,
    sender: CommandSender,
    reply: RegistrationReply,
}

/// Cloneable sending half.
#[derive(Clone)]
pub struct CommandSender {
    writer: FrameWriter,
}

impl CommandConnection {
    /// Opens the command channel, sends registration and waits for the `3:` reply.
    /// If a previous attempt received command 60, reuses that live connection
    /// first (as in the Windows client and LinuxViewer) before falling back to
    /// opening a fresh connection.
    pub fn register(registration: &Registration) -> Result<Self> {
        let text = registration.text()?;
        if let Some(pending) = take_pending() {
            pending.stop_keepalive.store(true, Ordering::Relaxed);
            if !pending.sender.is_closed() && Instant::now() < pending.expires_at {
                match Self::register_on(pending.reader, pending.sender, text.as_bytes()) {
                    Ok(connection) => return Ok(connection),
                    Err(e) if e.downcast_ref::<VerificationRequired>().is_some() => return Err(e),
                    Err(_) => {
                        // Connection dropped while solving captcha; fall back to opening a new one.
                    }
                }
            } else {
                pending.sender.shutdown();
            }
        }

        let mut last: Option<crate::wire::Error> = None;
        for addr in tls::resolve_ipv4(COMMAND_HOST, COMMAND_PORT)? {
            match Self::register_at(&addr.ip().to_string(), text.as_bytes()) {
                Ok(connection) => return Ok(connection),
                // Every server asks the same check; trying others does not help.
                Err(e) if e.downcast_ref::<VerificationRequired>().is_some() => return Err(e),
                Err(e) => last = Some(e),
            }
        }
        Err(last.unwrap_or_else(|| "UltraViewer did not answer the registration. Check the connection and try again.".into()))
    }

    fn register_at(address: &str, text: &[u8]) -> Result<Self> {
        let (reader, writer) = tls::open(address, COMMAND_PORT, COMMAND_HOST)?;
        let sender = CommandSender { writer };
        Self::register_on(reader, sender, text)
    }

    fn register_on(mut reader: FrameReader, sender: CommandSender, text: &[u8]) -> Result<Self> {
        if let Err(e) = sender.send(text) {
            sender.shutdown();
            return Err(e);
        }
        let deadline = Instant::now() + SERVER_REPLY_TIMEOUT;
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            let payload = match recv_system(&mut reader, left) {
                Ok(Some(payload)) => payload,
                Ok(None) => {
                    sender.shutdown();
                    return Err("The UltraViewer ID servers did not answer. Try again in a moment.".into());
                }
                Err(e) => {
                    sender.shutdown();
                    return Err(e);
                }
            };
            if let Some(challenge) = VerificationRequired::from_command(&payload) {
                // Keep the connection open with periodic keepalives: the server
                // forgets the challenge if this connection closes.
                park_pending(reader, sender);
                return Err(Box::new(challenge));
            }
            if payload.starts_with(b"3:") {
                let reply = match messages::parse_registration_reply(&payload) {
                    Ok(reply) => reply,
                    Err(e) => {
                        sender.shutdown();
                        return Err(e);
                    }
                };
                return Ok(CommandConnection { reader, sender, reply });
            }
        }
    }

    pub fn registration(&self) -> &RegistrationReply {
        &self.reply
    }

    /// Assigned UltraViewer ID.
    pub fn id(&self) -> &str {
        &self.reply.id
    }

    pub fn sender(&self) -> CommandSender {
        self.sender.clone()
    }

    /// Next plain system payload (e.g. `11:...`, `17:...`); forwards are skipped.
    pub fn recv(&mut self) -> Result<Vec<u8>> {
        loop {
            if let Some(p) = recv_system(&mut self.reader, Duration::MAX)? {
                return Ok(p);
            }
        }
    }

    /// Like `recv`, `Ok(None)` after `timeout` with nothing received.
    pub fn recv_timeout(&mut self, timeout: Duration) -> Result<Option<Vec<u8>>> {
        recv_system(&mut self.reader, timeout)
    }

    /// Command 8: looks up `target_id` and waits for the `8:` reply with the same
    /// correlation number. Status 2 is a wrong password.
    pub fn lookup(&mut self, target_id: &str, password: &str, local_password: &str) -> Result<PeerInfo> {
        self.lookup_with(target_id, password, local_password, "")
    }

    /// `lookup` advertising a LAN-direct listener (messages::direct_details_text).
    pub fn lookup_with(
        &mut self,
        target_id: &str,
        password: &str,
        local_password: &str,
        direct_details: &str,
    ) -> Result<PeerInfo> {
        let correlation = loop {
            let b = crate::wire::random_bytes(4);
            let n = i32::from_le_bytes([b[0], b[1], b[2], b[3]]) & i32::MAX;
            if n != 0 {
                break n;
            }
        };
        let text = messages::lookup_fields(&messages::LookupRequest {
            target_id,
            password,
            license: "",
            license2: "",
            local_id: &self.reply.id,
            local_password,
            correlation,
            referral: "0",
            payment: "0",
            tz_offset_minutes: local_utc_offset_minutes(),
            dictionary_count: 1,
            direct_details,
        })?;
        self.sender.send(text.as_bytes())?;
        let deadline = Instant::now() + REPLY_TIMEOUT;
        loop {
            let left = deadline.saturating_duration_since(Instant::now());
            let Some(payload) = self.recv_timeout(left)? else {
                return Err("UltraViewer did not answer the partner lookup.".into());
            };
            if !payload.starts_with(b"8:") {
                continue;
            }
            let reply: LookupReply = messages::parse_lookup_reply(&payload)?;
            if reply.correlation != Some(correlation) {
                continue;
            }
            return match (reply.status, reply.peer) {
                (2, _) => Err("UltraViewer rejected the partner password.".into()),
                (1, Some(peer)) => Ok(peer),
                (status, _) => Err(lookup_status_text(status).into()),
            };
        }
    }

    pub fn into_parts(self) -> (FrameReader, CommandSender, RegistrationReply) {
        (self.reader, self.sender, self.reply)
    }
}

fn lookup_status_text(status: i32) -> String {
    match status {
        0 => "The partner ID is not online.".into(),
        _ => format!("UltraViewer declined the partner lookup (code {status})."),
    }
}

impl CommandSender {
    /// Encrypts `plaintext` with the server cipher and sends it as `01 00 ct`.
    pub fn send(&self, plaintext: &[u8]) -> Result<()> {
        self.writer.send(&system_envelope(&CommandCipher::server().encrypt(plaintext), true))
    }

    /// Encrypted ASCII "2".
    pub fn keepalive(&self) -> Result<()> {
        self.writer.send(&command_keepalive_envelope())
    }

    /// Sends a keepalive every `interval` on a background thread until the
    /// channel is shut down or a send fails.
    pub fn spawn_keepalive(&self, interval: Duration) {
        let s = self.clone();
        thread::spawn(move || {
            let tick = Duration::from_millis(250);
            let mut next = Instant::now() + interval;
            while !s.writer.is_closed() {
                thread::sleep(tick);
                if Instant::now() >= next {
                    if s.keepalive().is_err() {
                        s.shutdown();
                        return;
                    }
                    next = Instant::now() + interval;
                }
            }
        });
    }

    pub fn shutdown(&self) {
        self.writer.shutdown();
    }

    pub fn is_closed(&self) -> bool {
        self.writer.is_closed()
    }
}

/// Next system payload within `timeout`; forwards and empty frames are skipped.
fn recv_system(reader: &mut FrameReader, timeout: Duration) -> Result<Option<Vec<u8>>> {
    let deadline = Instant::now().checked_add(timeout);
    loop {
        let wait = deadline.map(|d| d.saturating_duration_since(Instant::now()));
        if wait.is_some_and(|w| w.is_zero()) {
            return Ok(None);
        }
        let Some(frame) = reader.recv_timeout(wait)? else { return Ok(None) };
        if let Ok(Envelope::System(p)) = decode_envelope(&frame) {
            return Ok(Some(p.to_vec()));
        }
    }
}

/// Minutes east of UTC (TimeZone.secondsFromGMT / 60), from `date +%z`.
pub fn local_utc_offset_minutes() -> i32 {
    let out = std::process::Command::new("date").arg("+%z").output();
    out.ok().and_then(|o| parse_utc_offset(String::from_utf8_lossy(&o.stdout).trim())).unwrap_or(0)
}

fn parse_utc_offset(s: &str) -> Option<i32> {
    let (sign, rest) = match s.as_bytes().first()? {
        b'+' => (1, &s[1..]),
        b'-' => (-1, &s[1..]),
        _ => return None,
    };
    if rest.len() != 4 || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(sign * (rest[..2].parse::<i32>().ok()? * 60 + rest[2..].parse::<i32>().ok()?))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utc_offsets() {
        assert_eq!(parse_utc_offset("+0700"), Some(420));
        assert_eq!(parse_utc_offset("-0330"), Some(-210));
        assert_eq!(parse_utc_offset("0700"), None);
    }

    #[test]
    fn parses_security_check_command_without_matching_other_commands() {
        let challenge = VerificationRequired::from_command(b"60:Ab12:x9 z").unwrap();
        assert_eq!(challenge.esc, "Ab12");
        assert_eq!(challenge.extra, "x9 z");
        assert!(VerificationRequired::from_command(b"60").is_some());
        assert!(VerificationRequired::from_command(b"60:").is_some());
        assert!(VerificationRequired::from_command(b"600:1").is_none());
        assert!(VerificationRequired::from_command(b"3:443:123").is_none());
    }

    #[test]
    fn encrypted_command_envelope() {
        let ct = CommandCipher::server().encrypt(b"2");
        assert_eq!(system_envelope(&ct, true), command_keepalive_envelope());
    }
}
