# Jdownloader

A dark-mode Android app that downloads TikTok videos **without watermarks**, plus Facebook and Instagram videos, straight to your phone's Downloads folder.

No account, no ads, no tracking. The app requests internet access and nothing else.

---

## Features

- **TikTok without watermarks** — resolves the original source file rather than the re-encoded watermarked copy, in HD where available
- **Facebook videos and reels** — extracts the direct HD stream from public video pages
- **Instagram videos and reels** — pulls the original MP4 from public posts; Instagram doesn't watermark files, so what you get is what was uploaded
- **Share-sheet integration** — tap Share inside TikTok, Facebook, or Instagram, pick Jdownloader, and the download starts on its own
- **Dark mode only** — the interface ignores the system light/dark setting entirely
- **Tactile 3D interface** — extruded title, beveled control panel, and raised keys that visibly depress when pressed
- **Saves to Downloads** — files land in your public Downloads folder as `Jdownloader_TikTok_<timestamp>.mp4`, with a normal system download notification

## Requirements

Android 8.0 (API 26) or newer.

## Install

Grab the APK from the [latest release](../../releases/latest) and open it on your phone.

Android will warn you that the app didn't come from the Play Store. That's expected for any sideloaded app — approve the "install from unknown sources" prompt for whichever app you're installing from, usually your browser or file manager.

If you're replacing an older build that was signed with a different key, uninstall it first. Android refuses to treat a signature change as an update.

### About antivirus warnings

Sideloaded APKs frequently get flagged by automated scanners, and this one is no exception — some engines label it as generic Android spyware. That classification is wrong, and you can verify it yourself rather than taking my word for it:

- The app declares exactly two permissions: `INTERNET`, and legacy external storage access capped at Android 9. You can confirm this with `aapt2 dump badging Jdownloader-release.apk`.
- There is no SMS, contacts, location, microphone, or telephony code anywhere in the binary. Searching the compiled dex files for `SmsManager`, `sendTextMessage`, `content://sms`, or `android.provider.Telephony` returns nothing.
- The entire source is in this repository. `MainActivity.kt` is around 250 lines and is the whole app.

The flags come from heuristics rather than analysis: a newly built file has no reputation history, and "fetch a remote URL, parse the response, download a file to storage" is structurally identical to how a malware dropper behaves — while also being an exact description of what any video downloader must do. Release builds here are signed with a real certificate rather than the shared Android debug key, which reduces but does not eliminate this.

Build it yourself from source if you'd rather not trust a binary.

## How it works

**TikTok** links are resolved through the public [tikwm](https://www.tikwm.com) API, which returns the original watermark-free source that TikTok's own CDN hosts. The app asks for the HD variant and falls back to standard quality.

**Facebook** pages are fetched directly and the video stream URL is pulled from the JSON embedded in the page markup, preferring `browser_native_hd_url` and falling back through several other fields. This requires sending a full set of browser navigation headers — `Accept`, `Sec-Fetch-*`, and friends — because Facebook returns HTTP 400 and omits the stream data otherwise.

**Instagram** post and reel pages carry the direct MP4 URL in inline JSON (`video_url`). Logged-out visitors often get a page without it, so the app falls back to the post's `/embed/captioned/` page, which still includes the stream for public posts. Share links (`/share/reel/…`) are followed through their redirect to the canonical post first.

All paths hand the resolved URL to Android's system `DownloadManager`, so downloads survive leaving the app and show up in your notification shade like any other download.

### Known limitations

- Facebook and Instagram videos that are private, friends-only, or restricted can't be fetched — the app isn't logged in and has no way to be.
- The TikTok path depends on a third-party resolver staying available.
- Facebook and Instagram periodically change their page markup, which can break stream extraction until the patterns are updated.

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
│   └── MainActivity.kt        # link resolution, extraction, download handling
├── res/
│   ├── drawable/              # 3D bevel, raised-key, and carved-well drawables
│   ├── layout/                # single-screen layout
│   ├── values/                # dark-only theme, colors, strings
│   └── mipmap-anydpi-v26/     # adaptive launcher icon
└── AndroidManifest.xml
```

## Legal

This tool is for downloading videos for personal use. Redistributing other people's content, or using downloaded material in ways their creators haven't agreed to, may violate TikTok's, Facebook's, or Instagram's terms of service as well as copyright law. What you do with it is your responsibility.

## License

MIT — see [LICENSE](LICENSE).
