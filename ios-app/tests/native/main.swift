// Exercises the real downloader and merger on macOS against tests/native/server.mjs.
import AVFoundation
import CryptoKit
import Foundation

func check(_ ok: Bool, _ what: String) {
  print(ok ? "PASS" : "FAIL", what)
  if !ok { exit(1) }
}
func sha(_ url: URL) throws -> String {
  SHA256.hash(data: try Data(contentsOf: url)).map { String(format: "%02x", $0) }.joined()
}

let work = URL(fileURLWithPath: CommandLine.arguments[1])
let base = "http://127.0.0.1:8787"
let temp = work.appendingPathComponent("out")
try FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)

func get(_ path: String, query: Bool = false, bytes: Int64 = 0) async throws -> URL {
  let s = PakmanStream(url: base + path, bytes: bytes, queryRange: query, headers: ["User-Agent": "test"])
  let d = PakmanDownloader { _ in }
  let dest = temp.appendingPathComponent(UUID().uuidString + ".mp4")
  try await d.fetch(s, size: try await d.size(of: s), to: dest)
  return dest
}

let source = work.appendingPathComponent("big.bin")
let want = try sha(source)
let length = (try FileManager.default.attributesOfItem(atPath: source.path)[.size] as! NSNumber).int64Value
check(try sha(await get("/range/big.bin")) == want, "header ranges")
check(try sha(await get("/flaky/big.bin")) == want, "header ranges, failing chunks retried")
check(try sha(await get("/query/big.bin?x=1", query: true, bytes: length)) == want, "query ranges")
check(try sha(await get("/query/big.bin?x=1", query: true)) == want, "query ranges, unknown length")
check(try sha(await get("/plain/big.bin")) == want, "server without ranges")
do {
  _ = try await get("/missing")
  check(false, "missing file is an error")
} catch {
  check(error.localizedDescription.contains("404"), "missing file is an error: \(error.localizedDescription)")
}

for kind in ["frag", "sidx", "plain"] {
  let out = temp.appendingPathComponent("merged-\(kind).mp4")
  try await PakmanMerge.merge(video: work.appendingPathComponent("v-\(kind).mp4"),
                              audio: work.appendingPathComponent("a-\(kind).mp4"), to: out)
  let asset = AVURLAsset(url: out)
  let v = try await asset.loadTracks(withMediaType: .video).count
  let a = try await asset.loadTracks(withMediaType: .audio).count
  let seconds = try await asset.load(.duration).seconds
  check(v == 1 && a == 1 && abs(seconds - 20) < 0.3, "merge \(kind): \(v) video, \(a) audio, \(seconds)s")
}
do {
  try await PakmanMerge.merge(video: source, audio: source, to: temp.appendingPathComponent("bad.mp4"))
  check(false, "garbage is an error")
} catch {
  check(true, "garbage is an error: \(error.localizedDescription)")
}
