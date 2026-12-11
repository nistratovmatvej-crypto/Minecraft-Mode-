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
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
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

/**
 * Shrinking World. The logical Overworld block-placement ceiling descends
 * one block per 1,200 Overworld game ticks. Player movement is not height-limited.
 */
public final class ShrinkingWorldMod implements ModInitializer {
    public static final String MOD_ID = "shrinking_world";

    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final int START_HEIGHT = 319;
    private static final int LOWEST_HEIGHT = -64;
    private static final int TOTAL_MINUTES = START_HEIGHT - LOWEST_HEIGHT;
    private static final long TICKS_PER_MINUTE = 1_200L;

    // Include a useful area around every player; only already-loaded chunks are queued.
    private static final long HUD_UPDATE_INTERVAL = 20L;

    // A whole 16x16 horizontal layer is processed atomically for each chunk.
    private static final int CLEAR_SCAN_BUDGET_PER_TICK = 1_024;
    private static final int CLEAR_SCAN_BUDGET_PER_CHUNK_TICK = 256;
    private static final int MAX_CHUNK_TASKS_PER_TICK = 16;

    private static final Style LABEL_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF));

    private static long startGameTime = -1L;
    private static int lastKnownHeight = START_HEIGHT;
    private static long tickCounter;

    private static final ArrayDeque<ChunkClearTask> clearQueue = new ArrayDeque<>();
    private static final Map<Long, ChunkClearTask> pendingChunks = new HashMap<>();
    private static final Map<Long, Integer> processedChunks = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(ShrinkingWorldMod::loadOrCreateTimer);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> resetRuntimeState());
        ServerTickEvents.END_SERVER_TICK.register(ShrinkingWorldMod::onServerTick);

        // Restrict block placement, not Level build-height predicates: creative flight
        // and normal entity movement must remain independent of the shrinking ceiling.
        UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            if (level.isClientSide() || !(level instanceof ServerLevel serverLevel)
                    || !serverLevel.dimension().equals(Level.OVERWORLD)) {
                return InteractionResult.PASS;
            }

            // This callback runs for every right-click interaction. Only inspect actual
            // block items, otherwise buttons, doors, containers and other interactions
            // near the ceiling would be incorrectly cancelled.
            if (!(player.getItemInHand(hand).getItem() instanceof BlockItem)) {
                return InteractionResult.PASS;
            }

            // BlockPlaceContext accounts for replaceable clicked blocks, unlike simply
            // adding the hit face direction (which can reject valid placements).
            BlockPlaceContext context = new BlockPlaceContext(player, hand,
                    player.getItemInHand(hand), hit);
            BlockPos placementPosition = context.replacingClickedOnBlock()
                    ? hit.getBlockPos()
                    : hit.getBlockPos().relative(hit.getDirection());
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

    static int chunkDiscoveryRadius(int viewDistance) {
        return Math.max(8, viewDistance + 2);
    }

    static int colorForHeight(int height) {
        if (height >= 200) {
            return 0x55FF55;
        }
        if (height >= 150) {
            return 0xFFFF55;
        }
        if (height >= 50) {
            return 0xFFAA00;
        }
        return 0xFF5555;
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

        processClearQueue(overworld, height);

        if (++tickCounter % HUD_UPDATE_INTERVAL != 0L) {
            return;
        }

        Component hudMessage = createHudMessage(height);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() != overworld) {
                continue;
            }

            // Discover a broad square of loaded chunks around each Overworld player.
            // No chunk is force-loaded; chunks entering this area are picked up next refresh.
            int centerX = player.chunkPosition().x();
            int centerZ = player.chunkPosition().z();
            int discoveryRadius = chunkDiscoveryRadius(server.getPlayerList().getViewDistance());
            for (int chunkX = centerX - discoveryRadius;
                 chunkX <= centerX + discoveryRadius; chunkX++) {
                for (int chunkZ = centerZ - discoveryRadius;
                     chunkZ <= centerZ + discoveryRadius; chunkZ++) {
                    BlockPos probe = new BlockPos(chunkX << 4, overworld.getMinY(), chunkZ << 4);
                    if (overworld.hasChunkAt(probe)) {
                        scheduleChunkClear(chunkX, chunkZ, height);
                    }
                }
            }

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

        for (int i = 0; i < tasksToVisit && remainingBudget >= CLEAR_SCAN_BUDGET_PER_CHUNK_TICK; i++) {
            ChunkClearTask task = clearQueue.removeFirst();
            task.targetHeight = Math.min(task.targetHeight, currentHeight);

            BlockPos probe = new BlockPos(task.chunkX << 4, level.getMinY(), task.chunkZ << 4);
            long key = net.minecraft.world.level.ChunkPos.pack(task.chunkX, task.chunkZ);
            if (!level.hasChunkAt(probe)) {
                pendingChunks.remove(key);
                continue;
            }

            int scanned = task.scanOneWholeLayer(level);
            remainingBudget -= scanned;

            if (task.isComplete()) {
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

        private ChunkClearTask(int chunkX, int chunkZ, int previousHeight, int targetHeight) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.nextY = previousHeight;
            this.targetHeight = targetHeight;
        }

        /** Removes a complete 16x16 layer in one tick, never leaving visible scan stripes. */
        private int scanOneWholeLayer(ServerLevel level) {
            int minX = chunkX << 4;
            int minZ = chunkZ << 4;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int index = 0; index < CLEAR_SCAN_BUDGET_PER_CHUNK_TICK; index++) {
                int x = minX + (index >> 4);
                int z = minZ + (index & 15);
                pos.set(x, nextY, z);
                if (!level.getBlockState(pos).isAir()) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                }
            }

            nextY--;
            return CLEAR_SCAN_BUDGET_PER_CHUNK_TICK;
        }

        private boolean isComplete() {
            return nextY <= targetHeight;
        }
    }
}
