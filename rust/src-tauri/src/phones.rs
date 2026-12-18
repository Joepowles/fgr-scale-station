//! Phones: the scale and its alerts on the phones of the people watching it,
//! over the office LAN and nowhere else.
//!
//! The phone app connects to a PC with the station open, over TCP on
//! PHONE_PORT, and holds the connection for as long as it is on the same
//! network. The PC sends it the scale's status as the window gets it, and
//! runs the phone's own alert rules (the Alerts tab's rules, sent by the
//! phone) on what the scale does, sending each alert the moment it goes off.
//! Every PC parses the whole scale, leader or follower (share.rs), so any one
//! will do.
//!
//! One JSON message a line, each way:
//!
//!   phone -> PC  {"type":"pair","code":"482913","device":"Sam's iPhone","platform":"ios"}
//!                {"type":"hello","token":"…","alerts":{…the Alerts tab's shape…}}
//!                {"type":"alerts","alerts":{…}}      its rules changed
//!                {"type":"ack","id":17}              an alert arrived
//!                {"type":"statuses","on":false}      in the background: no
//!                                                    statuses, a beat each 15 s
//!                {"type":"ping"}                     at least every 20 s
//!   PC -> phone  {"type":"paired","phone":"…","token":"…"}   keep the token
//!                {"type":"welcome","pc":"OFFICE-1","version":"0.2.8","protocol":1,
//!                 "hosts":["192.168.1.20"],"pictures":47953,"status":…}
//!                {"type":"status","status":…}        null: no scale set up
//!                {"type":"alert","id":17,"at":…,"alert":{…}}
//!                {"type":"update","id":18,"at":…,"alert":17,"alertAt":…,
//!                 "message":"72,340 lb weighed"}
//!                                                    the truck that set off
//!                                                    alert 17 (a weightAbove
//!                                                    rule) has settled: its
//!                                                    weight now; acked like
//!                                                    an alert, by its own id
//!                {"type":"pong"}
//!                {"type":"error","message":"…"}      and it hangs up
//!
//! A phone pairs once with each PC, with the six-digit code (or QR code) the
//! Phones tab shows for ten minutes, and is given a token, of which the PC
//! keeps only a hash. An alert is sent until the phone acks it: one that
//! goes off while the phone is briefly off the Wi-Fi goes out when it is
//! back, within ALERT_KEPT_MS, and its rules keep running that long too.
//!
//! Pictures go over HTTP on the next port up (PICTURE_PORT), to a paired
//! phone only, its token in `Authorization: Bearer …` (or `?token=…`):
//!
//!   GET /status     the scale's status now, as the "status" message has it
//!                   (for an app that cannot hold a second connection)
//!   GET /snapshot   one JPEG of the camera now (the small stream)
//!   GET /live       the camera live: multipart/x-mixed-replace JPEGs, a few
//!                   a second, one ffmpeg per phone watching
//!
//! The welcome names the port: `"pictures":47953`.
//!
//! `Hub` does all of it but the app's part, which comes in as `Hooks`, so
//! tests drive a real connection with made-up scale events.

use std::collections::{HashMap, VecDeque};
use std::net::{Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tauri::async_runtime::JoinHandle;
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use tokio::time::{interval, timeout, MissedTickBehavior};

use crate::alerts::{fmt_weight, kind, AlertSettings, Engine, Input, Quiet};

pub const PHONE_PORT: u16 = 47952;
/// Pictures for the phones, over HTTP, on the port after PHONE_PORT.
pub const PICTURE_PORT: u16 = PHONE_PORT + 1;
/// Frames a second a phone watching live is sent.
const LIVE_FPS: f64 = 3.0;
/// Phones watching live at once, each costing an ffmpeg.
const LIVE_MAX: usize = 4;
const SNAPSHOT_WAIT: Duration = Duration::from_secs(12);
/// Goes up when a message changes in a way an older phone app would misread.
pub const PROTOCOL: u32 = 1;
const DEVICES_FILE: &str = "phones.json";
const PAIR_CODE_MS: i64 = 10 * 60_000;
/// Wrong codes before the code on show stops working.
const PAIR_TRIES: u32 = 5;
/// An alert not acked, and a phone gone from the network, are kept this long.
const ALERT_KEPT_MS: i64 = 5 * 60_000;
const ALERTS_KEPT: usize = 50;
const FIRST_LINE_WAIT: Duration = Duration::from_secs(10);
/// A phone in the background, not wanting statuses, is sent one this often
/// all the same, so it knows the link is up and pings back.
const BACKGROUND_HEARTBEAT: Duration = Duration::from_secs(15);
/// A phone pings at least every 20 s; one not heard from for this long is gone.
const PHONE_SILENT: Duration = Duration::from_secs(30);
/// The status goes out at least this often, so the phone knows the link is up
/// when the scale is quiet.
const HEARTBEAT: Duration = Duration::from_secs(2);
const WRITE_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_LINE: usize = 64 * 1024;

/// What the hub needs from the app.
#[derive(Clone)]
pub struct Hooks {
    pub log: Arc<dyn Fn(String) + Send + Sync>,
    /// The scale's status now, or null with no scale set up. Never called
    /// with the hub's lock held, so it may take the reader's.
    pub status: Arc<dyn Fn() -> Value + Send + Sync>,
    /// The phones, their pairing or their connections changed: for the window.
    pub changed: Arc<dyn Fn() + Send + Sync>,
    /// Whether quiet hours hold now for a phone's own quiet hours.
    pub quiet: Arc<dyn Fn(&Quiet) -> bool + Send + Sync>,
    /// This PC, as the phone shows it.
    pub pc: String,
    pub version: String,
    /// The camera's small stream, login included, for the phones' pictures:
    /// None with no camera set up.
    pub camera_url: Arc<dyn Fn() -> Option<String> + Send + Sync>,
}

/// A phone paired with this PC, as phones.json keeps it.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Device {
    id: String,
    name: String,
    platform: String,
    token_hash: String,
    paired_at: i64,
}

/// A phone, as the Phones tab lists it.
#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Phone {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub paired_at: i64,
    pub connected: bool,
    pub last_seen_at: Option<i64>,
}

/// Where staff get the phone app while it is in testing: each store lets in
/// only its testers, so each step is a link to scan with the phone's camera.
const APP_STEPS: &[(&str, &str, &str)] = &[
    ("android", "Join the testers' group with the Google account on the phone", "https://groups.google.com/g/falcon-scale-testers"),
    ("android", "Then join the test and install from the Play Store", PLAY_TEST_URL),
    ("ios", "Join the test in TestFlight (install TestFlight first if asked)", TESTFLIGHT_URL),
];
const PLAY_TEST_URL: &str = "https://play.google.com/apps/testing/com.falcongreenresources.scalephone";
const TESTFLIGHT_URL: &str = "https://testflight.apple.com/join/XUthpKRE";

/// One step to get the phone app: what to do, and its link as a QR code.
#[derive(Debug, Clone, Serialize)]
pub struct AppStep {
    pub platform: &'static str,
    pub text: &'static str,
    pub url: &'static str,
    pub svg: String,
}

/// The steps to get the phone app, the stores' that are set up.
pub fn app_steps() -> Vec<AppStep> {
    APP_STEPS
        .iter()
        .filter(|(_, _, url)| !url.is_empty())
        .map(|&(platform, text, url)| AppStep { platform, text, url, svg: qr_svg(url) })
        .collect()
}

/// The code on show for pairing, and what the phone needs to find this PC.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Pairing {
    pub code: String,
    pub expires_at: i64,
    pub pc: String,
    pub hosts: Vec<String>,
    pub port: u16,
    /// What the QR code says: the phone app opens it.
    pub url: String,
    /// The QR code, as an SVG.
    pub svg: String,
}

struct PairCode {
    code: String,
    expires_at: i64,
    tries: u32,
}

/// An alert sent and not acked yet.
struct Unacked {
    id: u64,
    at: i64,
    line: String,
}

impl Session {
    /// To the phone now if it is connected, and again when it is back until it acks.
    fn send(&mut self, id: u64, at: i64, line: String) {
        if let Some((_, tx)) = &self.link {
            let _ = tx.try_send(line.clone());
        }
        self.unacked.push_back(Unacked { id, at, line });
        while self.unacked.len() > ALERTS_KEPT {
            self.unacked.pop_front();
        }
    }
}

/// A phone that is connected, or was within ALERT_KEPT_MS.
struct Session {
    engine: Engine,
    alerts: AlertSettings,
    unacked: VecDeque<Unacked>,
    /// The connection now: its number, and where its lines go.
    link: Option<(u64, mpsc::Sender<String>)>,
    /// Whether the phone wants the scale's statuses (its app is on screen).
    statuses: Arc<AtomicBool>,
    last_seen_at: i64,
    /// The truck alert (weightAbove) for the truck on the scale now: its id
    /// and time, for the weight it settles at to update it. Gone once it clears.
    arrival: Option<(u64, i64)>,
}

struct Inner {
    devices: Vec<Device>,
    pair: Option<PairCode>,
    sessions: HashMap<String, Session>,
    next_alert: u64,
    next_link: u64,
    server: Option<(u16, JoinHandle<()>)>,
    /// The picture server's port, and its task.
    pictures: Option<(u16, JoinHandle<()>)>,
    /// Phones watching live now.
    watching: usize,
}

pub struct Hub {
    file: PathBuf,
    inner: Mutex<Inner>,
    hooks: Hooks,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "lowercase")]
enum Incoming {
    Pair {
        code: String,
        #[serde(default)]
        device: String,
        #[serde(default)]
        platform: String,
    },
    Hello {
        token: String,
        #[serde(default)]
        alerts: Option<Value>,
    },
    Alerts {
        alerts: Value,
    },
    Ack {
        id: u64,
    },
    Statuses {
        on: bool,
    },
    Ping,
}

fn now_ms() -> i64 {
    crate::scale::reader::now_ms()
}

fn random_hex(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    getrandom::fill(&mut buf).expect("the OS gives random bytes");
    buf.iter().map(|b| format!("{b:02x}")).collect()
}

fn hash(token: &str) -> String {
    Sha256::digest(token.as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

/// A phone's rules as it sent them. None sent is none to run: a phone that
/// has not set any up yet does not get the Alerts tab's defaults.
fn alerts_from(value: Option<&Value>) -> AlertSettings {
    let mut alerts: AlertSettings = value.cloned().and_then(|v| serde_json::from_value(v).ok()).unwrap_or_default();
    if value.and_then(|v| v.get("rules")).is_none() {
        alerts.rules.clear();
    }
    alerts
}

fn line(message: Value) -> String {
    message.to_string()
}

/// This PC's addresses on its LANs, for the phone to try.
pub fn local_hosts() -> Vec<String> {
    crate::scale::discovery::local_subnets().iter().map(|s| s.own.to_string()).collect()
}

fn pair_url(pc: &str, hosts: &[String], port: u16, code: &str) -> String {
    let enc = |s: &str| {
        s.bytes().map(|b| if b.is_ascii_alphanumeric() || b"-._~".contains(&b) { (b as char).to_string() } else { format!("%{b:02X}") }).collect::<String>()
    };
    format!("falconscale://pair?pc={}&hosts={}&port={port}&code={code}", enc(pc), hosts.join(","))
}

fn qr_svg(text: &str) -> String {
    use qrcode::render::svg;
    match qrcode::QrCode::new(text.as_bytes()) {
        Ok(code) => code.render::<svg::Color>().min_dimensions(220, 220).quiet_zone(true).build(),
        Err(_) => String::new(),
    }
}

impl Hub {
    pub fn new(data_dir: &Path, hooks: Hooks) -> Arc<Self> {
        let file = data_dir.join(DEVICES_FILE);
        let devices = std::fs::read_to_string(&file).ok().and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
        Arc::new(Self {
            file,
            inner: Mutex::new(Inner {
                devices,
                pair: None,
                sessions: HashMap::new(),
                // Counted on from the time, so a phone never sees an id twice
                // across restarts of the app.
                next_alert: now_ms().max(0) as u64,
                next_link: 0,
                server: None,
                pictures: None,
                watching: 0,
            }),
            hooks,
        })
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn log(&self, message: String) {
        (self.hooks.log)(message);
    }

    fn save(&self, devices: &[Device]) {
        let value = serde_json::to_value(devices).unwrap_or(Value::Array(vec![]));
        if let Err(err) = crate::settings::write_atomic(&self.file, &value) {
            self.log(format!("phones: could not save the paired phones ({err})"));
        }
    }

    /// The port it listens on, while it does.
    pub fn port(&self) -> Option<u16> {
        self.lock().server.as_ref().map(|(port, _)| *port)
    }

    /// Listens for phones on `port` (0: any), on every LAN.
    pub async fn start(self: &Arc<Self>, port: u16) -> std::io::Result<u16> {
        if let Some(port) = self.port() {
            return Ok(port);
        }
        let listener = TcpListener::bind((Ipv4Addr::UNSPECIFIED, port)).await?;
        let port = listener.local_addr()?.port();
        let task = tauri::async_runtime::spawn(self.clone().accept(listener));
        // The phones can do without pictures: their alerts still come.
        let wanted = if port == PHONE_PORT { PICTURE_PORT } else { 0 };
        let pictures = match TcpListener::bind((Ipv4Addr::UNSPECIFIED, wanted)).await {
            Ok(listener) => {
                let at = listener.local_addr().map(|a| a.port()).unwrap_or(wanted);
                let router = picture_router(self.clone());
                Some((at, tauri::async_runtime::spawn(async move {
                    let _ = axum::serve(listener, router).await;
                })))
            }
            Err(err) => {
                self.log(format!("phones: cannot listen on port {wanted} for pictures ({err}); phones get alerts but no camera"));
                None
            }
        };
        let mut inner = self.lock();
        inner.server = Some((port, task));
        inner.pictures = pictures;
        Ok(port)
    }

    /// The picture server's port, while it listens.
    pub fn picture_port(&self) -> Option<u16> {
        self.lock().pictures.as_ref().map(|(port, _)| *port)
    }

    /// Stops listening and hangs up on every phone.
    pub fn stop(&self) {
        let mut inner = self.lock();
        if let Some((_, task)) = inner.server.take() {
            task.abort();
        }
        if let Some((_, task)) = inner.pictures.take() {
            task.abort();
        }
        inner.pair = None;
        inner.sessions.clear();
        drop(inner);
        (self.hooks.changed)();
    }

    async fn accept(self: Arc<Self>, listener: TcpListener) {
        loop {
            let Ok((socket, from)) = listener.accept().await else { continue };
            tokio::spawn(self.clone().serve(socket, from));
        }
    }

    /// Shows a fresh pairing code, the last one void.
    pub fn pair_start(&self) -> Result<Pairing, String> {
        let port = self.port().ok_or("Turn on phones and save the settings first")?;
        let mut n = [0u8; 4];
        getrandom::fill(&mut n).map_err(|e| e.to_string())?;
        let code = format!("{:06}", u32::from_le_bytes(n) % 1_000_000);
        let expires_at = now_ms() + PAIR_CODE_MS;
        self.lock().pair = Some(PairCode { code: code.clone(), expires_at, tries: 0 });
        let hosts = local_hosts();
        let url = pair_url(&self.hooks.pc, &hosts, port, &code);
        Ok(Pairing { svg: qr_svg(&url), url, code, expires_at, pc: self.hooks.pc.clone(), hosts, port })
    }

    pub fn pair_cancel(&self) {
        self.lock().pair = None;
    }

    /// A phone gave the code: it is paired, and this is its id and token.
    fn pair(&self, code: &str, device: &str, platform: &str, now: i64) -> Result<(String, String), String> {
        let mut inner = self.lock();
        let Some(pair) = inner.pair.as_mut().filter(|p| now < p.expires_at) else {
            inner.pair = None;
            return Err("No pairing code is showing on that PC. Open Settings, Phones, Add a phone.".into());
        };
        if pair.code != code.trim() {
            pair.tries += 1;
            if pair.tries >= PAIR_TRIES {
                inner.pair = None;
                return Err("Wrong code too many times. Show a new code on the PC.".into());
            }
            return Err("That is not the code on the PC.".into());
        }
        inner.pair = None;
        let (id, token) = (random_hex(8), random_hex(32));
        let name: String = device.trim().chars().take(60).collect();
        let name = if name.is_empty() { "Phone".to_string() } else { name };
        inner.devices.push(Device {
            id: id.clone(),
            name: name.clone(),
            platform: platform.trim().chars().take(20).collect(),
            token_hash: hash(&token),
            paired_at: now,
        });
        let devices = inner.devices.clone();
        drop(inner);
        self.save(&devices);
        self.log(format!("phones: {name} paired"));
        (self.hooks.changed)();
        Ok((id, token))
    }

    fn verify(&self, token: &str) -> Option<(String, String)> {
        let hashed = hash(token);
        self.lock().devices.iter().find(|d| d.token_hash == hashed).map(|d| (d.id.clone(), d.name.clone()))
    }

    pub fn phones(&self) -> Vec<Phone> {
        let inner = self.lock();
        inner
            .devices
            .iter()
            .map(|d| {
                let session = inner.sessions.get(&d.id);
                Phone {
                    id: d.id.clone(),
                    name: d.name.clone(),
                    platform: d.platform.clone(),
                    paired_at: d.paired_at,
                    connected: session.is_some_and(|s| s.link.is_some()),
                    last_seen_at: session.map(|s| s.last_seen_at),
                }
            })
            .collect()
    }

    /// Unpairs a phone, hanging up on it.
    pub fn remove(&self, id: &str) -> bool {
        let mut inner = self.lock();
        let Some(at) = inner.devices.iter().position(|d| d.id == id) else { return false };
        let device = inner.devices.remove(at);
        inner.sessions.remove(id);
        let devices = inner.devices.clone();
        drop(inner);
        self.save(&devices);
        self.log(format!("phones: {} unpaired", device.name));
        (self.hooks.changed)();
        true
    }

    /// The phone's connection is this one now (an older one is hung up on),
    /// and it is sent the welcome and the alerts it has not acked.
    fn attach(&self, id: &str, tx: mpsc::Sender<String>, statuses: Arc<AtomicBool>, alerts: AlertSettings, welcome: String, now: i64) -> u64 {
        let mut inner = self.lock();
        inner.next_link += 1;
        let link = inner.next_link;
        let session = inner.sessions.entry(id.to_string()).or_insert_with(|| Session {
            engine: Engine::default(),
            alerts: AlertSettings::default(),
            unacked: VecDeque::new(),
            link: None,
            statuses: statuses.clone(),
            last_seen_at: now,
            arrival: None,
        });
        session.statuses = statuses;
        session.alerts = alerts;
        session.last_seen_at = now;
        let _ = tx.try_send(welcome);
        for u in &session.unacked {
            let _ = tx.try_send(u.line.clone());
        }
        session.link = Some((link, tx));
        drop(inner);
        (self.hooks.changed)();
        link
    }

    /// The connection ended; the session stays for ALERT_KEPT_MS, unless a
    /// newer connection has it already.
    fn detach(&self, id: &str, link: u64, now: i64) {
        let mut inner = self.lock();
        let Some(session) = inner.sessions.get_mut(id) else { return };
        if session.link.as_ref().is_some_and(|(l, _)| *l == link) {
            session.link = None;
            session.last_seen_at = now;
            drop(inner);
            (self.hooks.changed)();
        }
    }

    fn heard(&self, id: &str, now: i64) {
        if let Some(s) = self.lock().sessions.get_mut(id) {
            s.last_seen_at = now;
        }
    }

    fn set_alerts(&self, id: &str, alerts: AlertSettings) {
        if let Some(s) = self.lock().sessions.get_mut(id) {
            s.alerts = alerts;
        }
    }

    fn ack(&self, id: &str, alert: u64) {
        if let Some(s) = self.lock().sessions.get_mut(id) {
            s.unacked.retain(|u| u.id != alert);
        }
    }

    /// Something happened: each phone's rules decide whether it hears of it.
    pub fn feed(&self, input: &Input, now: i64) {
        let mut inner = self.lock();
        if matches!(input, Input::Tick { .. }) {
            sweep(&mut inner, now);
        }
        let Inner { sessions, next_alert, .. } = &mut *inner;
        for session in sessions.values_mut() {
            let quiet = (self.hooks.quiet)(&session.alerts.quiet);
            for fired in session.engine.handle(&session.alerts, input, now, quiet) {
                *next_alert += 1;
                let arrival = session.alerts.rules.iter().any(|r| r.id == fired.rule_id && r.kind == kind::WEIGHT_ABOVE);
                if arrival {
                    session.arrival = Some((*next_alert, now));
                }
                session.send(*next_alert, now, line(json!({ "type": "alert", "id": *next_alert, "at": now, "alert": fired })));
            }
            match input {
                // The truck alert said the weight as it rolled on; this is what it weighs.
                Input::Weighed { weight, unit } => {
                    if let Some((alert, alert_at)) = session.arrival {
                        *next_alert += 1;
                        let message = format!("{} weighed", fmt_weight(*weight, unit));
                        let update = json!({ "type": "update", "id": *next_alert, "at": now, "alert": alert, "alertAt": alert_at, "message": message });
                        session.send(*next_alert, now, line(update));
                    }
                }
                Input::Cleared => session.arrival = None,
                _ => {}
            }
        }
    }

    /// The scale's status, to every phone connected, as the window gets it.
    pub fn status(&self, status: &impl Serialize) {
        let inner = self.lock();
        let mut links = inner.sessions.values().filter(|s| s.statuses.load(Ordering::Relaxed)).filter_map(|s| s.link.as_ref()).peekable();
        if links.peek().is_none() {
            return;
        }
        let line = line(json!({ "type": "status", "status": status }));
        for (_, tx) in links {
            // A phone that has fallen this far behind gets the next one.
            let _ = tx.try_send(line.clone());
        }
    }

    async fn serve(self: Arc<Self>, socket: TcpStream, from: SocketAddr) {
        let _ = socket.set_nodelay(true);
        let keepalive = socket2::TcpKeepalive::new().with_time(Duration::from_secs(10));
        let _ = socket2::SockRef::from(&socket).set_tcp_keepalive(&keepalive);
        let (read, mut write) = socket.into_split();
        let mut read = BufReader::new(read);

        let first = match timeout(FIRST_LINE_WAIT, read_line(&mut read)).await {
            Ok(Some(text)) => serde_json::from_str::<Incoming>(&text).ok(),
            _ => return,
        };
        let refuse = |message: &str| line(json!({ "type": "error", "message": message }));
        let mut greeting = Vec::new();
        let (id, name, alerts) = match first {
            Some(Incoming::Pair { code, device, platform }) => match self.pair(&code, &device, &platform, now_ms()) {
                Ok((id, token)) => {
                    greeting.push(line(json!({ "type": "paired", "phone": id, "token": token })));
                    let name = if device.trim().is_empty() { "Phone".to_string() } else { device.trim().to_string() };
                    (id, name, alerts_from(None))
                }
                Err(message) => {
                    self.log(format!("phones: {from} could not pair: {message}"));
                    let _ = send(&mut write, &refuse(&message)).await;
                    return;
                }
            },
            Some(Incoming::Hello { token, alerts }) => match self.verify(&token) {
                Some((id, name)) => (id, name, alerts_from(alerts.as_ref())),
                None => {
                    let _ = send(&mut write, &refuse("This phone is not paired with this PC, or was removed. Pair it again.")).await;
                    return;
                }
            },
            _ => {
                let _ = send(&mut write, &refuse("Pair or say hello first.")).await;
                return;
            }
        };
        for g in &greeting {
            if !send(&mut write, g).await {
                return;
            }
        }

        let status = (self.hooks.status)();
        let welcome = line(json!({
            "type": "welcome",
            "pc": self.hooks.pc,
            "version": self.hooks.version,
            "protocol": PROTOCOL,
            "hosts": local_hosts(),
            "pictures": self.picture_port(),
            "status": status,
        }));
        let (tx, mut rx) = mpsc::channel::<String>(64);
        // Weak, so the hub dropping the phone's sender (it was removed, or
        // connected again) ends the writer and the connection with it.
        let pong = tx.downgrade();
        let statuses = Arc::new(AtomicBool::new(true));
        let link = self.attach(&id, tx, statuses.clone(), alerts, welcome, now_ms());
        self.log(format!("phones: {name} connected from {}", from.ip()));

        let status = self.hooks.status.clone();
        let wants = statuses.clone();
        let mut writer = tokio::spawn(async move {
            let mut beat = interval(HEARTBEAT);
            beat.set_missed_tick_behavior(MissedTickBehavior::Delay);
            beat.tick().await;
            let mut quiet_for = Duration::ZERO;
            loop {
                let next = tokio::select! {
                    next = rx.recv() => match next { Some(l) => { quiet_for = Duration::ZERO; l }, None => return },
                    _ = beat.tick() => {
                        quiet_for += HEARTBEAT;
                        if !wants.load(Ordering::Relaxed) && quiet_for < BACKGROUND_HEARTBEAT {
                            continue;
                        }
                        quiet_for = Duration::ZERO;
                        line(json!({ "type": "status", "status": status() }))
                    }
                };
                if !send(&mut write, &next).await {
                    return;
                }
            }
        });
        let reading = async {
            loop {
                let Ok(Some(text)) = timeout(PHONE_SILENT, read_line(&mut read)).await else { return };
                self.heard(&id, now_ms());
                match serde_json::from_str::<Incoming>(&text) {
                    Ok(Incoming::Ack { id: alert }) => self.ack(&id, alert),
                    Ok(Incoming::Alerts { alerts }) => self.set_alerts(&id, alerts_from(Some(&alerts))),
                    Ok(Incoming::Statuses { on }) => statuses.store(on, Ordering::Relaxed),
                    Ok(Incoming::Ping) => {
                        if let Some(tx) = pong.upgrade() {
                            let _ = tx.try_send(line(json!({ "type": "pong" })));
                        }
                    }
                    _ => {}
                }
            }
        };
        tokio::select! {
            _ = &mut writer => {}
            _ = reading => {}
        }
        writer.abort();
        self.detach(&id, link, now_ms());
        self.log(format!("phones: {name} disconnected"));
    }
}

fn picture_router(hub: Arc<Hub>) -> axum::Router {
    use axum::routing::get;
    axum::Router::new().route("/status", get(status_now)).route("/snapshot", get(snapshot)).route("/live", get(live)).with_state(hub)
}

/// The token a picture request carries, as a Bearer or `?token=`.
fn token_of(parts: &axum::http::request::Parts) -> Option<String> {
    let bearer = parts.headers.get(axum::http::header::AUTHORIZATION).and_then(|v| v.to_str().ok()).and_then(|v| v.strip_prefix("Bearer "));
    let query = parts.uri.query().unwrap_or("").split('&').find_map(|kv| kv.strip_prefix("token="));
    bearer.or(query).map(str::to_string)
}

/// A paired phone's request: its camera URL, or why it is refused.
fn picture_request(hub: &Hub, parts: &axum::http::request::Parts) -> Result<String, (axum::http::StatusCode, &'static str)> {
    use axum::http::StatusCode;
    if token_of(parts).and_then(|t| hub.verify(&t)).is_none() {
        return Err((StatusCode::UNAUTHORIZED, "This phone is not paired with this PC."));
    }
    (hub.hooks.camera_url)().ok_or((StatusCode::NOT_FOUND, "No camera is set up on this PC."))
}

async fn status_now(axum::extract::State(hub): axum::extract::State<Arc<Hub>>, request: axum::extract::Request) -> axum::response::Response {
    use axum::http::{header, StatusCode};
    use axum::response::IntoResponse;
    let (parts, _) = request.into_parts();
    if token_of(&parts).and_then(|t| hub.verify(&t)).is_none() {
        return (StatusCode::UNAUTHORIZED, "This phone is not paired with this PC.").into_response();
    }
    let status = (hub.hooks.status)();
    ([(header::CONTENT_TYPE, "application/json"), (header::CACHE_CONTROL, "no-store")], json!({ "pc": hub.hooks.pc, "status": status }).to_string()).into_response()
}

async fn snapshot(axum::extract::State(hub): axum::extract::State<Arc<Hub>>, request: axum::extract::Request) -> axum::response::Response {
    use axum::http::{header, StatusCode};
    use axum::response::IntoResponse;
    let (parts, _) = request.into_parts();
    let url = match picture_request(&hub, &parts) {
        Ok(url) => url,
        Err(refused) => return refused.into_response(),
    };
    match crate::camera::snapshot::capture(&url, "", "", SNAPSHOT_WAIT).await {
        Ok(jpeg) => ([(header::CONTENT_TYPE, "image/jpeg"), (header::CACHE_CONTROL, "no-store")], jpeg).into_response(),
        Err(err) => (StatusCode::BAD_GATEWAY, err).into_response(),
    }
}

/// One phone watching live: let go when its stream is dropped.
struct Watching(Arc<Hub>);

impl Drop for Watching {
    fn drop(&mut self) {
        let mut inner = self.0.lock();
        inner.watching = inner.watching.saturating_sub(1);
    }
}

async fn live(axum::extract::State(hub): axum::extract::State<Arc<Hub>>, request: axum::extract::Request) -> axum::response::Response {
    use axum::http::{header, StatusCode};
    use axum::response::IntoResponse;
    let (parts, _) = request.into_parts();
    let url = match picture_request(&hub, &parts) {
        Ok(url) => url,
        Err(refused) => return refused.into_response(),
    };
    {
        let mut inner = hub.lock();
        if inner.watching >= LIVE_MAX {
            return (StatusCode::SERVICE_UNAVAILABLE, "Too many phones are watching this camera.").into_response();
        }
        inner.watching += 1;
    }
    let watching = Watching(hub.clone());
    let burst = match crate::camera::burst::Burst::start(&url, LIVE_FPS) {
        Ok(burst) => burst,
        Err(err) => return (StatusCode::BAD_GATEWAY, err).into_response(),
    };
    let frames = futures_util::stream::unfold((burst, watching), |(mut burst, watching)| async move {
        let (jpeg, _) = burst.next(SNAPSHOT_WAIT).await?;
        let mut part = format!("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n", jpeg.len()).into_bytes();
        part.extend_from_slice(&jpeg);
        part.extend_from_slice(b"\r\n");
        Some((Ok::<_, std::convert::Infallible>(bytes::Bytes::from(part)), (burst, watching)))
    });
    (
        [(header::CONTENT_TYPE, "multipart/x-mixed-replace; boundary=frame"), (header::CACHE_CONTROL, "no-store")],
        axum::body::Body::from_stream(frames),
    )
        .into_response()
}

/// Alerts the phone never acked, and phones gone, after ALERT_KEPT_MS.
fn sweep(inner: &mut Inner, now: i64) {
    inner.sessions.retain(|_, s| s.link.is_some() || now - s.last_seen_at < ALERT_KEPT_MS);
    for s in inner.sessions.values_mut() {
        s.unacked.retain(|u| now - u.at < ALERT_KEPT_MS);
    }
    if inner.pair.as_ref().is_some_and(|p| now >= p.expires_at) {
        inner.pair = None;
    }
}

/// One line, without its ending; None at the end, or for a line too long.
async fn read_line<R: AsyncRead + Unpin>(read: &mut BufReader<R>) -> Option<String> {
    let mut buf = Vec::new();
    let n = (&mut *read).take(MAX_LINE as u64).read_until(b'\n', &mut buf).await.ok()?;
    if n == 0 || (!buf.ends_with(b"\n") && buf.len() >= MAX_LINE) {
        return None;
    }
    Some(String::from_utf8_lossy(&buf).trim_end().to_string())
}

async fn send<W: AsyncWriteExt + Unpin>(write: &mut W, text: &str) -> bool {
    let mut bytes = Vec::with_capacity(text.len() + 1);
    bytes.extend_from_slice(text.as_bytes());
    bytes.push(b'\n');
    matches!(timeout(WRITE_TIMEOUT, write.write_all(&bytes)).await, Ok(Ok(())))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::alerts::{kind, Rule};
    use tokio::io::{BufReader, Lines};
    use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("phones-test-{name}-{}", fastrand::u32(..)));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn hub(dir: &Path) -> Arc<Hub> {
        Hub::new(
            dir,
            Hooks {
                log: Arc::new(|_| {}),
                status: Arc::new(|| json!({ "weight": 1234.0 })),
                changed: Arc::new(|| {}),
                quiet: Arc::new(|_| false),
                pc: "OFFICE-1".into(),
                version: "0.0.0".into(),
                camera_url: Arc::new(|| None),
            },
        )
    }

    fn overweight() -> Value {
        let rule =
            Rule { id: "over".into(), name: "Overweight".into(), kind: kind::WEIGHED.into(), threshold: 80_000.0, cooldown_seconds: 0.0, ..Rule::default() };
        json!({ "rules": [rule] })
    }

    struct Handset {
        lines: Lines<BufReader<OwnedReadHalf>>,
        write: OwnedWriteHalf,
    }

    impl Handset {
        async fn connect(port: u16) -> Self {
            let (read, write) = TcpStream::connect(("127.0.0.1", port)).await.unwrap().into_split();
            Self { lines: BufReader::new(read).lines(), write }
        }
        async fn say(&mut self, message: Value) {
            self.write.write_all(format!("{message}\n").as_bytes()).await.unwrap();
        }
        /// The next message of this type, skipping the rest (statuses).
        async fn next(&mut self, kind: &str) -> Value {
            timeout(Duration::from_secs(5), async {
                loop {
                    let text = self.lines.next_line().await.unwrap().expect("still connected");
                    let message: Value = serde_json::from_str(&text).unwrap();
                    if message["type"] == kind {
                        return message;
                    }
                }
            })
            .await
            .unwrap_or_else(|_| panic!("no {kind} came"))
        }
        async fn hung_up(&mut self) -> bool {
            matches!(timeout(Duration::from_secs(5), self.lines.next_line()).await, Ok(Ok(None)) | Ok(Err(_)))
        }
    }

    async fn until(what: &str, done: impl Fn() -> bool) {
        for _ in 0..100 {
            if done() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        panic!("timed out waiting for {what}");
    }

    /// The status line of an HTTP GET to the picture server.
    async fn picture_status(port: u16, path: &str, token: Option<&str>) -> String {
        let mut socket = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        let auth = token.map(|t| format!("Authorization: Bearer {t}\r\n")).unwrap_or_default();
        socket.write_all(format!("GET {path} HTTP/1.1\r\nHost: pc\r\n{auth}Connection: close\r\n\r\n").as_bytes()).await.unwrap();
        let mut lines = BufReader::new(socket).lines();
        timeout(Duration::from_secs(5), lines.next_line()).await.unwrap().unwrap().unwrap_or_default()
    }

    /// The next message, whatever its type.
    async fn any_next(phone: &mut Handset) -> Value {
        let text = timeout(Duration::from_secs(5), phone.lines.next_line()).await.unwrap().unwrap().expect("still connected");
        serde_json::from_str(&text).unwrap()
    }

    #[tokio::test]
    async fn a_phone_in_the_background_gets_its_alerts_but_not_the_statuses() {
        let dir = scratch("background");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let code = hub.pair_start().unwrap().code;
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "pair", "code": code, "device": "Pixel", "platform": "android" })).await;
        phone.next("paired").await;
        let welcome = phone.next("welcome").await;
        assert!(welcome["hosts"].is_array());
        phone.say(json!({ "type": "alerts", "alerts": overweight() })).await;
        phone.say(json!({ "type": "statuses", "on": false })).await;
        phone.say(json!({ "type": "ping" })).await;
        phone.next("pong").await; // both read by now

        hub.status(&json!({ "weight": 1.0 }));
        hub.feed(&Input::Weighed { weight: 86_000.0, unit: "lb".into() }, now_ms());
        // Past a 2 s beat too: the alert, and no status.
        tokio::time::sleep(Duration::from_millis(2500)).await;
        phone.say(json!({ "type": "ping" })).await;
        assert_eq!(any_next(&mut phone).await["type"], "alert");
        assert_eq!(any_next(&mut phone).await["type"], "pong");

        phone.say(json!({ "type": "statuses", "on": true })).await;
        phone.say(json!({ "type": "ping" })).await;
        phone.next("pong").await;
        hub.status(&json!({ "weight": 2.0 }));
        assert_eq!(phone.next("status").await["status"]["weight"], 2.0);
        hub.stop();
    }

    /// The rules as the Android app sends them (AlertChoices.toPcRules).
    fn android_rules() -> Value {
        json!({
            "enabled": true, "volume": 100, "notifications": true, "trayIcon": false,
            "quiet": { "enabled": false },
            "rules": [
                { "id": "phone-arrival", "name": "Truck on the scale", "enabled": true, "kind": "weightAbove",
                  "sound": "none", "banner": false, "notify": false, "threshold": 1000, "cooldownSeconds": 5 },
                { "id": "phone-weighed", "name": "Truck weighed", "enabled": false, "kind": "weighed",
                  "sound": "none", "banner": false, "notify": false, "threshold": 0, "cooldownSeconds": 0 },
                { "id": "phone-offline", "name": "Scale not sending", "enabled": false, "kind": "scaleOffline",
                  "sound": "none", "banner": false, "notify": false, "seconds": 60, "cooldownSeconds": 600 }
            ]
        })
    }

    #[tokio::test]
    async fn the_android_apps_truck_alert_goes_off_once_as_a_truck_rolls_on() {
        let dir = scratch("android");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let code = hub.pair_start().unwrap().code;
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "pair", "code": code, "device": "Pixel", "platform": "android" })).await;
        let token = phone.next("paired").await["token"].as_str().unwrap().to_string();
        drop(phone);
        until("the pairing phone to be gone", || !hub.phones()[0].connected).await;

        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token, "alerts": android_rules() })).await;
        phone.next("welcome").await;
        // In a pocket: no statuses to get in the way of what is checked below.
        phone.say(json!({ "type": "statuses", "on": false })).await;
        let tick = |weight: f64, at: i64| Input::Tick { weight: Some(weight), scale_enabled: true, last_reading_at: Some(at), started_at: 0 };
        let t0 = now_ms();
        for (i, w) in [0.0, 400.0, 12_000.0, 31_000.0, 36_420.0, 36_420.0].iter().enumerate() {
            hub.feed(&tick(*w, t0 + i as i64 * 500), t0 + i as i64 * 500);
        }
        let alert = phone.next("alert").await;
        assert_eq!(alert["alert"]["ruleId"], "phone-arrival");
        assert_eq!(alert["alert"]["name"], "Truck on the scale");
        assert_eq!(alert["alert"]["message"], "12,000 lb on the scale");
        phone.say(json!({ "type": "ack", "id": alert["id"] })).await;
        phone.say(json!({ "type": "ping" })).await;
        // Nothing more while it stays on: the pong is next.
        assert_eq!(any_next(&mut phone).await["type"], "pong");

        // It settles: the same alert is updated with what the truck weighs.
        hub.feed(&Input::Weighed { weight: 72_340.0, unit: "lb".into() }, now_ms());
        let update = any_next(&mut phone).await;
        assert_eq!(update["type"], "update");
        assert_eq!(update["alert"], alert["id"]);
        assert_eq!(update["alertAt"], alert["at"]);
        assert_eq!(update["message"], "72,340 lb weighed");
        assert_ne!(update["id"], alert["id"]);
        phone.say(json!({ "type": "ack", "id": update["id"] })).await;

        // Gone, then the next truck weighed without an alert of its own (still
        // in its cooldown, say): nothing to update.
        hub.feed(&Input::Cleared, now_ms());
        hub.feed(&Input::Weighed { weight: 40_000.0, unit: "lb".into() }, now_ms());
        phone.say(json!({ "type": "ping" })).await;
        assert_eq!(any_next(&mut phone).await["type"], "pong");
        hub.stop();
    }

    #[tokio::test]
    async fn pictures_are_for_paired_phones_only() {
        let dir = scratch("pictures");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let pictures = hub.picture_port().expect("pictures served");
        let code = hub.pair_start().unwrap().code;
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "pair", "code": code, "device": "Pixel", "platform": "android" })).await;
        let token = phone.next("paired").await["token"].as_str().unwrap().to_string();
        assert_eq!(phone.next("welcome").await["pictures"], pictures);

        assert!(picture_status(pictures, "/snapshot", None).await.contains("401"));
        assert!(picture_status(pictures, "/status", None).await.contains("401"));
        assert!(picture_status(pictures, "/status", Some(&token)).await.contains("200"));
        assert!(picture_status(pictures, "/live", Some("not-the-token")).await.contains("401"));
        // Paired, but this PC has no camera.
        assert!(picture_status(pictures, "/snapshot", Some(&token)).await.contains("404"));
        assert!(picture_status(pictures, &format!("/live?token={token}"), None).await.contains("404"));
        hub.stop();
        assert_eq!(hub.picture_port(), None);
    }

    #[test]
    fn a_phone_without_rules_gets_no_alerts_not_the_defaults() {
        assert!(alerts_from(None).rules.is_empty());
        assert!(alerts_from(Some(&json!({ "enabled": true }))).rules.is_empty());
        assert_eq!(alerts_from(Some(&overweight())).rules.len(), 1);
    }

    #[test]
    fn the_steps_to_get_the_app_are_qr_codes_of_their_links() {
        let steps = app_steps();
        assert!(steps.iter().any(|s| s.platform == "android"));
        assert!(steps.iter().all(|s| s.url.starts_with("https://") && s.svg.starts_with("<?xml")));
    }

    #[test]
    fn the_pairing_link_carries_everything_the_phone_needs() {
        let url = pair_url("Sam's PC", &["192.168.1.20".into(), "10.0.0.5".into()], 47952, "004213");
        assert_eq!(url, "falconscale://pair?pc=Sam%27s%20PC&hosts=192.168.1.20,10.0.0.5&port=47952&code=004213");
        assert!(qr_svg(&url).starts_with("<?xml"));
    }

    #[tokio::test]
    async fn a_wrong_code_is_refused_and_too_many_void_it() {
        let dir = scratch("tries");
        let hub = hub(&dir);
        hub.start(0).await.unwrap();
        let code = hub.pair_start().unwrap().code;
        let wrong = if code == "000000" { "111111" } else { "000000" };
        for _ in 0..PAIR_TRIES - 1 {
            assert!(hub.pair(wrong, "x", "", now_ms()).is_err());
        }
        assert!(hub.pair(wrong, "x", "", now_ms()).is_err());
        assert!(hub.pair(&code, "x", "", now_ms()).is_err(), "the code is void now");
        assert!(hub.phones().is_empty());
        hub.stop();
    }

    #[tokio::test]
    async fn a_phone_pairs_comes_back_with_its_token_and_gets_its_alerts() {
        let dir = scratch("pair");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let code = hub.pair_start().unwrap().code;

        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "pair", "code": code, "device": "Sam's iPhone", "platform": "ios" })).await;
        let paired = phone.next("paired").await;
        let token = paired["token"].as_str().unwrap().to_string();
        assert_eq!(phone.next("welcome").await["status"]["weight"], 1234.0);
        assert!(hub.phones()[0].connected);
        drop(phone);
        until("the phone to be gone", || !hub.phones()[0].connected).await;

        // The pairing survives a restart; only the token's hash is kept.
        let saved = std::fs::read_to_string(dir.join(DEVICES_FILE)).unwrap();
        assert!(saved.contains("Sam's iPhone") && !saved.contains(&token));
        let hub = {
            hub.stop();
            self::hub(&dir)
        };
        let port = hub.start(0).await.unwrap();

        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token, "alerts": overweight() })).await;
        phone.next("welcome").await;
        hub.feed(&Input::Weighed { weight: 50_000.0, unit: "lb".into() }, now_ms());
        hub.feed(&Input::Weighed { weight: 86_000.0, unit: "lb".into() }, now_ms());
        let alert = phone.next("alert").await;
        assert_eq!(alert["alert"]["ruleId"], "over");
        assert_eq!(alert["alert"]["message"], "86,000 lb weighed");
        phone.say(json!({ "type": "ping" })).await;
        phone.next("pong").await;
        hub.stop();
    }

    #[tokio::test]
    async fn an_alert_missed_while_off_the_network_comes_when_the_phone_is_back() {
        let dir = scratch("missed");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let (_, token) = {
            hub.pair_start().unwrap();
            let code = hub.lock().pair.as_ref().unwrap().code.clone();
            hub.pair(&code, "Android", "android", now_ms()).unwrap()
        };

        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token, "alerts": overweight() })).await;
        phone.next("welcome").await;
        drop(phone);
        until("the phone to be gone", || !hub.phones()[0].connected).await;

        hub.feed(&Input::Weighed { weight: 90_000.0, unit: "lb".into() }, now_ms());
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token, "alerts": overweight() })).await;
        phone.next("welcome").await;
        let alert = phone.next("alert").await;
        assert_eq!(alert["alert"]["message"], "90,000 lb weighed");

        // Acked, it is not sent again.
        phone.say(json!({ "type": "ack", "id": alert["id"] })).await;
        until("the ack", || hub.lock().sessions.values().all(|s| s.unacked.is_empty())).await;
        drop(phone);
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token, "alerts": overweight() })).await;
        phone.next("welcome").await;
        hub.feed(&Input::Weighed { weight: 81_000.0, unit: "lb".into() }, now_ms());
        assert_eq!(phone.next("alert").await["alert"]["message"], "81,000 lb weighed");
        hub.stop();
    }

    #[tokio::test]
    async fn alerts_and_phones_gone_too_long_are_dropped() {
        let dir = scratch("sweep");
        let hub = hub(&dir);
        hub.start(0).await.unwrap();
        hub.pair_start().unwrap();
        let code = hub.lock().pair.as_ref().unwrap().code.clone();
        let (id, _) = hub.pair(&code, "Phone", "", now_ms()).unwrap();
        let (tx, _rx) = mpsc::channel(64);
        let link = hub.attach(&id, tx, Arc::new(AtomicBool::new(true)), alerts_from(Some(&overweight())), "{}".into(), 0);
        hub.detach(&id, link, 0);
        hub.feed(&Input::Weighed { weight: 90_000.0, unit: "lb".into() }, 1_000);
        assert_eq!(hub.lock().sessions[&id].unacked.len(), 1);
        let tick = |now| Input::Tick { weight: None, scale_enabled: true, last_reading_at: Some(now), started_at: 0 };
        hub.feed(&tick(ALERT_KEPT_MS - 1), ALERT_KEPT_MS - 1);
        assert_eq!(hub.lock().sessions[&id].unacked.len(), 1, "still within the time");
        hub.feed(&tick(ALERT_KEPT_MS + 1_001), ALERT_KEPT_MS + 1_001);
        assert!(hub.lock().sessions.is_empty());
        hub.stop();
    }

    #[tokio::test]
    async fn strangers_and_removed_phones_are_hung_up_on() {
        let dir = scratch("strangers");
        let hub = hub(&dir);
        let port = hub.start(0).await.unwrap();
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": "made-up" })).await;
        assert!(phone.next("error").await["message"].as_str().unwrap().contains("not paired"));
        assert!(phone.hung_up().await);

        hub.pair_start().unwrap();
        let code = hub.lock().pair.as_ref().unwrap().code.clone();
        let (id, token) = hub.pair(&code, "Phone", "", now_ms()).unwrap();
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token })).await;
        phone.next("welcome").await;
        assert!(hub.remove(&id));
        assert!(phone.hung_up().await, "removing a phone hangs up on it");
        let mut phone = Handset::connect(port).await;
        phone.say(json!({ "type": "hello", "token": token })).await;
        phone.next("error").await;
        hub.stop();
    }
}
