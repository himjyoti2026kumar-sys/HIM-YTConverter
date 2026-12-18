import asyncio
import json
import logging
from logging.handlers import RotatingFileHandler
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from typing import Literal, Optional
from urllib.parse import parse_qs, urlparse

import yt_dlp
from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, HTMLResponse, StreamingResponse
from pydantic import BaseModel
from yt_dlp.utils import DownloadCancelled, download_range_func


APP_VERSION = "2.0.0"


def get_resource_dir() -> Path:
    """Directory for bundled read-only assets (works in dev, onedir, and onefile)."""
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)
    return Path(__file__).resolve().parent


def get_app_dir() -> Path:
    """Directory where the executable or script lives."""
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


RESOURCE_DIR = get_resource_dir()
APP_DIR = get_app_dir()
CONFIG_DIR = Path.home() / ".him_yt_converter"
CONFIG_DIR.mkdir(parents=True, exist_ok=True)
TMP_ROOT = CONFIG_DIR / "tmp"
CONFIG_FILE = CONFIG_DIR / "config.json"
HISTORY_FILE = CONFIG_DIR / "history.json"
LOG_FILE = CONFIG_DIR / "app.log"
DEFAULT_OUTPUT_DIR = Path.home() / "Downloads" / "YTConverter"

# Rotating file logger so crashes or yt-dlp errors are always diagnosable
logger = logging.getLogger("him_yt_converter")
logger.setLevel(logging.INFO)
if not logger.handlers:
    try:
        fh = RotatingFileHandler(LOG_FILE, maxBytes=1_500_000, backupCount=2, encoding="utf-8")
        fh.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s"))
        logger.addHandler(fh)
    except Exception:
        pass

ALLOWED_HOSTS = {
    "youtube.com",
    "www.youtube.com",
    "m.youtube.com",
    "youtu.be",
    "www.youtu.be",
    "music.youtube.com",
    "youtube-nocookie.com",
    "www.youtube-nocookie.com",
}

ALLOWED_ASSETS = {
    "him_splash.png": "image/png",
    "logo.png": "image/png",
    "app_icon.ico": "image/x-icon",
    "intro_sound.wav": "audio/wav",
}

VALID_BITRATES = {64, 128, 192, 256, 320}
ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
WINDOWS_RESERVED = {
    "CON", "PRN", "AUX", "NUL",
    *{f"COM{i}" for i in range(1, 10)},
    *{f"LPT{i}" for i in range(1, 10)},
}

DEFAULT_CONFIG = {
    "output_dir": str(DEFAULT_OUTPUT_DIR),
    "intro_animation": True,
    "intro_sound": True,
    "default_mode": "mp4",
    "default_bitrate": 320,
}

app = FastAPI(title="YT Converter — HIM Production", version=APP_VERSION)

STATE_LOCK = threading.Lock()
JOBS: dict[str, dict] = {}
CANCEL_EVENTS: dict[str, threading.Event] = {}
ACTIVE_PROCS: dict[str, subprocess.Popen] = {}
JOB_QUEUE: "queue.Queue[tuple[str, ConvertRequest, Optional[float], Optional[float]]]" = queue.Queue()
WORKER_STARTED = False


def strip_ansi(text: Optional[str]) -> str:
    if not text:
        return ""
    return ANSI_RE.sub("", str(text)).strip()


def sanitize_filename(name: str, max_len: int = 120) -> str:
    """Produce a guaranteed Windows-safe filename stem."""
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name or "download")
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" .")
    if not cleaned:
        cleaned = "download"
    if cleaned.upper() in WINDOWS_RESERVED:
        cleaned = f"_{cleaned}"
    return cleaned[:max_len].rstrip(" .") or "download"


def cleanup_stale_temp() -> None:
    try:
        if TMP_ROOT.exists():
            shutil.rmtree(TMP_ROOT, ignore_errors=True)
        TMP_ROOT.mkdir(parents=True, exist_ok=True)
    except Exception as exc:
        logger.warning("Could not clean stale temp dir: %s", exc)


def load_config() -> dict:
    cfg = dict(DEFAULT_CONFIG)
    if CONFIG_FILE.exists():
        try:
            data = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                cfg.update(data)
        except Exception as exc:
            logger.warning("Failed to parse config.json, using defaults: %s", exc)
    return cfg


def save_config(cfg: dict) -> None:
    merged = dict(DEFAULT_CONFIG)
    merged.update(cfg)
    tmp = CONFIG_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(merged, indent=2), encoding="utf-8")
    os.replace(tmp, CONFIG_FILE)


def get_output_dir() -> Path:
    raw = load_config().get("output_dir") or str(DEFAULT_OUTPUT_DIR)
    out = Path(raw).expanduser()
    try:
        out.mkdir(parents=True, exist_ok=True)
        return out
    except Exception:
        DEFAULT_OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
        return DEFAULT_OUTPUT_DIR


def load_history() -> list[dict]:
    if not HISTORY_FILE.exists():
        return []
    try:
        items = json.loads(HISTORY_FILE.read_text(encoding="utf-8"))
        if not isinstance(items, list):
            return []
        valid = [it for it in items if isinstance(it, dict) and Path(it.get("filepath", "")).is_file()]
        if len(valid) != len(items):
            save_history(valid)
        return valid
    except Exception:
        return []


def save_history(items: list[dict]) -> None:
    try:
        trimmed = items[:60]
        tmp = HISTORY_FILE.with_suffix(".tmp")
        tmp.write_text(json.dumps(trimmed, indent=2), encoding="utf-8")
        os.replace(tmp, HISTORY_FILE)
    except Exception as exc:
        logger.warning("Failed to save history: %s", exc)


def record_history_entry(job: dict) -> None:
    items = load_history()
    entry = {
        "job_id": job["job_id"],
        "mode": job["mode"],
        "title": job.get("title") or job["filename"],
        "filename": job["filename"],
        "filepath": job["filepath"],
        "filesize": job["filesize"],
        "finished_at": job.get("finished_at", time.time()),
    }
    items = [it for it in items if it.get("job_id") != entry["job_id"]]
    items.insert(0, entry)
    save_history(items)


def find_binary(name: str) -> Optional[Path]:
    """Locate ffmpeg/ffprobe in bundled PyInstaller dir, app dir, bin/, or PATH."""
    exe_name = f"{name}.exe" if os.name == "nt" else name
    candidates = [
        RESOURCE_DIR / exe_name,
        RESOURCE_DIR / "bin" / exe_name,
        APP_DIR / exe_name,
        APP_DIR / "bin" / exe_name,
        APP_DIR / "_internal" / exe_name,
    ]
    for path in candidates:
        if path.is_file():
            return path
    found = shutil.which(name)
    return Path(found) if found else None


def find_uninstaller() -> Optional[Path]:
    candidates = [
        APP_DIR / "unins000.exe",
        APP_DIR / "UninstallYTConverter.exe",
        APP_DIR.parent / "unins000.exe",
        APP_DIR.parent / "UninstallYTConverter.exe",
    ]
    for c in candidates:
        if c.is_file():
            return c
    return None


def get_subprocess_kwargs() -> dict:
    if os.name == "nt":
        return {"creationflags": getattr(subprocess, "CREATE_NO_WINDOW", 0)}
    return {}


def play_intro_wav_async() -> bool:
    """Play bundled startup chime via Windows native winsound (immune to WebView autoplay blocks)."""
    cfg = load_config()
    if not cfg.get("intro_sound", True):
        return False
    wav = RESOURCE_DIR / "assets" / "intro_sound.wav"
    if not wav.is_file():
        return False
    if os.name == "nt":
        try:
            import winsound
            winsound.PlaySound(str(wav), winsound.SND_FILENAME | winsound.SND_ASYNC)
            return True
        except Exception as exc:
            logger.warning("winsound playback failed: %s", exc)
    return False


class InspectRequest(BaseModel):
    url: str


class ConvertRequest(BaseModel):
    url: str
    mode: Literal["mp4", "mp3"]
    format_id: Optional[str] = "best"
    has_audio: bool = False
    bitrate: int = 320
    embed_thumbnail: bool = True
    force_h264: bool = False
    start_time: Optional[str] = None
    end_time: Optional[str] = None
    title: Optional[str] = None


class SettingsUpdateRequest(BaseModel):
    output_dir: Optional[str] = None
    intro_animation: Optional[bool] = None
    intro_sound: Optional[bool] = None
    default_mode: Optional[Literal["mp4", "mp3"]] = None
    default_bitrate: Optional[int] = None


def is_youtube_url(url: str) -> bool:
    try:
        parsed = urlparse(url.strip())
        return parsed.scheme in {"http", "https"} and (parsed.hostname or "").lower() in ALLOWED_HOSTS
    except Exception:
        return False


def is_playlist_url(url: str) -> bool:
    try:
        parsed = urlparse(url.strip())
        qs = parse_qs(parsed.query)
        return "/playlist" in parsed.path.lower() or ("list" in qs and "v" not in qs)
    except Exception:
        return False


def parse_timestamp(ts: Optional[str]) -> Optional[float]:
    if not ts or not ts.strip():
        return None
    raw = ts.strip()
    if re.fullmatch(r"\d+(\.\d+)?", raw):
        val = float(raw)
        if val < 0:
            raise ValueError("Timestamp cannot be negative.")
        return val
    parts = raw.split(":")
    if len(parts) not in {2, 3}:
        raise ValueError("Use MM:SS or HH:MM:SS format.")
    try:
        nums = [float(p) for p in parts]
    except ValueError as exc:
        raise ValueError("Use numeric MM:SS or HH:MM:SS format.") from exc
    if any(n < 0 for n in nums):
        raise ValueError("Timestamp cannot be negative.")
    if len(nums) == 2:
        return nums[0] * 60 + nums[1]
    return nums[0] * 3600 + nums[1] * 60 + nums[2]


def format_duration(seconds: Optional[int]) -> str:
    if not seconds:
        return "0:00"
    h, rem = divmod(int(seconds), 3600)
    m, s = divmod(rem, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def resolution_label(height: int, fps: int) -> str:
    tags = {4320: "8K", 2160: "4K", 1440: "2K", 1080: "FHD", 720: "HD"}
    base = f"{height}p"
    if height in tags:
        base += f" ({tags[height]})"
    if fps >= 50:
        base += f" {fps}fps"
    return base


def codec_rank(vcodec: str, ext: str) -> int:
    vc = (vcodec or "").lower()
    if vc.startswith("avc1") and ext == "mp4":
        return 4
    if vc.startswith("avc1"):
        return 3
    if vc.startswith("av01"):
        return 2
    if vc.startswith("vp9") or vc.startswith("vp09"):
        return 1
    return 0


def short_codec(vcodec: str) -> str:
    vc = (vcodec or "").lower()
    if vc.startswith("avc1"):
        return "H.264"
    if vc.startswith("av01"):
        return "AV1"
    if vc.startswith("vp9") or vc.startswith("vp09"):
        return "VP9"
    return vc.split(".")[0].upper() or "VIDEO"


def unique_destination(directory: Path, stem: str, suffix: str) -> Path:
    safe_stem = sanitize_filename(stem)
    dest = directory / f"{safe_stem}{suffix}"
    if not dest.exists():
        return dest
    counter = 2
    while True:
        candidate = directory / f"{safe_stem} ({counter}){suffix}"
        if not candidate.exists():
            return candidate
        counter += 1


def inspect_video_sync(url: str) -> dict:
    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "skip_download": True,
        "socket_timeout": 20,
    }
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(url, download=False)

    formats = info.get("formats") or []

    audio_formats = [
        f for f in formats
        if f.get("vcodec") == "none" and f.get("acodec") not in (None, "none")
    ]
    audio_formats.sort(
        key=lambda f: (1 if f.get("ext") == "m4a" else 0, f.get("abr") or 0),
        reverse=True,
    )
    best_audio_size = 0
    if audio_formats:
        best_audio_size = audio_formats[0].get("filesize") or audio_formats[0].get("filesize_approx") or 0

    buckets: dict[tuple[int, int], list[dict]] = {}
    for f in formats:
        height = f.get("height")
        vcodec = f.get("vcodec")
        if not height or not vcodec or vcodec == "none":
            continue
        raw_fps = int(round(f.get("fps") or 30))
        fps_tier = raw_fps if raw_fps >= 50 else 30
        buckets.setdefault((int(height), fps_tier), []).append(f)

    resolutions = []
    for (height, fps_tier), candidates in sorted(buckets.items(), key=lambda x: (x[0][0], x[0][1]), reverse=True):
        candidates.sort(
            key=lambda f: (codec_rank(f.get("vcodec", ""), f.get("ext", "")), f.get("tbr") or 0),
            reverse=True,
        )
        best = candidates[0]
        has_audio = best.get("acodec") not in (None, "none")
        v_size = best.get("filesize") or best.get("filesize_approx") or 0
        est_size = v_size + (0 if has_audio or not v_size else best_audio_size)

        resolutions.append({
            "format_id": best["format_id"],
            "height": height,
            "fps": fps_tier,
            "label": resolution_label(height, fps_tier),
            "codec": short_codec(best.get("vcodec", "")),
            "has_audio": has_audio,
            "est_size_bytes": int(est_size) if est_size else None,
        })

    return {
        "type": "video",
        "id": info.get("id"),
        "url": info.get("webpage_url") or url,
        "title": info.get("title") or "Untitled Video",
        "channel": info.get("uploader") or info.get("channel") or "Unknown Channel",
        "duration": info.get("duration"),
        "duration_str": format_duration(info.get("duration")),
        "view_count": info.get("view_count"),
        "thumbnail": info.get("thumbnail"),
        "resolutions": resolutions,
        "mp3_bitrates": [320, 256, 192, 128, 64],
    }


def inspect_playlist_sync(url: str) -> dict:
    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "extract_flat": "in_playlist",
        "skip_download": True,
        "playlistend": 50,
        "socket_timeout": 20,
    }
    with yt_dlp.YoutubeDL(ydl_opts) as ydl:
        info = ydl.extract_info(url, download=False)

    entries = []
    for item in (info.get("entries") or []):
        if not item:
            continue
        vid = item.get("id")
        vurl = item.get("url") or (f"https://www.youtube.com/watch?v={vid}" if vid else None)
        if vurl and not vurl.startswith("http"):
            vurl = f"https://www.youtube.com/watch?v={vurl}"
        if not vurl:
            continue
        entries.append({
            "id": vid,
            "url": vurl,
            "title": item.get("title") or "Untitled Video",
            "duration_str": format_duration(item.get("duration")),
        })

    return {
        "type": "playlist",
        "title": info.get("title") or "YouTube Playlist",
        "channel": info.get("uploader") or info.get("channel") or "Playlist",
        "count": len(entries),
        "entries": entries,
    }


def update_job(job_id: str, **fields) -> None:
    with STATE_LOCK:
        job = JOBS.get(job_id)
        if job is not None:
            job.update(fields)


def transcode_to_h264_if_needed(job_id: str, filepath: Path, cancel_ev: threading.Event) -> Path:
    ffmpeg_bin = find_binary("ffmpeg")
    ffprobe_bin = find_binary("ffprobe")
    if not ffmpeg_bin:
        raise RuntimeError("ffmpeg binary not found.")

    if ffprobe_bin:
        probe = subprocess.run(
            [
                str(ffprobe_bin), "-v", "error",
                "-show_entries", "stream=codec_type,codec_name",
                "-of", "json", str(filepath),
            ],
            capture_output=True,
            text=True,
            **get_subprocess_kwargs(),
        )
        if probe.returncode == 0:
            streams = json.loads(probe.stdout).get("streams", [])
            v_codecs = {s["codec_name"] for s in streams if s.get("codec_type") == "video"}
            a_codecs = {s["codec_name"] for s in streams if s.get("codec_type") == "audio"}
            if v_codecs == {"h264"} and (not a_codecs or a_codecs == {"aac"}):
                return filepath

    update_job(job_id, status="converting", stage="Re-encoding to H.264/AAC...", percent=95.0)
    converted = filepath.with_name(f"{filepath.stem}_h264.mp4")
    cmd = [
        str(ffmpeg_bin), "-y", "-i", str(filepath),
        "-c:v", "libx264", "-preset", "fast", "-crf", "20",
        "-c:a", "aac", "-b:a", "192k",
        "-movflags", "+faststart",
        str(converted),
    ]
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
        **get_subprocess_kwargs(),
    )
    with STATE_LOCK:
        ACTIVE_PROCS[job_id] = proc
    try:
        while proc.poll() is None:
            if cancel_ev.is_set():
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                raise DownloadCancelled("Cancelled by user.")
            time.sleep(0.2)
        stderr_out = proc.stderr.read() if proc.stderr else ""
        if proc.returncode != 0:
            raise RuntimeError(f"H.264 transcode failed: {stderr_out[-260:]}")
    finally:
        with STATE_LOCK:
            ACTIVE_PROCS.pop(job_id, None)

    filepath.unlink(missing_ok=True)
    converted.rename(filepath)
    return filepath


def execute_conversion(job_id: str, req: ConvertRequest, start_sec: Optional[float], end_sec: Optional[float]) -> None:
    cancel_ev = CANCEL_EVENTS.get(job_id) or threading.Event()
    if cancel_ev.is_set():
        update_job(job_id, status="cancelled", stage="Cancelled", percent=0.0)
        return

    output_dir = get_output_dir()
    temp_dir = TMP_ROOT / job_id
    temp_dir.mkdir(parents=True, exist_ok=True)
    ffmpeg_bin = find_binary("ffmpeg")

    def progress_hook(d: dict) -> None:
        if cancel_ev.is_set():
            raise DownloadCancelled("Cancelled by user.")
        status = d.get("status")
        if status == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            downloaded = d.get("downloaded_bytes") or 0
            pct = (downloaded / total * 100.0) if total else 0.0
            update_job(
                job_id,
                status="downloading",
                stage="Downloading streams...",
                percent=round(min(pct, 99.0), 1),
                speed=strip_ansi(d.get("_speed_str")),
                eta=strip_ansi(d.get("_eta_str")),
            )
        elif status == "finished":
            update_job(job_id, status="converting", stage="Merging / finalizing...", percent=99.0, speed="", eta="")

    def postprocessor_hook(d: dict) -> None:
        if cancel_ev.is_set():
            raise DownloadCancelled("Cancelled by user.")
        if d.get("status") == "started":
            pp = d.get("postprocessor", "Post-processing")
            update_job(job_id, status="converting", stage=f"Processing ({pp})...")

    def build_opts(embed_thumb: bool) -> dict:
        opts: dict = {
            "outtmpl": str(temp_dir / "%(title).110B.%(ext)s"),
            "windowsfilenames": True,
            "noplaylist": True,
            "quiet": True,
            "no_warnings": True,
            "retries": 3,
            "fragment_retries": 3,
            "socket_timeout": 25,
            "progress_hooks": [progress_hook],
            "postprocessor_hooks": [postprocessor_hook],
        }
        if ffmpeg_bin:
            opts["ffmpeg_location"] = str(ffmpeg_bin.parent)

        if start_sec is not None or end_sec is not None:
            s = start_sec if start_sec is not None else 0.0
            e = end_sec if end_sec is not None else float("inf")
            opts["download_ranges"] = download_range_func(None, [(s, e)])
            opts["force_keyframes_at_cuts"] = True

        if req.mode == "mp4":
            if req.format_id and req.format_id != "best":
                if req.has_audio:
                    opts["format"] = req.format_id
                else:
                    opts["format"] = f"{req.format_id}+bestaudio[ext=m4a]/{req.format_id}+bestaudio"
            else:
                opts["format"] = "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
            opts["merge_output_format"] = "mp4"
        else:
            opts["format"] = "bestaudio/best"
            postprocessors = [
                {
                    "key": "FFmpegExtractAudio",
                    "preferredcodec": "mp3",
                    "preferredquality": str(req.bitrate),
                },
                {"key": "FFmpegMetadata", "add_metadata": True},
            ]
            if embed_thumb:
                opts["writethumbnail"] = True
                postprocessors.append({"key": "EmbedThumbnail"})
            opts["postprocessors"] = postprocessors
        return opts

    try:
        try:
            with yt_dlp.YoutubeDL(build_opts(req.embed_thumbnail)) as ydl:
                info = ydl.extract_info(req.url, download=True)
                title = info.get("title") or req.title or "download"
                update_job(job_id, title=title)
        except DownloadCancelled:
            raise
        except Exception as first_err:
            # Graceful retry if MP3 thumbnail embedding fails on unusual thumbnails
            if req.mode == "mp3" and req.embed_thumbnail and not cancel_ev.is_set():
                logger.warning("MP3 embed thumbnail failed (%s); retrying without cover art.", first_err)
                for leftover in temp_dir.iterdir():
                    if leftover.is_file():
                        leftover.unlink(missing_ok=True)
                with yt_dlp.YoutubeDL(build_opts(False)) as ydl:
                    info = ydl.extract_info(req.url, download=True)
                    title = info.get("title") or req.title or "download"
                    update_job(job_id, title=title)
            else:
                raise

        if cancel_ev.is_set():
            raise DownloadCancelled("Cancelled by user.")

        target_ext = f".{req.mode}"
        output_files = [p for p in temp_dir.iterdir() if p.is_file() and p.suffix.lower() == target_ext]
        if not output_files:
            raise RuntimeError(f"Expected {target_ext.upper()} output file was not produced.")

        temp_path = output_files[0]
        if req.mode == "mp4" and req.force_h264:
            temp_path = transcode_to_h264_if_needed(job_id, temp_path, cancel_ev)

        final_path = unique_destination(output_dir, temp_path.stem, target_ext)
        shutil.move(str(temp_path), str(final_path))
        shutil.rmtree(temp_dir, ignore_errors=True)

        finished_ts = time.time()
        update_job(
            job_id,
            filepath=str(final_path),
            filename=final_path.name,
            filesize=final_path.stat().st_size,
            percent=100.0,
            stage=f"Saved to {final_path.parent}",
            status="done",
            speed="",
            eta="",
            finished_at=finished_ts,
        )
        with STATE_LOCK:
            snapshot = dict(JOBS[job_id])
        record_history_entry(snapshot)
        logger.info("Completed [%s] -> %s", req.mode.upper(), final_path)
    except DownloadCancelled:
        update_job(job_id, status="cancelled", stage="Cancelled by user", speed="", eta="")
        shutil.rmtree(temp_dir, ignore_errors=True)
        logger.info("Cancelled job %s", job_id)
    except Exception as exc:
        err_msg = strip_ansi(str(exc))
        update_job(job_id, status="error", error=err_msg, stage="Failed", speed="", eta="")
        shutil.rmtree(temp_dir, ignore_errors=True)
        logger.error("Job %s failed: %s", job_id, err_msg)


def worker_loop() -> None:
    while True:
        job_id, req, start_sec, end_sec = JOB_QUEUE.get()
        try:
            execute_conversion(job_id, req, start_sec, end_sec)
        except Exception as exc:
            logger.exception("Unhandled worker error for %s: %s", job_id, exc)
        finally:
            JOB_QUEUE.task_done()


def ensure_worker() -> None:
    global WORKER_STARTED
    with STATE_LOCK:
        if not WORKER_STARTED:
            cleanup_stale_temp()
            t = threading.Thread(target=worker_loop, daemon=True, name="YTConverterWorker")
            t.start()
            WORKER_STARTED = True


def cancel_all_jobs() -> None:
    with STATE_LOCK:
        for ev in CANCEL_EVENTS.values():
            ev.set()
        for proc in list(ACTIVE_PROCS.values()):
            try:
                proc.terminate()
            except Exception:
                pass


def open_path_in_os(path: Path, reveal: bool = False) -> None:
    if os.name == "nt":
        if reveal:
            subprocess.Popen(["explorer", f"/select,{str(path)}"])
        else:
            os.startfile(str(path))
    elif sys.platform == "darwin":
        cmd = ["open", "-R", str(path)] if reveal else ["open", str(path)]
        subprocess.Popen(cmd)
    else:
        target = path.parent if reveal else path
        subprocess.Popen(["xdg-open", str(target)])


# ------------------------------------------------------------------
# FastAPI Routes
# ------------------------------------------------------------------
@app.on_event("startup")
def on_startup():
    ensure_worker()


@app.get("/", response_class=HTMLResponse)
def serve_ui():
    return (RESOURCE_DIR / "index.html").read_text(encoding="utf-8")


@app.get("/assets/{filename}")
def serve_asset(filename: str):
    if filename not in ALLOWED_ASSETS:
        raise HTTPException(status_code=404, detail="Asset not found.")
    path = RESOURCE_DIR / "assets" / filename
    if not path.is_file():
        raise HTTPException(status_code=404, detail="Asset missing on disk.")
    return FileResponse(path, media_type=ALLOWED_ASSETS[filename])


@app.post("/api/play-intro")
def play_intro():
    played = play_intro_wav_async()
    return {"played_native": played}


@app.get("/api/health")
def health():
    ffmpeg_bin = find_binary("ffmpeg")
    cfg = load_config()
    return {
        "version": APP_VERSION,
        "ffmpeg": ffmpeg_bin is not None,
        "ffmpeg_path": str(ffmpeg_bin) if ffmpeg_bin else None,
        "yt_dlp_version": yt_dlp.version.__version__,
        "output_dir": str(get_output_dir()),
        "desktop_mode": os.environ.get("YT_DESKTOP_MODE") == "1",
        "has_uninstaller": find_uninstaller() is not None,
        "settings": cfg,
    }


@app.get("/api/settings")
def get_settings():
    return load_config()


@app.post("/api/settings")
def update_settings(req: SettingsUpdateRequest):
    cfg = load_config()
    if req.output_dir is not None:
        p = Path(req.output_dir).expanduser()
        try:
            p.mkdir(parents=True, exist_ok=True)
            cfg["output_dir"] = str(p)
        except Exception as exc:
            raise HTTPException(status_code=400, detail=f"Cannot use folder: {exc}")
    if req.intro_animation is not None:
        cfg["intro_animation"] = req.intro_animation
    if req.intro_sound is not None:
        cfg["intro_sound"] = req.intro_sound
    if req.default_mode is not None:
        cfg["default_mode"] = req.default_mode
    if req.default_bitrate is not None and req.default_bitrate in VALID_BITRATES:
        cfg["default_bitrate"] = req.default_bitrate
    save_config(cfg)
    return cfg


@app.post("/api/open-output-dir")
def open_output_dir():
    open_path_in_os(get_output_dir(), reveal=False)
    return {"ok": True}


@app.post("/api/open-logs-dir")
def open_logs_dir():
    open_path_in_os(CONFIG_DIR, reveal=False)
    return {"ok": True}


@app.post("/api/launch-uninstaller")
def launch_uninstaller():
    uninst = find_uninstaller()
    if not uninst:
        raise HTTPException(status_code=404, detail="UninstallYTConverter.exe is only available in the installed app.")
    subprocess.Popen([str(uninst)], cwd=str(uninst.parent))
    return {"ok": True}


@app.post("/api/inspect")
async def inspect_url(req: InspectRequest):
    url = req.url.strip()
    if not is_youtube_url(url):
        raise HTTPException(status_code=400, detail="Only valid YouTube URLs are supported.")
    try:
        if is_playlist_url(url):
            return await asyncio.to_thread(inspect_playlist_sync, url)
        return await asyncio.to_thread(inspect_video_sync, url)
    except Exception as exc:
        err = strip_ansi(str(exc))
        logger.warning("Inspect failed for %s: %s", url, err)
        raise HTTPException(status_code=400, detail=f"Could not fetch video info: {err}")


@app.post("/api/convert")
def start_convert(req: ConvertRequest):
    ensure_worker()
    if not is_youtube_url(req.url):
        raise HTTPException(status_code=400, detail="Only valid YouTube URLs are supported.")
    if find_binary("ffmpeg") is None:
        raise HTTPException(status_code=500, detail="ffmpeg was not found. Re-run install_app.bat to bundle it.")
    if req.mode == "mp3" and req.bitrate not in VALID_BITRATES:
        raise HTTPException(status_code=400, detail=f"Invalid MP3 bitrate. Choose from {sorted(VALID_BITRATES)}.")

    try:
        start_sec = parse_timestamp(req.start_time)
        end_sec = parse_timestamp(req.end_time)
        if start_sec is not None and end_sec is not None and end_sec <= start_sec:
            raise ValueError("End time must be greater than start time.")
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))

    job_id = uuid.uuid4().hex[:12]
    cancel_ev = threading.Event()
    job_record = {
        "job_id": job_id,
        "url": req.url.strip(),
        "mode": req.mode,
        "status": "queued",
        "stage": "Waiting in queue...",
        "percent": 0.0,
        "speed": "",
        "eta": "",
        "title": req.title or req.url.strip(),
        "filename": "",
        "filesize": 0,
        "error": None,
        "created_at": time.time(),
    }
    with STATE_LOCK:
        JOBS[job_id] = job_record
        CANCEL_EVENTS[job_id] = cancel_ev

    JOB_QUEUE.put((job_id, req, start_sec, end_sec))
    return {"job_id": job_id}


@app.get("/api/jobs")
def list_jobs():
    with STATE_LOCK:
        items = [
            {k: v for k, v in job.items() if k != "filepath"}
            for job in JOBS.values()
        ]
    items.sort(key=lambda x: x.get("created_at", 0), reverse=True)
    return items[:25]


@app.post("/api/job/{job_id}/cancel")
def cancel_job(job_id: str):
    with STATE_LOCK:
        ev = CANCEL_EVENTS.get(job_id)
        job = JOBS.get(job_id)
        proc = ACTIVE_PROCS.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job not found.")
    if ev:
        ev.set()
    if proc and proc.poll() is None:
        try:
            proc.terminate()
        except Exception:
            pass
    if job.get("status") == "queued":
        update_job(job_id, status="cancelled", stage="Cancelled")
    return {"cancelled": True}


@app.get("/api/progress/{job_id}")
async def job_progress(job_id: str):
    with STATE_LOCK:
        exists = job_id in JOBS
    if not exists:
        raise HTTPException(status_code=404, detail="Job not found.")

    async def event_stream():
        while True:
            with STATE_LOCK:
                job = dict(JOBS[job_id]) if job_id in JOBS else None
            if not job:
                break
            payload = {k: v for k, v in job.items() if k != "filepath"}
            yield f"data: {json.dumps(payload)}\n\n"
            if job["status"] in {"done", "error", "cancelled"}:
                break
            await asyncio.sleep(0.25)

    return StreamingResponse(event_stream(), media_type="text/event-stream")


def _resolve_job_filepath(job_id: str) -> Path:
    with STATE_LOCK:
        job = JOBS.get(job_id)
        if job and job.get("filepath"):
            return Path(job["filepath"])
    for item in load_history():
        if item.get("job_id") == job_id and item.get("filepath"):
            return Path(item["filepath"])
    raise HTTPException(status_code=404, detail="File record not found.")


@app.post("/api/job/{job_id}/open")
def open_job_file(job_id: str):
    path = _resolve_job_filepath(job_id)
    if not path.is_file():
        raise HTTPException(status_code=404, detail="File no longer exists on disk.")
    open_path_in_os(path, reveal=False)
    return {"ok": True}


@app.post("/api/job/{job_id}/reveal")
def reveal_job_file(job_id: str):
    path = _resolve_job_filepath(job_id)
    if not path.is_file():
        raise HTTPException(status_code=404, detail="File no longer exists on disk.")
    open_path_in_os(path, reveal=True)
    return {"ok": True}


@app.get("/api/history")
def list_history():
    items = load_history()
    return [
        {k: v for k, v in item.items() if k != "filepath"}
        for item in items
    ]


@app.delete("/api/history/{job_id}")
def delete_history_file(job_id: str):
    removed_path = None
    items = load_history()
    new_items = []
    for it in items:
        if it.get("job_id") == job_id:
            removed_path = it.get("filepath")
        else:
            new_items.append(it)
    save_history(new_items)
    with STATE_LOCK:
        job = JOBS.pop(job_id, None)
        if not removed_path and job:
            removed_path = job.get("filepath")
    if removed_path:
        try:
            Path(removed_path).unlink(missing_ok=True)
        except Exception as exc:
            raise HTTPException(status_code=500, detail=f"Could not delete file: {exc}")
    return {"deleted": True}
