import ExpoModulesCore
import Photos
import UIKit

struct RequestOptions: Record {
  @Field var url: String = ""
  @Field var method: String = "GET"
  @Field var headers: [String: String] = [:]
  @Field var body: String?
}

struct StreamOptions: Record {
  @Field var url: String = ""
  @Field var bytes: Double = 0
  @Field var rangeMode: String = "header"
  @Field var headers: [String: String] = [:]

  var stream: PakmanStream {
    PakmanStream(url: url, bytes: Int64(bytes), queryRange: rangeMode == "query", headers: headers)
  }
}

struct DownloadOptions: Record {
  @Field var label: String = ""
  @Field var fileName: String = ""
  @Field var video: StreamOptions = StreamOptions()
  @Field var audio: StreamOptions?
}

/// Errors travel back as `{ error }` so the app shows the plain message rather
/// than Expo's "Calling the … function has failed" wrapper.
public class PakmanNativeModule: Module {
  private var current: Task<String, Error>?

  public func definition() -> ModuleDefinition {
    Name("PakmanNative")
    Events("onProgress")

    AsyncFunction("request") { (o: RequestOptions) async -> [String: Any] in
      do {
        let r = try await PakmanHttp.shared.send(url: o.url, method: o.method, headers: o.headers, body: o.body)
        return ["status": r.status, "url": r.url, "body": r.body]
      } catch {
        return ["error": error.localizedDescription]
      }
    }

    AsyncFunction("isSignedIn") { (site: String) async -> Bool in
      await PakmanAccounts.isSignedIn(site)
    }

    AsyncFunction("cookieValue") { (site: String, name: String) async -> String? in
      await PakmanAccounts.cookies(site).first { $0.name == name }?.value
    }

    AsyncFunction("signOut") { (site: String) async in
      await PakmanAccounts.signOut(site)
    }

    AsyncFunction("download") { (o: DownloadOptions) async -> [String: Any] in
      let task = Task { try await self.run(o) }
      self.current = task
      defer { self.current = nil }
      do {
        return ["where": try await task.value]
      } catch is CancellationError {
        return ["error": "Download cancelled", "cancelled": true]
      } catch {
        if task.isCancelled { return ["error": "Download cancelled", "cancelled": true] }
        return ["error": error.localizedDescription]
      }
    }

    Function("cancel") { self.current?.cancel() }
  }

  private func report(_ percent: Int, _ note: String) {
    sendEvent("onProgress", ["percent": percent, "note": note])
  }

  private func run(_ o: DownloadOptions) async throws -> String {
    // iOS gives a backgrounded app a short grace period to finish work; anything
    // cut off after that is retried range by range when the app comes back.
    let background = await Self.beginBackground()
    defer { Task { await Self.endBackground(background) } }

    let temp = FileManager.default.temporaryDirectory
    let id = UUID().uuidString
    let videoFile = temp.appendingPathComponent("\(id)-v.mp4")
    let audioFile = temp.appendingPathComponent("\(id)-a.mp4")
    let merged = temp.appendingPathComponent(o.fileName)
    defer { for f in [videoFile, audioFile, merged] { try? FileManager.default.removeItem(at: f) } }

    report(-1, "Sizing up \(o.label)…")
    let video = o.video.stream
    let audio = o.audio?.stream
    let sizer = PakmanDownloader { _ in }
    let videoSize = try await sizer.size(of: video)
    var audioSize: PakmanDownloader.Size?
    if let audio { audioSize = try await sizer.size(of: audio) }
    let total: Int64 = videoSize.total > 0 && (audioSize == nil || audioSize!.total > 0) ? videoSize.total + (audioSize?.total ?? 0) : 0
    let cap: Int64 = audio != nil ? 95 : 99

    let throttle = Throttle()
    let label = o.label
    let downloader = PakmanDownloader { [weak self] done in
      let pct = total > 0 ? Int(min(done, total) * cap / total) : -1
      guard throttle.changed(pct) else { return }
      self?.report(pct, pct >= 0 ? "Chomping \(label) — \(pct)%" : "Chomping \(label)…")
    }
    try await downloader.fetch(video, size: videoSize, to: videoFile)
    var result = videoFile
    if let audio, let audioSize {
      try await downloader.fetch(audio, size: audioSize, to: audioFile)
      try Task.checkCancellation()
      report(97, "Merging video and audio…")
      try await PakmanMerge.merge(video: videoFile, audio: audioFile, to: merged)
      result = merged
    } else {
      try FileManager.default.moveItem(at: videoFile, to: merged)
      result = merged
    }
    try Task.checkCancellation()
    report(99, "Saving…")
    return try await Self.save(result, name: o.fileName)
  }

  /// Photos when allowed; otherwise Files › On My iPhone › Pak-man.
  private static func save(_ file: URL, name: String) async throws -> String {
    let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
    if status == .authorized || status == .limited {
      do {
        try await PHPhotoLibrary.shared().performChanges {
          let options = PHAssetResourceCreationOptions()
          options.originalFilename = name
          PHAssetCreationRequest.forAsset().addResource(with: .video, fileURL: file, options: options)
        }
        return "Photos"
      } catch {
        // Photos refused this file (an unusual codec, say): keep it in Files instead.
      }
    }
    let docs = try FileManager.default.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    let dest = docs.appendingPathComponent(name)
    try? FileManager.default.removeItem(at: dest)
    try FileManager.default.moveItem(at: file, to: dest)
    return "Files › On My iPhone › Pak-man"
  }

  @MainActor
  private static func beginBackground() -> UIBackgroundTaskIdentifier {
    let box = IdBox()
    box.id = UIApplication.shared.beginBackgroundTask(withName: "pakman-download") {
      UIApplication.shared.endBackgroundTask(box.id)
    }
    return box.id
  }

  @MainActor
  private static func endBackground(_ id: UIBackgroundTaskIdentifier) {
    if id != .invalid { UIApplication.shared.endBackgroundTask(id) }
  }
}

@MainActor
private final class IdBox {
  var id: UIBackgroundTaskIdentifier = .invalid
}

/// Lets only whole-percent changes through to JavaScript.
private final class Throttle: @unchecked Sendable {
  private let lock = NSLock()
  private var last = -2
  func changed(_ value: Int) -> Bool {
    lock.lock()
    defer { lock.unlock() }
    if value == last { return false }
    last = value
    return true
  }
}
