// Headphone play/pause button -> capture.
// Run next to server.py:  swift headphone_trigger.swift
//
// macOS sends headphone buttons (wired remote or Bluetooth) to whichever app is "now playing".
// This helper claims that role, so the press lands here instead of in Music, and forwards it
// to the server's /capture endpoint. While it runs, the button no longer controls music.
// ponytail: if another app starts playing audio it takes the role back; restart this helper.
// If that gets annoying, switch to a CGEventTap on media keys (needs Accessibility permission).
import AppKit
import MediaPlayer

setvbuf(stdout, nil, _IOLBF, 0)  // print immediately even when output is piped

let port = ProcessInfo.processInfo.environment["PORT"] ?? "8000"
var request = URLRequest(url: URL(string: "http://localhost:\(port)/capture")!)
request.httpMethod = "POST"

let commands = MPRemoteCommandCenter.shared()
for command in [commands.togglePlayPauseCommand, commands.playCommand, commands.pauseCommand] {
    command.addTarget { _ in
        URLSession.shared.dataTask(with: request) { _, _, error in
            print(error.map { "button pressed, but the server did not answer: \($0.localizedDescription)" }
                  ?? "button pressed -> capture")
        }.resume()
        return .success
    }
}

let nowPlaying = MPNowPlayingInfoCenter.default()
nowPlaying.nowPlayingInfo = [MPMediaItemPropertyTitle: "Camera AI trigger"]
nowPlaying.playbackState = .playing  // always "playing", so every press is delivered

let app = NSApplication.shared
app.setActivationPolicy(.accessory)  // no Dock icon
print("Listening for the headphone play/pause button (server port \(port))...")
app.run()
