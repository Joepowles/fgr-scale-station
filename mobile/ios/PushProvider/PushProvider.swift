import Foundation
import NetworkExtension
import UserNotifications

/// Keeps the link to a paired PC while the phone is on the office Wi-Fi, and
/// only then: iOS starts this extension when the phone joins one of
/// `officeSSIDs` and stops it when it leaves, whether the app is open or not
/// (Local Push Connectivity). It asks the PC for the phone's alerts, as the
/// Android app's Link.kt does, and posts each as a notification: the truck
/// alert Time Sensitive, with its sound and the camera's picture.
final class PushProvider: NEAppPushProvider {
    private let queue = DispatchQueue(label: "falconscale.link")
    private var settings = ProviderSettings()
    private var connection: LineConnection?
    private var connectedPc: Pc?
    private var connectedHost = ""
    private var picturePort: Int?
    private var running = false
    private var lastHeard = Date()
    private var lastPing = Date()
    private var retryDelay: TimeInterval = 2
    private var watchdog: DispatchSourceTimer?
    /// Alerts already given, so one sent again (its ack was lost) is not given twice.
    private var seen: [String] = []
    private var lastPcName = ""
    /// What each truck alert says now, by notification id: its weight once weighed.
    private var bodies: [String: String] = [:]

    /// The PC sends at least every 15 s; quiet longer than this, it is gone.
    private let silentLimit: TimeInterval = 40
    /// An alert older than this when it finally comes is shown, but quietly.
    private let staleAfter: TimeInterval = 120

    override func start() {
        queue.async {
            self.running = true
            self.settings = ProviderSettings.decode(self.providerConfiguration?[ProviderSettings.key] as? String)
            self.startWatchdog()
            self.connect()
        }
    }

    override func stop(with reason: NEProviderStopReason, completionHandler: @escaping () -> Void) {
        queue.async {
            self.running = false
            self.watchdog?.cancel()
            self.watchdog = nil
            self.connection?.cancel()
            self.connection = nil
            completionHandler()
        }
    }

    override func handleTimerEvent() {
        queue.async { self.checkLink() }
    }

    // MARK: - The link

    private func startWatchdog() {
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 5, repeating: 5)
        timer.setEventHandler { [weak self] in self?.checkLink() }
        timer.resume()
        watchdog = timer
    }

    private func checkLink() {
        guard running else { return }
        // The settings the app saved last (a PC paired or forgotten, a choice changed).
        let now = ProviderSettings.decode(providerConfiguration?[ProviderSettings.key] as? String)
        if now.encoded() != settings.encoded() {
            let pcsChanged = now.pcs != settings.pcs
            settings = now
            if pcsChanged {
                connection?.cancel()
                return
            }
            connection?.send(["type": "alerts", "alerts": settings.choices.pcRules()])
        }
        if connection != nil, connectedPc != nil, Date().timeIntervalSince(lastHeard) > silentLimit {
            connection?.cancel()
        }
    }

    /// Tries each PC (the last one that answered first), each address in turn.
    private func connect() {
        guard running, connection == nil else { return }
        let pcs = settings.pcs.sorted { a, _ in a.name == lastPcName }
        var attempts: [(Pc, String)] = []
        for pc in pcs { for host in pc.hosts { attempts.append((pc, host)) } }
        attempt(attempts[...])
    }

    private func attempt(_ rest: ArraySlice<(Pc, String)>) {
        guard running else { return }
        guard let next = rest.first else {
            retryLater()
            return
        }
        let (pc, host) = next
        let c = LineConnection(host: host, port: pc.port, wifiOnly: true, queue: queue)
        var opened = false
        c.onReady = { [weak self] in
            guard let self else { return }
            opened = true
            self.connection = c
            self.connectedPc = pc
            self.connectedHost = host
            self.lastHeard = Date()
            self.lastPing = Date()
            c.send(["type": "hello", "token": pc.token, "alerts": self.settings.choices.pcRules()])
            // No weight every second: only alerts and a beat every 15 s.
            c.send(["type": "statuses", "on": false])
        }
        c.onLine = { [weak self] line in self?.handle(line, from: pc) }
        c.onClose = { [weak self] _ in
            guard let self else { return }
            if opened {
                if self.connection === c {
                    self.connection = nil
                    self.connectedPc = nil
                }
                self.retryDelay = 2
                self.retryLater()
            } else {
                self.attempt(rest.dropFirst())
            }
        }
        c.start()
    }

    private func retryLater() {
        guard running else { return }
        let wait = retryDelay
        retryDelay = min(retryDelay * 2, 30)
        queue.asyncAfter(deadline: .now() + wait) { [weak self] in self?.connect() }
    }

    private func handle(_ line: String, from pc: Pc) {
        guard let message = parseJSON(line) else { return }
        lastHeard = Date()
        switch message["type"] as? String {
        case "welcome":
            lastPcName = (message["pc"] as? String) ?? pc.name
            picturePort = message["pictures"] as? Int
            retryDelay = 2
        case "alert":
            let id = (message["id"] as? NSNumber)?.int64Value ?? 0
            connection?.send(["type": "ack", "id": id])
            let at = (message["at"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970 * 1000
            let key = "\(pc.token)/\(id)/\(Int64(at))"
            if !seen.contains(key), let alert = message["alert"] as? [String: Any] {
                seen.append(key)
                if seen.count > 200 { seen.removeFirst(seen.count - 200) }
                give(alert, at: at, pcName: lastPcName.isEmpty ? pc.name : lastPcName, pc: pc)
            }
        case "update":
            let id = (message["id"] as? NSNumber)?.int64Value ?? 0
            connection?.send(["type": "ack", "id": id])
            let at = (message["at"] as? NSNumber)?.int64Value ?? 0
            let key = "\(pc.token)/\(id)/\(at)"
            if !seen.contains(key), let alertAt = (message["alertAt"] as? NSNumber)?.doubleValue {
                seen.append(key)
                if seen.count > 200 { seen.removeFirst(seen.count - 200) }
                weighed(alertAt: alertAt, message: message["message"] as? String ?? "", pcName: lastPcName.isEmpty ? pc.name : lastPcName, pc: pc)
            }
        case "error":
            let said = (message["message"] as? String) ?? ""
            if said.localizedCaseInsensitiveContains("not paired") {
                post(id: "refused-\(pc.name)", title: "\(pc.name) removed this phone", body: "Pair with it again in the Falcon Scale app.", loud: false, sound: .default)
            }
        default:
            break
        }
        // Ping on what comes in: the PC sends at least every 15 s.
        if Date().timeIntervalSince(lastPing) >= 10 {
            lastPing = Date()
            connection?.send(["type": "ping"])
        }
    }

    // MARK: - Notifications

    private func give(_ alert: [String: Any], at: Double, pcName: String, pc: Pc) {
        let ruleId = alert["ruleId"] as? String ?? ""
        let loud = ruleId == AlertChoices.ruleArrival
        let title = (alert["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "Scale alert"
        let message = alert["message"] as? String ?? ""
        let time = DateFormatter.localizedString(from: Date(timeIntervalSince1970: at / 1000), dateStyle: .none, timeStyle: .short)
        let body = "\(message) · \(pcName) · \(time)"
        let stale = Date().timeIntervalSince1970 - at / 1000 > staleAfter
        let id = "alert-\(Int64(at))"
        let sound = loud && !stale ? toneSound() : (stale ? nil : UNNotificationSound.default)
        bodies[id] = body
        if bodies.count > 20 { bodies.removeValue(forKey: bodies.keys.sorted().first!) }
        post(id: id, title: title, body: body, loud: loud && !stale, sound: sound)

        // The camera's picture, a moment later, in the same notification.
        if let port = picturePort {
            let host = connectedHost
            fetchSnapshot(host: host, port: port, token: pc.token) { [weak self] file in
                guard let self, let file else { return }
                self.queue.async {
                    // Weighed meanwhile: that one, with its own picture, is newer.
                    guard self.bodies[id] == body else { return }
                    self.post(id: id, title: title, body: body, loud: false, sound: nil, picture: file)
                }
            }
        }
        if loud && !stale && settings.style.repeatUntilSeen {
            remind(id: id, title: title, body: body, round: 1)
        }
    }

    /// The truck of the alert given at `alertAt` has settled: the notification,
    /// if still there, says its weight now, with a picture of it stopped. Quietly.
    private func weighed(alertAt: Double, message: String, pcName: String, pc: Pc) {
        let id = "alert-\(Int64(alertAt))"
        let time = DateFormatter.localizedString(from: Date(timeIntervalSince1970: alertAt / 1000), dateStyle: .none, timeStyle: .short)
        let body = "\(message) · \(pcName) · \(time)"
        bodies[id] = body
        let host = connectedHost
        let port = picturePort
        UNUserNotificationCenter.current().getDeliveredNotifications { [weak self] delivered in
            guard let self, let still = delivered.first(where: { $0.request.identifier == id }) else { return }
            let title = still.request.content.title
            self.post(id: id, title: title, body: body, loud: false, sound: nil)
            guard let port else { return }
            self.fetchSnapshot(host: host, port: port, token: pc.token) { file in
                guard let file else { return }
                self.queue.async {
                    guard self.bodies[id] == body else { return }
                    self.post(id: id, title: title, body: body, loud: false, sound: nil, picture: file)
                }
            }
        }
    }

    /// Again every 15 s while the notification is still there unopened, as the
    /// Android app repeats its alarm, four times at most.
    private func remind(id: String, title: String, body: String, round: Int) {
        guard round <= 4 else { return }
        queue.asyncAfter(deadline: .now() + 15) { [weak self] in
            guard let self, self.running else { return }
            UNUserNotificationCenter.current().getDeliveredNotifications { delivered in
                guard let still = delivered.first(where: { $0.request.identifier == id }) else { return }
                let content = still.request.content.mutableCopy() as! UNMutableNotificationContent
                content.sound = self.toneSound()
                content.interruptionLevel = .timeSensitive
                let request = UNNotificationRequest(identifier: id, content: content, trigger: nil)
                UNUserNotificationCenter.current().add(request)
                self.queue.async { self.remind(id: id, title: title, body: body, round: round + 1) }
            }
        }
    }

    private func toneSound() -> UNNotificationSound {
        let tone = settings.style.tone
        if tone == "default" { return .default }
        return UNNotificationSound(named: UNNotificationSoundName("\(tone).wav"))
    }

    private func post(id: String, title: String, body: String, loud: Bool, sound: UNNotificationSound?, picture: URL? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = sound
        content.interruptionLevel = loud ? .timeSensitive : .active
        content.threadIdentifier = "scale"
        content.userInfo = ["openCamera": true]
        if let picture, let attachment = try? UNNotificationAttachment(identifier: "camera", url: picture, options: [UNNotificationAttachmentOptionsTypeHintKey: "public.jpeg"]) {
            content.attachments = [attachment]
        }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: nil))
    }

    private func fetchSnapshot(host: String, port: Int, token: String, done: @escaping (URL?) -> Void) {
        guard let url = URL(string: "http://\(host):\(port)/snapshot") else { return done(nil) }
        var request = URLRequest(url: url, timeoutInterval: 15)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        URLSession(configuration: config).dataTask(with: request) { data, response, _ in
            guard let data, (response as? HTTPURLResponse)?.statusCode == 200 else { return done(nil) }
            // The attachment takes the file away: a fresh one each time.
            let file = FileManager.default.temporaryDirectory.appendingPathComponent("camera-\(UUID().uuidString).jpg")
            do {
                try data.write(to: file)
                done(file)
            } catch {
                done(nil)
            }
        }.resume()
    }
}
