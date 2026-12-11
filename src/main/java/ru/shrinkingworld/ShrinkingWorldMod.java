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
import java.util.HashMap;
import java.util.Map;

/**
 * Shrinking World. One block of ceiling is removed per 1,200 Overworld ticks.
 * The countdown is persisted as an absolute Overworld game-time start value.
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

    private static final Style LABEL_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF));
    private static final Style VALUE_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0x55FF55));

    private static long startGameTime = -1L;
    private static int lastKnownHeight = START_HEIGHT;
    private static long tickCounter;

    // Last cleared ceiling for each chunk loaded during this server session.
    private static final Map<Long, Integer> processedChunks = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(ShrinkingWorldMod::loadOrCreateTimer);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            processedChunks.clear();
            startGameTime = -1L;
        });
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

        LOGGER.info("Shrinking World initialized: Y={}..{}, one block per minute.",
                LOWEST_HEIGHT, START_HEIGHT);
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
                Files.writeString(timerFile, Long.toString(startGameTime));
            } catch (IOException writeException) {
                LOGGER.error("Could not persist the shrinking-world timer.", writeException);
            }
            LOGGER.error("Could not load the shrinking-world timer; starting a new run.", exception);
        }

        lastKnownHeight = getCurrentHeight(server.overworld().getGameTime());
        processedChunks.clear();
        tickCounter = 0L;
        LOGGER.info("Shrinking World timer loaded. Current ceiling: Y={}", lastKnownHeight);
    }

    private static Path timerFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("shrinking-world-timer.dat");
    }

    /** Returns the inclusive maximum block Y for the current Overworld game time. */
    public static int getCurrentHeight(long gameTime) {
        if (startGameTime < 0L) {
            return START_HEIGHT;
        }
        long elapsedTicks = Math.max(0L, gameTime - startGameTime);
        long elapsedMinutes = Math.min(TOTAL_MINUTES, elapsedTicks / TICKS_PER_MINUTE);
        return Math.max(LOWEST_HEIGHT, START_HEIGHT - (int) elapsedMinutes);
    }

    private static void onServerTick(MinecraftServer server) {
        if (startGameTime < 0L || ++tickCounter % HUD_UPDATE_INTERVAL != 0L) {
            return;
        }

        ServerLevel overworld = server.overworld();
        long gameTime = overworld.getGameTime();
        int height = getCurrentHeight(gameTime);
        boolean heightChanged = height != lastKnownHeight;

        Component hudMessage = Component.literal("Высота мира: ")
                .withStyle(LABEL_STYLE)
                .append(Component.literal(Integer.toString(height)).withStyle(VALUE_STYLE));

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() != overworld) {
                continue;
            }

            // Do not let a player remain above the moving ceiling.
            if (player.getY() > height + 1.0D) {
                player.teleportTo(player.getX(), height + 1.0D, player.getZ());
                player.setDeltaMovement(0.0D, 0.0D, 0.0D);
            }

            // Clear already-generated terrain nearby without force-loading chunks.
            int centerX = player.chunkPosition().x();
            int centerZ = player.chunkPosition().z();
            for (int chunkX = centerX - PLAYER_CHUNK_RADIUS;
                 chunkX <= centerX + PLAYER_CHUNK_RADIUS; chunkX++) {
                for (int chunkZ = centerZ - PLAYER_CHUNK_RADIUS;
                     chunkZ <= centerZ + PLAYER_CHUNK_RADIUS; chunkZ++) {
                    BlockPos probe = new BlockPos(chunkX << 4, overworld.getMinY(), chunkZ << 4);
                    if (overworld.hasChunkAt(probe)) {
                        clearNewlyExposedLayer(overworld, chunkX, chunkZ, height);
                    }
                }
            }

            // Vanilla action bar: Minecraft font, centered above the hotbar.
            player.connection.send(new ClientboundSetActionBarTextPacket(hudMessage));
        }

        if (heightChanged) {
            lastKnownHeight = height;
            LOGGER.info("World ceiling descended to Y={}", height);
        }
    }

    private static void clearNewlyExposedLayer(
            ServerLevel level, int chunkX, int chunkZ, int currentHeight) {
        long chunkKey = net.minecraft.world.level.ChunkPos.pack(chunkX, chunkZ);
        int previousHeight = processedChunks.getOrDefault(chunkKey, START_HEIGHT);
        if (currentHeight >= previousHeight) {
            return;
        }

        int minX = chunkX << 4;
        int minZ = chunkZ << 4;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int y = currentHeight + 1; y <= previousHeight; y++) {
            for (int x = minX; x < minX + 16; x++) {
                for (int z = minZ; z < minZ + 16; z++) {
                    pos.set(x, y, z);
                    if (!level.getBlockState(pos).isAir()) {
                        level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }

        processedChunks.put(chunkKey, currentHeight);
    }
}
