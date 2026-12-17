import SwiftUI
import UIKit

/// Reads the PC's /live stream (multipart JPEGs, each with its
/// Content-Length; phones.rs `live`) and hands out each picture.
final class MjpegStream: NSObject, URLSessionDataDelegate {
    private var buffer = Data()
    private var session: URLSession?
    var onPicture: ((UIImage) -> Void)?
    var onProblem: ((String) -> Void)?

    func start(url: URL, token: String) {
        stop()
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 15
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        var request = URLRequest(url: url)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        session.dataTask(with: request).resume()
        self.session = session
    }

    func stop() {
        session?.invalidateAndCancel()
        session = nil
        buffer.removeAll()
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        if code == 200 {
            completionHandler(.allow)
        } else {
            onProblem?(code == 404 ? "No camera is set up on the PC" : "The camera isn't answering (\(code))")
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        buffer.append(data)
        while let picture = nextPicture() {
            if let image = UIImage(data: picture) { onPicture?(image) }
        }
        if buffer.count > 16 * 1024 * 1024 { buffer.removeAll() }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error, (error as NSError).code != NSURLErrorCancelled {
            onProblem?("Can't reach the camera")
        }
    }

    /// One whole part off the front of the buffer, when it has all arrived.
    private func nextPicture() -> Data? {
        let separator = Data("\r\n\r\n".utf8)
        guard let headerEnd = buffer.range(of: separator) else { return nil }
        let header = String(decoding: buffer.subdata(in: buffer.startIndex..<headerEnd.lowerBound), as: UTF8.self)
        var length = -1
        for line in header.components(separatedBy: "\r\n") {
            let parts = line.split(separator: ":", maxSplits: 1)
            if parts.count == 2, parts[0].trimmingCharacters(in: .whitespaces).lowercased() == "content-length" {
                length = Int(parts[1].trimmingCharacters(in: .whitespaces)) ?? -1
            }
        }
        if length < 0 {
            buffer.removeSubrange(buffer.startIndex..<headerEnd.upperBound)
            return nil
        }
        let start = headerEnd.upperBound
        guard buffer.count - (start - buffer.startIndex) >= length else { return nil }
        let picture = buffer.subdata(in: start..<(start + length))
        buffer.removeSubrange(buffer.startIndex..<(start + length))
        return picture
    }
}

struct LiveCameraView: View {
    let url: URL?
    let token: String
    @State private var image: UIImage?
    @State private var problem: String?
    @State private var stream = MjpegStream()

    var body: some View {
        ZStack {
            Color.black
            if let image {
                Image(uiImage: image).resizable().scaledToFit()
            } else if let problem {
                Text(problem).foregroundColor(.gray).padding()
            } else if url == nil {
                Text("The camera shows when a PC answers").foregroundColor(.gray).padding()
            } else {
                ProgressView()
            }
        }
        .aspectRatio(16 / 9, contentMode: .fit)
        .onAppear(perform: start)
        .onDisappear { stream.stop() }
        .onChange(of: url) { _ in start() }
    }

    private func start() {
        guard let url else { stream.stop(); return }
        stream.onPicture = { picture in DispatchQueue.main.async { image = picture; problem = nil } }
        stream.onProblem = { text in
            DispatchQueue.main.async {
                if image == nil { problem = text }
                // Try again in a moment.
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { if self.url == url { start() } }
            }
        }
        stream.start(url: url, token: token)
    }
}
