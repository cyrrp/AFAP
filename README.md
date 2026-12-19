# AFAP

AFAP shortens startup by saving the initialized game and mod state just before the main menu. The first launch loads normally and builds a snapshot. Later launches restore the Java objects and graphics resources, then upload textures and sounds as the game uses them. Campaign saves stay in Starsector’s normal save folder.

## Requirements

- Windows x64, Java 27 or 28 x64 and Starsector 0.98.5a-RC10.
- Faster Rendering 1.0.8 with the merged `fr.jar`. Tested with StarsectorPrepatcher 0.23.0, AoTD and MagicLib.
- A working Java 27/28 launch configuration. Some FR presets include `-XX:+UseVectorStubs` or `-XX:+UseShenandoahGC` that these Windows JDKs reject. Remove the first and use `-XX:+UseG1GC` for the second if needed. Keep enough heap for the first capture.

## Install and launch

1. Close the game. Put AFAP in `Starsector\mods\AFAP`. Check that `agent\AFAPAgent.jar` exists. The mod does not need to be enabled in the launcher.
2. Run `AFAP.bat install` from that folder. It backs up and edits `starsector-core\fr.vmparams` and any `vmparams` or `Miko_Simple.txt` in the game or core folder that loads `fr.jar` as a Java agent. It adds AFAP and sets the XML depth limit to 256 if absent. Reinstall after regenerating launcher files.
3. Set `JAVA_HOME` to your JDK, then run `AFAP.bat` for direct launch using `fr.vmparams`. Without `JAVA_HOME` it tries the game's `jre`, then Java on PATH. The console reports `CAPTURE`, `RESTORE` or `PASS_THROUGH`.

Both PowerShell scripts check for the installed JAR before editing. To override FR detection, use `.\install.ps1 -Target starsector-core\vmparams` for one known file or `-All` for all known files. The same switches work with `uninstall.ps1`. Only override detection for compatible launchers.

Keep the agents in this order when present.

```text
-javaagent:fr.jar
-javaagent:../mods/AFAP/agent/AFAPAgent.jar
-javaagent:../mods/StarsectorMapTelemetry/agent/StarsectorMapTelemetryAgent.jar
-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar
```

A damaged profile detected during startup goes into `quarantine`. If detected early, startup continues normally. If restore fails after changing the game, AFAP exits with code 79. Only `AFAP.bat` automatically retries once with AFAP disabled. With another launcher, restart manually. Once restore finishes, texture and sound upload errors are logged and the game keeps running.

## Settings and cache

Edit `afap.properties` with the game closed.

| Key | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | Set to `false` for normal startup. |
| `cacheDir` | blank | Uses `%LOCALAPPDATA%\StarsectorAFAP` or `.starsector-afap` in the user home if `LOCALAPPDATA` is missing or blank. Relative paths start at the AFAP folder. Use forward slashes and keep the cache outside scanned game and mod folders. |
| `compressionLevel` | `1` | Zstd level for new data, from 1 to 22. |
| `forceRebuild` | `false` | Rebuild on every launch while enabled. To discard an existing profile, clear the cache as described below. |
| `verboseLog` | `false` | Show agent preparation time. |

Profiles depend on the JDK, game path, JVM arguments, AFAP configuration and JAR, enabled mod list, and file metadata in the core and enabled mods. Changing file size or modification time can trigger a rebuild. A same-size edit with a preserved timestamp can escape detection. Profiles share compressed media by content. Keep the cache private and local, and run only one game per cache.

To reset, close the game and delete the AFAP cache directory. To uninstall, run `AFAP.bat uninstall` before removing the AFAP folder. Backups and the cache remain on disk.

## Build from source

Run `.\build.ps1 -Test -JdkHome C:\Java\jdk-27 -LwjglJar C:\Starsector\starsector-core\lwjgl.jar` in PowerShell. JDK 28 can also build the Java 27 agent. LWJGL comes from the game at runtime.

Without `-JdkHome`, the build checks `JAVA_HOME` and then `javac` on `PATH`. Set `STARSECTOR_DIR` to the game directory to omit `-LwjglJar`.
