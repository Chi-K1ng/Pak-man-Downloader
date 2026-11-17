# Pak-man Downloader

An arcade-themed Android app that downloads videos from **TikTok (no watermarks), Facebook, Instagram, YouTube, Reddit and Snapchat** straight to your phone's Downloads folder, while a little chomper eats a row of dots to show the progress.

No ads, no tracking. Formerly **Jdownloader**.

---

## Features

- **TikTok without watermarks**: the clean source file, read from TikTok's own page, with the tikwm.com resolver as a fallback
- **Facebook videos and reels**: the direct HD stream from the video page
- **Instagram videos and reels**: the original MP4, which Instagram doesn't watermark
- **YouTube videos and Shorts**: up to 1080p, with the separate video and audio streams merged into one MP4 on the phone
- **Reddit videos**: Reddit-hosted (v.redd.it) video and audio merged into one MP4; crossposts and posts that link to another supported site are followed
- **Snapchat**: public Spotlight videos and public stories
- **Optional sign-in** for Facebook, Instagram and Reddit, to reach private, friends-only and 18+ videos your account can see
- **Fast downloads**: every file is fetched as several parallel byte ranges over one shared connection pool
- **Chomper progress bar**: the chomper runs along a neon maze lane and eats a dot for every bit of the download
- **Share-sheet integration**: tap Share in any of those apps, pick Pak-man, and the download starts on its own
- **Paste and Clear** buttons, and a progress notification with Cancel
- **Saves to Downloads** as `PakMan_<site>_<timestamp>.mp4`

## Requirements

Android 8.0 (API 26) or newer.

## Install

Grab the APK from the [latest release](../../releases/latest) and open it on your phone.

Android will warn you that the app didn't come from the Play Store. That's expected for any sideloaded app: approve the "install from unknown sources" prompt for whichever app you're installing from, usually your browser or file manager.

Pak-man has its own app ID (`com.chiking.pakman`), so it installs **alongside** the old Jdownloader rather than over it. Uninstall Jdownloader whenever you like.

### Signing in (optional)

Public videos never need an account. For private Facebook/Instagram videos and for Reddit (which requires a login for 18+ posts and increasingly blocks logged-out downloads), tap **Sign in** in the Accounts panel.

- You log in on the site's **own** page inside the app; Pak-man never sees your password.
- What's kept is the session cookie the site sets, in the app's private storage, and it is only ever sent back to that same site, never to the video CDNs and never anywhere else.
- **Sign out** deletes it.
- Reddit uses old.reddit.com's login form, because the new reddit.com login page renders blank inside an Android WebView. Same account either way.

### About antivirus warnings

Sideloaded APKs frequently get flagged by automated scanners, and you can verify this one yourself rather than taking my word for it:

- The app declares five permissions, all things a downloader visibly needs: `INTERNET`; legacy external storage access capped at Android 9; `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`, so a download survives you leaving the app; and `POST_NOTIFICATIONS`, for progress. Confirm with `aapt2 dump badging` on the APK.
- There is no SMS, contacts, location, microphone, or telephony code anywhere in the binary.
- The entire source is in this repository.

The flags come from heuristics: a newly built file has no reputation, and "fetch a remote URL, parse it, download a file" is structurally what a dropper does, while also being an exact description of any video downloader. Release builds are signed with a real certificate, not the shared Android debug key.

Build it yourself from source if you'd rather not trust a binary.

## How it works

Every link goes through a resolver that turns it into one or two direct file URLs, then a single foreground `DownloadService` fetches them.

**Downloading.** The service asks the server for the file size, then pulls it as 2 MB byte ranges with four requests in flight, each written straight into place in the file, over one shared OkHttp client so connections stay warm. A failed range is retried on its own. Servers that don't honour ranges get a single streamed download instead. When video and audio arrive separately (YouTube, Reddit), they're remuxed into one MP4 with `MediaMuxer`, a container-level copy, so nothing is re-encoded. The service publishes its progress as a `StateFlow`, which drives both the chomper and the notification.

**TikTok.** The video page embeds `__UNIVERSAL_DATA_FOR_REHYDRATION__` JSON listing every rendition's clean play address; the highest-bitrate one is used. Those URLs only answer with the cookies from the page load that issued them plus a TikTok `Referer`, which an in-memory cookie jar handles. If TikTok changes its page, the public [tikwm](https://www.tikwm.com) API is the fallback.

**Facebook.** The page's inline JSON carries the stream URLs (`progressive_urls` with an HD/SD quality tag on current pages; `browser_native_hd_url`, `playable_url` and friends on older ones). The request has to carry a full set of browser navigation headers (`Accept`, `Sec-Fetch-*`), or Facebook returns HTTP 400 without the stream data. Signed in, the same page includes videos only your account can see.

**Instagram.** Signed in, the shortcode is converted to a media ID (it's the ID in base 64) and Instagram's own media-info API returns the video versions. Signed out, the page's inline `video_url` is used, falling back to the post's `/embed/captioned/` page.

**YouTube.** Format discovery goes through InnerTube's `VISIONOS` client, the one that still returns plain, un-ciphered stream URLs (the web client needs YouTube's obfuscated player JS to decipher them; the iOS and Android clients answer with a bot check or URLs that stop serving after the first request). A visitor token is fetched first or the player API replies "Sign in to confirm you're not a bot". The best H.264 stream at or below 1080p and the best AAC audio are downloaded and merged. `googlevideo` ignores `Range:` headers, so on these URLs the byte range travels as a `&range=` query parameter instead.

**Reddit.** Share links (`/r/…/s/…`, `redd.it`, `v.redd.it`) are followed to the post, whose JSON gives the DASH video file; the audio track's file name is read from the DASH manifest because Reddit has renamed it over the years. Reddit asks API clients for a descriptive User-Agent, and logged-out API requests are often refused outright, which is what the sign-in is for.

**Snapchat.** Public Spotlight and story pages list the video file in their structured data (`contentUrl`) or Next.js page data (`mediaUrl`). Private snaps and chats aren't reachable and aren't meant to be.

### Known limitations

- Snapchat support covers public Spotlight videos and public stories only.
- Sites change their page markup and APIs regularly; Facebook, Instagram and YouTube are the most likely to need updates.
- YouTube caps at 1080p, and age-restricted or members-only YouTube videos won't resolve.
- Reddit mostly needs the sign-in.
- Downloads run one at a time; a second link shared mid-download waits its turn.

## Building from source

Requirements: JDK 17 or newer, Android SDK with platform 34 and build-tools 34.0.0, Gradle 8.9.

```bash
git clone https://github.com/Chi-K1ng/Pak-man-Downloader.git
cd Pak-man-Downloader
echo "sdk.dir=/path/to/your/android-sdk" > local.properties
gradle assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`.

For a release-signed build, create your own keystore and a `keystore.properties` file at the project root:

```properties
storeFile=your-keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then run `gradle assembleRelease`. Both files are gitignored and never part of this repository.

## Project layout

```
app/src/main/
├── java/com/chiking/jdownloader/
│   ├── MainActivity.kt      # screen, link routing, Paste/Clear, accounts panel
│   ├── Resolvers.kt         # per-site link → file URL resolvers
│   ├── YouTube.kt           # InnerTube lookup and stream selection
│   ├── DownloadService.kt   # parallel ranged downloads, MediaMuxer merge, progress
│   ├── ChomperView.kt       # the dot-eating progress bar (pure Canvas)
│   ├── Http.kt              # shared HTTP client, cookie handling, sign-in accounts
│   ├── LoginActivity.kt     # WebView sign-in on the sites' own login pages
│   └── Text.kt              # shared JSON unescaping
├── res/
│   ├── drawable/            # maze panels, raised keys, vector launcher icon
│   ├── layout/              # main screen
│   ├── values/              # arcade colors, theme, strings
│   └── mipmap-anydpi-v26/   # adaptive launcher icon
└── AndroidManifest.xml
```

(The Kotlin package is still `com.chiking.jdownloader`; only the installed app ID changed.)

## Legal

This tool is for downloading videos for personal use. Redistributing other people's content, or using it in ways its creators haven't agreed to, may violate the sites' terms of service and copyright law. What you do with it is your responsibility.

Pak-man Downloader is an independent fan project. Its chomper and arcade look are drawn from scratch and it is not affiliated with or endorsed by any game publisher.

## License

MIT — see [LICENSE](LICENSE).
