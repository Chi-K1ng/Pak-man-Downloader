import Foundation
import WebKit

struct PakmanError: LocalizedError {
  let message: String
  init(_ message: String) { self.message = message }
  var errorDescription: String? { message }
}

/// The in-app sign-ins. Logging in happens on the sites' own pages in a web view;
/// the app never sees the password. Cookies stay in this app's private web view
/// store and are only ever sent back to the site that set them.
enum PakmanAccounts {
  static let sessionCookie = ["Facebook": "c_user", "Instagram": "sessionid", "Reddit": "reddit_session"]
  static let domains = ["Facebook": "facebook.com", "Instagram": "instagram.com", "Reddit": "reddit.com"]

  static func belongs(_ host: String, to domain: String) -> Bool {
    host == domain || host.hasSuffix("." + domain)
  }

  static func site(forHost host: String) -> String? {
    let h = host.lowercased()
    return domains.first { belongs(h, to: $0.value) }?.key
  }

  @MainActor
  private static func all() async -> [HTTPCookie] {
    await withCheckedContinuation { c in
      WKWebsiteDataStore.default().httpCookieStore.getAllCookies { c.resume(returning: $0) }
    }
  }

  static func cookies(_ site: String) async -> [HTTPCookie] {
    guard let domain = domains[site] else { return [] }
    let now = Date()
    return await all().filter { cookie in
      var d = cookie.domain.lowercased()
      if d.hasPrefix(".") { d.removeFirst() }
      return belongs(d, to: domain) && (cookie.expiresDate ?? .distantFuture) > now
    }
  }

  static func isSignedIn(_ site: String) async -> Bool {
    guard let name = sessionCookie[site] else { return false }
    return await cookies(site).contains { $0.name == name && !$0.value.isEmpty }
  }

  /// The Cookie header for a request, only if it goes to a signed-in site's own host.
  static func header(for url: URL) async -> String? {
    guard url.scheme == "https", let host = url.host?.lowercased(), let site = site(forHost: host) else { return nil }
    let cookies = await cookies(site)
    guard let session = sessionCookie[site], cookies.contains(where: { $0.name == session && !$0.value.isEmpty }) else { return nil }
    let sendable = cookies.filter { c in
      let d = c.domain.lowercased()
      let hostOk = d.hasPrefix(".") ? belongs(host, to: String(d.dropFirst())) : host == d
      let path = url.path.isEmpty ? "/" : url.path
      return hostOk && path.hasPrefix(c.path)
    }
    return sendable.isEmpty ? nil : sendable.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
  }

  @MainActor
  static func signOut(_ site: String) async {
    let store = WKWebsiteDataStore.default().httpCookieStore
    for cookie in await cookies(site) {
      await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
        store.delete(cookie) { c.resume() }
      }
    }
  }
}

/// One HTTP session for the whole app, so connections stay warm between the
/// resolve step and the download. Cookies are memory only: TikTok's play URLs
/// refuse to answer without the cookie from the page that issued them.
final class PakmanHttp: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
  static let shared = PakmanHttp()

  private(set) lazy var session: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.timeoutIntervalForRequest = 45
    config.timeoutIntervalForResource = 3600
    config.httpMaximumConnectionsPerHost = 6
    config.httpCookieAcceptPolicy = .always
    config.urlCache = nil
    config.requestCachePolicy = .reloadIgnoringLocalCacheData
    return URLSession(configuration: config, delegate: self, delegateQueue: nil)
  }()

  func request(_ string: String, method: String = "GET", headers: [String: String], body: String? = nil) async throws -> URLRequest {
    guard let url = URL(string: string), url.scheme == "https" || url.scheme == "http" else {
      throw PakmanError("not a web address")
    }
    var req = URLRequest(url: url)
    req.httpMethod = method
    for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
    if let body { req.httpBody = Data(body.utf8) }
    return await Self.withAccount(req)
  }

  /// Login hosts never use the shared cookie jar, only the web view's cookies.
  private static func withAccount(_ original: URLRequest) async -> URLRequest {
    var req = original
    req.setValue(nil, forHTTPHeaderField: "Cookie")
    guard let url = req.url, let host = url.host, PakmanAccounts.site(forHost: host) != nil else {
      req.httpShouldHandleCookies = true
      return req
    }
    req.httpShouldHandleCookies = false
    if let cookie = await PakmanAccounts.header(for: url) {
      req.setValue(cookie, forHTTPHeaderField: "Cookie")
    }
    return req
  }

  // A redirect can leave the signed-in site, so cookies are worked out afresh per hop.
  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    Task { completionHandler(await Self.withAccount(request)) }
  }

  func send(url: String, method: String, headers: [String: String], body: String?) async throws -> (status: Int, url: String, body: String) {
    let req = try await request(url, method: method, headers: headers, body: body)
    let (data, response) = try await session.data(for: req)
    guard let http = response as? HTTPURLResponse else { throw PakmanError("no answer from the site") }
    return (http.statusCode, http.url?.absoluteString ?? url, String(decoding: data, as: UTF8.self))
  }
}
