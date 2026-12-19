# AFAP

AFAP (As Fast As Possible) caches the initialized game and mod state on the first launch so subsequent startups jump straight to the main menu in seconds.

Designed to work alongside [StarsectorPrepatcher](https://github.com/cyrrp/StarsectorPrepatcher) (not required to run AFAP).

## Requirements

- Windows x64
- **Java 27 or 28 x64** — recommended to install via [Mikohime's Unofficial Java 28 Configurator](https://github.com/GaiusCassiusL/Starsector_Mikohime-Unofficial-Java28-Configurator/)
- Modern **Faster Rendering** (`fr.jar` loaded as `-javaagent:fr.jar`)

## Installation

1. Close Starsector and extract AFAP to `Starsector\mods\AFAP`. (You do not need to enable it in the mod launcher)
2. Double-click `AFAP.bat` inside `mods\AFAP` and choose **1. Install AFAP**. This backs up and updates `fr.vmparams` / `Miko_Simple.txt` with the AFAP agent. For large modded saves it sets `-Djdk.xml.maxElementDepth=256` unless the launcher already specifies a depth or an XML configuration file such as Mikohime's `miko_jxp.properties`.
3. Launch Starsector the way you normally do (for example via `fr.exe`, `fr.bat`, or `Miko_Rouge.bat`). You do **not** need to launch through `AFAP.bat`.

The first launch loads normally while building the cache; every launch after that restores directly to the main menu. If you later update Faster Rendering or re-run the Mikohime Java configurator (which overwrites `fr.vmparams` / `Miko_Simple.txt`), run `AFAP.bat install` again.

**3. Launch Starsector** (`AFAP.bat launch`) prints the JVM and configuration it uses. When `Miko_Rouge.bat` is present, it uses that launcher's Java path and `Miko_Simple.txt`. Otherwise it uses the game's `jre` and `starsector-core\fr.vmparams`, looking for another Java 27+ installation if the bundled runtime is missing or too old.

### Manual agent order

`AFAP.bat install` keeps Mikohime's optional FR Resource Cache agent and its arguments before `fr.jar`. Keep Faster Rendering before AFAP and StarsectorPrepatcher last.

```text
-javaagent:fr.jar
-javaagent:../mods/AFAP/agent/AFAPAgent.jar
-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar
-Djdk.xml.maxElementDepth=256
```

## Recovery and cache invalidation

AFAP automatically detects changes to your enabled mod list, mod files, LunaSettings (`saves\common\LunaSettings`), JVM flags, or Java version and rebuilds the cache on the next launch (reusing unchanged compressed textures and audio). Starsector's own launcher/gameplay settings are reloaded from Windows Preferences on every startup without rebuilding the cache.

If a cached snapshot ever fails to load, AFAP automatically discards it and falls back to a normal startup. If an error happens mid-restore and the game closes, just start Starsector once more (`AFAP.bat` retries automatically) and AFAP will rebuild a fresh cache.

Check `mods\AFAP\afap.log` after launch to see whether AFAP ran `CAPTURE`, `RESTORE`, or fell back to `PASS_THROUGH` (and why).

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
