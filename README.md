# AFAP

AFAP (As Fast As Possible) caches the initialized game and mod state on the first launch so subsequent startups jump straight to the main menu in seconds.

Designed to work alongside [StarsectorPrepatcher](https://github.com/cyrrp/StarsectorPrepatcher) (not required to run AFAP).

## Requirements

- Windows x64
- **Java 27 or 28 x64** — recommended to install via [Mikohime's Unofficial Java 28 Configurator](https://github.com/GaiusCassiusL/Starsector_Mikohime-Unofficial-Java28-Configurator/)
- Modern **Fast Rendering** (`fr.jar` loaded as `-javaagent:fr.jar`)

## Installation

1. Close Starsector and extract AFAP to `Starsector\mods\AFAP`. (You do not need to enable it in the mod launcher)
2. Double-click `AFAP.bat` in the folder you just extracted and choose **1. Install or repair AFAP**. Check the selected folder and version. The installer backs up and updates `fr.vmparams` and compatible Mikohime launch files.
3. Use a launcher with Java 27 or 28. **On Modpack v6.6 use `Miko_Rouge.bat`**. Its bundled `fr.bat` uses Java 25, which cannot load AFAP. The installer warns about older runtimes and leaves Java unchanged.

**Already have AFAP in a modpack?** Run option 1 from the new copy even if you previously installed from a renamed folder such as `(OPTIMIZATION) AFAP`. It switches stale paths and merges duplicate AFAP entries. If two entries specify conflicting options, the installer stops before writing any files. Keep the entry with the options you want and retry.

Move unused copies outside `mods` after switching. **Do not run Uninstall from an old copy** as that can disconnect the new one. The installer leaves each folder's settings and cache in place. Check `afap.log` in the selected folder.

When upgrading from 0.1.x, option 1 also removes AFAP's old XML depth limit of 256 for large saves. Mikohime keeps its own XML configuration. Other launchers use unlimited depth unless a custom limit is set.

On Modpack v6.6 with VRAM Optimizer enabled, run `DDSCreator.exe` from the optimizer's `bin` folder and choose **Process Mods** before starting the game. An empty `mods\DDSCache` folder does not provide textures for deferred loading.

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

AFAP 0.4.2 sorts file entries while preserving mod load order. It ignores empty subfolders and common log files, including numbered rotations, compressed logs and lock files. Changes to actual resources inside log folders still count. After upgrading you may see one new capture. Keep your cache.

With GraphicsLib enabled, upgrading from a version older than 0.4.0 rebuilds the snapshot once. Keep your existing normal maps. During capture, AFAP can read newly generated maps that Faster Rendering hasn't indexed yet. Creating the GraphicsLib cache or StarsectorPrepatcher's `cache/bindings.cache` won't trigger another rebuild.

LunaSettings changes apply on the next launch without a rebuild unless the affected mod's settings were read during startup. Starsector's own launcher and gameplay preferences reload every time.

If a cached snapshot ever fails to load, AFAP automatically discards it and falls back to a normal startup. If an error happens mid-restore and the game closes, just start Starsector once more (`AFAP.bat` retries automatically) and AFAP will rebuild a fresh cache.

Check `mods\AFAP\afap.log` after launch to see whether AFAP ran `CAPTURE`, `RESTORE`, or fell back to `PASS_THROUGH` (and why).

A successful first launch logs `published`. Check for `RESTORE` and `restored` on the next launch. Each launch appends a dated section to `afap.log`. At 2 MiB AFAP rotates the log and keeps three backups, with `afap.log.1` the newest. For repeated captures, share the log sections covering both launches.

Look for `CAPTURE reason=` to see why AFAP is rebuilding. When the profile changes, AFAP compares it with the most recent successful capture or restore. It reports added, removed and modified paths, size and timestamp changes, and changes to inputs such as JVM options and mod order. The first successful run after upgrading records the comparison data in `cache/last-profile.bin`. Missing or unreadable diagnostics do not invalidate a snapshot.

If AFAP 0.4.0 reports `Unsupported class file major version 72` in `PatchLibPlan.validate`, update AFAP to 0.4.1 or later. AFAP bundles ASM 9.11.1 to read Java 28 classes. Keep your cache and launch again.

AFAP 0.4.2 also addresses a separate error, `Unsupported class file version 72.65535`. It lets AFAP's bundled ASM read and preserve the preview marker within its supported class versions. It does not enable preview features in the JVM or implement new bytecode formats.

With Peerless Skills 0.1.1 on RC10, you may see `Static field fallback` and `Instance field fallback` in `afap.log`. The mod's missile HUD references a missing game class. AFAP checks that the affected field is null on every saved instance and preserves the remaining fields. A non-null value there stops capture. The mod's HUD may still fail. Check `starsector.log` for the underlying error.

If LunaLib or Nexerelin is still checking for updates during capture, AFAP can save the local version list and let the current check finish normally. Look for `Deferred version check` in `afap.log`. Each restore starts those checks again in the background. The v10 snapshot format requires one new capture after upgrading from v9. Keep your cache to reuse media and compiled scripts.

With PatchLib 1.1.2, AFAP records classes that PatchLib left unpatched and handlers it could not bind during startup. Look for `PatchLib skipped`, `skippedClasses` and `skippedHandlers` in the capture log. Those patches stay inactive on restore. Check `starsector.log` for the underlying mod errors. A failed replay of a previously applied patch still invalidates the snapshot.

## Memory during capture

AFAP writes new textures and audio to disk in batches of up to 128 MiB. A single larger item gets its own batch. New optional PNG and OGG decode entries share a 256 MiB budget. These limits apply to queued data only. Large textures, compression, the game and other mods still require additional memory.

## Settings

Edit `mods\AFAP\afap.properties` while the game is closed:

| Key | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Set to `false` to temporarily disable AFAP. |
| `overlay` | `true` | Show the 60 FPS loading screen during RESTORE on Windows. Use `-Dafap.overlay=false` to disable it for one launch. |
| `cacheDir` | `mods\AFAP\cache` | Custom folder for the snapshot cache (leave blank for default). |
| `compressionLevel` | `1` | Zstd compression level (`1`–`22`). Level `1` is fastest and recommended. |
| `forceRebuild` | `false` | Force a fresh cache capture on launch. |
| `verboseLog` | `false` | Print extra startup timings and show up to 50 changed paths instead of 10. |

## Reset and uninstall

- **Reset cache:** close Starsector and delete `mods\AFAP\cache`.
- **Uninstall:** double-click `AFAP.bat` and choose **2. Uninstall AFAP** (or run `AFAP.bat uninstall`), then delete the `mods\AFAP` folder.
