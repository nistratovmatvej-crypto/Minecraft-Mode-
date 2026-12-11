# Shrinking World

Fabric server-side mod for Minecraft 26.3.

## Mechanics
- Starts at inclusive ceiling **Y=319**.
- Every 1,200 Overworld game ticks (one in-game minute), the ceiling descends by one block.
- Stops at **Y=-64** after 383 elapsed minutes; the full 384-height range is represented by 384 distinct ceiling values.
- The timer is stored in the world save as `shrinking-world-timer.dat`.
- Players see `Высота мира: N` in the vanilla Minecraft action bar, using the game's own font and native position.
- The number changes through Minecraft's green, yellow, gold/orange and red text colors as the ceiling descends.
- A server-side Mixin applies the moving ceiling to build-height predicates in the Overworld. Other dimensions are unchanged.
- Terrain above the ceiling is removed from nearby loaded chunks. Cleanup is processed incrementally with a hard budget of 1,024 inspected block positions per server tick (up to 20,480 per second at 20 TPS); chunks are never force-loaded.
- Multiple players share deduplicated chunk-cleanup tasks. Tasks for chunks that unload are discarded and safely rescheduled if those chunks load again.

## Build
Requires JDK 25 and Gradle 9.9.3.

```bash
gradle clean build
```

The distributable mod JAR is written to `build/libs/shrinking-world-1.0.0.jar`.

## Important implementation detail
Minecraft's chunk storage and dimension vertical range remain the vanilla -64..319 range. The mod enforces a dynamic logical build ceiling and removes blocks above it; it does not rewrite the world's dimension-type height metadata.
