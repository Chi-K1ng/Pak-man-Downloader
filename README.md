# Jdownloader

A dark-mode Android app that downloads TikTok videos **without watermarks**, plus Facebook, Instagram, and YouTube videos, straight to your phone's Downloads folder.

No account, no ads, no tracking.

---

## Features

- **TikTok without watermarks** — resolves the original source file rather than the re-encoded watermarked copy, in HD where available
- **Facebook videos and reels** — extracts the direct HD stream from public video pages
- **Instagram videos and reels** — pulls the original MP4 from public posts; Instagram doesn't watermark files, so what you get is what was uploaded
- **YouTube videos and Shorts** — downloads up to 1080p and merges the separate video and audio streams into a single MP4 on the phone
- **Share-sheet integration** — tap Share inside TikTok, Facebook, Instagram, or YouTube, pick Jdownloader, and the download starts on its own
- **Dark mode only** — the interface ignores the system light/dark setting entirely
- **Tactile 3D interface** — extruded title, beveled control panel, and raised keys that visibly depress when pressed
- **Saves to Downloads** — files land in your public Downloads folder as `Jdownloader_<site>_<timestamp>.mp4`, with a progress notification

## Requirements

Android 8.0 (API 26) or newer.

## Install

Grab the APK from the [latest release](../../releases/latest) and open it on your phone.

Android will warn you that the app didn't come from the Play Store. That's expected for any sideloaded app — approve the "install from unknown sources" prompt for whichever app you're installing from, usually your browser or file manager.

If you're replacing an older build that was signed with a different key, uninstall it first. Android refuses to treat a signature change as an update.

### About antivirus warnings

Sideloaded APKs frequently get flagged by automated scanners, and this one is no exception — some engines label it as generic Android spyware. That classification is wrong, and you can verify it yourself rather than taking my word for it:

- The app declares five permissions, all of them things a downloader visibly needs: `INTERNET`; legacy external storage access capped at Android 9; `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`, so a YouTube download survives you leaving the app; and `POST_NOTIFICATIONS`, so it can show progress. You can confirm this with `aapt2 dump badging Jdownloader-release.apk`.
- There is no SMS, contacts, location, microphone, or telephony code anywhere in the binary. Searching the compiled dex files for `SmsManager`, `sendTextMessage`, `content://sms`, or `android.provider.Telephony` returns nothing.
- The entire source is in this repository — four Kotlin files, well under a thousand lines all told.

The flags come from heuristics rather than analysis: a newly built file has no reputation history, and "fetch a remote URL, parse the response, download a file to storage" is structurally identical to how a malware dropper behaves — while also being an exact description of what any video downloader must do. Release builds here are signed with a real certificate rather than the shared Android debug key, which reduces but does not eliminate this.

Build it yourself from source if you'd rather not trust a binary.

## How it works

**TikTok** links are resolved through the public [tikwm](https://www.tikwm.com) API, which returns the original watermark-free source that TikTok's own CDN hosts. The app asks for the HD variant and falls back to standard quality.

**Facebook** pages are fetched directly and the video stream URL is pulled from the JSON embedded in the page markup, preferring `browser_native_hd_url` and falling back through several other fields. This requires sending a full set of browser navigation headers — `Accept`, `Sec-Fetch-*`, and friends — because Facebook returns HTTP 400 and omits the stream data otherwise.

**Instagram** post and reel pages carry the direct MP4 URL in inline JSON (`video_url`). Logged-out visitors often get a page without it, so the app falls back to the post's `/embed/captioned/` page, which still includes the stream for public posts. Share links (`/share/reel/…`) are followed through their redirect to the canonical post first.

**YouTube** works differently from the other three, because YouTube no longer publishes progressive formats — video and audio are only available as separate adaptive streams, so there is no single URL to download. Format discovery goes through InnerTube's `VISIONOS` client, which is the one that still returns plain, un-ciphered stream URLs: the web client hides them behind a signature that can only be undone by running YouTube's obfuscated player JS, and the iOS and Android clients answer with either a bot check or URLs that stop serving bytes after the first request. A visitor token is fetched first, or the player API replies "Sign in to confirm you're not a bot".

The app then downloads the best H.264 stream at or below 1080p alongside the best AAC audio and remuxes them into one MP4 with `MediaMuxer` — a container-level copy, so nothing is re-encoded and no quality is lost. Two details make this awkward enough to need its own download path: `googlevideo` answers a plain GET with HTTP 403 and ignores `Range:` headers on these URLs, so the byte range has to travel as a query parameter and the transfer is driven a megabyte at a time; and the merge has to happen locally. That work runs in a foreground service with a progress notification so it survives leaving the app.

TikTok, Facebook, and Instagram hand the resolved URL to Android's system `DownloadManager`, so those downloads behave like any other system download.

### Known limitations

- Facebook and Instagram videos that are private, friends-only, or restricted can't be fetched — the app isn't logged in and has no way to be.
- The TikTok path depends on a third-party resolver staying available.
- Facebook and Instagram periodically change their page markup, which can break stream extraction until the patterns are updated.
- YouTube caps at 1080p, and age-restricted or members-only videos won't resolve without an account. YouTube changes its client behaviour fairly often, so this is the path most likely to need maintenance.

## Building from source

Requirements: JDK 17, Android SDK with platform 34 and build-tools 34.0.0, Gradle 8.9.

```bash
git clone https://github.com/Chi-K1ng/Jdownloader.git
cd Jdownloader
echo "sdk.dir=/path/to/your/android-sdk" > local.properties
gradle assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`.

To produce a release-signed build, create your own keystore and a `keystore.properties` file at the project root:

```properties
storeFile=your-keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then run `gradle assembleRelease`. Both files are gitignored and are never part of this repository — you'll need to generate your own.

## Project layout

```
app/src/main/
├── java/com/chiking/jdownloader/
│   ├── MainActivity.kt              # UI, link routing, TikTok/Facebook/Instagram extraction
│   ├── YouTube.kt                   # InnerTube lookup and stream selection
│   ├── YouTubeDownloadService.kt    # chunked download + MediaMuxer merge
│   └── Text.kt                      # shared JSON unescaping
├── res/
│   ├── drawable/              # 3D bevel, raised-key, and carved-well drawables
│   ├── layout/                # single-screen layout
│   ├── values/                # dark-only theme, colors, strings
│   └── mipmap-anydpi-v26/     # adaptive launcher icon
└── AndroidManifest.xml
```

## Legal

This tool is for downloading videos for personal use. Redistributing other people's content, or using downloaded material in ways their creators haven't agreed to, may violate TikTok's, Facebook's, Instagram's, or YouTube's terms of service as well as copyright law. What you do with it is your responsibility.

## License

MIT — see [LICENSE](LICENSE).
