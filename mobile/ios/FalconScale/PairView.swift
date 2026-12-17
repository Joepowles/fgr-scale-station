import AVFoundation
import SwiftUI

struct PairView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let link: PairLink?
    @State private var host = ""
    @State private var code = ""
    @State private var pcName = ""
    @State private var busy = false
    @State private var error: String?
    @State private var scanning = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("On the PC running Falcon Scale Station, open Settings, then Phones. Turn on \"Let phones connect\", save, and click \"Add a phone\". This phone must be on the office Wi-Fi.")
                        .font(.callout)
                    Button { scanning = true } label: { Label("Scan the PC's QR code", systemImage: "qrcode.viewfinder") }
                        .disabled(busy)
                }
                Section("Or enter what the PC shows") {
                    TextField("PC address, e.g. 192.168.1.20", text: $host)
                        .keyboardType(.numbersAndPunctuation)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    TextField("Six-digit code", text: $code)
                        .keyboardType(.numberPad)
                        .onChange(of: code) { c in code = String(c.filter(\.isNumber).prefix(6)) }
                    Button("Pair") {
                        pair(PairLink(pc: pcName, hosts: host.split(whereSeparator: { $0 == "," || $0 == " " }).map(String.init), port: phonePort, code: code))
                    }
                    .disabled(busy || code.count != 6 || host.isEmpty)
                }
                if busy {
                    HStack { ProgressView(); Text("Pairing\(pcName.isEmpty ? "" : " with \(pcName)")…") }
                }
                if let error {
                    Text(error).foregroundColor(.orange)
                }
            }
            .navigationTitle("Pair with a PC")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
            .sheet(isPresented: $scanning) {
                QRScanner { text in
                    scanning = false
                    if let scanned = PairLink.parse(text) {
                        host = scanned.hosts.joined(separator: ",")
                        code = scanned.code
                        pcName = scanned.pc
                        pair(scanned)
                    } else {
                        error = "That isn't the Phones tab's code."
                    }
                }
                .ignoresSafeArea()
            }
            .onAppear {
                if let link {
                    host = link.hosts.joined(separator: ",")
                    code = link.code
                    pcName = link.pc
                    pair(link)
                }
            }
        }
    }

    private func pair(_ l: PairLink) {
        busy = true
        error = nil
        Task {
            do {
                let pc = try await pairWith(l)
                model.addPc(pc)
                busy = false
                dismiss()
            } catch {
                self.error = error.localizedDescription
                busy = false
            }
        }
    }
}

/// The camera, reading QR codes.
struct QRScanner: UIViewControllerRepresentable {
    let found: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerController {
        let c = ScannerController()
        c.found = found
        return c
    }

    func updateUIViewController(_ controller: ScannerController, context: Context) {}
}

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var found: ((String) -> Void)?
    private let session = AVCaptureSession()
    private var done = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let camera = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: camera),
              session.canAddInput(input) else {
            let label = UILabel()
            label.text = "The camera isn't available. Enter the code instead."
            label.textColor = .white
            label.numberOfLines = 0
            label.frame = view.bounds.insetBy(dx: 24, dy: 24)
            view.addSubview(label)
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        if session.canAddOutput(output) {
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = [.qr]
        }
        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        preview.frame = view.layer.bounds
        view.layer.addSublayer(preview)
        DispatchQueue.global(qos: .userInitiated).async { self.session.startRunning() }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        view.layer.sublayers?.first { $0 is AVCaptureVideoPreviewLayer }?.frame = view.layer.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        session.stopRunning()
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !done, let text = (objects.first as? AVMetadataMachineReadableCodeObject)?.stringValue else { return }
        done = true
        session.stopRunning()
        found?(text)
    }
}
