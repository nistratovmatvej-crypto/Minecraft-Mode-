# Shrinking World

Fabric server-side mod for Minecraft 26.3.

## Mechanics
- Starts at inclusive logical block ceiling **Y=319**.
- Every 1,200 Overworld game ticks (one in-game minute), the ceiling descends by one block.
- Stops at **Y=-64** after 383 elapsed minutes.
- The timer is stored in the world save as `shrinking-world-timer.dat` and survives restarts.
- Players see `Высота мира: N` in the vanilla Minecraft action bar.
- The number changes through green, yellow, gold/orange and red text colors.
- A server-side block-write guard rejects non-air block states above the current ceiling in the Overworld, while allowing air writes for cleanup. It does not modify vanilla build-height predicates, so creative flight and entity movement remain unrestricted by the moving ceiling.
- Existing terrain above the ceiling is removed from already-loaded chunks within the server view distance plus a 2-chunk safety margin around each Overworld player.
- Cleanup removes a complete 16x16 layer per chunk task, with a hard budget of 1,024 block positions per server tick. This avoids partial row-by-row visual clearing.
- Chunks are never force-loaded. Newly loaded chunks around players are discovered on each HUD refresh.

## Build
Requires JDK 25 and Gradle 9.9.3.

```bash
gradle clean build
```

The distributable mod JAR is written to `build/libs/Shrinking-World-1.0.2.jar`.
