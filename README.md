<p align="center">
  <img src="assets/logo.png" alt="YT Converter Logo" width="110" />
</p>

<h1 align="center">YT Converter — HIM Production</h1>

<p align="center">
  A local, ad-free Windows desktop app for converting YouTube videos and playlists to <strong>MP4 (144p–8K)</strong> and <strong>MP3 (64–320 kbps)</strong>, powered by <code>pywebview</code>, <code>FastAPI</code>, <code>yt-dlp</code>, and <code>ffmpeg</code>.
</p>

---

## Features

- **One-Click Windows Installer (`YTConverter-Setup.exe`):** Installs cleanly into **Start Menu → All Apps**, Desktop, and **Windows Settings → Apps** with a standard Windows uninstall wizard—no Python required on end-user PCs.
- **HIM Production Intro:** Smooth fade-in title splash (`assets/him_splash.png`) synced with a custom studio chime (`assets/intro_sound.wav`), toggleable in Settings.
- **MP4 in All Resolutions:** Dynamically lists every available resolution (144p, 240p, 360p, 480p, 720p, 1080p, 1440p 2K, 2160p 4K, 4320p 8K, including 60fps streams) and merges adaptive audio automatically, with an optional **Force H.264/AAC** mode.
- **MP3 Audio Extraction:** 64, 128, 192, 256, and 320 kbps with embedded thumbnail cover art and ID3 metadata tags.
- **Batch Queue & Clip Trimming:** Queue playlists (up to 50 videos), cancel active jobs mid-flight, trim start/end timestamps, and manage saved history.

## Install from GitHub Releases (No Python Needed)

1. Open the **Releases** page of this repository.
2. Download **`YTConverter-Setup.exe`** (recommended installer) or **`YTConverter-Windows-Portable.zip`**.
3. Run **`YTConverter-Setup.exe`** — it installs **YT Converter** into your Start Menu (**All Apps**) and Desktop with `ffmpeg` already bundled.

## Build & Install Locally from Source (Windows 10 / 11)

1. Install **Python 3.10+** (check **"Add Python to PATH"**).
2. Clone or download this repository.
3. Double-click **`install_app.bat`** to compile and install locally (includes `UninstallYTConverter.exe`).

To preview without compiling an EXE, double-click **`run_dev.bat`**.

## Automated Windows Releases (GitHub Actions)

`.github/workflows/build-windows.yml` runs on every push to `main`, manual dispatch, and version tags (`v*`):

- Compiles **`YTConverter.exe`** and **`UninstallYTConverter.exe`** with static `ffmpeg.exe` + `ffprobe.exe` bundled.
- Compiles **`installer.iss`** with **Inno Setup 6** into **`YTConverter-Setup.exe`**.
- Uploads both `YTConverter-Setup.exe` and `YTConverter-Windows-Portable.zip` as build artifacts, and attaches both to a GitHub Release on any `v*` tag:

```bash
git tag v2.0.0
git push origin v2.0.0
```

## License

MIT © HIM Production
