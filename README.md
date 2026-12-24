# FireDeck

A lightweight (**~45 KB**), zero-Gradle custom **Fire TV home launcher + self-hosted pocket remote web app** — built for Fire OS 6 (Android 7.1.2, `AFTMM` / Fire TV Stick 4K) and compatible Android TV devices.

No laptop needs to stay on. No cloud bridge. No external dependencies.

## Features

- **Custom TV Home UI (`tv.html`)**
  - Deep obsidian ambient aesthetic with dynamic spotlight glow matching the focused app
  - Live clock & weather (Open-Meteo, no API key required)
  - Favorites rail with real app banners extracted via `PackageManager`
  - Full Library grid with category filters (`All`, `Streaming`, `Sports`, `News & Live TV`, `Music`, `Apps`)
  - Built-in **Home Lock** watcher (`UsageStatsManager`) so pressing **Home** snaps back to FireDeck
  - Quick menu (`MENU` key) to open Fire TV Settings or temporarily pause Home Lock for the stock launcher
- **Self-Hosted Pocket Remote (`remote.html` on port `:8765`)**
  - Clean dark hardware UI styled with **Geist** & **Geist Mono**
  - D-pad, OK, Back, Home, Menu, Play/Pause, Rewind, Fast Forward, Volume, Mute, Sleep
  - **Type on TV** input bar (plus Delete / Enter)
  - **Live Screen Preview** with one-tap refresh & Auto mode
  - **Quick Launch** app grid with live search filter & real icons
  - Desktop keyboard shortcuts (`Arrows`, `Enter`, `Esc`/`Backspace`, `H`, `M`, `Space`)
  - Haptic feedback on mobile

## Project Structure

```
firedeck/
├── AndroidManifest.xml
├── build.ps1                      # Zero-Gradle build using Android SDK + JDK 17
├── assets/
│   ├── tv.html                    # TV launcher UI (WebView)
│   └── remote.html                # Phone/desktop remote web app
├── res/
│   ├── values/strings.xml
│   └── xml/home_guard_config.xml
└── src/com/firedeck/home/
    ├── MainActivity.java          # Fullscreen WebView shell
    ├── RemoteService.java         # Embedded HTTP server (:8765) + Home Lock watcher
    ├── ShellBridge.java           # Localhost-only input/screenshot bridge (127.0.0.1:8766)
    ├── LocalAdbClient.java        # Fallback minimal ADB protocol client
    ├── AppCatalog.java            # App discovery, icon/banner cache & launcher
    ├── HomeGuardService.java      # Optional AccessibilityService Home guard
    └── BootReceiver.java          # Auto-starts FireDeck on boot
```

## Build & Install

Requirements: **JDK 17** and **Android SDK** (`platforms/android-28` + `build-tools/34.0.0`).

```powershell
# 1. Build & sign FireDeck.apk (generates a local debug keystore automatically)
.\firedeck\build.ps1

# 2. Connect & install on your Fire TV
adb connect <FIRE_TV_IP>:5555
adb -s <FIRE_TV_IP>:5555 install -r .\firedeck\build\FireDeck.apk

# 3. Grant usage stats permission (for Home Lock) and launch
adb -s <FIRE_TV_IP>:5555 shell "appops set com.firedeck.home GET_USAGE_STATS allow; am start -n com.firedeck.home/.MainActivity"
```

### Enable Full Remote Control (D-pad, Typing, Live Screen)

On Fire OS 6, `adbd` drops loopback connections from the TV to itself. Start the localhost-only `ShellBridge` daemon (`127.0.0.1:8766`) once via ADB:

```powershell
$apk = (adb -s <FIRE_TV_IP>:5555 shell 'pm path com.firedeck.home' | Out-String).Trim() -replace '^package:',''
adb -s <FIRE_TV_IP>:5555 shell "printf '#!/system/bin/sh\nCLASSPATH=$apk app_process / com.firedeck.home.ShellBridge </dev/null >/data/local/tmp/sb.log 2>&1 &\n' > /data/local/tmp/sb.sh && chmod 755 /data/local/tmp/sb.sh && /data/local/tmp/sb.sh"
```

After a reboot, Home Lock, Home, Volume, and Quick Launch auto-start; re-run `/data/local/tmp/sb.sh` over ADB to restart `ShellBridge`.

## Open the Remote

Open **`http://<FIRE_TV_IP>:8765`** from any phone, tablet, or computer on the same Wi-Fi.

## Security Note

FireDeck is designed strictly for a trusted **home LAN**. `ShellBridge` binds exclusively to `127.0.0.1:8766`. Do not port-forward port `8765` to the public internet.

## License

MIT
