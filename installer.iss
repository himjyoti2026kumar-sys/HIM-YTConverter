; Inno Setup 6 Script — YT Converter (HIM Production)
; Builds a single Windows installer: setup_out\YTConverter-Setup.exe
; Supports passing /DMyAppVersion=X.Y.Z from GitHub Actions

#ifndef MyAppVersion
  #define MyAppVersion "2.0.0"
#endif

[Setup]
AppId={{8E92D94A-3B56-4D7E-A28C-54E3E11F9A01}
AppName=YT Converter
AppVersion={#MyAppVersion}
AppVerName=YT Converter {#MyAppVersion}
AppPublisher=HIM Production
DefaultDirName={localappdata}\Programs\HIM Production\YT Converter
DefaultGroupName=YT Converter
AllowNoIcons=yes
LicenseFile=LICENSE
SetupIconFile=assets\app_icon.ico
UninstallDisplayName=YT Converter
UninstallDisplayIcon={app}\_internal\assets\app_icon.ico
OutputDir=setup_out
OutputBaseFilename=YTConverter-Setup
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
AppMutex=Global\HIM_YTConverter_SingleInstance_v2
CloseApplications=yes
CloseApplicationsFilter=YTConverter.exe
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "dist\YTConverter\*"; DestDir: "{app}"; Excludes: "UninstallYTConverter.exe"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\YT Converter"; Filename: "{app}\YTConverter.exe"; WorkingDir: "{app}"; IconFilename: "{app}\_internal\assets\app_icon.ico"; Comment: "YT Converter by HIM Production"
Name: "{autodesktop}\YT Converter"; Filename: "{app}\YTConverter.exe"; WorkingDir: "{app}"; IconFilename: "{app}\_internal\assets\app_icon.ico"; Comment: "YT Converter by HIM Production"; Tasks: desktopicon

[Run]
Filename: "{app}\YTConverter.exe"; Description: "{cm:LaunchProgram,YT Converter}"; Flags: nowait postinstall skipifsilent
