import ctypes
import os
import shutil
import subprocess
import sys
import tkinter as tk
from tkinter import messagebox
from pathlib import Path

if os.name == "nt":
    import winreg

APP_NAME = "YT Converter"
PUBLISHER = "HIM Production"
REG_PATH = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter"
INSTALL_DIR = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "Programs" / "HIM Production" / "YT Converter"
CONFIG_DIR = Path.home() / ".him_yt_converter"


def get_resource_dir() -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)
    return Path(__file__).resolve().parent


def get_desktop_path() -> Path:
    if os.name == "nt":
        try:
            # Query actual Windows Desktop folder (handles OneDrive redirected Desktops!)
            buf = ctypes.create_unicode_buffer(260)
            CSIDL_DESKTOPDIRECTORY = 0x0010
            if ctypes.windll.shell32.SHGetFolderPathW(None, CSIDL_DESKTOPDIRECTORY, None, 0, buf) == 0:
                return Path(buf.value)
        except Exception:
            pass
    return Path.home() / "Desktop"


def get_start_menu_programs() -> Path:
    if os.name == "nt":
        try:
            buf = ctypes.create_unicode_buffer(260)
            CSIDL_PROGRAMS = 0x0002
            if ctypes.windll.shell32.SHGetFolderPathW(None, CSIDL_PROGRAMS, None, 0, buf) == 0:
                return Path(buf.value)
        except Exception:
            pass
    return Path(os.environ.get("APPDATA", str(Path.home()))) / "Microsoft" / "Windows" / "Start Menu" / "Programs"


def kill_running_app() -> None:
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/f", "/im", "YTConverter.exe"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )


def remove_registry_key() -> None:
    if os.name != "nt":
        return
    try:
        winreg.DeleteKey(winreg.HKEY_CURRENT_USER, REG_PATH)
    except FileNotFoundError:
        pass
    except Exception:
        pass


def remove_shortcuts() -> None:
    targets = [
        get_start_menu_programs() / "YT Converter.lnk",
        get_start_menu_programs() / "HIM Production" / "YT Converter.lnk",
        get_start_menu_programs() / "HIM Production" / "Uninstall YT Converter.lnk",
        get_desktop_path() / "YT Converter.lnk",
    ]
    for link in targets:
        try:
            if link.exists():
                link.unlink()
        except Exception:
            pass
    him_start_dir = get_start_menu_programs() / "HIM Production"
    try:
        if him_start_dir.is_dir() and not any(him_start_dir.iterdir()):
            him_start_dir.rmdir()
    except Exception:
        pass


def schedule_self_cleanup(install_dir: Path) -> None:
    """Delete the installation directory (including this EXE) cleanly after process exit."""
    if os.name != "nt":
        return
    parent_dir = install_dir.parent
    cmd = (
        f'ping 127.0.0.1 -n 3 >nul '
        f'& rmdir /s /q "{install_dir}" '
        f'& rmdir "{parent_dir}" 2>nul'
    )
    subprocess.Popen(
        ["cmd.exe", "/c", cmd],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )


def perform_uninstall(remove_settings: bool) -> None:
    kill_running_app()
    remove_shortcuts()
    remove_registry_key()

    if remove_settings and CONFIG_DIR.exists():
        shutil.rmtree(CONFIG_DIR, ignore_errors=True)

    # Determine actual install folder (prefer current EXE folder if inside Programs\HIM Production)
    target_dir = INSTALL_DIR
    if getattr(sys, "frozen", False):
        exe_parent = Path(sys.executable).resolve().parent
        if exe_parent.name.lower() == "yt converter":
            target_dir = exe_parent

    if target_dir.exists():
        schedule_self_cleanup(target_dir)


def run_gui() -> None:
    root = tk.Tk()
    root.title("Uninstall YT Converter — HIM Production")
    root.configure(bg="#121212")
    root.resizable(False, False)

    w, h = 460, 290
    sw, sh = root.winfo_screenwidth(), root.winfo_screenheight()
    root.geometry(f"{w}x{h}+{(sw - w) // 2}+{(sh - h) // 2}")

    ico = get_resource_dir() / "assets" / "app_icon.ico"
    if ico.is_file():
        try:
            root.iconbitmap(str(ico))
        except Exception:
            pass

    header = tk.Frame(root, bg="#191c22", height=68)
    header.pack(fill="x")
    header.pack_propagate(False)

    badge = tk.Label(
        header, text="YT", bg="#e61e25", fg="#ffffff",
        font=("Segoe UI", 12, "bold"), width=4, height=1, padx=4, pady=4,
    )
    badge.pack(side="left", padx=(20, 12), pady=16)

    title_box = tk.Frame(header, bg="#191c22")
    title_box.pack(side="left", pady=12)
    tk.Label(
        title_box, text="Uninstall YT Converter", bg="#191c22", fg="#f1f4f9",
        font=("Segoe UI", 13, "bold"), anchor="w",
    ).pack(anchor="w")
    tk.Label(
        title_box, text="HIM Production · Local MP3 / MP4 Converter", bg="#191c22", fg="#98a2b3",
        font=("Segoe UI", 8.5), anchor="w",
    ).pack(anchor="w")

    body = tk.Frame(root, bg="#121212", padx=22, pady=18)
    body.pack(fill="both", expand=True)

    tk.Label(
        body,
        text=(
            "This will permanently remove YT Converter from your PC,\n"
            "Start Menu (All Apps), Desktop, and Installed Apps list.\n\n"
            "Your downloaded MP3 and MP4 files will NOT be deleted."
        ),
        bg="#121212",
        fg="#d0d7e2",
        font=("Segoe UI", 9.5),
        justify="left",
        anchor="w",
    ).pack(fill="x")

    remove_cfg_var = tk.BooleanVar(value=False)
    cb = tk.Checkbutton(
        body,
        text="Also delete saved app preferences & history (~/.him_yt_converter)",
        variable=remove_cfg_var,
        bg="#121212",
        fg="#98a2b3",
        selectcolor="#1f242e",
        activebackground="#121212",
        activeforeground="#ffffff",
        font=("Segoe UI", 8.5),
    )
    cb.pack(anchor="w", pady=(14, 18))

    btn_row = tk.Frame(body, bg="#121212")
    btn_row.pack(fill="x", side="bottom")

    def on_uninstall():
        uninstall_btn.config(state="disabled", text="Uninstalling...")
        cancel_btn.config(state="disabled")
        root.update()
        try:
            perform_uninstall(remove_cfg_var.get())
            messagebox.showinfo(
                "Uninstall Complete",
                "YT Converter (HIM Production) has been successfully uninstalled.",
                parent=root,
            )
            root.destroy()
        except Exception as exc:
            messagebox.showerror("Uninstall Error", f"An error occurred:\n{exc}", parent=root)
            uninstall_btn.config(state="normal", text="Uninstall")
            cancel_btn.config(state="normal")

    uninstall_btn = tk.Button(
        btn_row,
        text="Uninstall",
        command=on_uninstall,
        bg="#e61e25",
        fg="#ffffff",
        activebackground="#c9161d",
        activeforeground="#ffffff",
        relief="flat",
        font=("Segoe UI", 9.5, "bold"),
        padx=20,
        pady=8,
        cursor="hand2",
    )
    uninstall_btn.pack(side="right")

    cancel_btn = tk.Button(
        btn_row,
        text="Cancel",
        command=root.destroy,
        bg="#212630",
        fg="#f1f4f9",
        activebackground="#2c3342",
        activeforeground="#ffffff",
        relief="flat",
        font=("Segoe UI", 9.5),
        padx=18,
        pady=8,
        cursor="hand2",
    )
    cancel_btn.pack(side="right", padx=(0, 10))

    root.mainloop()


def main() -> None:
    if "--silent" in sys.argv:
        perform_uninstall(remove_settings="--purge" in sys.argv)
        return
    run_gui()


if __name__ == "__main__":
    main()
