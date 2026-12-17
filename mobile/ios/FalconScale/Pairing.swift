import Foundation
import UIKit

enum PairingError: LocalizedError {
    case message(String)
    var errorDescription: String? { if case .message(let m) = self { return m } else { return nil } }
}

/// Pairs with a PC: the six-digit code from its Phones tab, given once, for a
/// token kept for good. Tries each address the PC gave in turn.
func pairWith(_ link: PairLink) async throws -> Pc {
    if link.hosts.isEmpty {
        throw PairingError.message("Enter the PC's address, shown under the code on its Phones tab.")
    }
    var lastError = "Couldn't reach the PC."
    for host in link.hosts {
        do {
            return try await pairAt(host: host, link: link)
        } catch PairingError.message(let m) where !m.hasPrefix("Couldn't reach") {
            throw PairingError.message(m)
        } catch {
            lastError = "Couldn't reach \(link.pc.isEmpty ? "the PC" : link.pc) at \(host). Is this phone on the office Wi-Fi, and the app open there with \"Let phones connect\" on?"
        }
    }
    throw PairingError.message(lastError)
}

private func pairAt(host: String, link: PairLink) async throws -> Pc {
    let queue = DispatchQueue(label: "falconscale.pair")
    let device = await MainActor.run { UIDevice.current.name }
    return try await withCheckedThrowingContinuation { (done: CheckedContinuation<Pc, Error>) in
        let c = LineConnection(host: host, port: link.port, wifiOnly: false, queue: queue)
        var finished = false
        var phoneId = ""
        var token = ""
        func finish(_ result: Result<Pc, Error>) {
            if finished { return }
            finished = true
            done.resume(with: result)
            c.cancel()
        }
        c.onReady = {
            c.send(["type": "pair", "code": link.code, "device": device, "platform": "ios"])
        }
        c.onLine = { line in
            guard let m = parseJSON(line) else { return }
            switch m["type"] as? String {
            case "paired":
                phoneId = m["phone"] as? String ?? ""
                token = m["token"] as? String ?? ""
            case "welcome":
                guard !token.isEmpty else { return finish(.failure(PairingError.message("The PC did not give this phone a token."))) }
                var hosts = [host] + ((m["hosts"] as? [String]) ?? []) + link.hosts
                var unique: [String] = []
                for h in hosts where !unique.contains(h) { unique.append(h) }
                hosts = unique
                let name = (m["pc"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? (link.pc.isEmpty ? host : link.pc)
                finish(.success(Pc(phoneId: phoneId, name: name, hosts: hosts, port: link.port, token: token)))
            case "error":
                finish(.failure(PairingError.message((m["message"] as? String) ?? "The PC refused the code.")))
            default:
                break
            }
        }
        c.onClose = { _ in
            finish(.failure(PairingError.message("Couldn't reach the PC.")))
        }
        queue.asyncAfter(deadline: .now() + 12) {
            finish(.failure(PairingError.message("Couldn't reach the PC: it did not answer.")))
        }
        c.start()
    }
}
