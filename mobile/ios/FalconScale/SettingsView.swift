import AVFoundation
import SwiftUI
import UserNotifications

struct SettingsView: View {
    @EnvironmentObject var model: AppModel
    @Binding var showPair: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var weightText = ""
    @State private var player: AVAudioPlayer?

    var body: some View {
        NavigationStack {
            Form {
                Section("Tell me when") {
                    Toggle(isOn: binding(\.arrival)) {
                        VStack(alignment: .leading) {
                            Text("A truck pulls onto the scale")
                            Text("The moment the weight goes over the amount below").font(.caption).foregroundColor(.secondary)
                        }
                    }
                    HStack {
                        Text("Counts as a truck over")
                        TextField("1000", text: $weightText)
                            .keyboardType(.numberPad)
                            .multilineTextAlignment(.trailing)
                            .onChange(of: weightText) { text in
                                if let w = Int(text.filter(\.isNumber)), w >= 50 {
                                    model.choices.arrivalWeight = w
                                    model.save()
                                }
                            }
                        Text("lb")
                    }
                    .disabled(!model.choices.arrival)
                    Toggle("A truck is weighed", isOn: binding(\.weighed))
                    Toggle("The scale stops sending", isOn: binding(\.scaleOffline))
                }

                Section {
                    ForEach(AlertStyle.tones, id: \.id) { tone in
                        Button {
                            model.style.tone = tone.id
                            model.save()
                            preview(tone.id)
                        } label: {
                            HStack {
                                Text(tone.name).foregroundColor(.primary)
                                Spacer()
                                if model.style.tone == tone.id { Image(systemName: "checkmark") }
                            }
                        }
                    }
                    Toggle(isOn: Binding(get: { model.style.repeatUntilSeen }, set: { model.style.repeatUntilSeen = $0; model.save() })) {
                        VStack(alignment: .leading) {
                            Text("Again until I look")
                            Text("Every 15 s until opened or cleared, up to a minute").font(.caption).foregroundColor(.secondary)
                        }
                    }
                    Button("Test the truck alert") { test() }
                } header: {
                    Text("Truck alert")
                } footer: {
                    Text("The truck alert is Time Sensitive, so it comes through Focus. With the ringer switch on silent the iPhone only buzzes, with its own buzz: iPhones let no app choose its pattern.")
                }

                Section {
                    ForEach(model.pcs) { pc in
                        VStack(alignment: .leading) {
                            Text(pc.name)
                            Text(pc.hosts.joined(separator: ", ")).font(.caption).foregroundColor(.secondary)
                        }
                    }
                    .onDelete { rows in rows.map { model.pcs[$0] }.forEach(model.removePc) }
                    Button(model.pcs.isEmpty ? "Pair with a PC" : "Pair with another PC") {
                        dismiss()
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { showPair = true }
                    }
                } header: {
                    Text("PCs")
                } footer: {
                    Text("Swipe a PC to forget it. Alerts come only on the office Wi-Fi (\(officeSSIDs.joined(separator: ", "))).")
                }

                Section {
                    Text("Falcon Scale \(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "") (\(Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""))")
                        .font(.caption).foregroundColor(.secondary)
                }
            }
            .navigationTitle("Settings")
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
            .onAppear { weightText = String(model.choices.arrivalWeight) }
        }
    }

    private func binding(_ key: WritableKeyPath<AlertChoices, Bool>) -> Binding<Bool> {
        Binding(get: { model.choices[keyPath: key] }, set: { model.choices[keyPath: key] = $0; model.save() })
    }

    private func preview(_ tone: String) {
        guard tone != "default", let url = Bundle.main.url(forResource: tone, withExtension: "wav") else { return }
        try? AVAudioSession.sharedInstance().setCategory(.playback)
        player = try? AVAudioPlayer(contentsOf: url)
        player?.play()
    }

    private func test() {
        let content = UNMutableNotificationContent()
        content.title = "Truck on the scale"
        content.body = "A test of the truck alert"
        content.interruptionLevel = .timeSensitive
        content.sound = model.style.tone == "default" ? .default : UNNotificationSound(named: UNNotificationSoundName("\(model.style.tone).wav"))
        // A few seconds off, to lock the phone and feel it.
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: 5, repeats: false)
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "test", content: content, trigger: trigger))
    }
}
