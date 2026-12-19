# YT Converter Android APK v2.1 — HIM Production

## Fixed & Upgraded in v2.1
1. **Trim is strictly optional:** Fixed the JSON `"null"` timestamp bug so full-length MP4/MP3 downloads are always the default unless you flip the Trim toggle ON. Also supports both `:` and `.` formats (`01:30` or `01.30`).
2. **True Background Execution:** Application-scoped conversion queue + Android 14 Foreground Service (`dataSync`) + `PARTIAL_WAKE_LOCK` + live status-bar progress & completion notifications.
3. **Automatic `yt-dlp` Nightly Updates:** Automatically updates `yt-dlp` via the Nightly channel (with Stable fallback) every 12h + one-tap manual Update in Settings.
4. **Smooth Real-Time Progress Bar:** Passes `--newline --progress` and parses live stream percentage/speed/ETA smoothly across both video + audio streams (no more 1% -> 98% freeze).
5. **Zero Folder Prompts:** Automatically saves directly into `Downloads/YTConverter`.
6. **Extra Hardening:** Non-blocking clipboard paste, safe WebView JS Unicode escaping, rotation/reopen queue sync, Clear Done button, and optional Battery Optimization toggle.
