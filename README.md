# AFAP

AFAP (As Fast As Possible) caches the initialized game and mod state on the first launch so subsequent startups jump straight to the main menu in seconds.

Designed to work alongside [StarsectorPrepatcher](https://github.com/cyrrp/StarsectorPrepatcher) (not required to run AFAP).

## Requirements

- Windows x64 or Linux x86_64. Download the matching archive for AFAP 0.5.1.
- **Java 27 or 28 x64** — recommended to install via [Mikohime's Unofficial Java 28 Configurator](https://github.com/GaiusCassiusL/Starsector_Mikohime-Unofficial-Java28-Configurator/)
- Modern **Faster Rendering** (loaded as a Java agent)

## Linux installation

Close Starsector. Extract the Linux archive into the game's `mods` folder. Check that `mods/AFAP/agent/AFAPAgent.jar` exists. AFAP runs as a Java agent even if its launcher checkbox is off. Use the same Java 27 or 28 that runs Faster Rendering.

**Shell launcher** — Back up the launcher you normally run. Inside its Java command, add the AFAP agent immediately after Faster Rendering. Keep any resource cache agent before Faster Rendering and StarsectorPrepatcher last. Keep your existing FR filename, including `fr-linux.jar` if applicable. This example runs from the game root. In a launcher that changes into `starsector-core`, replace `./mods/` with `../mods/`. Include each line once and omit the last line if you do not use Prepatcher.

```sh
--enable-native-access=ALL-UNNAMED \
-javaagent:fr.jar \
-javaagent:./mods/AFAP/agent/AFAPAgent.jar \
-javaagent:./mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar \
```

Leave the classpath and remaining arguments after these lines. Start your launcher as usual.

**Mikohime Java argument file** — If your existing `Miko_Simple.txt` already launches Faster Rendering, you can leave it unchanged and run the following from the game root. The script inserts AFAP after the FR agent in a temporary copy. It preserves any existing Prepatcher entry. If you normally use a separate wrapper to add Prepatcher, include its agent line in the argument file after FR. Avoid adding AFAP twice.

```sh
JAVA_HOME="/path/to/jdk" bash ./mods/AFAP/AFAP.sh
```

The script looks beside the game JARs. Set `AFAP_ARGS` to an absolute path for another Java argument file. Each agent must be on its own line. If your system blocks native libraries in `/tmp`, set `-Djava.io.tmpdir` to an existing, writable directory on a filesystem that permits them. The Windows overlay is disabled on Linux.

To uninstall, remove the AFAP agent line or return to your original launcher, then delete `mods/AFAP`.

## Windows installation

1. Close Starsector and extract AFAP to `Starsector\mods\AFAP`. (You do not need to enable it in the mod launcher)
2. Double-click `AFAP.bat` in the folder you just extracted and choose **1. Install or repair AFAP**. Check the selected folder and version. The installer backs up and updates `fr.vmparams` and compatible Mikohime launch files.
3. Use a launcher with Java 27 or 28. **On Modpack v6.6 use `Miko_Rouge.bat`**. Its bundled `fr.bat` uses Java 25, which cannot load AFAP. The installer warns about older runtimes and leaves Java unchanged.

**Already have AFAP in a modpack?** Run option 1 from the new copy even if you previously installed from a renamed folder such as `(OPTIMIZATION) AFAP`. It switches stale paths and merges duplicate AFAP entries. If two entries specify conflicting options, the installer stops before writing any files. Keep the entry with the options you want and retry.

Move unused copies outside `mods` after switching. **Do not run Uninstall from an old copy** as that can disconnect the new one. The installer leaves each folder's settings and cache in place. Check `afap.log` in the selected folder.

When upgrading from 0.1.x, option 1 also removes AFAP's old XML depth limit of 256 for large saves. Mikohime keeps its own XML configuration. Other launchers use unlimited depth unless a custom limit is set.

On Modpack v6.6 with VRAM Optimizer enabled, run `DDSCreator.exe` from the optimizer's `bin` folder and choose **Process Mods** before starting the game. An empty `mods\DDSCache` folder does not provide textures for deferred loading.

The first launch loads normally. AFAP finishes saving the cache in the background while you use the menu. If you later update Faster Rendering or re-run the Mikohime Java configurator (which overwrites `fr.vmparams` / `Miko_Simple.txt`), run `AFAP.bat install` again.

**3. Launch Starsector** (`AFAP.bat launch`) prints the JVM and configuration it uses. When `Miko_Rouge.bat` is present, it uses that launcher's Java path and `Miko_Simple.txt`. Otherwise it uses the game's `jre` and `starsector-core\fr.vmparams`, looking for another Java 27+ installation if the bundled runtime is missing or too old.

### Windows manual agent order

`AFAP.bat install` keeps Mikohime's optional FR Resource Cache agent and its arguments before `fr.jar`. Keep Faster Rendering before AFAP and StarsectorPrepatcher last. Omit the last line if the launcher already sets an XML depth or uses `-Djava.xml.config.file`.

```text
-javaagent:fr.jar
-javaagent:../mods/AFAP/agent/AFAPAgent.jar
-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar
-Djdk.xml.maxElementDepth=0
```

## Recovery and cache invalidation

**Upgrading to 0.5.1** can trigger one fresh capture as the set of checked files and arguments has changed. Leave the cache in place.

Java Flight Recorder (JFR) can record a normal launch or a restore. Starting or stopping a recording, changing its output path, and writing `.jfr` files all share the same snapshot. To profile full initialization, use `-Dafap.forceRebuild=true` for one run and remove it afterwards.

AFAP checks the effective JVM flags, agent order and classpath. It ignores the timestamps of `vmparams`, `fr.vmparams`, `fr.linux.vmparams` and `Miko_Simple.txt` at the core root. JFR settings, JVM heap and crash dumps, and IDE project metadata (including `.idea`, `.vscode` and `.settings`) are excluded. Keep mod assets out of these directories. Additional Java agents and native profilers can affect game code and still count toward the profile.

Changes to the mod list, load order, Java version or relevant JVM flags trigger a rebuild. AFAP checks ordinary game and mod files by path, size and modification time. If you replace a file and preserve both its size and timestamp, AFAP can miss the edit. Set `forceRebuild=true` for one launch and switch it back to `false` after the log shows `published`.

During a rebuild, AFAP can reuse compatible compiled scripts and media from earlier captures. For expensive PNG images and OGG sounds it can also skip decoding by looking up the pixels or audio already in the media cache. If the link is missing or fails validation, the game decodes the original file.

AFAP 0.4.2 sorts file entries while preserving mod load order. It ignores empty subfolders and common log files, including numbered rotations, compressed logs and lock files. Changes to actual resources inside log folders still count. After upgrading you may see one new capture. Keep your cache.

Keep your GraphicsLib normal maps when upgrading. Different mod profiles can write different maps to the same filenames. AFAP records a checksum of StarsectorPrepatcher's `cache/prepatcher-normal-content.bin` in the snapshot after startup. Before restoring, AFAP checks that index once. A changed index, or an older snapshot without a checksum when the index exists, triggers a fresh capture. StarsectorPrepatcher can reuse maps that still match. Repeated launches with the same index can restore the new snapshot.

AFAP can read newly generated maps during capture even before Faster Rendering indexes them. It does not scan individual normal PNGs on restore. If you manually replace or delete those files, use `forceRebuild` for one launch. Switching back and forth between profiles that change the index can trigger further captures. Replaced snapshots take up space in `cache/quarantine`.

LunaSettings changes apply on the next launch without a rebuild unless the affected mod's settings were read during startup. Starsector's own launcher and gameplay preferences reload every time.

If a cached snapshot ever fails to load, AFAP automatically discards it and falls back to a normal startup. If an error happens mid-restore and the game closes, the next AFAP launch rebuilds the cache. On exit code 79 the AFAP launch scripts first retry once with AFAP disabled.

Check `mods\AFAP\afap.log` after launch to see whether AFAP ran `CAPTURE`, `RESTORE`, or fell back to `PASS_THROUGH` (and why).

A successful first launch logs `published`. Check for `RESTORE` and `restored` on the next launch. Each launch appends a dated section to `afap.log`. At 2 MiB AFAP rotates the log and keeps three backups, with `afap.log.1` the newest. For repeated captures, share the log sections covering both launches.

Look for `CAPTURE reason=` to see why AFAP is rebuilding. When the profile changes, AFAP compares it with the most recent successful capture or restore. It reports added, removed and modified paths, size and timestamp changes, and changes to inputs such as JVM options and mod order. The first successful run after upgrading records the comparison data in `cache/last-profile.bin`. Missing or unreadable diagnostics do not invalidate a snapshot.

If AFAP 0.4.0 reports `Unsupported class file major version 72` in `PatchLibPlan.validate`, update AFAP to 0.4.1 or later. AFAP bundles ASM 9.11.1 to read Java 28 classes. Keep your cache and launch again.

AFAP 0.4.2 also addresses a separate error, `Unsupported class file version 72.65535`. It lets AFAP's bundled ASM read and preserve the preview marker within its supported class versions. It does not enable preview features in the JVM or implement new bytecode formats.

With Peerless Skills 0.1.1 on RC10, you may see `Static field fallback` and `Instance field fallback` in `afap.log`. The mod's missile HUD references a missing game class. AFAP checks that the affected field is null on every saved instance and preserves the remaining fields. A non-null value there stops capture. The mod's HUD may still fail. Check `starsector.log` for the underlying error.

If LunaLib or Nexerelin is still checking for updates during capture, AFAP can save the local version list and let the current check finish normally. Look for `Deferred version check` in `afap.log`. Each restore starts those checks again in the background.

With PatchLib 1.1.2, AFAP records classes that PatchLib left unpatched and handlers it could not bind during startup. Look for `PatchLib skipped`, `skippedClasses` and `skippedHandlers` in the capture log. Those patches stay inactive on restore. Check `starsector.log` for the underlying mod errors. A failed replay of a previously applied patch still invalidates the snapshot.

The first restore with PatchLib can save additional patch results in `patchlib-replay.bin` inside that snapshot. Later restores can reuse them when the patch plan and input class match. AFAP ignores a damaged replay file and lets PatchLib process the affected classes again.

## Memory during capture

AFAP writes new textures and audio to disk in batches of up to 128 MiB. A single larger item gets its own batch. While capturing textures, AFAP can also use up to three 16 MiB buffers to calculate hashes in parallel. New optional PNG and OGG references share a 256 MiB budget. These limits apply to queued data only. Large textures, compression, the game and other mods still require additional memory.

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
- **Windows uninstall:** double-click `AFAP.bat` and choose **2. Uninstall AFAP** (or run `AFAP.bat uninstall`), then delete the `mods\AFAP` folder.
