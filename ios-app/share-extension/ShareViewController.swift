import UIKit
import UniformTypeIdentifiers

/// The "Pak-man" entry in the share sheet: pulls the link out of whatever was
/// shared and opens the app with it. Nothing is stored, so no App Group is needed.
@objc(ShareViewController)
final class ShareViewController: UIViewController {
  private var started = false

  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    guard !started else { return }
    started = true
    Task { @MainActor in
      if let link = await sharedLink() { openApp(link) }
      extensionContext?.completeRequest(returningItems: nil)
    }
  }

  private func sharedLink() async -> String? {
    let items = (extensionContext?.inputItems as? [NSExtensionItem]) ?? []
    let providers = items.flatMap { $0.attachments ?? [] }
    for type in [UTType.url.identifier, UTType.plainText.identifier] {
      for provider in providers where provider.hasItemConformingToTypeIdentifier(type) {
        guard let item = try? await provider.loadItem(forTypeIdentifier: type) else { continue }
        let text = (item as? URL)?.absoluteString ?? (item as? String)
          ?? (item as? Data).flatMap { String(data: $0, encoding: .utf8) } ?? ""
        if let range = text.range(of: "https?://\\S+", options: .regularExpression) { return String(text[range]) }
      }
    }
    return nil
  }

  private func openApp(_ link: String) {
    guard let encoded = link.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
          let url = URL(string: "pakman://share?url=\(encoded)") else { return }
    // Extensions have no direct call for this; the app object is up the responder chain.
    var responder: UIResponder? = self
    while let current = responder {
      if let app = current as? UIApplication {
        app.open(url, options: [:], completionHandler: nil)
        return
      }
      responder = current.next
    }
  }
}
