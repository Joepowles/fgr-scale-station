import Foundation

/// The office Wi-Fi networks the alerts work on. iOS runs the alert
/// extension only while the phone is on one of these (NEAppPushManager.matchSSIDs).
let officeSSIDs = ["falconwifi"]

let phonePort: UInt16 = 47952
let pushProviderBundleID = "com.falcongreenresources.scalephone.push"

/// A PC this phone is paired with: where to find it, and the token it gave
/// the phone (the PC keeps only its hash). As on Android (Model.kt).
struct Pc: Codable, Equatable, Identifiable {
    var phoneId: String
    var name: String
    var hosts: [String]
    var port: UInt16
    var token: String
    var id: String { name }
}

/// The alerts this phone asks its PC for.
struct AlertChoices: Codable, Equatable {
    /// A truck pulls onto the scale: the loud alert.
    var arrival = true
    /// The weight that counts as a truck, in the scale's unit.
    var arrivalWeight = 1000
    var weighed = false
    var scaleOffline = false

    static let ruleArrival = "phone-arrival"
    static let ruleWeighed = "phone-weighed"
    static let ruleOffline = "phone-offline"

    /// The Alerts tab's shape, as the PC runs it for this phone (phones.rs).
    func pcRules() -> [String: Any] {
        func rule(_ id: String, _ name: String, _ on: Bool, _ kind: String, _ extra: [String: Any]) -> [String: Any] {
            var r: [String: Any] = ["id": id, "name": name, "enabled": on, "kind": kind, "sound": "none", "banner": false, "notify": false]
            r.merge(extra) { _, new in new }
            return r
        }
        return [
            "enabled": true,
            "volume": 100,
            "notifications": true,
            "trayIcon": false,
            "quiet": ["enabled": false],
            "rules": [
                rule(Self.ruleArrival, "Truck on the scale", arrival, "weightAbove", ["threshold": arrivalWeight, "cooldownSeconds": 5]),
                rule(Self.ruleWeighed, "Truck weighed", weighed, "weighed", ["threshold": 0, "cooldownSeconds": 0]),
                rule(Self.ruleOffline, "Scale not sending", scaleOffline, "scaleOffline", ["seconds": 60, "cooldownSeconds": 600]),
            ],
        ]
    }
}

/// How the truck alert sounds. iPhones allow no buzz pattern of an app's own.
struct AlertStyle: Codable, Equatable {
    /// A sound file in the app (without ".wav"), or "default".
    var tone = "alert_horn"
    /// Sent again every 15 s until it is opened or cleared, four times at most.
    var repeatUntilSeen = true

    static let tones: [(id: String, name: String)] = [
        ("alert_horn", "Air horn"),
        ("alert_beeper", "Reversing beeper"),
        ("alert_bell", "Bell"),
        ("default", "Standard iPhone sound"),
    ]
}

/// What the app hands the alert extension, as its providerConfiguration.
struct ProviderSettings: Codable {
    var pcs: [Pc] = []
    var choices = AlertChoices()
    var style = AlertStyle()

    static let key = "settings"

    func encoded() -> String {
        (try? String(data: JSONEncoder().encode(self), encoding: .utf8)) ?? "{}"
    }

    static func decode(_ text: String?) -> ProviderSettings {
        guard let data = text?.data(using: .utf8), let s = try? JSONDecoder().decode(ProviderSettings.self, from: data) else {
            return ProviderSettings()
        }
        return s
    }
}

/// What the QR code on the PC's Phones tab says.
struct PairLink: Equatable {
    var pc: String
    var hosts: [String]
    var port: UInt16
    var code: String

    /// falconscale://pair?pc=OFFICE-1&hosts=192.168.1.20,10.0.0.5&port=47952&code=004213
    static func parse(_ text: String) -> PairLink? {
        guard let c = URLComponents(string: text.trimmingCharacters(in: .whitespacesAndNewlines)),
              c.scheme == "falconscale", c.host == "pair" else { return nil }
        var q: [String: String] = [:]
        for item in c.queryItems ?? [] { q[item.name] = item.value ?? "" }
        let code = (q["code"] ?? "").filter(\.isNumber)
        guard code.count == 6 else { return nil }
        return PairLink(
            pc: q["pc"] ?? "",
            hosts: (q["hosts"] ?? "").split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty },
            port: UInt16(q["port"] ?? "") ?? phonePort,
            code: code
        )
    }
}

/// "36,420 lb"
func formatWeight(_ weight: Double, _ unit: String) -> String {
    let f = NumberFormatter()
    f.numberStyle = .decimal
    f.maximumFractionDigits = 0
    let n = f.string(from: NSNumber(value: weight.rounded())) ?? "\(Int(weight.rounded()))"
    return "\(n) \(unit == "kg" ? "kg" : "lb")"
}

func jsonLine(_ object: [String: Any]) -> Data {
    var data = (try? JSONSerialization.data(withJSONObject: object)) ?? Data("{}".utf8)
    data.append(10)
    return data
}

func parseJSON(_ text: String) -> [String: Any]? {
    guard let data = text.data(using: .utf8) else { return nil }
    return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
}
