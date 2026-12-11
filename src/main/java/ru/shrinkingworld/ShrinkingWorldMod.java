package ru.shrinkingworld;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Shrinking World. The logical Overworld ceiling descends one block per
 * 1,200 Overworld game ticks. Terrain cleanup is incremental and tick-budgeted.
 */
public final class ShrinkingWorldMod implements ModInitializer {
    public static final String MOD_ID = "shrinking_world";

    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final int START_HEIGHT = 319;
    private static final int LOWEST_HEIGHT = -64;
    private static final int TOTAL_MINUTES = START_HEIGHT - LOWEST_HEIGHT;
    private static final long TICKS_PER_MINUTE = 1_200L;
    private static final int PLAYER_CHUNK_RADIUS = 4;
    private static final long HUD_UPDATE_INTERVAL = 20L;

    // Hard upper bound: at most 2,048 block positions are inspected per server tick.
    private static final int CLEAR_SCAN_BUDGET_PER_TICK = 1_024;
    private static final int CLEAR_SCAN_BUDGET_PER_CHUNK_TICK = 64;
    private static final int MAX_CHUNK_TASKS_PER_TICK = 16;

    private static final Style LABEL_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF));

    private static long startGameTime = -1L;
    private static int lastKnownHeight = START_HEIGHT;
    private static long tickCounter;

    // A task only touches chunks that are already loaded; it never requests a chunk load.
    private static final ArrayDeque<ChunkClearTask> clearQueue = new ArrayDeque<>();
    private static final Map<Long, ChunkClearTask> pendingChunks = new HashMap<>();
    private static final Map<Long, Integer> processedChunks = new HashMap<>();
    private static final ThreadLocal<Boolean> TERRAIN_CLEANUP_WRITE = ThreadLocal.withInitial(() -> false);

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(ShrinkingWorldMod::loadOrCreateTimer);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> resetRuntimeState());
        ServerTickEvents.END_SERVER_TICK.register(ShrinkingWorldMod::onServerTick);

        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (level.isClientSide() || !(level instanceof ServerLevel serverLevel)
                    || !serverLevel.dimension().equals(Level.OVERWORLD)) {
                return InteractionResult.PASS;
            }

            BlockPos placementPosition = hit.getBlockPos().relative(hit.getDirection());
            return placementPosition.getY() > getCurrentHeight(serverLevel.getGameTime())
                    ? InteractionResult.FAIL
                    : InteractionResult.PASS;
        });

        LOGGER.info("Shrinking World initialized: Y={}..{}, one block per in-game minute.",
                LOWEST_HEIGHT, START_HEIGHT);
    }

    private static void resetRuntimeState() {
        clearQueue.clear();
        pendingChunks.clear();
        processedChunks.clear();
        startGameTime = -1L;
        tickCounter = 0L;
        lastKnownHeight = START_HEIGHT;
    }

    private static void loadOrCreateTimer(MinecraftServer server) {
        Path timerFile = timerFile(server);
        try {
            Files.createDirectories(timerFile.getParent());
            if (Files.exists(timerFile)) {
                startGameTime = Long.parseLong(Files.readString(timerFile).trim());
                if (startGameTime < 0L) {
                    throw new NumberFormatException("Negative start game time");
                }
            } else {
                startGameTime = server.overworld().getGameTime();
                Files.writeString(timerFile, Long.toString(startGameTime));
            }
        } catch (IOException | NumberFormatException exception) {
            startGameTime = server.overworld().getGameTime();
            try {
                Files.createDirectories(timerFile.getParent());
                Files.writeString(timerFile, Long.toString(startGameTime));
            } catch (IOException writeException) {
                LOGGER.error("Could not persist the shrinking-world timer.", writeException);
            }
            LOGGER.error("Could not load the shrinking-world timer; starting a new run.", exception);
        }

        clearQueue.clear();
        pendingChunks.clear();
        processedChunks.clear();
        lastKnownHeight = getCurrentHeight(server.overworld().getGameTime());
        tickCounter = 0L;
        LOGGER.info("Shrinking World timer loaded. Current ceiling: Y={}", lastKnownHeight);
    }

    private static Path timerFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("shrinking-world-timer.dat");
    }

    /** Returns the inclusive maximum block Y for the current Overworld game time. */
    public static int getCurrentHeight(long gameTime) {
        return heightAt(startGameTime, gameTime);
    }

    static int heightAt(long startTime, long gameTime) {
        if (startTime < 0L) {
            return START_HEIGHT;
        }
        long elapsedTicks = Math.max(0L, gameTime - startTime);
        long elapsedMinutes = Math.min(TOTAL_MINUTES, elapsedTicks / TICKS_PER_MINUTE);
        return Math.max(LOWEST_HEIGHT, START_HEIGHT - (int) elapsedMinutes);
    }

    /** True only while this mod removes an existing block above the moving ceiling. */
    public static boolean isTerrainCleanupWrite() {
        return TERRAIN_CLEANUP_WRITE.get();
    }

    static void runDuringTerrainCleanup(Runnable action) {
        boolean wasActive = TERRAIN_CLEANUP_WRITE.get();
        TERRAIN_CLEANUP_WRITE.set(true);
        try {
            action.run();
        } finally {
            if (wasActive) {
                TERRAIN_CLEANUP_WRITE.set(true);
            } else {
                TERRAIN_CLEANUP_WRITE.remove();
            }
        }
    }

    /** Discrete Minecraft text colors matching the reference's green/yellow/orange/red stages. */
    static int colorForHeight(int height) {
        if (height >= 200) {
            return 0x55FF55; // Minecraft green
        }
        if (height >= 150) {
            return 0xFFFF55; // Minecraft yellow
        }
        if (height >= 50) {
            return 0xFFAA00; // Minecraft gold/orange
        }
        return 0xFF5555; // Minecraft red
    }

    private static Component createHudMessage(int height) {
        Style valueStyle = Style.EMPTY.withColor(TextColor.fromRgb(colorForHeight(height)));
        return Component.literal("Высота мира: ")
                .withStyle(LABEL_STYLE)
                .append(Component.literal(Integer.toString(height)).withStyle(valueStyle));
    }

    private static void onServerTick(MinecraftServer server) {
        if (startGameTime < 0L) {
            return;
        }

        ServerLevel overworld = server.overworld();
        int height = getCurrentHeight(overworld.getGameTime());

        // Work is spread across ticks, including ticks between HUD refreshes.
        processClearQueue(overworld, height);

        if (++tickCounter % HUD_UPDATE_INTERVAL != 0L) {
            return;
        }

        Component hudMessage = createHudMessage(height);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() != overworld) {
                continue;
            }

            // Keep the player's feet immediately below the inclusive ceiling.
            if (player.getY() > height + 1.0D) {
                player.teleportTo(player.getX(), height + 1.0D, player.getZ());
                player.setDeltaMovement(0.0D, 0.0D, 0.0D);
            }

            // Discover nearby loaded chunks. The queue deduplicates chunks shared by players.
            int centerX = player.chunkPosition().x();
            int centerZ = player.chunkPosition().z();
            for (int chunkX = centerX - PLAYER_CHUNK_RADIUS;
                 chunkX <= centerX + PLAYER_CHUNK_RADIUS; chunkX++) {
                for (int chunkZ = centerZ - PLAYER_CHUNK_RADIUS;
                     chunkZ <= centerZ + PLAYER_CHUNK_RADIUS; chunkZ++) {
                    BlockPos probe = new BlockPos(chunkX << 4, overworld.getMinY(), chunkZ << 4);
                    if (overworld.hasChunkAt(probe)) {
                        scheduleChunkClear(chunkX, chunkZ, height);
                    }
                }
            }

            // Vanilla action bar: native Minecraft font, alignment and shadow.
            player.connection.send(new ClientboundSetActionBarTextPacket(hudMessage));
        }

        if (height != lastKnownHeight) {
            lastKnownHeight = height;
            LOGGER.info("World ceiling descended to Y={}", height);
        }
    }

    private static void scheduleChunkClear(int chunkX, int chunkZ, int currentHeight) {
        long key = net.minecraft.world.level.ChunkPos.pack(chunkX, chunkZ);
        ChunkClearTask pending = pendingChunks.get(key);
        if (pending != null) {
            pending.targetHeight = Math.min(pending.targetHeight, currentHeight);
            return;
        }

        int previousHeight = processedChunks.getOrDefault(key, START_HEIGHT);
        if (currentHeight >= previousHeight) {
            return;
        }

        ChunkClearTask task = new ChunkClearTask(chunkX, chunkZ, previousHeight, currentHeight);
        pendingChunks.put(key, task);
        clearQueue.addLast(task);
    }

    private static void processClearQueue(ServerLevel level, int currentHeight) {
        int remainingBudget = CLEAR_SCAN_BUDGET_PER_TICK;
        int tasksToVisit = Math.min(MAX_CHUNK_TASKS_PER_TICK, clearQueue.size());

        for (int i = 0; i < tasksToVisit && remainingBudget > 0; i++) {
            ChunkClearTask task = clearQueue.removeFirst();
            task.targetHeight = Math.min(task.targetHeight, currentHeight);

            BlockPos probe = new BlockPos(task.chunkX << 4, level.getMinY(), task.chunkZ << 4);
            if (!level.hasChunkAt(probe)) {
                long key = net.minecraft.world.level.ChunkPos.pack(task.chunkX, task.chunkZ);
                pendingChunks.remove(key);
                continue;
            }

            int taskBudget = Math.min(CLEAR_SCAN_BUDGET_PER_CHUNK_TICK, remainingBudget);
            int scanned = task.scan(level, taskBudget);
            remainingBudget -= scanned;

            if (task.isComplete()) {
                long key = net.minecraft.world.level.ChunkPos.pack(task.chunkX, task.chunkZ);
                processedChunks.put(key, task.targetHeight);
                pendingChunks.remove(key);
            } else {
                clearQueue.addLast(task);
            }
        }
    }

    private static final class ChunkClearTask {
        private final int chunkX;
        private final int chunkZ;
        private int targetHeight;
        private int nextY;
        private int blockIndex;

        private ChunkClearTask(int chunkX, int chunkZ, int previousHeight, int targetHeight) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.nextY = previousHeight;
            this.targetHeight = targetHeight;
        }

        private int scan(ServerLevel level, int budget) {
            int scanned = 0;
            int minX = chunkX << 4;
            int minZ = chunkZ << 4;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            while (scanned < budget && !isComplete()) {
                int x = minX + (blockIndex >> 4);
                int z = minZ + (blockIndex & 15);
                pos.set(x, nextY, z);

                if (!level.getBlockState(pos).isAir()) {
                    // Neighbor/client updates are retained, but their work is bounded per tick.
                    runDuringTerrainCleanup(() -> level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3));
                }

                scanned++;
                blockIndex++;
                if (blockIndex == 256) {
                    blockIndex = 0;
                    nextY--;
                }
            }
            return scanned;
        }

        private boolean isComplete() {
            return nextY <= targetHeight;
        }
    }
}
