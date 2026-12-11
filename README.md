# Shrinking World

Fabric server-side mod for Minecraft 26.3 (Java 25).

## Gameplay
- Starts with an inclusive Overworld ceiling at **Y=319**.
- The ceiling descends by one block at the configured interval (default: 60 seconds / 1,200 server ticks).
- Stops at **Y=-64**.
- The vanilla action bar displays the current ceiling and a live MM:SS countdown to the next descent. While paused, the countdown displays ПАУЗА.
- Every descent plays a short vanilla amethyst chime for each online Overworld player. No copyrighted music is bundled.
- A server-side block-write guard rejects non-air block states above the current ceiling. Air writes and terrain cleanup remain allowed.
- Cleanup discovers only already-loaded chunks around online Overworld players. It never force-loads chunks.
- Cleanup uses a resumable, round-robin queue and a strict configurable block-position budget per server tick. Partial chunk layers resume where they stopped.

## Commands
All commands require permission level 2 (operator):
- /shrinkingworld status — current height, countdown, pause state, online player count and interval.
- /shrinkingworld pause — pause the timer and terrain cleanup.
- /shrinkingworld resume — resume both.
- /shrinkingworld reset — reset the timer and ceiling to Y=319. Already removed terrain is not regenerated.

## Per-world configuration
On first start, the mod creates shrinking-world.properties in the world save directory:

| Property | Default | Range / meaning |
|---|---:|---|
| interval-seconds | 60 | 1–86,400 seconds per block |
| radius-chunks | -1 | -1 = server view distance + 2; 0–32 = explicit radius |
| blocks-per-tick | 1024 | 256–65,536 scanned positions per server tick |
| sound-enabled | true | Play the vanilla descent sound |

Restart the server after editing configuration. Settings are per-world, so a dedicated server and single-player save each keep their own configuration.

## Persistence and multiplayer
- shrinking-world-state.properties stores elapsed active ticks and pause state.
- State is atomically saved every second, on command changes, and during shutdown.
- The legacy shrinking-world-timer.dat from 1.0.x is migrated automatically.
- The server is authoritative: all connected players share one ceiling, timer, configuration, commands and cleanup queue. Players in other dimensions are not shown the Overworld action bar or descent sound.

## Build
Requires JDK 25 and Gradle 9.9.3.

```bash
gradle --no-daemon clean build
```

The distributable JAR is build/libs/Shrinking-World-1.1.0.jar.
