# AFAP

AFAP (As Fast As Possible) caches the initialized game and mod state on the first launch so subsequent startups jump straight to the main menu in seconds.

Designed to work alongside [StarsectorPrepatcher](https://github.com/cyrrp/StarsectorPrepatcher) (not required to run AFAP).

## Requirements

- Windows x64
- **Java 27 or 28 x64** — recommended to install via [Mikohime's Unofficial Java 28 Configurator](https://github.com/GaiusCassiusL/Starsector_Mikohime-Unofficial-Java28-Configurator/)
- Modern **Faster Rendering** (`fr.jar` loaded as `-javaagent:fr.jar`)

## Installation

1. Close Starsector and extract AFAP to `Starsector\mods\AFAP`. (You do not need to enable it in the mod launcher.)
2. Double-click `AFAP.bat` inside `mods\AFAP` and choose **1. Install AFAP** (or run `AFAP.bat install`). This backs up and updates `fr.vmparams` / `Miko_Simple.txt` with the AFAP agent and sets `-Djdk.xml.maxElementDepth=256` if absent (prevents Java 28 from hitting its default XML nesting limit of 100 on large modded saves).
3. Launch Starsector the way you normally do (for example via `fr.exe`, `fr.bat`, or `Miko_Rouge.bat`). You do **not** need to launch through `AFAP.bat` — it is only an installer menu and optional shortcut.

The first launch loads normally while building the cache; every launch after that restores directly to the main menu. If you later update Faster Rendering or re-run the Mikohime Java configurator (which overwrites `fr.vmparams` / `Miko_Simple.txt`), run `AFAP.bat install` again.

### Manual agent order

`AFAP.bat install` sets this automatically. If you edit your `vmparams` / `fr.vmparams` manually, Faster Rendering must come before AFAP and StarsectorPrepatcher must come last:

```text
-javaagent:fr.jar
-javaagent:../mods/AFAP/agent/AFAPAgent.jar
-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar
-Djdk.xml.maxElementDepth=256
```

## Recovery and cache invalidation

AFAP automatically detects changes to your enabled mod list, mod files, JVM flags, or Java version and rebuilds the cache on the next launch (reusing unchanged compressed textures and audio).

If a cached snapshot ever fails to load, AFAP automatically discards it and falls back to a normal startup. If an error happens mid-restore and the game closes, just start Starsector once more (`AFAP.bat` retries automatically) and AFAP will rebuild a fresh cache.

## Settings

Edit `mods\AFAP\afap.properties` while the game is closed:

| Key | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Set to `false` to temporarily disable AFAP. |
| `cacheDir` | `mods\AFAP\cache` | Custom folder for the snapshot cache (leave blank for default). |
| `compressionLevel` | `1` | Zstd compression level (`1`–`22`). Level `1` is fastest and recommended. |
| `forceRebuild` | `false` | Force a fresh cache capture on launch. |
| `verboseLog` | `false` | Print extra startup timing details in the console/log. |

## Reset and uninstall

- **Reset cache:** close Starsector and delete `mods\AFAP\cache`.
- **Uninstall:** double-click `AFAP.bat` and choose **2. Uninstall AFAP** (or run `AFAP.bat uninstall`), then delete the `mods\AFAP` folder.
