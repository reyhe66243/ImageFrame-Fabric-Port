package com.loohp.imageframe.fabric.client;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.loohp.imageframe.fabric.payload.*;
import com.mojang.blaze3d.platform.NativeImage;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class ImageFrameClientHandler implements ClientModInitializer {

    public static final Logger LOGGER = LoggerFactory.getLogger("imageframe-client");
    public static ImageFrameClientHandler INSTANCE;

    private static final int MAX_IN_FLIGHT = 12;
    private static final long REQUEST_TIMEOUT_TICKS = 300L; // 15 seconds
    private static final int MAX_RETRIES = 3;
    private static final long DENIED_COOLDOWN_TICKS = 600L; // 30 seconds
    private static final long TIMEOUT_COOLDOWN_TICKS = 200L; // 10 seconds
    private static final long UPLOAD_PIXEL_BUDGET_PER_TICK = 4L * 1024L * 1024L;

    private static final AtomicInteger DECODE_THREAD_COUNTER = new AtomicInteger(0);
    private static final ExecutorService DECODE_EXECUTOR = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 2)),
            r -> {
                Thread thread = new Thread(r, "ImageFrame-HdDecode-" + DECODE_THREAD_COUNTER.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
    );

    private record DecodedFrame(long sessionId, int mapGeneration, int mapId, int frameIndex, int totalFrames,
                                NativeImage image, int width, int height) {
    }

    private final AtomicBoolean currentServerSupported = new AtomicBoolean(false);
    private final Int2ObjectMap<Optional<Identifier>> loadedHdImages = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectMap<Map<Integer, Identifier>> loadedHdFrameTextures = new Int2ObjectOpenHashMap<>();
    private final Int2IntMap activeMapFrameIndex = new Int2IntOpenHashMap();
    private final Int2ObjectMap<Optional<ImageMapData>> imageMapData = new Int2ObjectOpenHashMap<>();
    private final Cache<Integer, MultipartHdMapInfo> pendingMultipart = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.of(10, ChronoUnit.SECONDS)).build();

    private final HdDiskCache diskCache = new HdDiskCache();

    // Client-thread download, retry, invalidation, and decode pipeline state
    private final ArrayDeque<Long> priorityQueue = new ArrayDeque<>();
    private final ArrayDeque<Long> prefetchQueue = new ArrayDeque<>();
    private final LongOpenHashSet queuedKeys = new LongOpenHashSet();
    private final Long2LongOpenHashMap inFlightDeadlines = new Long2LongOpenHashMap();
    private final Long2IntOpenHashMap retryCounts = new Long2IntOpenHashMap();
    private final Long2LongOpenHashMap delayedRetries = new Long2LongOpenHashMap();
    private final Int2IntOpenHashMap mapGenerations = new Int2IntOpenHashMap();
    private final Int2IntOpenHashMap mapTotalFrames = new Int2IntOpenHashMap();
    private final Int2LongOpenHashMap deniedMapsUntilTick = new Int2LongOpenHashMap();
    private final LongOpenHashSet loadingFromDisk = new LongOpenHashSet();
    private final ConcurrentLinkedQueue<DecodedFrame> decodedQueue = new ConcurrentLinkedQueue<>();

    private volatile long currentSessionId = 0L;
    private ClientPacketListener activeConnection = null;
    private long clientTick = 0L;

    public static boolean useNativeResMapImages = true;
    public static boolean previewMapsInTooltip = true;
    public static boolean previewPaintingsInTooltip = true;

    public ImageFrameClientHandler() {
        inFlightDeadlines.defaultReturnValue(-1L);
        retryCounts.defaultReturnValue(0);
        delayedRetries.defaultReturnValue(-1L);
        mapGenerations.defaultReturnValue(0);
        mapTotalFrames.defaultReturnValue(1);
        deniedMapsUntilTick.defaultReturnValue(-1L);
    }

    @Override
    public void onInitializeClient() {
        INSTANCE = this;
        LOGGER.info("[ImageFrame] Client-side HD rendering initialized with Multi-Frame GIF sync.");

        // Auto-disable ImmediatelyFast map_atlas_generation in memory (config + runtimeConfig)
        // so resource pack reloads do not re-enable it.
        try {
            Class<?> clazz = Class.forName("net.raphimc.immediatelyfast.ImmediatelyFast");
            boolean disabled = false;
            for (String cfgFieldName : new String[]{"config", "runtimeConfig"}) {
                try {
                    Object cfg = clazz.getField(cfgFieldName).get(null);
                    if (cfg != null) {
                        cfg.getClass().getField("map_atlas_generation").setBoolean(cfg, false);
                        disabled = true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (disabled) {
                LOGGER.info("[ImageFrame] Disabled ImmediatelyFast map_atlas_generation for HD map compatibility.");
            }
        } catch (Throwable ignored) {
        }

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            client.execute(() -> beginSession(client, handler));
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            client.execute(() -> endSessionIfCurrent(handler));
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);

        ClientPlayNetworking.registerGlobalReceiver(ClientboundAcknowledgement.ID, (payload, context) -> {
            context.client().execute(() -> {
                ClientPacketListener conn = Minecraft.getInstance().getConnection();
                if (conn != null && conn != activeConnection) {
                    beginSession(Minecraft.getInstance(), conn);
                }

                ServerboundAcknowledgement reply = new ServerboundAcknowledgement(payload.id());
                if (ClientPlayNetworking.canSend(ServerboundAcknowledgement.ID)) {
                    ClientPlayNetworking.send(reply);
                }
                currentServerSupported.set(true);
                LOGGER.debug("[ImageFrame] Handshake complete! Server supports HD.");

                try {
                    net.minecraft.client.gui.components.toasts.ToastManager toastManager = getToastManager(Minecraft.getInstance());
                    if (toastManager != null) {
                        net.minecraft.client.gui.components.toasts.SystemToast.add(
                            toastManager,
                            net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId.NARRATOR_TOGGLE,
                            net.minecraft.network.chat.Component.translatable("imageframe.toast.title").withStyle(net.minecraft.ChatFormatting.GOLD),
                            net.minecraft.network.chat.Component.translatable("imageframe.toast.server_supported")
                        );
                    }
                } catch (Throwable ignored) {
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(ClientboundHdImageResponse.ID, (payload, context) -> {
            context.client().execute(() -> {
                LOGGER.debug("[ImageFrame] Received HD Image Response for map {} (frame {}/{}). Accepted={}",
                        payload.mapId(), payload.frameIndex(), payload.totalFrames(), payload.requestAccepted());
                int mapId = payload.mapId();
                int frameIndex = payload.frameIndex();
                int totalFrames = payload.totalFrames();
                long key = frameKey(mapId, frameIndex);

                if (!useNativeResMapImages) {
                    inFlightDeadlines.remove(key);
                    retryCounts.remove(key);
                    return;
                }

                if (payload.requestAccepted()) {
                    deniedMapsUntilTick.remove(mapId);
                    if (totalFrames > 1) {
                        mapTotalFrames.put(mapId, totalFrames);
                    }
                    Optional<Integer> opt = payload.multipart();
                    byte[] data = payload.data();
                    if (opt.isPresent()) {
                        MultipartHdMapInfo info = new MultipartHdMapInfo(frameIndex, totalFrames, currentSessionId, mapGenerations.get(mapId));
                        info.put(0, data);
                        pendingMultipart.put(opt.get(), info);
                        inFlightDeadlines.put(key, clientTick + REQUEST_TIMEOUT_TICKS);
                    } else {
                        inFlightDeadlines.remove(key);
                        retryCounts.remove(key);
                        if (data.length > 0) {
                            handleCompletedPng(currentSessionId, mapGenerations.get(mapId), mapId, frameIndex, totalFrames, data);
                        } else {
                            handleFrameLoadFailure(mapId, frameIndex);
                        }
                        pumpRequestQueues();
                    }
                } else {
                    inFlightDeadlines.remove(key);
                    retryCounts.remove(key);
                    if (frameIndex == 0) {
                        deniedMapsUntilTick.put(mapId, clientTick + DENIED_COOLDOWN_TICKS);
                        releaseMapTextures(mapId);
                    }
                    pumpRequestQueues();
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(ClientboundHdImageMultipartResponse.ID, (payload, context) -> {
            context.client().execute(() -> {
                if (!useNativeResMapImages) {
                    return;
                }
                int mapId = payload.mapId();
                int multipartId = payload.multipart();
                MultipartHdMapInfo info = pendingMultipart.getIfPresent(multipartId);
                if (info == null) {
                    return;
                }
                if (info.getSessionId() != currentSessionId || info.getMapGeneration() != mapGenerations.get(mapId)) {
                    pendingMultipart.invalidate(multipartId);
                    return;
                }
                long key = frameKey(mapId, info.getFrameIndex());
                inFlightDeadlines.put(key, clientTick + REQUEST_TIMEOUT_TICKS);

                byte[] data = payload.data();
                int index = payload.index();
                if (data.length > 0) {
                    info.put(index, data);
                }
                if (payload.end()) {
                    info.setLastIndex(index);
                }
                if (info.isCompleted()) {
                    pendingMultipart.invalidate(multipartId);
                    inFlightDeadlines.remove(key);
                    retryCounts.remove(key);
                    handleCompletedPng(info.getSessionId(), info.getMapGeneration(), mapId, info.getFrameIndex(), info.getTotalFrames(), info.complete());
                    pumpRequestQueues();
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(ClientboundImageUpdatedSignal.ID, (payload, context) -> {
            context.client().execute(() -> {
                for (int index : payload.indexes()) {
                    imageMapData.remove(index);
                }
                int signalFrameIndex = payload.frameIndex();
                if (signalFrameIndex >= 0) {
                    // Frame advance signal for animated maps
                    for (int mapId : payload.mapIds()) {
                        activeMapFrameIndex.put(mapId, signalFrameIndex);
                    }
                } else {
                    // Invalidation signal
                    for (int mapId : payload.mapIds()) {
                        mapGenerations.put(mapId, mapGenerations.get(mapId) + 1);
                        mapTotalFrames.remove(mapId);
                        deniedMapsUntilTick.remove(mapId);
                        activeMapFrameIndex.remove(mapId);
                        clearPendingForMap(mapId);
                        releaseMapTextures(mapId);
                        diskCache.invalidate(mapId);
                    }
                }
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(ClientboundImageMapDetailsResponse.ID, (payload, context) -> {
            context.client().execute(() -> {
                if (payload.width() > 0 && payload.height() > 0) {
                    imageMapData.put(payload.index(), Optional.of(new ImageMapData(payload.width(), payload.height(), payload.mapIds())));
                }
            });
        });
    }

    private void beginSession(Minecraft client, ClientPacketListener connection) {
        if (connection != null && connection == activeConnection) {
            return;
        }
        resetSessionState();
        activeConnection = connection;
        currentServerSupported.set(false);
        diskCache.openServer(HdDiskCache.resolveServerKey(client));
    }

    private void endSessionIfCurrent(ClientPacketListener handler) {
        // Ignore late DISCONNECT callbacks from a previous server after a proxy transfer
        if (activeConnection != null && activeConnection != handler) {
            return;
        }
        resetSessionState();
        activeConnection = null;
        currentServerSupported.set(false);
        diskCache.closeServer();
    }

    private void resetSessionState() {
        currentSessionId++;
        imageMapData.clear();
        activeMapFrameIndex.clear();
        pendingMultipart.invalidateAll();

        for (Map<Integer, Identifier> frameMap : loadedHdFrameTextures.values()) {
            for (Identifier id : frameMap.values()) {
                HdTextureManager.release(id);
            }
        }
        loadedHdFrameTextures.clear();

        for (int mapId : new IntOpenHashSet(loadedHdImages.keySet())) {
            Optional<Identifier> id = loadedHdImages.remove(mapId);
            if (id != null && id.isPresent()) {
                HdTextureManager.release(id.get());
            }
        }

        priorityQueue.clear();
        prefetchQueue.clear();
        queuedKeys.clear();
        inFlightDeadlines.clear();
        retryCounts.clear();
        delayedRetries.clear();
        mapGenerations.clear();
        mapTotalFrames.clear();
        deniedMapsUntilTick.clear();
        loadingFromDisk.clear();

        DecodedFrame stale;
        while ((stale = decodedQueue.poll()) != null) {
            stale.image.close();
        }
    }

    private void releaseMapTextures(int mapId) {
        Map<Integer, Identifier> frameMap = loadedHdFrameTextures.remove(mapId);
        if (frameMap != null) {
            for (Identifier id : frameMap.values()) {
                HdTextureManager.release(id);
            }
        }
        Optional<Identifier> id = loadedHdImages.remove(mapId);
        if (id != null && id.isPresent()) {
            HdTextureManager.release(id.get());
        }
    }

    private void onClientTick(Minecraft client) {
        clientTick++;

        // 1. Upload decoded textures to GPU within the per-tick pixel budget
        long pixelsUploaded = 0L;
        int uploadedCount = 0;
        DecodedFrame frame;
        while ((uploadedCount == 0 || pixelsUploaded < UPLOAD_PIXEL_BUDGET_PER_TICK) && (frame = decodedQueue.poll()) != null) {
            if (frame.sessionId != currentSessionId || frame.mapGeneration != mapGenerations.get(frame.mapId)) {
                frame.image.close();
                continue;
            }
            long key = frameKey(frame.mapId, frame.frameIndex);
            loadingFromDisk.remove(key);
            retryCounts.remove(key);

            Identifier id = Identifier.fromNamespaceAndPath("imageframe", "hdmap_" + frame.mapId + "_f" + frame.frameIndex);
            try {
                HdTextureManager.register(id, frame.image);
            } catch (Throwable t) {
                LOGGER.error("[ImageFrame] Error uploading HD texture for map {} frame {}: ", frame.mapId, frame.frameIndex, t);
                handleFrameLoadFailure(frame.mapId, frame.frameIndex);
                continue;
            }

            pixelsUploaded += (long) frame.width * frame.height;
            uploadedCount++;

            Map<Integer, Identifier> frameMap = loadedHdFrameTextures.computeIfAbsent(frame.mapId, k -> new HashMap<>());
            frameMap.put(frame.frameIndex, id);
            loadedHdImages.put(frame.mapId, Optional.of(id));

            // Pre-fetch remaining frames of animated GIFs starting from the currently active frame
            if (frame.totalFrames > 1) {
                mapTotalFrames.put(frame.mapId, frame.totalFrames);
                if (frameMap.size() < frame.totalFrames) {
                    int start = Math.floorMod(activeMapFrameIndex.get(frame.mapId), frame.totalFrames);
                    for (int offset = 0; offset < frame.totalFrames; offset++) {
                        int f = (start + offset) % frame.totalFrames;
                        if (!frameMap.containsKey(f)) {
                            enqueueRequest(frame.mapId, f, false);
                        }
                    }
                }
            }
        }

        // 2. Promote due delayed retries back to the queue
        if (!delayedRetries.isEmpty()) {
            ObjectIterator<Long2LongMap.Entry> retryIt = delayedRetries.long2LongEntrySet().fastIterator();
            while (retryIt.hasNext()) {
                Long2LongMap.Entry entry = retryIt.next();
                if (clientTick >= entry.getLongValue()) {
                    long key = entry.getLongKey();
                    retryIt.remove();
                    enqueueRequest(keyMapId(key), keyFrameIndex(key), keyFrameIndex(key) == 0);
                }
            }
        }

        // 3. Check in-flight request timeouts and schedule backoff retries
        if (!inFlightDeadlines.isEmpty()) {
            ObjectIterator<Long2LongMap.Entry> inFlightIt = inFlightDeadlines.long2LongEntrySet().fastIterator();
            while (inFlightIt.hasNext()) {
                Long2LongMap.Entry entry = inFlightIt.next();
                if (clientTick >= entry.getLongValue()) {
                    long key = entry.getLongKey();
                    inFlightIt.remove();
                    int retries = retryCounts.get(key);
                    if (retries < MAX_RETRIES) {
                        retryCounts.put(key, retries + 1);
                        delayedRetries.put(key, clientTick + (40L << retries));
                    } else {
                        retryCounts.remove(key);
                        if (keyFrameIndex(key) == 0) {
                            int mapId = keyMapId(key);
                            loadedHdImages.remove(mapId);
                            deniedMapsUntilTick.put(mapId, clientTick + TIMEOUT_COOLDOWN_TICKS);
                        }
                    }
                }
            }
        }

        // 4. Pump queued network requests up to MAX_IN_FLIGHT
        pumpRequestQueues();
    }

    private void pumpRequestQueues() {
        if (priorityQueue.isEmpty() && prefetchQueue.isEmpty()) {
            return;
        }
        if (!(currentServerSupported.get() || ClientPlayNetworking.canSend(ServerboundHdImageRequest.ID))) {
            return;
        }
        while (inFlightDeadlines.size() < MAX_IN_FLIGHT) {
            Long next = !priorityQueue.isEmpty() ? priorityQueue.pollFirst() : prefetchQueue.pollFirst();
            if (next == null) {
                break;
            }
            long key = next;
            queuedKeys.remove(key);

            if (!useNativeResMapImages) {
                continue;
            }
            int mapId = keyMapId(key);
            int frameIndex = keyFrameIndex(key);
            if (deniedMapsUntilTick.get(mapId) > clientTick) {
                continue;
            }
            Map<Integer, Identifier> frameMap = loadedHdFrameTextures.get(mapId);
            if (frameMap != null && frameMap.containsKey(frameIndex)) {
                continue;
            }

            ClientPlayNetworking.send(new ServerboundHdImageRequest(mapId, frameIndex));
            inFlightDeadlines.put(key, clientTick + REQUEST_TIMEOUT_TICKS);
        }
    }

    private void enqueueRequest(int mapId, int frameIndex, boolean highPriority) {
        long key = frameKey(mapId, frameIndex);
        if (queuedKeys.contains(key) || inFlightDeadlines.containsKey(key)
                || delayedRetries.containsKey(key) || loadingFromDisk.contains(key)) {
            return;
        }
        Map<Integer, Identifier> frameMap = loadedHdFrameTextures.get(mapId);
        if (frameMap != null && frameMap.containsKey(frameIndex)) {
            return;
        }
        queuedKeys.add(key);
        if (highPriority) {
            priorityQueue.addLast(key);
        } else {
            prefetchQueue.addLast(key);
        }
    }

    private void handleCompletedPng(long sessionId, int mapGeneration, int mapId, int frameIndex, int totalFrames, byte[] pngBytes) {
        if (sessionId != currentSessionId || mapGeneration != mapGenerations.get(mapId)) {
            return;
        }
        if (pngBytes == null || pngBytes.length == 0) {
            handleFrameLoadFailure(mapId, frameIndex);
            return;
        }
        if (totalFrames == 1 && frameIndex == 0) {
            long colorsHash = computeCurrentColorsHash(mapId);
            if (colorsHash != HdDiskCache.NO_HASH) {
                diskCache.saveAsync(mapId, colorsHash, pngBytes);
            }
        }
        submitAsyncDecode(sessionId, mapGeneration, mapId, frameIndex, totalFrames, pngBytes);
    }

    private void submitAsyncDecode(long sessionId, int mapGeneration, int mapId, int frameIndex, int totalFrames, byte[] pngBytes) {
        DECODE_EXECUTOR.execute(() -> {
            if (sessionId != currentSessionId) {
                return;
            }
            try {
                NativeImage nativeImage = NativeImage.read(pngBytes);
                if (sessionId != currentSessionId) {
                    nativeImage.close();
                    return;
                }
                decodedQueue.add(new DecodedFrame(sessionId, mapGeneration, mapId, frameIndex, totalFrames,
                        nativeImage, nativeImage.getWidth(), nativeImage.getHeight()));
            } catch (Throwable t) {
                LOGGER.error("[ImageFrame] Error decoding HD image for map {} frame {}: ", mapId, frameIndex, t);
                Minecraft.getInstance().execute(() -> {
                    if (sessionId == currentSessionId && mapGeneration == mapGenerations.get(mapId)) {
                        handleFrameLoadFailure(mapId, frameIndex);
                    }
                });
            }
        });
    }

    private void handleFrameLoadFailure(int mapId, int frameIndex) {
        if (frameIndex == 0) {
            Map<Integer, Identifier> frameMap = loadedHdFrameTextures.get(mapId);
            if (frameMap == null || frameMap.isEmpty()) {
                loadedHdImages.remove(mapId);
                deniedMapsUntilTick.put(mapId, clientTick + TIMEOUT_COOLDOWN_TICKS);
            }
        }
    }

    private void clearPendingForMap(int mapId) {
        priorityQueue.removeIf(k -> keyMapId(k) == mapId);
        prefetchQueue.removeIf(k -> keyMapId(k) == mapId);
        queuedKeys.removeIf(k -> keyMapId(k) == mapId);
        loadingFromDisk.removeIf(k -> keyMapId(k) == mapId);

        ObjectIterator<Long2LongMap.Entry> inFlightIt = inFlightDeadlines.long2LongEntrySet().fastIterator();
        while (inFlightIt.hasNext()) {
            if (keyMapId(inFlightIt.next().getLongKey()) == mapId) {
                inFlightIt.remove();
            }
        }
        ObjectIterator<Long2LongMap.Entry> retryIt = delayedRetries.long2LongEntrySet().fastIterator();
        while (retryIt.hasNext()) {
            if (keyMapId(retryIt.next().getLongKey()) == mapId) {
                retryIt.remove();
            }
        }
        retryCounts.long2IntEntrySet().removeIf(e -> keyMapId(e.getLongKey()) == mapId);
    }

    private static long computeCurrentColorsHash(int mapId) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return HdDiskCache.NO_HASH;
        }
        MapItemSavedData data = level.getMapData(new MapId(mapId));
        if (data == null) {
            return HdDiskCache.NO_HASH;
        }
        return HdDiskCache.hashColors(data.colors);
    }

    private static long frameKey(int mapId, int frameIndex) {
        return (((long) mapId) << 32) | (frameIndex & 0xFFFFFFFFL);
    }

    private static int keyMapId(long key) {
        return (int) (key >>> 32);
    }

    private static int keyFrameIndex(long key) {
        return (int) key;
    }

    public Identifier getOrRequestLoadedHdMap(int mapId) {
        Map<Integer, Identifier> frameMap = loadedHdFrameTextures.get(mapId);
        if (frameMap != null && !frameMap.isEmpty()) {
            int activeFrame = activeMapFrameIndex.get(mapId);
            Identifier id = frameMap.get(activeFrame);
            if (id != null) {
                return id;
            }
            if (activeFrame >= 0 && activeFrame < mapTotalFrames.get(mapId)) {
                enqueueRequest(mapId, activeFrame, true);
                pumpRequestQueues();
            }
            // Fall back to the closest loaded frame <= activeFrame (or highest loaded frame)
            int bestIndex = Integer.MIN_VALUE;
            Identifier bestId = null;
            int highestIndex = Integer.MIN_VALUE;
            Identifier highestId = null;
            for (Map.Entry<Integer, Identifier> entry : frameMap.entrySet()) {
                int idx = entry.getKey();
                if (idx <= activeFrame && idx > bestIndex) {
                    bestIndex = idx;
                    bestId = entry.getValue();
                }
                if (idx > highestIndex) {
                    highestIndex = idx;
                    highestId = entry.getValue();
                }
            }
            return bestId != null ? bestId : highestId;
        }

        Optional<Identifier> result = loadedHdImages.get(mapId);
        if (result == null) {
            if (deniedMapsUntilTick.get(mapId) > clientTick) {
                return null;
            }
            if (currentServerSupported.get() || ClientPlayNetworking.canSend(ServerboundHdImageRequest.ID)) {
                loadedHdImages.put(mapId, Optional.empty());
                long colorsHash = computeCurrentColorsHash(mapId);
                Path cachedFile = diskCache.lookup(mapId, colorsHash);
                if (cachedFile != null) {
                    long key = frameKey(mapId, 0);
                    long sessionId = currentSessionId;
                    int mapGen = mapGenerations.get(mapId);
                    loadingFromDisk.add(key);
                    diskCache.touchAsync(cachedFile);
                    DECODE_EXECUTOR.execute(() -> {
                        if (sessionId != currentSessionId) {
                            return;
                        }
                        try {
                            byte[] bytes = Files.readAllBytes(cachedFile);
                            NativeImage nativeImage = NativeImage.read(bytes);
                            if (sessionId != currentSessionId) {
                                nativeImage.close();
                                return;
                            }
                            decodedQueue.add(new DecodedFrame(sessionId, mapGen, mapId, 0, 1,
                                    nativeImage, nativeImage.getWidth(), nativeImage.getHeight()));
                        } catch (Throwable t) {
                            diskCache.deleteCorruptAsync(mapId, cachedFile);
                            Minecraft.getInstance().execute(() -> {
                                if (sessionId == currentSessionId && mapGen == mapGenerations.get(mapId)) {
                                    loadingFromDisk.remove(key);
                                    enqueueRequest(mapId, 0, true);
                                    pumpRequestQueues();
                                }
                            });
                        }
                    });
                } else {
                    enqueueRequest(mapId, 0, true);
                    pumpRequestQueues();
                    LOGGER.debug("[ImageFrame] Queued HD Request for map {}", mapId);
                }
            }
            return null;
        }
        return result.orElse(null);
    }

    @SuppressWarnings("OptionalAssignedToNull")
    public ImageMapData getOrRequestImageMapData(int index) {
        Optional<ImageMapData> result = imageMapData.get(index);
        if (result == null) {
            if (currentServerSupported.get() || ClientPlayNetworking.canSend(ServerboundImageMapDetailsRequest.ID)) {
                ServerboundImageMapDetailsRequest request = new ServerboundImageMapDetailsRequest(index);
                ClientPlayNetworking.send(request);
                imageMapData.put(index, Optional.empty());
            }
            return null;
        }
        return result.orElse(null);
    }

    private static net.minecraft.client.gui.components.toasts.ToastManager getToastManager(Minecraft client) {
        try {
            Object gui = client.gui;
            try {
                return (net.minecraft.client.gui.components.toasts.ToastManager) gui.getClass().getMethod("toastManager").invoke(gui);
            } catch (NoSuchMethodException e) {
                return (net.minecraft.client.gui.components.toasts.ToastManager) gui.getClass().getMethod("getToastManager").invoke(gui);
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
