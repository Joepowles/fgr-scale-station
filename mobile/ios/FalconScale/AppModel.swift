import Foundation
import NetworkExtension
import SwiftUI
import UserNotifications

/// What the app knows and keeps: the PCs, the alert choices, and whether
/// iOS is running the alert extension (PushProvider) now.
@MainActor
final class AppModel: ObservableObject {
    @Published var pcs: [Pc] = []
    @Published var choices = AlertChoices()
    @Published var style = AlertStyle()
    /// iOS is running the extension: on the office Wi-Fi, watching.
    @Published var watching = false
    @Published var setupProblem: String?
    /// The scale's status, while the app is open and a PC answers.
    @Published var status: [String: Any]?
    @Published var statusPc = ""
    /// The PC address that answered last, for the camera.
    @Published var reachableHost: String?
    @Published var openCamera = false
    @Published var pairLink: PairLink?

    private var manager: NEAppPushManager?
    private var activeObservation: NSKeyValueObservation?
    private var polling: Task<Void, Never>?
    private let defaults = UserDefaults.standard

    var connectedPc: Pc? { pcs.first { $0.name == statusPc } ?? pcs.first }

    init() {
        let s = ProviderSettings.decode(defaults.string(forKey: ProviderSettings.key))
        pcs = s.pcs
        choices = s.choices
        style = s.style
    }

    // MARK: - Settings, to the extension

    func save() {
        let s = ProviderSettings(pcs: pcs, choices: choices, style: style)
        defaults.set(s.encoded(), forKey: ProviderSettings.key)
        configurePush()
    }

    func addPc(_ pc: Pc) {
        pcs = [pc] + pcs.filter { $0.name != pc.name }
        save()
    }

    func removePc(_ pc: Pc) {
        pcs.removeAll { $0.name == pc.name }
        save()
    }

    /// False in a build without the alert extension, made while Apple has yet
    /// to grant Local Push Connectivity: the weight and camera work, no pocket alerts.
    let localPush = Bundle.main.object(forInfoDictionaryKey: "FalconLocalPush") as? Bool ?? false

    /// Hands the PCs and choices to iOS, for the extension to run on the office Wi-Fi.
    func configurePush() {
        guard localPush else { return }
        NEAppPushManager.loadAllFromPreferences { [weak self] managers, error in
            Task { @MainActor in
                guard let self else { return }
                if let error {
                    self.setupProblem = "Couldn't set up background alerts: \(error.localizedDescription)"
                    return
                }
                let m = managers?.first ?? NEAppPushManager()
                m.localizedDescription = "Falcon Scale"
                m.providerBundleIdentifier = pushProviderBundleID
                m.matchSSIDs = officeSSIDs
                m.providerConfiguration = [ProviderSettings.key: ProviderSettings(pcs: self.pcs, choices: self.choices, style: self.style).encoded()]
                m.isEnabled = !self.pcs.isEmpty
                m.saveToPreferences { error in
                    Task { @MainActor in
                        if let error {
                            self.setupProblem = "Couldn't set up background alerts: \(error.localizedDescription)"
                        } else {
                            self.setupProblem = nil
                            self.observe(m)
                        }
                    }
                }
            }
        }
    }

    private func observe(_ m: NEAppPushManager) {
        manager = m
        watching = m.isActive
        activeObservation = m.observe(\.isActive, options: [.new]) { [weak self] m, _ in
            Task { @MainActor in self?.watching = m.isActive }
        }
    }

    func requestNotifications() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    // MARK: - The weight, while the app is open

    /// Asks the PCs for the scale's status about once a second (phones.rs /status).
    func startPolling() {
        polling?.cancel()
        polling = Task { [weak self] in
            while !Task.isCancelled {
                await self?.pollOnce()
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
    }

    func stopPolling() {
        polling?.cancel()
        polling = nil
    }

    private func pollOnce() async {
        let order = pcs.flatMap { pc in
            pc.hosts.sorted { a, _ in a == reachableHost }.map { (pc, $0) }
        }
        for (pc, host) in order {
            guard let url = URL(string: "http://\(host):\(Int(pc.port) + 1)/status") else { continue }
            var request = URLRequest(url: url, timeoutInterval: 2.5)
            request.setValue("Bearer \(pc.token)", forHTTPHeaderField: "Authorization")
            guard let reply = try? await URLSession.shared.data(for: request),
                  (reply.1 as? HTTPURLResponse)?.statusCode == 200,
                  let body = (try? JSONSerialization.jsonObject(with: reply.0)) as? [String: Any] else { continue }
            reachableHost = host
            statusPc = (body["pc"] as? String) ?? pc.name
            status = body["status"] as? [String: Any] ?? [:]
            return
        }
        reachableHost = nil
        status = nil
    }

    var cameraURL: URL? {
        guard let pc = connectedPc, let host = reachableHost else { return nil }
        return URL(string: "http://\(host):\(Int(pc.port) + 1)/live")
    }

    var cameraToken: String { connectedPc?.token ?? "" }
}
