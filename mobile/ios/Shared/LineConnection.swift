import Foundation
import Network

/// One TCP connection to a PC, one JSON message a line each way (phones.rs).
/// Callbacks come on `queue`.
final class LineConnection {
    private let connection: NWConnection
    private let queue: DispatchQueue
    private var buffer = Data()
    private var finished = false

    var onReady: (() -> Void)?
    var onLine: ((String) -> Void)?
    /// Once, when it fails, is closed by the PC, or is cancelled.
    var onClose: ((Error?) -> Void)?

    init(host: String, port: UInt16, wifiOnly: Bool, queue: DispatchQueue) {
        self.queue = queue
        let tcp = NWProtocolTCP.Options()
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 10
        tcp.connectionTimeout = 3
        tcp.noDelay = true
        let parameters = NWParameters(tls: nil, tcp: tcp)
        if wifiOnly { parameters.requiredInterfaceType = .wifi }
        connection = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port) ?? 47952, using: parameters)
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                self.onReady?()
                self.receive()
            case .failed(let error), .waiting(let error):
                // Waiting is no route to the PC: as good as failed here.
                self.finish(error)
            case .cancelled:
                self.finish(nil)
            default:
                break
            }
        }
        connection.start(queue: queue)
    }

    func send(_ message: [String: Any]) {
        connection.send(content: jsonLine(message), completion: .contentProcessed { [weak self] error in
            if let error { self?.finish(error) }
        })
    }

    func cancel() {
        finish(nil)
    }

    private func finish(_ error: Error?) {
        if finished { return }
        finished = true
        connection.cancel()
        onClose?(error)
        onClose = nil
        onLine = nil
        onReady = nil
    }

    private func receive() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.buffer.append(data)
                while let newline = self.buffer.firstIndex(of: 10) {
                    let line = self.buffer.subdata(in: self.buffer.startIndex..<newline)
                    self.buffer.removeSubrange(self.buffer.startIndex...newline)
                    if let text = String(data: line, encoding: .utf8) {
                        self.onLine?(text.trimmingCharacters(in: .whitespacesAndNewlines))
                    }
                }
                if self.buffer.count > 256 * 1024 { self.buffer.removeAll() }
            }
            if isComplete || error != nil {
                self.finish(error)
            } else if !self.finished {
                self.receive()
            }
        }
    }
}
