import ctypes
import logging
import os
import socket
import sys
import threading
import time
import traceback
import urllib.request
from pathlib import Path

# Fix stdout/stderr when frozen with PyInstaller --windowed (--noconsole)
if sys.stdout is None:
    sys.stdout = open(os.devnull, "w", encoding="utf-8")
if sys.stderr is None:
    sys.stderr = open(os.devnull, "w", encoding="utf-8")

WINDOW_TITLE = "YT Converter — HIM Production"
APP_USER_MODEL_ID = "HIMProduction.YTConverter.Desktop.2.0"
MUTEX_NAME = "Global\\HIM_YTConverter_SingleInstance_v2"


def show_windows_error(title: str, message: str) -> None:
    if os.name == "nt":
        try:
            ctypes.windll.user32.MessageBoxW(0, message, title, 0x10)
        except Exception:
            pass


def focus_existing_window() -> bool:
    """Bring an already-running YT Converter window to the foreground on Windows."""
    if os.name != "nt":
        return False
    try:
        user32 = ctypes.windll.user32
        hwnd = user32.FindWindowW(None, WINDOW_TITLE)
        if hwnd:
            SW_RESTORE = 9
            user32.ShowWindow(hwnd, SW_RESTORE)
            user32.SetForegroundWindow(hwnd)
            return True
    except Exception:
        pass
    return False


def acquire_single_instance_mutex():
    """Return mutex handle if this is the first instance, or None if already running."""
    if os.name != "nt":
        return True
    try:
        kernel32 = ctypes.windll.kernel32
        mutex = kernel32.CreateMutexW(None, False, MUTEX_NAME)
        ERROR_ALREADY_EXISTS = 183
        if kernel32.GetLastError() == ERROR_ALREADY_EXISTS:
            kernel32.CloseHandle(mutex)
            return None
        return mutex
    except Exception:
        return True


def apply_win32_window_icon(ico_path: Path) -> None:
    """Apply our custom YT Converter .ico directly to the native Win32 window."""
    if os.name != "nt" or not ico_path.is_file():
        return
    try:
        user32 = ctypes.windll.user32
        IMAGE_ICON = 1
        LR_LOADFROMFILE = 0x0010
        WM_SETICON = 0x0080
        ICON_SMALL = 0
        ICON_BIG = 1

        hwnd = None
        for _ in range(40):
            hwnd = user32.FindWindowW(None, WINDOW_TITLE)
            if hwnd:
                break
            time.sleep(0.1)
        if not hwnd:
            return

        hicon_small = user32.LoadImageW(0, str(ico_path), IMAGE_ICON, 16, 16, LR_LOADFROMFILE)
        hicon_big = user32.LoadImageW(0, str(ico_path), IMAGE_ICON, 48, 48, LR_LOADFROMFILE)
        if hicon_small:
            user32.SendMessageW(hwnd, WM_SETICON, ICON_SMALL, hicon_small)
        if hicon_big:
            user32.SendMessageW(hwnd, WM_SETICON, ICON_BIG, hicon_big)
    except Exception:
        pass


# Bind Windows Taskbar & Start Menu identity before creating any window
if os.name == "nt":
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(APP_USER_MODEL_ID)
    except Exception:
        pass

os.environ["YT_DESKTOP_MODE"] = "1"

import uvicorn
import webview
from app import (
    RESOURCE_DIR,
    app,
    cancel_all_jobs,
    get_output_dir,
    load_config,
    logger,
    save_config,
)


class DesktopAPI:
    def __init__(self) -> None:
        self._window = None

    def attach(self, window) -> None:
        self._window = window

    def choose_folder(self) -> str:
        if not self._window:
            return str(get_output_dir())
        folder_dialog = (
            webview.FileDialog.FOLDER
            if hasattr(webview, "FileDialog")
            else webview.FOLDER_DIALOG
        )
        result = self._window.create_file_dialog(
            folder_dialog,
            directory=str(get_output_dir()),
        )
        if result and len(result) > 0:
            chosen = result[0]
            cfg = load_config()
            cfg["output_dir"] = chosen
            save_config(cfg)
            return chosen
        return str(get_output_dir())


def get_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_for_server(port: int, timeout: float = 12.0) -> bool:
    deadline = time.time() + timeout
    url = f"http://127.0.0.1:{port}/api/health"
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=0.5) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.08)
    return False


def main() -> None:
    mutex = acquire_single_instance_mutex()
    if mutex is None:
        focus_existing_window()
        return

    port = get_free_port()
    config = uvicorn.Config(
        app,
        host="127.0.0.1",
        port=port,
        log_config=None,
        access_log=False,
    )
    server = uvicorn.Server(config)

    server_thread = threading.Thread(target=server.run, daemon=True)
    server_thread.start()

    if not wait_for_server(port):
        logger.error("Local backend failed to start on port %s", port)
        show_windows_error(
            "YT Converter — Startup Error",
            "Could not start the local conversion server. Check ~/.him_yt_converter/app.log for details.",
        )
        return

    js_api = DesktopAPI()
    window = webview.create_window(
        title=WINDOW_TITLE,
        url=f"http://127.0.0.1:{port}",
        width=920,
        height=810,
        min_size=(680, 620),
        background_color="#121212",
        js_api=js_api,
    )
    js_api.attach(window)

    ico_path = RESOURCE_DIR / "assets" / "app_icon.ico"
    threading.Thread(target=apply_win32_window_icon, args=(ico_path,), daemon=True).start()

    def on_closed() -> None:
        cancel_all_jobs()
        server.should_exit = True

    window.events.closed += on_closed
    try:
        webview.start(debug=False)
    finally:
        cancel_all_jobs()
        server.should_exit = True


if __name__ == "__main__":
    try:
        main()
    except Exception:
        err = traceback.format_exc()
        try:
            logger.critical("Fatal desktop error:\n%s", err)
        except Exception:
            pass
        show_windows_error("YT Converter — Unexpected Error", err[-800:])
