# YT Converter Android APK — HIM Production

Native Android app powered by `youtubedl-android` (bundled Python + `yt-dlp` + `ffmpeg`), Kotlin, and a touch-optimized WebView UI with the **HIM production** startup fade-in animation & intro sound.

## Features
- **100% On-Device:** Runs `yt-dlp` + `ffmpeg` locally on Android (no server, no ads).
- **MP4 (144p–8K 60fps) + MP3 (64–320 kbps)** with embedded cover art, clip trimming, and playlist batch queue.
- **Share from YouTube App:** Tap **Share → YT Converter** directly in YouTube to auto-fetch formats.
- **Saves to `Downloads/YTConverter`:** Uses Android MediaStore so saved MP4/MP3 files appear immediately in Gallery, Files, and Music apps.
- **In-App `yt-dlp` Updater:** Tap **Settings → Update** anytime without rebuilding the APK.

## Build via GitHub Actions (No Android Studio Needed)
1. Upload the `android/` folder to your GitHub repository.
2. Add `.github/workflows/build-android.yml` via **Add file → Create new file**.
3. Create a Release tag like `v2.1.0` — GitHub compiles and attaches **`YTConverter-Android-arm64.apk`** (recommended for modern phones) and **`YTConverter-Android-armv7.apk`** automatically!

## Build Locally in Android Studio
Open the `android/` folder in Android Studio (JDK 17) and click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
