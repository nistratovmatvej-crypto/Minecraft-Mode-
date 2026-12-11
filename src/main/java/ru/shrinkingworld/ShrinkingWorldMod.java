package ru.shrinkingworld;

import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Server-authoritative shrinking ceiling, timer, commands and bounded terrain cleanup. */
public final class ShrinkingWorldMod implements ModInitializer {
    public static final String MOD_ID = "shrinking_world";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final int START_HEIGHT = 319;
    private static final int LOWEST_HEIGHT = -64;
    private static final int TOTAL_LAYERS = START_HEIGHT - LOWEST_HEIGHT;
    private static final long TICKS_PER_SECOND = 20L;
    private static final Style LABEL_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF));

    private static long elapsedTicks;
    private static boolean paused;
    private static int lastKnownHeight = START_HEIGHT;
    private static long serverTickCounter;
    private static int intervalSeconds = 60;
    /** -1 means automatic radius: server view distance + two chunks. */
    private static int radiusChunks = -1;
    private static int blocksPerTick = 1_024;
    private static boolean soundEnabled = true;

    private static final ArrayDeque<ChunkClearTask> clearQueue = new ArrayDeque<>();
    private static final Map<Long, ChunkClearTask> pendingChunks = new HashMap<>();
    private static final Map<Long, Integer> processedChunks = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(ShrinkingWorldMod::loadWorldData);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            saveWorldData(server);
            resetRuntimeState();
        });
        ServerTickEvents.END_SERVER_TICK.register(ShrinkingWorldMod::onServerTick);
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                registerCommands(dispatcher));
        LOGGER.info("Shrinking World initialized.");
    }

    private static void resetRuntimeState() {
        elapsedTicks = 0L;
        paused = false;
        lastKnownHeight = START_HEIGHT;
        serverTickCounter = 0L;
        clearQueue.clear();
        pendingChunks.clear();
        processedChunks.clear();
        applyDefaultSettings();
    }

    private static void applyDefaultSettings() {
        intervalSeconds = 60;
        radiusChunks = -1;
        blocksPerTick = 1_024;
        soundEnabled = true;
    }

    private static Path stateFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("shrinking-world-state.properties");
    }

    private static Path configFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("shrinking-world.properties");
    }

    private static void loadWorldData(MinecraftServer server) {
        resetRuntimeState();
        loadSettings(configFile(server));
        Path file = stateFile(server);
        if (Files.exists(file)) {
            Properties state = readProperties(file);
            elapsedTicks = Math.max(0L, parseLong(state, "elapsed-ticks", 0L));
            paused = Boolean.parseBoolean(state.getProperty("paused", "false"));
        } else {
            // Migrate saves created by 1.0.x without losing their existing countdown.
            Path legacy = server.getWorldPath(LevelResource.ROOT).resolve("shrinking-world-timer.dat");
            if (Files.exists(legacy)) {
                try {
                    long startGameTime = Long.parseLong(Files.readString(legacy).trim());
                    elapsedTicks = Math.max(0L, server.overworld().getGameTime() - startGameTime);
                } catch (IOException | NumberFormatException exception) {
                    LOGGER.error("Could not migrate the legacy shrinking-world timer.", exception);
                }
            }
        }
        elapsedTicks = Math.min(elapsedTicks, totalDurationTicks());
        lastKnownHeight = getCurrentHeight();
        serverTickCounter = 0L;
        clearQueue.clear();
        pendingChunks.clear();
        processedChunks.clear();
        saveWorldData(server);
        LOGGER.info("Shrinking World loaded: Y={}, paused={}, interval={}s, radius={} chunks, budget={} blocks/tick.",
                lastKnownHeight, paused, intervalSeconds, radiusChunks, blocksPerTick);
    }

    private static Properties readProperties(Path file) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        } catch (IOException exception) {
            LOGGER.error("Could not read {}", file, exception);
        }
        return properties;
    }

    private static long parseLong(Properties properties, String key, long fallback) {
        try {
            return Long.parseLong(properties.getProperty(key, Long.toString(fallback)).trim());
        } catch (NumberFormatException exception) {
            LOGGER.warn("Invalid {} value; using {}.", key, fallback);
            return fallback;
        }
    }

    private static int parseInt(Properties properties, String key, int fallback) {
        try {
            return Integer.parseInt(properties.getProperty(key, Integer.toString(fallback)).trim());
        } catch (NumberFormatException exception) {
            LOGGER.warn("Invalid {} value; using {}.", key, fallback);
            return fallback;
        }
    }

    private static void loadSettings(Path file) {
        if (!Files.exists(file)) {
            writeDefaultSettings(file);
            return;
        }
        Properties config = readProperties(file);
        intervalSeconds = clamp(parseInt(config, "interval-seconds", 60), 1, 86_400);
        radiusChunks = clamp(parseInt(config, "radius-chunks", -1), -1, 32);
        blocksPerTick = clamp(parseInt(config, "blocks-per-tick", 1_024), 256, 65_536);
        soundEnabled = Boolean.parseBoolean(config.getProperty("sound-enabled", "true"));
    }

    private static void writeDefaultSettings(Path file) {
        Properties config = new Properties();
        config.setProperty("interval-seconds", "60");
        config.setProperty("radius-chunks", "-1");
        config.setProperty("blocks-per-tick", "1024");
        config.setProperty("sound-enabled", "true");
        writePropertiesAtomically(file, config, "Shrinking World server configuration");
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void saveWorldData(MinecraftServer server) {
        Properties state = new Properties();
        state.setProperty("elapsed-ticks", Long.toString(elapsedTicks));
        state.setProperty("paused", Boolean.toString(paused));
        writePropertiesAtomically(stateFile(server), state, "Shrinking World persistent state");
    }

    private static void writePropertiesAtomically(Path file, Properties properties, String comment) {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(temporary)) {
                properties.store(writer, comment);
            }
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveUnsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            LOGGER.error("Could not persist {}", file, exception);
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // The original state file remains intact.
            }
        }
    }

    private static long intervalTicks() {
        return intervalSeconds * TICKS_PER_SECOND;
    }

    private static long totalDurationTicks() {
        return (long) TOTAL_LAYERS * intervalTicks();
    }

    /** Inclusive maximum placeable block Y, shared by the server-side mixin. */
    public static int getCurrentHeight() {
        return heightAt(elapsedTicks, intervalTicks());
    }

    static int heightAt(long elapsed, long ticksPerLayer) {
        if (ticksPerLayer <= 0L) return START_HEIGHT;
        long layers = Math.min(TOTAL_LAYERS, Math.max(0L, elapsed) / ticksPerLayer);
        return Math.max(LOWEST_HEIGHT, START_HEIGHT - (int) layers);
    }

    static int chunkDiscoveryRadius(int viewDistance) {
        return Math.max(8, viewDistance + 2);
    }

    static int colorForHeight(int height) {
        if (height >= 200) return 0x55FF55;
        if (height >= 150) return 0xFFFF55;
        if (height >= 50) return 0xFFAA00;
        return 0xFF5555;
    }

    private static String countdownText() {
        if (paused) return "ПАУЗА";
        if (getCurrentHeight() <= LOWEST_HEIGHT) return "ЗАВЕРШЕНО";
        long remainingTicks = intervalTicks() - (elapsedTicks % intervalTicks());
        long seconds = (remainingTicks + TICKS_PER_SECOND - 1L) / TICKS_PER_SECOND;
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60L, seconds % 60L);
    }

    private static Component createHudMessage(int height) {
        Style valueStyle = Style.EMPTY.withColor(TextColor.fromRgb(colorForHeight(height)));
        return Component.literal("Высота мира: ")
                .withStyle(LABEL_STYLE)
                .append(Component.literal(Integer.toString(height)).withStyle(valueStyle))
                .append(Component.literal("  |  Следующее уменьшение: " + countdownText())
                        .withStyle(LABEL_STYLE));
    }

    private static void onServerTick(MinecraftServer server) {
        if (!paused && elapsedTicks < totalDurationTicks()) elapsedTicks++;

        int height = getCurrentHeight();
        if (height != lastKnownHeight) {
            lastKnownHeight = height;
            LOGGER.info("World ceiling descended to Y={}", height);
            notifyHeightChange(server);
        }
        if (!paused) processClearQueue(server.overworld(), height);

        serverTickCounter++;
        if (serverTickCounter % 20L == 0L) {
            ServerLevel overworld = server.overworld();
            int discoveryRadius = radiusChunks < 0
                    ? chunkDiscoveryRadius(server.getPlayerList().getViewDistance())
                    : radiusChunks;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.level() != overworld) continue;
                discoverLoadedChunks(overworld, player, discoveryRadius, height);
                player.connection.send(new ClientboundSetActionBarTextPacket(createHudMessage(height)));
            }
            saveWorldData(server);
        }
    }

    private static void notifyHeightChange(MinecraftServer server) {
        if (!soundEnabled) return;
        float pitch = 0.75F + heightForPitch() * 0.25F;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() == server.overworld()) {
                player.connection.send(new ClientboundSoundPacket(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.AMETHYST_BLOCK_CHIME),
                        SoundSource.BLOCKS, player.getX(), player.getY(), player.getZ(),
                        0.8F, pitch, player.getRandom().nextLong()));
            }
        }
    }

    private static float heightForPitch() {
        return Math.max(0.0F, Math.min(1.0F,
                (float) (START_HEIGHT - getCurrentHeight()) / TOTAL_LAYERS));
    }

    private static void discoverLoadedChunks(ServerLevel level, ServerPlayer player, int radius, int height) {
        int centerX = player.chunkPosition().x();
        int centerZ = player.chunkPosition().z();
        int radiusSquared = radius * radius;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (dx * dx + dz * dz > radiusSquared) continue;
                int chunkX = centerX + dx;
                int chunkZ = centerZ + dz;
                BlockPos probe = new BlockPos(chunkX << 4, level.getMinY(), chunkZ << 4);
                if (level.hasChunkAt(probe)) scheduleChunkClear(chunkX, chunkZ, height);
            }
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
        if (currentHeight >= previousHeight) return;
        ChunkClearTask task = new ChunkClearTask(chunkX, chunkZ, previousHeight, currentHeight);
        pendingChunks.put(key, task);
        clearQueue.addLast(task);
    }

    private static void processClearQueue(ServerLevel level, int currentHeight) {
        int remainingBudget = blocksPerTick;
        int tasksToVisit = clearQueue.size();
        while (tasksToVisit-- > 0 && remainingBudget > 0 && !clearQueue.isEmpty()) {
            ChunkClearTask task = clearQueue.removeFirst();
            task.targetHeight = Math.min(task.targetHeight, currentHeight);
            long key = net.minecraft.world.level.ChunkPos.pack(task.chunkX, task.chunkZ);
            BlockPos probe = new BlockPos(task.chunkX << 4, level.getMinY(), task.chunkZ << 4);
            if (!level.hasChunkAt(probe)) {
                pendingChunks.remove(key);
                continue;
            }
            remainingBudget -= task.scan(level, remainingBudget);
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
        private int indexInLayer;

        private ChunkClearTask(int chunkX, int chunkZ, int previousHeight, int targetHeight) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.nextY = previousHeight;
            this.targetHeight = targetHeight;
        }

        /** Resumable scan: never exceeds the configured per-tick block-position budget. */
        private int scan(ServerLevel level, int budget) {
            int scanned = 0;
            int minX = chunkX << 4;
            int minZ = chunkZ << 4;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            while (scanned < budget && nextY > targetHeight) {
                pos.set(minX + (indexInLayer >> 4), nextY, minZ + (indexInLayer & 15));
                if (!level.getBlockState(pos).isAir()) level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
                scanned++;
                if (++indexInLayer == 256) {
                    indexInLayer = 0;
                    nextY--;
                }
            }
            return scanned;
        }

        private boolean isComplete() {
            return nextY <= targetHeight;
        }
    }

    private static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("shrinkingworld")
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                .then(Commands.literal("status").executes(context -> {
                    context.getSource().sendSuccess(
                            () -> Component.literal(statusLine(context.getSource().getServer())), false);
                    return 1;
                }))
                .then(Commands.literal("pause").executes(context -> {
                    MinecraftServer server = context.getSource().getServer();
                    if (paused) {
                        context.getSource().sendFailure(Component.literal("Shrinking World уже на паузе."));
                        return 0;
                    }
                    paused = true;
                    saveWorldData(server);
                    context.getSource().sendSuccess(
                            () -> Component.literal("Shrinking World поставлен на паузу."), true);
                    return 1;
                }))
                .then(Commands.literal("resume").executes(context -> {
                    MinecraftServer server = context.getSource().getServer();
                    if (!paused) {
                        context.getSource().sendFailure(Component.literal("Shrinking World уже запущен."));
                        return 0;
                    }
                    paused = false;
                    saveWorldData(server);
                    context.getSource().sendSuccess(
                            () -> Component.literal("Shrinking World продолжен."), true);
                    return 1;
                }))
                .then(Commands.literal("reset").executes(context -> {
                    MinecraftServer server = context.getSource().getServer();
                    elapsedTicks = 0L;
                    paused = false;
                    lastKnownHeight = START_HEIGHT;
                    clearQueue.clear();
                    pendingChunks.clear();
                    processedChunks.clear();
                    saveWorldData(server);
                    context.getSource().sendSuccess(
                            () -> Component.literal("Таймер Shrinking World сброшен. Высота снова Y=319. "
                                    + "Удалённые блоки не восстанавливаются."), true);
                    return 1;
                })));
    }

    private static String statusLine(MinecraftServer server) {
        return "Shrinking World | высота Y=" + getCurrentHeight()
                + " | до следующего уменьшения: " + countdownText()
                + " | " + (paused ? "пауза" : "работает")
                + " | игроков онлайн: " + server.getPlayerList().getPlayerCount()
                + " | интервал: " + intervalSeconds + "с";
    }
}
