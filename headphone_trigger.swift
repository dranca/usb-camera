// Mac-side input helper, started by server.py:
//   - mouse wheel -> scroll the page on the phone (always)
//   - headphone play/pause button -> capture (only with HEADPHONES=1 in .env)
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

// Off by default: while active it takes the play/pause button away from music apps.
let headphones = ProcessInfo.processInfo.environment["HEADPHONES"] == "1"
let commands = MPRemoteCommandCenter.shared()
for command in !headphones ? [] : [commands.togglePlayPauseCommand, commands.playCommand, commands.pauseCommand] {
    command.addTarget { _ in
        URLSession.shared.dataTask(with: request) { _, _, error in
            print(error.map { "button pressed, but the server did not answer: \($0.localizedDescription)" }
                  ?? "button pressed -> capture")
        }.resume()
        return .success
    }
}

// Mouse wheel anywhere on the Mac -> scroll the page on the phone, so long answers can be
// read hands-free. Deltas are batched every 50 ms to avoid one request per wheel tick.
var pendingScroll = 0.0
NSEvent.addGlobalMonitorForEvents(matching: .scrollWheel) { event in
    // Trackpads report pixels; a classic wheel reports lines, so scale those up.
    pendingScroll -= event.scrollingDeltaY * (event.hasPreciseScrollingDeltas ? 1 : 12)
}
Timer.scheduledTimer(withTimeInterval: 0.05, repeats: true) { _ in
    guard abs(pendingScroll) >= 1 else { return }
    var scroll = URLRequest(url: URL(string: "http://localhost:\(port)/scroll?dy=\(Int(pendingScroll))")!)
    scroll.httpMethod = "POST"
    pendingScroll = 0
    URLSession.shared.dataTask(with: scroll).resume()
}

if headphones {
    let nowPlaying = MPNowPlayingInfoCenter.default()
    nowPlaying.nowPlayingInfo = [MPMediaItemPropertyTitle: "Camera AI trigger"]
    nowPlaying.playbackState = .playing  // always "playing", so every press is delivered
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)  // no Dock icon
print("Mouse wheel scrolls the phone page" + (headphones ? "; headphone button triggers a capture." : "."))
app.run()
