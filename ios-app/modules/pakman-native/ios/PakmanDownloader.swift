import AVFoundation
import Foundation

struct PakmanStream: Sendable {
  let url: String
  let bytes: Int64
  let queryRange: Bool
  let headers: [String: String]
}

/// Port of the Android DownloadService's transfer code: 2 MB byte ranges, four
/// requests in flight, each written straight into place. Servers without range
/// support get one plain streamed download instead.
final class PakmanDownloader: @unchecked Sendable {
  static let chunk: Int64 = 2 << 20
  static let workers = 4
  static let maxAttempts = 4

  private let lock = NSLock()
  private var done: Int64 = 0
  private let onBytes: @Sendable (Int64) -> Void

  /// `onBytes` receives the running total.
  init(onBytes: @escaping @Sendable (Int64) -> Void) { self.onBytes = onBytes }

  private func add(_ n: Int64) {
    lock.lock()
    done += n
    let total = done
    lock.unlock()
    onBytes(total)
  }

  struct Size: Sendable { let total: Int64; let ranged: Bool }

  private func request(_ s: PakmanStream, _ start: Int64? = nil, _ end: Int64? = nil) async throws -> URLRequest {
    var url = s.url
    var headers = s.headers
    headers["Accept-Encoding"] = "identity"
    if let start, let end {
      if s.queryRange { url += "&range=\(start)-\(end)" } else { headers["Range"] = "bytes=\(start)-\(end)" }
    }
    return try await PakmanHttp.shared.request(url, headers: headers)
  }

  func size(of s: PakmanStream) async throws -> Size {
    if s.queryRange { return Size(total: s.bytes, ranged: s.bytes > 0) }
    let req = try await request(s, 0, 0)
    // Streamed, so a server that ignores the range doesn't send the whole file here.
    let (stream, response) = try await PakmanHttp.shared.session.bytes(for: req)
    stream.task.cancel()
    guard let http = response as? HTTPURLResponse else { throw PakmanError("no answer from the video server") }
    if http.statusCode == 206 {
      let total = http.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/").last.flatMap { Int64($0) } ?? 0
      return Size(total: total > 0 ? total : s.bytes, ranged: total > 0)
    }
    guard (200...299).contains(http.statusCode) else { throw PakmanError("HTTP \(http.statusCode) from the video server") }
    return Size(total: max(0, http.expectedContentLength), ranged: false)
  }

  func fetch(_ s: PakmanStream, size: Size, to dest: URL) async throws {
    if size.ranged && size.total > 0 {
      try await fetchParallel(s, total: size.total, to: dest)
    } else if s.queryRange {
      try await fetchSequential(s, to: dest)
    } else {
      try await fetchWhole(s, to: dest)
    }
  }

  private func fetchParallel(_ s: PakmanStream, total: Int64, to dest: URL) async throws {
    FileManager.default.createFile(atPath: dest.path, contents: nil)
    let fd = open(dest.path, O_RDWR)
    guard fd >= 0 else { throw PakmanError("couldn't create a temporary file") }
    defer { close(fd) }
    guard ftruncate(fd, off_t(total)) == 0 else { throw PakmanError("not enough free space") }
    let chunks = (total + Self.chunk - 1) / Self.chunk
    try await withThrowingTaskGroup(of: Void.self) { group in
      var next: Int64 = 0
      func launch() {
        guard next < chunks else { return }
        let start = next * Self.chunk
        next += 1
        group.addTask {
          let end = min(start + Self.chunk, total) - 1
          let data = try await self.range(s, start, end, exact: true)
          try Self.write(data, fd: fd, at: start)
          self.add(Int64(data.count))
        }
      }
      for _ in 0..<Self.workers { launch() }
      while try await group.next() != nil { launch() }
    }
  }

  private static func write(_ data: Data, fd: Int32, at offset: Int64) throws {
    try data.withUnsafeBytes { raw in
      var sent = 0
      while sent < raw.count {
        let n = pwrite(fd, raw.baseAddress! + sent, raw.count - sent, off_t(offset) + off_t(sent))
        if n <= 0 { throw PakmanError("couldn't write to storage (is it full?)") }
        sent += n
      }
    }
  }

  private func range(_ s: PakmanStream, _ start: Int64, _ end: Int64, exact: Bool) async throws -> Data {
    try await Self.retrying {
      let req = try await self.request(s, start, end)
      let (data, response) = try await PakmanHttp.shared.session.data(for: req)
      let code = (response as? HTTPURLResponse)?.statusCode ?? 0
      guard (200...299).contains(code) else { throw PakmanError("HTTP \(code) at byte \(start)") }
      if exact {
        if !s.queryRange && code != 206 { throw PakmanError("server stopped honouring ranges at byte \(start)") }
        let want = Int(end - start + 1)
        if data.count != want { throw PakmanError("short chunk at byte \(start) (\(data.count) of \(want))") }
      }
      return data
    }
  }

  /// googlevideo without a published length: walk forward until a slice comes back short.
  private func fetchSequential(_ s: PakmanStream, to dest: URL) async throws {
    FileManager.default.createFile(atPath: dest.path, contents: nil)
    let out = try FileHandle(forWritingTo: dest)
    defer { try? out.close() }
    var pos: Int64 = 0
    while true {
      let data: Data
      do {
        data = try await range(s, pos, pos + Self.chunk - 1, exact: false)
      } catch let e as PakmanError where pos > 0 && e.message.hasPrefix("HTTP 416") {
        break // Past the end.
      }
      if data.isEmpty { break }
      try out.write(contentsOf: data)
      pos += Int64(data.count)
      add(Int64(data.count))
      if Int64(data.count) < Self.chunk { break }
    }
  }

  /// No range support: one plain download, retried from scratch if it dies.
  private func fetchWhole(_ s: PakmanStream, to dest: URL) async throws {
    try await Self.retrying {
      let req = try await self.request(s)
      let (temp, response) = try await PakmanHttp.shared.session.download(for: req)
      let code = (response as? HTTPURLResponse)?.statusCode ?? 0
      guard (200...299).contains(code) else {
        try? FileManager.default.removeItem(at: temp)
        throw PakmanError("HTTP \(code) from the video server")
      }
      try? FileManager.default.removeItem(at: dest)
      try FileManager.default.moveItem(at: temp, to: dest)
      let bytes = (try? FileManager.default.attributesOfItem(atPath: dest.path)[.size] as? NSNumber)?.int64Value ?? 0
      self.add(bytes)
    }
  }

  private static func retrying<T>(_ work: () async throws -> T) async throws -> T {
    var attempt = 0
    while true {
      try Task.checkCancellation()
      do {
        return try await work()
      } catch {
        if error is CancellationError || Task.isCancelled { throw CancellationError() }
        attempt += 1
        if attempt >= maxAttempts { throw error }
        try await Task.sleep(nanoseconds: UInt64(400_000_000) << UInt64(attempt - 1))
      }
    }
  }
}

enum PakmanMerge {
  /// Straight remux: the tracks are already H.264 and AAC, so samples are copied
  /// into one MP4 without re-encoding.
  static func merge(video: URL, audio: URL, to out: URL) async throws {
    let videoAsset = AVURLAsset(url: video, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    let audioAsset = AVURLAsset(url: audio, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    guard let videoTrack = try await videoAsset.loadTracks(withMediaType: .video).first else { throw PakmanError("no video track in the download") }
    guard let audioTrack = try await audioAsset.loadTracks(withMediaType: .audio).first else { throw PakmanError("no audio track in the download") }

    try? FileManager.default.removeItem(at: out)
    let writer = try AVAssetWriter(outputURL: out, fileType: .mp4)
    writer.shouldOptimizeForNetworkUse = true
    let videoPump = try await Pump(asset: videoAsset, track: videoTrack, writer: writer)
    let audioPump = try await Pump(asset: audioAsset, track: audioTrack, writer: writer)

    guard writer.startWriting() else { throw writer.error ?? PakmanError("couldn't start the merge") }
    writer.startSession(atSourceTime: .zero)
    // Both must run together: the writer interleaves, and makes one wait for the other.
    async let v: Void = videoPump.run(writer)
    async let a: Void = audioPump.run(writer)
    do {
      _ = try await (v, a)
    } catch {
      writer.cancelWriting()
      throw error
    }
    await writer.finishWriting()
    guard writer.status == .completed else { throw writer.error ?? PakmanError("the merge didn't finish") }
  }

  private final class Pump: @unchecked Sendable {
    let reader: AVAssetReader
    let output: AVAssetReaderTrackOutput
    let input: AVAssetWriterInput
    let queue = DispatchQueue(label: "pakman.merge")

    init(asset: AVAsset, track: AVAssetTrack, writer: AVAssetWriter) async throws {
      let formats = try await track.load(.formatDescriptions)
      reader = try AVAssetReader(asset: asset)
      output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
      output.alwaysCopiesSampleData = false
      input = AVAssetWriterInput(mediaType: track.mediaType, outputSettings: nil, sourceFormatHint: formats.first)
      input.expectsMediaDataInRealTime = false
      if track.mediaType == .video { input.transform = try await track.load(.preferredTransform) }
      guard reader.canAdd(output), writer.canAdd(input) else { throw PakmanError("this video's format can't be merged") }
      reader.add(output)
      writer.add(input)
    }

    func run(_ writer: AVAssetWriter) async throws {
      guard reader.startReading() else { throw reader.error ?? PakmanError("couldn't read the download") }
      var finished = false
      try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
        input.requestMediaDataWhenReady(on: queue) { [self] in
          while !finished && input.isReadyForMoreMediaData {
            if let sample = output.copyNextSampleBuffer() {
              // Marker-only buffers carry no media; passing them on fails the writer.
              if CMSampleBufferGetNumSamples(sample) == 0 { continue }
              if input.append(sample) { continue }
              finished = true
              reader.cancelReading()
              input.markAsFinished()
              c.resume(throwing: writer.error ?? PakmanError("the merge failed"))
            } else {
              finished = true
              input.markAsFinished()
              if reader.status == .failed {
                c.resume(throwing: reader.error ?? PakmanError("the download couldn't be read"))
              } else {
                c.resume()
              }
            }
          }
        }
      }
    }
  }
}
