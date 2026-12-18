@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

set "APP_NAME=YT Converter"
set "PUBLISHER=HIM Production"
set "APP_VERSION=2.0.0"
set "INSTALL_DIR=%LOCALAPPDATA%\Programs\HIM Production\YT Converter"
set "EXE_PATH=%INSTALL_DIR%\YTConverter.exe"
set "UNINST_PATH=%INSTALL_DIR%\UninstallYTConverter.exe"
set "ICON_PATH=%INSTALL_DIR%\_internal\assets\app_icon.ico"

echo ============================================================
echo   Installing %APP_NAME% v%APP_VERSION% by %PUBLISHER%
echo   Install Folder: %INSTALL_DIR%
echo ============================================================
echo.

where python >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Python 3.10+ is not installed or not on PATH.
    echo Download from https://www.python.org/downloads/ and check "Add Python to PATH".
    pause
    exit /b 1
)

if not exist ".venv" (
    echo [1/6] Creating isolated build environment...
    python -m venv .venv
    if errorlevel 1 (
        echo [ERROR] Could not create virtual environment.
        pause
        exit /b 1
    )
)

echo [2/6] Installing dependencies...
call .venv\Scripts\activate.bat
python -m pip install --upgrade pip >nul
pip install -r requirements.txt
if errorlevel 1 (
    echo [ERROR] Failed to install Python packages.
    pause
    exit /b 1
)

echo [3/6] Preparing bundled ffmpeg.exe and ffprobe.exe...
if not exist "bin" mkdir bin

if not exist "bin\ffmpeg.exe" (
    for /f "delims=" %%i in ('where ffmpeg 2^>nul') do (
        copy /y "%%i" "bin\ffmpeg.exe" >nul
        goto :got_ffmpeg
    )
)
:got_ffmpeg

if not exist "bin\ffprobe.exe" (
    for /f "delims=" %%i in ('where ffprobe 2^>nul') do (
        copy /y "%%i" "bin\ffprobe.exe" >nul
        goto :got_ffprobe
    )
)
:got_ffprobe

if not exist "bin\ffmpeg.exe" (
    echo Downloading static Windows ffmpeg essentials ^(one-time^)...
    powershell -NoProfile -ExecutionPolicy Bypass -Command ^
      "$ProgressPreference = 'SilentlyContinue';" ^
      "$zip = 'bin\ffmpeg.zip';" ^
      "Invoke-WebRequest -Uri 'https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip' -OutFile $zip;" ^
      "Expand-Archive -Path $zip -DestinationPath 'bin\ffmpeg_tmp' -Force;" ^
      "$ff = Get-ChildItem -Path 'bin\ffmpeg_tmp' -Recurse -Filter 'ffmpeg.exe' | Select-Object -First 1;" ^
      "$fp = Get-ChildItem -Path 'bin\ffmpeg_tmp' -Recurse -Filter 'ffprobe.exe' | Select-Object -First 1;" ^
      "Copy-Item $ff.FullName 'bin\ffmpeg.exe' -Force;" ^
      "Copy-Item $fp.FullName 'bin\ffprobe.exe' -Force;" ^
      "Remove-Item $zip -Force;" ^
      "Remove-Item 'bin\ffmpeg_tmp' -Recurse -Force;"
    if not exist "bin\ffmpeg.exe" (
        echo [WARNING] Could not auto-download ffmpeg. Place ffmpeg.exe and ffprobe.exe in bin\ and re-run.
    )
)

set "BIN_ARGS="
if exist "bin\ffmpeg.exe" set "BIN_ARGS=!BIN_ARGS! --add-binary bin\ffmpeg.exe;."
if exist "bin\ffprobe.exe" set "BIN_ARGS=!BIN_ARGS! --add-binary bin\ffprobe.exe;."

taskkill /f /im YTConverter.exe >nul 2>nul
taskkill /f /im UninstallYTConverter.exe >nul 2>nul

echo [4/6] Building native YTConverter.exe...
pyinstaller ^
  --noconfirm ^
  --clean ^
  --onedir ^
  --windowed ^
  --name "YTConverter" ^
  --icon "assets\app_icon.ico" ^
  --add-data "index.html;." ^
  --add-data "assets;assets" ^
  --collect-submodules yt_dlp ^
  --hidden-import uvicorn.logging ^
  --hidden-import uvicorn.loops ^
  --hidden-import uvicorn.loops.auto ^
  --hidden-import uvicorn.protocols ^
  --hidden-import uvicorn.protocols.http ^
  --hidden-import uvicorn.protocols.http.auto ^
  --hidden-import uvicorn.protocols.websockets ^
  --hidden-import uvicorn.protocols.websockets.auto ^
  --hidden-import uvicorn.lifespan ^
  --hidden-import uvicorn.lifespan.on ^
  !BIN_ARGS! ^
  desktop_app.py

if errorlevel 1 (
    echo [ERROR] Failed to compile YTConverter.exe.
    pause
    exit /b 1
)

echo [5/6] Building native GUI UninstallYTConverter.exe...
pyinstaller ^
  --noconfirm ^
  --clean ^
  --onefile ^
  --windowed ^
  --name "UninstallYTConverter" ^
  --icon "assets\app_icon.ico" ^
  --add-data "assets\app_icon.ico;assets" ^
  uninstaller.py

if errorlevel 1 (
    echo [ERROR] Failed to compile UninstallYTConverter.exe.
    pause
    exit /b 1
)

echo [6/6] Installing to Start Menu (All Apps), Desktop, and Windows Installed Apps...
if exist "%INSTALL_DIR%" rmdir /s /q "%INSTALL_DIR%"
mkdir "%INSTALL_DIR%"
xcopy /e /i /y /q "dist\YTConverter\*" "%INSTALL_DIR%\" >nul
copy /y "dist\UninstallYTConverter.exe" "%UNINST_PATH%" >nul

if not exist "%ICON_PATH%" set "ICON_PATH=%EXE_PATH%"

:: Calculate installed size in KB for Windows Settings -> Apps
for /f %%s in ('powershell -NoProfile -Command "[int]((Get-ChildItem -Recurse -File '%INSTALL_DIR%' | Measure-Object -Property Length -Sum).Sum / 1KB)"') do set "EST_SIZE=%%s"
if "%EST_SIZE%"=="" set "EST_SIZE=95000"

:: Create Start Menu All Apps + Desktop shortcuts using real Windows shell folders (OneDrive-safe)
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$WshShell = New-Object -ComObject WScript.Shell;" ^
  "$programs = [Environment]::GetFolderPath('Programs');" ^
  "$desktop = [Environment]::GetFolderPath('Desktop');" ^
  "$s1 = $WshShell.CreateShortcut((Join-Path $programs 'YT Converter.lnk'));" ^
  "$s1.TargetPath = '%EXE_PATH%';" ^
  "$s1.WorkingDirectory = '%INSTALL_DIR%';" ^
  "$s1.IconLocation = '%ICON_PATH%,0';" ^
  "$s1.Description = 'YT Converter by HIM Production';" ^
  "$s1.Save();" ^
  "$s2 = $WshShell.CreateShortcut((Join-Path $desktop 'YT Converter.lnk'));" ^
  "$s2.TargetPath = '%EXE_PATH%';" ^
  "$s2.WorkingDirectory = '%INSTALL_DIR%';" ^
  "$s2.IconLocation = '%ICON_PATH%,0';" ^
  "$s2.Description = 'YT Converter by HIM Production';" ^
  "$s2.Save();"

:: Register in Windows Settings -> Apps -> Installed Apps with UninstallYTConverter.exe
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "DisplayName" /t REG_SZ /d "%APP_NAME%" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "Publisher" /t REG_SZ /d "%PUBLISHER%" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "DisplayVersion" /t REG_SZ /d "%APP_VERSION%" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "DisplayIcon" /t REG_SZ /d "%ICON_PATH%" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "InstallLocation" /t REG_SZ /d "%INSTALL_DIR%" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "UninstallString" /t REG_SZ /d "\"%UNINST_PATH%\"" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "QuietUninstallString" /t REG_SZ /d "\"%UNINST_PATH%\" --silent" /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "EstimatedSize" /t REG_DWORD /d %EST_SIZE% /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "NoModify" /t REG_DWORD /d 1 /f >nul
reg add "HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\HIM_YTConverter" /v "NoRepair" /t REG_DWORD /d 1 /f >nul

echo.
echo ============================================================
echo   INSTALLED SUCCESSFULLY!
echo   - Start Button -^> All Apps -^> "YT Converter"
echo   - Desktop shortcut: "YT Converter"
echo   - Native GUI Uninstaller: "%UNINST_PATH%"
echo     (also available in Windows Settings -^> Apps)
echo ============================================================
echo.
set /p LAUNCH="Launch YT Converter now? (Y/N): "
if /i "%LAUNCH%"=="Y" start "" "%EXE_PATH%"
pause
