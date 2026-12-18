import SwiftUI

private let green = Color(red: 0.20, green: 0.83, blue: 0.60)

struct HomeView: View {
    @EnvironmentObject var model: AppModel
    @State private var showSettings = false
    @State private var showPair = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    watchingRow
                    if let problem = model.setupProblem {
                        Text(problem).foregroundColor(.orange).font(.footnote)
                    }
                    if model.pcs.isEmpty {
                        Text("Pair this phone with the PC running Falcon Scale Station to get an alert the moment a truck pulls onto the scale.")
                            .foregroundColor(.secondary)
                        Button("Pair with a PC") { showPair = true }.buttonStyle(.borderedProminent)
                    } else {
                        weightCard
                        LiveCameraView(url: model.cameraURL, token: model.cameraToken)
                            .clipShape(RoundedRectangle(cornerRadius: 10))
                            .onTapGesture { model.openCamera = true }
                    }
                }
                .padding()
            }
            .navigationTitle("Falcon Scale")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button { showSettings = true } label: { Image(systemName: "gearshape") }
                }
            }
            .sheet(isPresented: $showSettings) { SettingsView(showPair: $showPair).environmentObject(model) }
            .sheet(isPresented: $showPair) { PairView(link: nil).environmentObject(model) }
            .sheet(item: Binding(get: { model.pairLink.map(IdentifiedLink.init) }, set: { model.pairLink = $0?.link })) { item in
                PairView(link: item.link).environmentObject(model)
            }
            .fullScreenCover(isPresented: $model.openCamera) {
                ZStack(alignment: .topTrailing) {
                    Color.black.ignoresSafeArea()
                    LiveCameraView(url: model.cameraURL, token: model.cameraToken).frame(maxHeight: .infinity)
                    Button { model.openCamera = false } label: {
                        Image(systemName: "xmark.circle.fill").font(.largeTitle).foregroundColor(.white.opacity(0.8))
                    }.padding()
                }
            }
        }
    }

    private var watchingRow: some View {
        HStack(spacing: 8) {
            Circle().fill(model.watching ? green : .orange).frame(width: 10, height: 10)
            Text(!model.localPush
                 ? "This test build has no alerts in the pocket yet: open the app to see the scale"
                 : model.watching
                 ? "Watching the scale on \(officeSSIDs.joined(separator: " or "))"
                 : model.pcs.isEmpty ? "Not paired with a PC yet"
                 : "Not watching: alerts come only on \(officeSSIDs.joined(separator: " or "))")
                .font(.subheadline)
        }
    }

    private var weightCard: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let status = model.status {
                let weight = (status["weight"] as? NSNumber)?.doubleValue
                let unit = status["unit"] as? String ?? "lb"
                let connected = status["connected"] as? Bool ?? false
                Text(weight.map { formatWeight($0, unit) } ?? "—")
                    .font(.system(size: 44, weight: .semibold))
                    .foregroundColor(connected ? .primary : .secondary)
                Text(connected ? phaseText(status["phase"] as? String) : "The scale is not sending")
                    .foregroundColor(connected ? .secondary : .orange)
                Text("Through \(model.statusPc)").font(.caption).foregroundColor(.secondary)
            } else {
                Text("—").font(.system(size: 44, weight: .semibold)).foregroundColor(.secondary)
                Text("Can't reach the PC: not on the office Wi-Fi, or the app is closed there.")
                    .font(.footnote).foregroundColor(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding()
        .background(Color(white: 0.12))
        .clipShape(RoundedRectangle(cornerRadius: 10))
    }

    private func phaseText(_ phase: String?) -> String {
        switch phase {
        case "arriving": return "A truck is coming on"
        case "weighed": return "Weighed"
        case "moving": return "Weighed, moving"
        case "empty": return "Empty"
        default: return ""
        }
    }
}

struct IdentifiedLink: Identifiable {
    let link: PairLink
    var id: String { link.code }
}
