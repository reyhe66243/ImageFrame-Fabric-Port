package com.loohp.imageframe.fabric.network;

import com.loohp.imageframe.fabric.FabricImageMapManager;
import com.loohp.imageframe.fabric.FabricImageMapManager.FabricImageMap;
import com.loohp.imageframe.fabric.ImageFrameMod;
import com.loohp.imageframe.fabric.nms.FabricMapHelper;
import com.loohp.imageframe.fabric.payload.*;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles all ImageFrame HD protocol networking on the server side.
 * Compatible with the official ImageFrameClient mod.
 */
public class ImageFrameNetworkHandler {

    private static final int MAX_PAYLOAD_SIZE = 900_000; // ~900KB per packet chunk
    private static final Set<UUID> hdClients = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger multipartIdCounter = new AtomicInteger(0);

    /**
     * Register all payload types. Must be called during ModInitializer.onInitialize().
     */
    public static void registerPayloads() {
        PayloadTypeRegistry.clientboundPlay().register(ClientboundAcknowledgement.ID, ClientboundAcknowledgement.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ServerboundAcknowledgement.ID, ServerboundAcknowledgement.CODEC);

        PayloadTypeRegistry.serverboundPlay().register(ServerboundHdImageRequest.ID, ServerboundHdImageRequest.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ClientboundHdImageResponse.ID, ClientboundHdImageResponse.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ClientboundHdImageMultipartResponse.ID, ClientboundHdImageMultipartResponse.CODEC);

        PayloadTypeRegistry.clientboundPlay().register(ClientboundImageUpdatedSignal.ID, ClientboundImageUpdatedSignal.CODEC);

        PayloadTypeRegistry.serverboundPlay().register(ServerboundImageMapDetailsRequest.ID, ServerboundImageMapDetailsRequest.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ClientboundImageMapDetailsResponse.ID, ClientboundImageMapDetailsResponse.CODEC);
    }

    /**
     * Register server-side packet handlers. Must be called during ModInitializer.onInitialize().
     */
    public static void registerServerHandlers() {
        // Handle handshake acknowledgement from client
        ServerPlayNetworking.registerGlobalReceiver(ServerboundAcknowledgement.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            hdClients.add(player.getUUID());
            ImageFrameMod.LOGGER.info("[ImageFrame] Player {} has ImageFrame HD client mod.", player.getScoreboardName());
        });

        // Handle HD image requests
        ServerPlayNetworking.registerGlobalReceiver(ServerboundHdImageRequest.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            handleHdImageRequest(payload, player);
        });

        // Handle image map details requests
        ServerPlayNetworking.registerGlobalReceiver(ServerboundImageMapDetailsRequest.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            int index = payload.index();
            handleImageMapDetailsRequest(player, index);
        });

        // Clean up on disconnect
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            hdClients.remove(handler.getPlayer().getUUID());
            server.execute(() -> FabricImageMapManager.refreshOnlinePlayersSnapshot(server.getPlayerList()));
        });

        // Send handshake on join only if client supports the custom channel
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            FabricImageMapManager.refreshOnlinePlayersSnapshot(server.getPlayerList());
            ServerPlayer player = handler.getPlayer();
            if (ServerPlayNetworking.canSend(player, ClientboundAcknowledgement.ID)) {
                long handshakeId = ThreadLocalRandom.current().nextLong();
                ServerPlayNetworking.send(player, new ClientboundAcknowledgement(handshakeId));
            }
        });
    }

    private static void handleHdImageRequest(ServerboundHdImageRequest payload, ServerPlayer player) {
        int mapId = payload.mapId();
        int reqFrameIndex = payload.frameIndex();

        FabricImageMapManager manager = FabricImageMapManager.getInstance();
        FabricImageMap map = manager.getMapByMapId(mapId);

        if (map == null || map.deleted) {
            ServerPlayNetworking.send(player, new ClientboundHdImageResponse(mapId, false, new byte[0], Optional.empty(), reqFrameIndex, 1));
            return;
        }

        int tileIndex = manager.getTileIndex(map, mapId);
        if (tileIndex < 0) {
            ServerPlayNetworking.send(player, new ClientboundHdImageResponse(mapId, false, new byte[0], Optional.empty(), reqFrameIndex, 1));
            return;
        }

        // Determine the PNG filename
        String pngFilename;
        int numFrames = 1;
        int frameIndex = reqFrameIndex;

        if (map.isAnimated) {
            java.util.List<byte[][]> frames = map.framesColors;
            numFrames = (frames != null && !frames.isEmpty())
                    ? frames.size()
                    : Math.max(1, map.frameCount);
            if (reqFrameIndex < 0 || reqFrameIndex >= numFrames) {
                ServerPlayNetworking.send(player, new ClientboundHdImageResponse(mapId, false, new byte[0], Optional.empty(), reqFrameIndex, numFrames));
                return;
            }
            pngFilename = (tileIndex * numFrames + frameIndex) + ".png";
        } else {
            if (reqFrameIndex != 0) {
                ServerPlayNetworking.send(player, new ClientboundHdImageResponse(mapId, false, new byte[0], Optional.empty(), reqFrameIndex, 1));
                return;
            }
            frameIndex = 0;
            pngFilename = tileIndex + ".png";
        }

        File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
        File mapFolder = new File(dataFolder, String.valueOf(map.index));
        File pngFile = new File(mapFolder, pngFilename);
        final int finalFrameIndex = frameIndex;
        final int finalNumFrames = numFrames;
        final UUID playerUuid = player.getUUID();
        final net.minecraft.server.MinecraftServer server = ((net.minecraft.server.level.ServerLevel) player.level()).getServer();

        com.loohp.platformscheduler.Scheduler.runTaskAsynchronously(null, () -> {
            byte[] imageData = null;
            if (!map.deleted && pngFile.exists()) {
                try {
                    imageData = Files.readAllBytes(pngFile.toPath());
                } catch (IOException e) {
                    ImageFrameMod.LOGGER.error("[ImageFrame] Error reading HD image file: ", e);
                }
            }
            final byte[] finalData = imageData;
            server.execute(() -> {
                ServerPlayer livePlayer = server.getPlayerList().getPlayer(playerUuid);
                if (livePlayer != player) {
                    return;
                }
                if (map.deleted || finalData == null || finalData.length == 0) {
                    ServerPlayNetworking.send(livePlayer, new ClientboundHdImageResponse(mapId, false, new byte[0], Optional.empty(), finalFrameIndex, finalNumFrames));
                    return;
                }

                if (finalData.length <= MAX_PAYLOAD_SIZE) {
                    ServerPlayNetworking.send(livePlayer, new ClientboundHdImageResponse(mapId, true, finalData, Optional.empty(), finalFrameIndex, finalNumFrames));
                } else {
                    int multipartId = multipartIdCounter.incrementAndGet();
                    int totalChunks = (int) Math.ceil((double) finalData.length / MAX_PAYLOAD_SIZE);

                    byte[] firstChunk = new byte[Math.min(MAX_PAYLOAD_SIZE, finalData.length)];
                    System.arraycopy(finalData, 0, firstChunk, 0, firstChunk.length);
                    ServerPlayNetworking.send(livePlayer, new ClientboundHdImageResponse(mapId, true, firstChunk, Optional.of(multipartId), finalFrameIndex, finalNumFrames));

                    for (int i = 1; i < totalChunks; i++) {
                        int offset = i * MAX_PAYLOAD_SIZE;
                        int length = Math.min(MAX_PAYLOAD_SIZE, finalData.length - offset);
                        byte[] chunk = new byte[length];
                        System.arraycopy(finalData, offset, chunk, 0, length);
                        boolean isLast = (i == totalChunks - 1);
                        ServerPlayNetworking.send(livePlayer, new ClientboundHdImageMultipartResponse(mapId, multipartId, i, chunk, isLast));
                    }
                }
            });
        });
    }

    private static void handleImageMapDetailsRequest(ServerPlayer player, int index) {
        FabricImageMapManager manager = FabricImageMapManager.getInstance();
        FabricImageMap map = manager.getMapByIndex(index);

        if (map == null || map.deleted) {
            // Send empty/invalid response
            ServerPlayNetworking.send(player, new ClientboundImageMapDetailsResponse(index, 0, 0, new IntArrayList()));
            return;
        }

        IntList mapIds = new IntArrayList(map.mapIds);
        ServerPlayNetworking.send(player, new ClientboundImageMapDetailsResponse(index, map.width, map.height, mapIds));

        if (map.framesColors != null && !map.framesColors.isEmpty()) {
            int frameIdx = Math.max(0, Math.min(map.currentFrameIndex, map.framesColors.size() - 1));
            byte[][] frameColors = map.framesColors.get(frameIdx);
            if (frameColors != null) {
                int tiles = Math.min(map.mapIds.size(), frameColors.length);
                for (int i = 0; i < tiles; i++) {
                    byte[] colors = frameColors[i];
                    if (colors != null && colors.length == FabricMapHelper.COLOR_ARRAY_LENGTH) {
                        FabricMapHelper.sendPacket(player, FabricMapHelper.createMapPacket(map.mapIds.get(i), colors, Collections.emptyList()));
                    }
                }
            }
        }
    }

    public static void clearSessionState() {
        hdClients.clear();
    }

    /**
     * Returns true if the given player has the ImageFrame HD client mod.
     */
    public static boolean isHdClient(UUID playerUuid) {
        return hdClients.contains(playerUuid);
    }

    /**
     * Broadcast an image update signal to all connected HD clients.
     * Call this when a map is created, refreshed, or deleted.
     */
    public static void broadcastImageUpdate(FabricImageMap map) {
        if (map == null) return;

        IntSet indexes = new IntOpenHashSet();
        indexes.add(map.index);

        IntSet mapIds = new IntOpenHashSet(map.mapIds);

        ClientboundImageUpdatedSignal signal = new ClientboundImageUpdatedSignal(indexes, mapIds);

        try {
            net.minecraft.server.players.PlayerList playerList = FabricImageMapManager.getPlayerListSourceStatic();
            if (playerList != null) {
                for (ServerPlayer player : playerList.getPlayers()) {
                    if (hdClients.contains(player.getUUID())) {
                        ServerPlayNetworking.send(player, signal);
                    }
                }
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error broadcasting image update: ", e);
        }
    }

    /**
     * Broadcast an animation frame update to all connected HD clients.
     */
    public static void broadcastFrameUpdate(FabricImageMap map, int frameIndex) {
        if (map == null) return;

        IntSet mapIds = new IntOpenHashSet(map.mapIds);
        ClientboundImageUpdatedSignal signal = new ClientboundImageUpdatedSignal(new IntOpenHashSet(), mapIds, frameIndex);

        try {
            for (ServerPlayer player : FabricImageMapManager.getOnlinePlayersSnapshot()) {
                if (hdClients.contains(player.getUUID())) {
                    ServerPlayNetworking.send(player, signal);
                }
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error broadcasting frame update: ", e);
        }
    }
}
