# AFAP

AFAP (As Fast As Possible) caches the initialized game and mod state on the first launch so subsequent startups jump straight to the main menu in seconds.

Designed to work alongside [StarsectorPrepatcher](https://github.com/cyrrp/StarsectorPrepatcher) (not required to run AFAP).

## Requirements

- Windows x64
- **Java 27 or 28 x64** — recommended to install via [Mikohime's Unofficial Java 28 Configurator](https://github.com/GaiusCassiusL/Starsector_Mikohime-Unofficial-Java28-Configurator/)
- Modern **Faster Rendering** (`fr.jar` loaded as `-javaagent:fr.jar`)

## Installation

1. Close Starsector and extract AFAP to `Starsector\mods\AFAP`. (You do not need to enable it in the mod launcher)
2. Double-click `AFAP.bat` inside `mods\AFAP` and choose **1. Install AFAP**. This backs up and updates `fr.vmparams` / `Miko_Simple.txt` with the AFAP agent. Run the installer again when upgrading from 0.1.x. It removes AFAP's old XML depth limit of 256 for large saves. Mikohime keeps its own XML configuration. Other launchers use unlimited depth unless a custom limit is set.
3. Launch Starsector the way you normally do (for example via `fr.exe`, `fr.bat`, or `Miko_Rouge.bat`). You do **not** need to launch through `AFAP.bat`.

The first launch loads normally. AFAP finishes saving the cache in the background while you use the menu. If you later update Faster Rendering or re-run the Mikohime Java configurator (which overwrites `fr.vmparams` / `Miko_Simple.txt`), run `AFAP.bat install` again.

**3. Launch Starsector** (`AFAP.bat launch`) prints the JVM and configuration it uses. When `Miko_Rouge.bat` is present, it uses that launcher's Java path and `Miko_Simple.txt`. Otherwise it uses the game's `jre` and `starsector-core\fr.vmparams`, looking for another Java 27+ installation if the bundled runtime is missing or too old.

### Manual agent order

`AFAP.bat install` keeps Mikohime's optional FR Resource Cache agent and its arguments before `fr.jar`. Keep Faster Rendering before AFAP and StarsectorPrepatcher last. Omit the last line if the launcher already sets an XML depth or uses `-Djava.xml.config.file`.

```text
-javaagent:fr.jar
-javaagent:../mods/AFAP/agent/AFAPAgent.jar
-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar
-Djdk.xml.maxElementDepth=0
```

## Recovery and cache invalidation

Changes to enabled mods, their files, JVM flags or Java version trigger a rebuild. AFAP reuses unchanged textures and sounds, expensive PNG and OGG decodes, and compiled scripts when compatible.

LunaSettings changes apply on the next launch without a rebuild unless the affected mod's settings were read during startup. Starsector's own launcher and gameplay preferences reload every time.

If a cached snapshot ever fails to load, AFAP automatically discards it and falls back to a normal startup. If an error happens mid-restore and the game closes, just start Starsector once more (`AFAP.bat` retries automatically) and AFAP will rebuild a fresh cache.

Check `mods\AFAP\afap.log` after launch to see whether AFAP ran `CAPTURE`, `RESTORE`, or fell back to `PASS_THROUGH` (and why).

### PatchLib

AFAP recognizes the enabled [PatchLib 1.1.2 release](https://github.com/Lukas22041/PatchLib/releases/tag/1.1.2) automatically. Leave its mod files and launch options unchanged. AFAP checks both release JARs by SHA-256. Other builds use normal startup.

The first launch runs PatchLib normally. On subsequent launches AFAP recreates the scanner and patch runtime after restoring the heap, rebinds handlers, restores toggles and patch sites, and runs PatchLib's bundled tests. The live transformer reuses cached output only when the defining loader, class name, code source and input bytes match. It handles changed and newly loaded classes during gameplay.

AFAP skips snapshot publication if a live agent object or a game object with PatchLib transient data would lose state. PatchLib 1.1.2 shares site IDs across loaders. If two loaders patch the same binary name, AFAP rejects the snapshot. A collision detected during gameplay blocks the conflicting definition and quarantines the profile. See `afap.log` for the class and loader.

### Building and testing

Run `build.ps1 -JdkHome <jdk> -LwjglJar <starsector-core\lwjgl.jar> -Test` with JDK 27 or 28. Keep the game's API, Log4j, JSON and LWJGL utility JARs next to `lwjgl.jar`. The build downloads and verifies the official PatchLib archive once. For offline builds place the original `PatchLib.zip` at `build\PatchLib-1.1.2.zip`. PatchLib stays outside the AFAP agent JAR.

The integration test uses separate JVMs, a mock settings and mod manager, the release JARs, and a small fixture mod. It never starts Starsector.

## Settings

Edit `mods\AFAP\afap.properties` while the game is closed:

| Key | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Set to `false` to temporarily disable AFAP. |
| `overlay` | `true` | Show the 60 FPS loading screen during RESTORE on Windows. Use `-Dafap.overlay=false` to disable it for one launch. |
| `cacheDir` | `mods\AFAP\cache` | Custom folder for the snapshot cache (leave blank for default). |
| `compressionLevel` | `1` | Zstd compression level (`1`–`22`). Level `1` is fastest and recommended. |
| `forceRebuild` | `false` | Force a fresh cache capture on launch. |
| `verboseLog` | `false` | Print extra startup timing details in the console/log. |

The overlay follows the game's client area and hides when the game loses focus. Moving the mouse shifts the star field, which gently recenters when the pointer leaves the client area. The timer starts at RESTORE. The counters show buffer records, registered textures, loaded classes and allocated heap objects. The percentage estimates overall progress using stage weights, including both heap passes. MENU shows the completed restore time while waiting for the first title render.

The overlay uses Win32 GDI on a separate thread and logs its frame timings to `afap.log`. During RESTORE, the game's window thread (FR-Render) services Win32 messages so the window remains responsive to clicks and dragging. The overlay never submits graphics commands to FR. Changing this setting does not invalidate the cache.

## Reset and uninstall

- **Reset cache:** close Starsector and delete `mods\AFAP\cache`.
- **Uninstall:** double-click `AFAP.bat` and choose **2. Uninstall AFAP** (or run `AFAP.bat uninstall`), then delete the `mods\AFAP` folder.
