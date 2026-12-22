package com.loohp.imageframe.fabric;

import com.loohp.imageframe.fabric.language.FabricLanguageManager;
import com.loohp.imageframe.fabric.nms.FabricMapHelper;
import com.loohp.imageframe.fabric.utils.FabricMapColorPalette;
import com.loohp.imageframe.utils.GifReader;
import com.loohp.imageframe.utils.SizeLimitedByteArrayOutputStream;
import com.loohp.platformscheduler.Scheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.AABB;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.net.URLConnection;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public class FabricImageMapManager {

    public static class FabricImageMap {
        public int index;
        public String name;
        public String url;
        public int width;
        public int height;
        public List<Integer> mapIds;
        public UUID owner;
        public String dithering;
        public boolean isCombined;
        public long creationDate;

        // Animation metadata if it is a GIF
        public volatile boolean isAnimated;
        public volatile int frameCount = 1;
        public volatile List<byte[][]> framesColors; // Frame list, each frame has [tileIndex][colorBytes]
        public volatile List<Integer> framesDelays; // Delays in ms
        public volatile int currentFrameIndex = 0;
        public volatile long lastFrameUpdate = 0;
        public volatile boolean isPaused = false;

        // Transient (not persisted): empty maps consumed on creation, refunded if the creation fails
        public int consumedEmptyMaps = 0;
        public volatile boolean deleted = false;
    }

    public static class PlayerSelection {
        public ItemFrame corner1;
        public ItemFrame corner2;
        public float yaw = 0F;
        public boolean active = false;
    }

    private static FabricImageMapManager instance;
    private final Map<String, FabricImageMap> maps = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerSelection> selections = new ConcurrentHashMap<>();
    private final Set<UUID> invisibleFrames = ConcurrentHashMap.newKeySet();

    public static FabricImageMapManager getInstance() {
        if (instance == null) {
            instance = new FabricImageMapManager();
        }
        return instance;
    }

    private FabricImageMapManager() {
        loadInvisibleFrames();
        loadMaps();

        // Start periodic animation updater (GIFs)
        Scheduler.runTaskAsynchronously(null, this::runAnimationLoop);
    }

    private void loadInvisibleFrames() {
        try {
            File file = new File(ImageFrameMod.instance.getConfigFolder(), "invisible_frames.json");
            if (file.exists()) {
                try (java.io.BufferedReader br = java.nio.file.Files.newBufferedReader(file.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                    com.google.gson.JsonArray arr = new com.google.gson.Gson().fromJson(br, com.google.gson.JsonArray.class);
                    if (arr != null) {
                        for (com.google.gson.JsonElement elem : arr) {
                            try {
                                invisibleFrames.add(UUID.fromString(elem.getAsString()));
                            } catch (Exception e) {
                                ImageFrameMod.LOGGER.warn("[ImageFrame] Skipping invalid UUID in invisible_frames.json: {}", elem);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error loading invisible_frames.json: ", e);
        }
    }

    private static void writeJsonAtomically(File targetFile, com.google.gson.JsonElement json) throws Exception {
        Path target = targetFile.toPath();
        Path tmp = target.resolveSibling(targetFile.getName() + ".tmp");
        try {
            try (java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.OutputStreamWriter(Files.newOutputStream(tmp), java.nio.charset.StandardCharsets.UTF_8))) {
                pw.println(new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(json));
                pw.flush();
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    public synchronized void saveInvisibleFrames() {
        try {
            File file = new File(ImageFrameMod.instance.getConfigFolder(), "invisible_frames.json");
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (UUID uuid : invisibleFrames) {
                arr.add(uuid.toString());
            }
            writeJsonAtomically(file, arr);
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error saving invisible_frames.json: ", e);
        }
    }

    public Set<UUID> getInvisibleFrames() {
        return invisibleFrames;
    }

    public boolean isInvisibleFrame(UUID uuid) {
        return invisibleFrames.contains(uuid);
    }

    public void addInvisibleFrame(UUID uuid) {
        invisibleFrames.add(uuid);
        saveInvisibleFrames();
    }

    public void removeInvisibleFrame(UUID uuid) {
        invisibleFrames.remove(uuid);
        saveInvisibleFrames();
    }

    public void updateInvisibleItemFrame(ItemFrame itemFrame) {
        if (itemFrame == null || !itemFrame.isAlive()) return;
        ItemStack item = itemFrame.getItem();
        if (item.isEmpty()) {
            itemFrame.setInvisible(false);
            itemFrame.setGlowingTag(ImageFrameMod.instance.isGlowEmptyFrames());
        } else {
            itemFrame.setInvisible(true);
            itemFrame.setGlowingTag(false);
        }
    }

    public static boolean isInvisibleItemFrame(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        net.minecraft.world.item.component.CustomData customData = stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        if (customData == null) return false;
        net.minecraft.nbt.CompoundTag tag = customData.copyTag();
        if (tag.contains("invisible")) {
            return tag.getBoolean("invisible").orElse(false) || tag.getByte("invisible").orElse((byte) 0) > 0;
        }
        if (tag.contains("PublicBukkitValues")) {
            net.minecraft.nbt.CompoundTag pdc = tag.getCompound("PublicBukkitValues").orElse(null);
            if (pdc != null && pdc.contains("imageframe:invisible")) {
                return pdc.getByte("imageframe:invisible").orElse((byte) 0) > 0;
            }
        }
        return false;
    }

    public void setSelectionActive(UUID uuid, boolean active) {
        PlayerSelection selection = selections.computeIfAbsent(uuid, k -> new PlayerSelection());
        selection.active = active;
        if (!active) {
            // Turning the mode off cancels the pending selection
            selection.corner1 = null;
            selection.corner2 = null;
        } else if (selection.corner1 != null && selection.corner2 != null) {
            // A previous selection was already completed: start a fresh one on the next click
            selection.corner1 = null;
            selection.corner2 = null;
        }
    }

    public boolean isSelectionActive(UUID uuid) {
        PlayerSelection selection = selections.get(uuid);
        return selection != null && selection.active;
    }

    public PlayerSelection getSelection(UUID uuid) {
        return selections.get(uuid);
    }

    public void clearSelection(UUID uuid) {
        selections.remove(uuid);
    }

    public boolean deleteMap(FabricImageMap map) {
        if (map == null) {
            return false;
        }
        map.deleted = true;
        maps.remove(map.name.toLowerCase(), map);
        deleteMapFolder(map);
        return true;
    }

    private synchronized int allocateNextIndex() {
        int nextIndex = 0;
        File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
        while (true) {
            if (!new File(dataFolder, String.valueOf(nextIndex)).exists()) {
                boolean inUse = false;
                for (FabricImageMap m : maps.values()) {
                    if (m.index == nextIndex) {
                        inUse = true;
                        break;
                    }
                }
                if (!inUse) {
                    new File(dataFolder, String.valueOf(nextIndex)).mkdirs();
                    return nextIndex;
                }
            }
            nextIndex++;
        }
    }

    public static boolean isHttpOrHttpsUrl(String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            return scheme != null
                    && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    && uri.getHost() != null
                    && !uri.getHost().isBlank();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isUrlAllowed(String url) {
        if (!isHttpOrHttpsUrl(url)) {
            return false;
        }
        if (ImageFrameMod.instance == null || !ImageFrameMod.instance.isRestrictImageUrl()) {
            return true;
        }
        String lowerUrl = url.trim().toLowerCase(Locale.ROOT);
        for (String rawPrefix : ImageFrameMod.instance.getImageUrlWhitelist()) {
            if (rawPrefix == null) {
                continue;
            }
            String prefix = rawPrefix.trim().toLowerCase(Locale.ROOT);
            if (prefix.isEmpty() || !lowerUrl.startsWith(prefix)) {
                continue;
            }
            if (prefix.endsWith("/") || lowerUrl.length() == prefix.length()) {
                return true;
            }
            char next = lowerUrl.charAt(prefix.length());
            if (next == '/' || next == '?' || next == '#' || next == ':') {
                return true;
            }
        }
        return false;
    }

    public Map<String, FabricImageMap> getMaps() {
        return maps;
    }

    public FabricImageMap getMap(String name) {
        return maps.get(name.toLowerCase());
    }

    /**
     * Find a map by its storage index.
     */
    public FabricImageMap getMapByIndex(int index) {
        for (FabricImageMap map : maps.values()) {
            if (map.index == index) {
                return map;
            }
        }
        return null;
    }

    /**
     * Find the map that contains a specific Minecraft map ID.
     */
    public FabricImageMap getMapByMapId(int mapId) {
        for (FabricImageMap map : maps.values()) {
            if (map.mapIds.contains(mapId)) {
                return map;
            }
        }
        return null;
    }

    /**
     * Get the tile index of a specific map ID within its parent ImageMap.
     */
    public int getTileIndex(FabricImageMap map, int mapId) {
        return map.mapIds.indexOf(mapId);
    }

    private MapItemSavedData getOrCreateMapData(ServerLevel level, int id) {
        MapId mapId = new MapId(id);
        MapItemSavedData data = level.getMapData(mapId);
        if (data == null) {
            data = MapItemSavedData.createFresh(0, 0, (byte) 3, false, false, level.dimension());
            level.setMapData(mapId, data);
        }
        return data;
    }

    public synchronized void saveMapData(FabricImageMap map) {
        try {
            File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
            File folder = new File(dataFolder, String.valueOf(map.index));
            folder.mkdirs();

            File dataFile = new File(folder, "data.json");
            com.google.gson.JsonObject json = new com.google.gson.JsonObject();
            json.addProperty("type", map.isAnimated ? "imageframe:url_animated" : "imageframe:url_static");
            json.addProperty("index", map.index);
            json.addProperty("name", map.name);
            json.addProperty("url", map.url);
            json.addProperty("width", map.width);
            json.addProperty("height", map.height);
            json.addProperty("ditheringType", map.dithering);
            json.addProperty("creationTime", map.creationDate);
            json.addProperty("creator", map.owner.toString());
            json.addProperty("isCombined", map.isCombined);

            com.google.gson.JsonArray mapDataArray = new com.google.gson.JsonArray();
            if (map.isAnimated) {
                int u = 0;
                List<byte[][]> frames = map.framesColors;
                int numFrames = (frames != null && !frames.isEmpty())
                        ? frames.size()
                        : Math.max(1, map.frameCount);
                for (int i = 0; i < map.mapIds.size(); i++) {
                    int id = map.mapIds.get(i);
                    com.google.gson.JsonObject obj = new com.google.gson.JsonObject();
                    obj.addProperty("mapid", id);
                    com.google.gson.JsonArray framesArray = new com.google.gson.JsonArray();
                    for (int f = 0; f < numFrames; f++) {
                        framesArray.add(u + ".png");
                        u++;
                    }
                    obj.add("images", framesArray);
                    obj.add("markers", new com.google.gson.JsonArray());
                    mapDataArray.add(obj);
                }
            } else {
                for (int i = 0; i < map.mapIds.size(); i++) {
                    int id = map.mapIds.get(i);
                    com.google.gson.JsonObject obj = new com.google.gson.JsonObject();
                    obj.addProperty("mapid", id);
                    obj.addProperty("image", i + ".png");
                    obj.add("markers", new com.google.gson.JsonArray());
                    mapDataArray.add(obj);
                }
            }
            json.add("mapdata", mapDataArray);

            List<Integer> delays = map.framesDelays;
            if (map.isAnimated && delays != null && !delays.isEmpty()) {
                com.google.gson.JsonArray delaysArray = new com.google.gson.JsonArray();
                for (Integer delay : delays) {
                    delaysArray.add(delay != null ? delay : 50);
                }
                json.add("delays", delaysArray);
            }

            writeJsonAtomically(dataFile, json);
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error saving data.json for " + map.name + ": ", e);
        }
    }

    public synchronized void deleteMapFolder(FabricImageMap map) {
        try {
            File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
            File folder = new File(dataFolder, String.valueOf(map.index));
            if (folder.exists() && folder.isDirectory()) {
                File[] files = folder.listFiles();
                if (files != null) {
                    for (File file : files) {
                        file.delete();
                    }
                }
                folder.delete();
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error deleting map directory for " + map.name + ": ", e);
        }
    }

    private boolean tryLoadFromLocalFiles(FabricImageMap map) {
        File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
        File folder = new File(dataFolder, String.valueOf(map.index));
        if (!folder.exists() || !folder.isDirectory()) {
            return false;
        }

        File dataFile = new File(folder, "data.json");
        if (!dataFile.exists()) {
            return false;
        }

        try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(dataFile.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
            com.google.gson.JsonObject json = new com.google.gson.Gson().fromJson(reader, com.google.gson.JsonObject.class);
            if (json == null || !json.has("mapdata")) {
                return false;
            }

            com.google.gson.JsonArray mapDataArray = json.get("mapdata").getAsJsonArray();
            if (mapDataArray.isEmpty()) {
                return false;
            }

            String type = json.has("type") ? json.get("type").getAsString() : "";
            boolean animated = type.contains("animated");
            int tilesWide = Math.max(1, map.width);
            int tilesHigh = Math.max(1, map.height);
            int tileCount = Math.min(mapDataArray.size(), tilesWide * tilesHigh);

            if (animated) {
                com.google.gson.JsonObject firstTile = mapDataArray.get(0).getAsJsonObject();
                if (!firstTile.has("images")) {
                    return false;
                }
                com.google.gson.JsonArray firstTileImages = firstTile.get("images").getAsJsonArray();
                int numFrames = firstTileImages.size();
                if (numFrames == 0) {
                    return false;
                }

                List<List<File>> tileFiles = new ArrayList<>();
                for (int i = 0; i < tileCount; i++) {
                    com.google.gson.JsonObject tileObj = mapDataArray.get(i).getAsJsonObject();
                    if (!tileObj.has("images")) {
                        return false;
                    }
                    com.google.gson.JsonArray imagesArr = tileObj.get("images").getAsJsonArray();
                    if (imagesArr.size() != numFrames) {
                        return false;
                    }
                    List<File> files = new ArrayList<>();
                    for (int f = 0; f < numFrames; f++) {
                        File imgFile = new File(folder, imagesArr.get(f).getAsString());
                        if (!imgFile.exists()) {
                            return false;
                        }
                        files.add(imgFile);
                    }
                    tileFiles.add(files);
                }

                List<byte[][]> framesColors = new ArrayList<>(numFrames);
                BufferedImage combined = new BufferedImage(tilesWide * 128, tilesHigh * 128, BufferedImage.TYPE_INT_ARGB);
                for (int f = 0; f < numFrames; f++) {
                    Graphics2D g = combined.createGraphics();
                    try {
                        g.setComposite(java.awt.AlphaComposite.Src);
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                        for (int i = 0; i < tileCount; i++) {
                            File imgFile = tileFiles.get(i).get(f);
                            BufferedImage img = ImageIO.read(imgFile);
                            if (img == null) {
                                return false;
                            }
                            g.drawImage(img, (i % tilesWide) * 128, (i / tilesWide) * 128, 128, 128, null);
                        }
                    } finally {
                        g.dispose();
                    }
                    framesColors.add(FabricMapColorPalette.convertImageToTiles(combined, tilesWide, tilesHigh, map.dithering));
                }

                map.isAnimated = true;
                map.framesColors = new CopyOnWriteArrayList<>(framesColors);
                map.frameCount = Math.max(1, map.framesColors.size());
                List<Integer> delays = new ArrayList<>(numFrames);
                if (json.has("delays") && json.get("delays").isJsonArray()) {
                    com.google.gson.JsonArray delaysArr = json.get("delays").getAsJsonArray();
                    if (delaysArr.size() == numFrames) {
                        for (int f = 0; f < numFrames; f++) {
                            delays.add(delaysArr.get(f).getAsInt());
                        }
                    }
                }
                if (delays.size() != numFrames) {
                    delays.clear();
                    for (int f = 0; f < numFrames; f++) {
                        delays.add(50);
                    }
                }
                map.framesDelays = delays;
                return true;

            } else {
                List<File> files = new ArrayList<>();
                for (int i = 0; i < tileCount; i++) {
                    com.google.gson.JsonObject tileObj = mapDataArray.get(i).getAsJsonObject();
                    String imgName = tileObj.has("image") ? tileObj.get("image").getAsString() : (i + ".png");
                    File imgFile = new File(folder, imgName);
                    if (!imgFile.exists()) {
                        imgFile = new File(folder, i + ".png");
                        if (!imgFile.exists()) {
                            return false;
                        }
                    }
                    files.add(imgFile);
                }

                BufferedImage combined = new BufferedImage(tilesWide * 128, tilesHigh * 128, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = combined.createGraphics();
                try {
                    g.setComposite(java.awt.AlphaComposite.Src);
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    for (int i = 0; i < tileCount; i++) {
                        File imgFile = files.get(i);
                        BufferedImage img = ImageIO.read(imgFile);
                        if (img == null) {
                            return false;
                        }
                        g.drawImage(img, (i % tilesWide) * 128, (i / tilesWide) * 128, 128, 128, null);
                    }
                } finally {
                    g.dispose();
                }

                byte[][] frameTilesColors = FabricMapColorPalette.convertImageToTiles(combined, tilesWide, tilesHigh, map.dithering);
                map.isAnimated = false;
                map.framesColors = new CopyOnWriteArrayList<>();
                map.framesColors.add(frameTilesColors);
                map.frameCount = 1;
                List<Integer> delays = new ArrayList<>();
                delays.add(0);
                map.framesDelays = delays;
                return true;
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error trying to load map " + map.name + " from local files: ", e);
        }
        return false;
    }

    private void saveLocalPNGFiles(FabricImageMap map, List<BufferedImage> images) {
        if (images == null || images.isEmpty()) {
            return;
        }
        try {
            File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
            File folder = new File(dataFolder, String.valueOf(map.index));
            folder.mkdirs();

            int targetWidth = map.width * 128;
            int targetHeight = map.height * 128;

            List<BufferedImage> scaledFrames = new ArrayList<>(images.size());
            for (BufferedImage rawImg : images) {
                scaledFrames.add(scaleTo(rawImg, targetWidth, targetHeight));
            }

            int writtenCount = 0;
            if (map.isAnimated && scaledFrames.size() > 1) {
                int u = 0;
                for (int i = 0; i < map.mapIds.size(); i++) {
                    int x = i % map.width;
                    int y = i / map.width;
                    for (int f = 0; f < scaledFrames.size(); f++) {
                        BufferedImage scaled = scaledFrames.get(f);
                        BufferedImage tileImg = scaled.getSubimage(x * 128, y * 128, 128, 128);
                        File outFile = new File(folder, u + ".png");
                        ImageIO.write(tileImg, "png", outFile);
                        u++;
                    }
                }
                writtenCount = u;
            } else {
                BufferedImage scaled = scaledFrames.get(0);
                for (int i = 0; i < map.mapIds.size(); i++) {
                    int x = i % map.width;
                    int y = i / map.width;
                    BufferedImage tileImg = scaled.getSubimage(x * 128, y * 128, 128, 128);
                    File outFile = new File(folder, i + ".png");
                    ImageIO.write(tileImg, "png", outFile);
                }
                writtenCount = map.mapIds.size();
            }

            // Prune stale numbered PNGs left over from a longer previous animation
            File[] existingFiles = folder.listFiles();
            if (existingFiles != null) {
                for (File existing : existingFiles) {
                    String fname = existing.getName();
                    if (!fname.endsWith(".png")) {
                        continue;
                    }
                    try {
                        int idx = Integer.parseInt(fname.substring(0, fname.length() - 4));
                        if (idx >= writtenCount) {
                            existing.delete();
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error saving local PNG images for " + map.name + ": ", e);
        }
    }

    public synchronized void loadMaps() {
        File dataFolder = new File(ImageFrameMod.instance.getConfigFolder(), "data");
        dataFolder.mkdirs();

        maps.clear();
        File[] subfolders = dataFolder.listFiles();
        if (subfolders != null) {
            for (File folder : subfolders) {
                if (folder.isDirectory()) {
                    File dataFile = new File(folder, "data.json");
                    if (dataFile.exists()) {
                        try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(dataFile.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                            com.google.gson.JsonObject json = new com.google.gson.Gson().fromJson(reader, com.google.gson.JsonObject.class);
                            if (json == null) {
                                continue;
                            }

                            int index = json.has("index") ? json.get("index").getAsInt() : Integer.parseInt(folder.getName());
                            String name = json.has("name") ? json.get("name").getAsString() : folder.getName();
                            String url = json.has("url") ? json.get("url").getAsString() : "";
                            int width = json.has("width") ? json.get("width").getAsInt() : 1;
                            int height = json.has("height") ? json.get("height").getAsInt() : 1;
                            UUID creator = json.has("creator") ? UUID.fromString(json.get("creator").getAsString()) : UUID.randomUUID();
                            String dithering = json.has("ditheringType") ? json.get("ditheringType").getAsString() : "floyd-steinberg";
                            long creationTime = json.has("creationTime") ? json.get("creationTime").getAsLong() : System.currentTimeMillis();
                            String type = json.has("type") ? json.get("type").getAsString() : "";
                            boolean animated = type.contains("animated");
                            int frameCount = 1;

                            List<Integer> mapIds = new ArrayList<>();
                            if (json.has("mapdata")) {
                                com.google.gson.JsonArray mapDataArray = json.get("mapdata").getAsJsonArray();
                                if (animated && !mapDataArray.isEmpty()) {
                                    com.google.gson.JsonObject firstTile = mapDataArray.get(0).getAsJsonObject();
                                    if (firstTile.has("images") && firstTile.get("images").isJsonArray()) {
                                        frameCount = Math.max(1, firstTile.get("images").getAsJsonArray().size());
                                    }
                                }
                                for (com.google.gson.JsonElement elem : mapDataArray) {
                                    com.google.gson.JsonObject obj = elem.getAsJsonObject();
                                    if (obj.has("mapid")) {
                                        mapIds.add(obj.get("mapid").getAsInt());
                                    }
                                }
                            }

                            FabricImageMap map = new FabricImageMap();
                            map.index = index;
                            map.name = name;
                            map.url = url;
                            map.width = width;
                            map.height = height;
                            map.mapIds = mapIds;
                            map.owner = creator;
                            map.dithering = dithering;
                            map.isCombined = json.has("isCombined") ? json.get("isCombined").getAsBoolean() : false;
                            map.creationDate = creationTime;
                            map.isAnimated = animated;
                            map.frameCount = frameCount;

                            maps.put(name.toLowerCase(), map);
                        } catch (Exception e) {
                            ImageFrameMod.LOGGER.error("[ImageFrame] Error loading map in " + folder.getAbsolutePath() + ": ", e);
                        }
                    }
                }
            }
            ImageFrameMod.LOGGER.info("[ImageFrame] Successfully loaded " + maps.size() + " maps from the 'data' storage directory.");
        }

        // Load and process images asynchronously to update states and animations
        for (FabricImageMap map : maps.values()) {
            Scheduler.runTaskAsynchronously(null, () -> loadAndProcessImageAsync(map, false, null, null, 0));
        }
    }

    public void handleItemFrameInteraction(ServerPlayer player, ItemFrame itemFrame) {
        UUID uuid = player.getUUID();
        PlayerSelection selection = selections.computeIfAbsent(uuid, k -> new PlayerSelection());
        if (!selection.active) return;

        if (selection.corner1 == null) {
            selection.corner1 = itemFrame;
            player.sendSystemMessage(Component.literal("§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.corner1")));
        } else if (selection.corner2 == null) {
            selection.corner2 = itemFrame;
            selection.yaw = player.getYRot();
            player.sendSystemMessage(Component.literal("§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.corner2")));
            selection.active = false;

            // Calculate selected frames
            List<ItemFrame> frames = getSelectedFrames(player, selection.corner1, selection.corner2);
            if (frames.isEmpty()) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.invalid")));
                selection.corner1 = null;
                selection.corner2 = null;
            } else {
                player.sendSystemMessage(Component.literal("§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.success", getSelectionWidth(player, frames), getSelectionHeight(player, frames))));
            }
        } else {
            // The previous selection already had both corners: start a new one instead of ignoring the click
            selection.corner1 = itemFrame;
            selection.corner2 = null;
            player.sendSystemMessage(Component.literal("§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.corner1")));
        }
    }

    private float getSelectionYaw(ServerPlayer player) {
        if (player == null) {
            return 180F;
        }
        PlayerSelection sel = selections.get(player.getUUID());
        return (sel != null && sel.corner2 != null) ? sel.yaw : player.getYRot();
    }

    public List<ItemFrame> getSelectedFrames(ServerPlayer player, ItemFrame corner1, ItemFrame corner2) {
        if (corner1 == null || corner2 == null || !corner1.isAlive() || !corner2.isAlive()) {
            return Collections.emptyList();
        }
        if (!corner1.level().equals(corner2.level())) {
            return Collections.emptyList();
        }
        if (player != null && !corner1.level().equals(player.level())) {
            return Collections.emptyList();
        }

        Direction dir = corner1.getDirection();
        if (!corner2.getDirection().equals(dir)) {
            return Collections.emptyList();
        }
        int plane = FabricMapHelper.project(corner1.getPos(), dir);
        if (FabricMapHelper.project(corner2.getPos(), dir) != plane) {
            return Collections.emptyList();
        }

        ServerLevel level = (ServerLevel) corner1.level();
        AABB box = corner1.getBoundingBox().minmax(corner2.getBoundingBox());

        List<ItemFrame> frames = level.getEntitiesOfClass(ItemFrame.class, box);

        // Filter by the same item frame direction/plane and skip fixed or dead item frames
        frames.removeIf(f -> !f.isAlive()
                || !f.getDirection().equals(dir)
                || FabricMapHelper.isItemFrameFixed(f)
                || FabricMapHelper.project(f.getPos(), dir) != plane);
        if (frames.isEmpty()) {
            return Collections.emptyList();
        }

        // Sort frames from top to bottom, left to right using the player's viewing direction on floors/ceilings
        FabricMapHelper.GridOrientation orient = FabricMapHelper.getGridOrientation(dir, getSelectionYaw(player));
        Direction rowDir = orient.rowDir();
        Direction colDir = orient.colDir();

        int minRow = Integer.MAX_VALUE;
        int maxRow = Integer.MIN_VALUE;
        int minCol = Integer.MAX_VALUE;
        int maxCol = Integer.MIN_VALUE;
        for (ItemFrame f : frames) {
            BlockPos pos = f.getPos();
            int r = FabricMapHelper.project(pos, rowDir);
            int c = FabricMapHelper.project(pos, colDir);
            if (r < minRow) minRow = r;
            if (r > maxRow) maxRow = r;
            if (c < minCol) minCol = c;
            if (c > maxCol) maxCol = c;
        }

        int width = maxCol - minCol + 1;
        int height = maxRow - minRow + 1;
        if (width <= 0 || height <= 0 || (long) width * height != frames.size()) {
            return Collections.emptyList();
        }

        boolean[] seen = new boolean[width * height];
        for (ItemFrame f : frames) {
            BlockPos pos = f.getPos();
            int r = FabricMapHelper.project(pos, rowDir) - minRow;
            int c = FabricMapHelper.project(pos, colDir) - minCol;
            if (r < 0 || r >= height || c < 0 || c >= width) {
                return Collections.emptyList();
            }
            int cell = r * width + c;
            if (seen[cell]) {
                return Collections.emptyList();
            }
            seen[cell] = true;
        }

        frames.sort((f1, f2) -> {
            BlockPos p1 = f1.getPos();
            BlockPos p2 = f2.getPos();
            int rowCmp = Integer.compare(FabricMapHelper.project(p1, rowDir), FabricMapHelper.project(p2, rowDir));
            if (rowCmp != 0) {
                return rowCmp;
            }
            return Integer.compare(FabricMapHelper.project(p1, colDir), FabricMapHelper.project(p2, colDir));
        });

        return frames;
    }

    public int getSelectionWidth(ServerPlayer player, List<ItemFrame> frames) {
        if (frames.isEmpty()) return 0;
        ItemFrame first = frames.get(0);
        FabricMapHelper.GridOrientation orient = FabricMapHelper.getGridOrientation(first.getDirection(), getSelectionYaw(player));
        int firstRow = FabricMapHelper.project(first.getPos(), orient.rowDir());
        int width = 0;
        for (ItemFrame f : frames) {
            if (FabricMapHelper.project(f.getPos(), orient.rowDir()) == firstRow) {
                width++;
            } else {
                break;
            }
        }
        return width;
    }

    public int getSelectionHeight(ServerPlayer player, List<ItemFrame> frames) {
        if (frames.isEmpty()) return 0;
        int width = getSelectionWidth(player, frames);
        return width > 0 ? frames.size() / width : 0;
    }

    public int getSelectionWidth(List<ItemFrame> frames) {
        return getSelectionWidth(null, frames);
    }

    public int getSelectionHeight(List<ItemFrame> frames) {
        return getSelectionHeight(null, frames);
    }

    public boolean createMap(String name, String url, int width, int height, UUID owner, String dithering, boolean combined, boolean useSelection, ServerPlayer player) {
        ServerLevel overworld = ((ServerLevel) player.level()).getServer().getLevel(Level.OVERWORLD);

        List<ItemFrame> selectedFrames = null;
        int selectedRotation = 0;
        if (useSelection) {
            PlayerSelection sel = selections.get(player.getUUID());
            if (sel == null || sel.corner1 == null || sel.corner2 == null) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.no_selection")));
                return false;
            }
            selectedFrames = getSelectedFrames(player, sel.corner1, sel.corner2);
            if (selectedFrames.isEmpty()) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.invalid")));
                return false;
            }
            width = getSelectionWidth(player, selectedFrames);
            height = getSelectionHeight(player, selectedFrames);
            selectedRotation = FabricMapHelper.getGridOrientation(selectedFrames.get(0).getDirection(), sel.yaw).rotation();
        }

        if (maps.containsKey(name.toLowerCase())) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.duplicate_map_name")));
            return false;
        }

        // Validate dimensions (protects against zero/negative values and int overflow)
        if (width <= 0 || height <= 0) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_map_size")));
            return false;
        }
        long totalMapsLong = (long) width * height;
        if (totalMapsLong > Integer.MAX_VALUE) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_map_size")));
            return false;
        }
        int requiredMaps = (int) totalMapsLong;

        // 1. Check MaxSize
        int maxSize = ImageFrameMod.instance.getMaxSize();
        if (maxSize > 0 && (width > maxSize || height > maxSize)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.oversize", maxSize)));
            return false;
        }

        // 2. Check URL Scheme & Whitelist
        if (!isHttpOrHttpsUrl(url)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] Only http:// and https:// URLs are allowed."));
            return false;
        }
        if (!isUrlAllowed(url)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.url_restricted")));
            return false;
        }

        // 3. Check PlayerCreationLimit
        int creationLimit = ImageFrameMod.instance.getPlayerCreationLimit(player);
        if (creationLimit >= 0) {
            long existingCount = maps.values().stream().filter(m -> m.owner.equals(player.getUUID())).count();
            if (existingCount >= creationLimit) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.player_creation_limit_reached", creationLimit)));
                return false;
            }
        }

        // 4. Check & consume empty maps if required
        int takenMaps = 0;
        if (!player.isCreative() && ImageFrameMod.instance.isRequireEmptyMaps()) {
            if (!FabricMapHelper.removeEmptyMaps(player, requiredMaps)) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.not_enough_maps", requiredMaps)));
                return false;
            }
            takenMaps = requiredMaps;
        }

        player.sendSystemMessage(Component.literal("§e[ImageFrame] Reserving Map IDs and downloading image..."));

        List<Integer> mapIds = new ArrayList<>();
        for (int i = 0; i < requiredMaps; i++) {
            MapId mapId = overworld.getFreeMapId();
            mapIds.add(mapId.id());

            // Register MapItemSavedData in overworld
            MapItemSavedData savedData = MapItemSavedData.createFresh(
                player.getX(), player.getZ(), (byte) 3, false, false, overworld.dimension()
            );
            overworld.setMapData(mapId, savedData);
        }

        // Allocate next free index for storage subdirectory
        int nextIndex = allocateNextIndex();

        FabricImageMap map = new FabricImageMap();
        map.index = nextIndex;
        map.name = name;
        map.url = url;
        map.width = width;
        map.height = height;
        map.mapIds = mapIds;
        map.owner = owner;
        map.dithering = dithering;
        map.isCombined = combined;
        map.creationDate = System.currentTimeMillis();
        map.consumedEmptyMaps = takenMaps;

        maps.put(name.toLowerCase(), map);
        saveMapData(map);

        // Process image asynchronously
        final List<ItemFrame> finalFrames = selectedFrames;
        final int finalRotation = selectedRotation;
        Scheduler.runTaskAsynchronously(null, () -> loadAndProcessImageAsync(map, true, player, finalFrames, finalRotation));
        return true;
    }

    private void loadAndProcessImageAsync(FabricImageMap map, boolean isNewCreation, ServerPlayer notifyPlayer, List<ItemFrame> fillFrames, int rotation) {
        try {
            // Try loading from local pre-existing files first to avoid re-downloading
            if (!isNewCreation && tryLoadFromLocalFiles(map)) {
                ImageFrameMod.LOGGER.info("[ImageFrame] Map \"" + map.name + "\" loaded locally (no network download needed).");
                runSync(() -> {
                    applyInitialFrameToMaps(map, null);
                    net.minecraft.server.players.PlayerList pl = playerListSource();
                    if (map.isAnimated && pl != null) {
                        updateVisibleMapsCache(pl.getServer());
                    }
                });
                return;
            }

            List<BufferedImage> images = downloadAndProcessFrames(map, map.url);
            if (map.deleted) {
                return;
            }

            if (isNewCreation) {
                // Save local PNG images for absolute offline parity with Spigot
                saveLocalPNGFiles(map, images);
                if (map.deleted) {
                    return;
                }

                // Save the final updated data.json with isAnimated and markers properties
                saveMapData(map);
            }

            // World/player mutations must happen on the server thread.
            runSync(() -> {
                if (map.deleted) {
                    return;
                }
                applyInitialFrameToMaps(map, notifyPlayer, true);

                net.minecraft.server.players.PlayerList pl = playerListSource();
                ServerPlayer livePlayer = (notifyPlayer != null && pl != null) ? pl.getPlayer(notifyPlayer.getUUID()) : null;
                if (isNewCreation && livePlayer != null) {
                    livePlayer.sendSystemMessage(Component.literal("§a[ImageFrame] Image map \"" + map.name + "\" created and rendered successfully!"));
                    // Give maps
                    try {
                        giveMapsToPlayer(livePlayer, map, fillFrames, rotation);
                    } catch (Throwable t) {
                        ImageFrameMod.LOGGER.error("[ImageFrame] Map \"" + map.name + "\" was created, but delivering items/filling frames failed: ", t);
                    }
                }

                // Broadcast update to HD clients so they re-fetch textures
                try {
                    com.loohp.imageframe.fabric.network.ImageFrameNetworkHandler.broadcastImageUpdate(map);
                } catch (Exception ex) {
                    ImageFrameMod.LOGGER.debug("[ImageFrame] Could not broadcast HD update (server may not be fully started): " + ex.getMessage());
                }
            });

        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error processing image for " + map.name + ": ", e);
            if (isNewCreation && !map.deleted) {
                // Remove map created in error
                map.deleted = true;
                maps.remove(map.name.toLowerCase(), map);
                deleteMapFolder(map);
                refundConsumedEmptyMaps(map, notifyPlayer);
                if (notifyPlayer != null) {
                    String error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    runSync(() -> {
                        net.minecraft.server.players.PlayerList pl = playerListSource();
                        ServerPlayer livePlayer = pl != null ? pl.getPlayer(notifyPlayer.getUUID()) : null;
                        if (livePlayer != null) {
                            livePlayer.sendSystemMessage(Component.literal("§c[ImageFrame] Error downloading/processing image: " + error));
                        }
                    });
                }
            }
        }
    }

    /**
     * Downloads the map URL and converts every frame into Minecraft map color bytes,
     * updating {@code map.isAnimated}, {@code map.framesColors} and {@code map.framesDelays}.
     * This method only touches the map object and the network, never the world/player,
     * so it can safely run on an async thread.
     */
    private List<BufferedImage> downloadAndProcessFrames(FabricImageMap map) throws Exception {
        return downloadAndProcessFrames(map, map.url);
    }

    private List<BufferedImage> downloadAndProcessFrames(FabricImageMap map, String sourceUrl) throws Exception {
        DownloadedImage downloaded = downloadImage(sourceUrl);

        // Process each frame into local storage first so the animation loop never sees partial frames during refresh
        int targetWidth = map.width * 128;
        int targetHeight = map.height * 128;
        List<BufferedImage> scaledFrames = new ArrayList<>(downloaded.images.size());
        List<byte[][]> newFramesColors = new ArrayList<>(downloaded.images.size());

        for (BufferedImage rawImg : downloaded.images) {
            BufferedImage scaled = scaleTo(rawImg, targetWidth, targetHeight);
            scaledFrames.add(scaled);
            byte[][] frameTilesColors = FabricMapColorPalette.convertImageToTiles(scaled, map.width, map.height, map.dithering);
            newFramesColors.add(frameTilesColors);
        }

        map.framesDelays = downloaded.delays;
        map.framesColors = new CopyOnWriteArrayList<>(newFramesColors);
        map.frameCount = Math.max(1, newFramesColors.size());
        map.isAnimated = downloaded.animated;
        if (map.currentFrameIndex >= newFramesColors.size()) {
            map.currentFrameIndex = 0;
        }

        return scaledFrames;
    }

    private static class DownloadedImage {
        final List<BufferedImage> images;
        final List<Integer> delays;
        final boolean animated;

        DownloadedImage(List<BufferedImage> images, List<Integer> delays, boolean animated) {
            this.images = images;
            this.delays = delays;
            this.animated = animated;
        }
    }

    private URLConnection openImageConnection(String url, int timeout) throws Exception {
        if (!isHttpOrHttpsUrl(url)) {
            throw new IllegalArgumentException("Only http:// and https:// URLs are supported.");
        }
        URLConnection conn = URI.create(url.trim()).toURL().openConnection();
        conn.setUseCaches(false);
        conn.setDefaultUseCaches(false);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        conn.setConnectTimeout(timeout);
        conn.setReadTimeout(timeout);
        return conn;
    }

    private DownloadedImage downloadImage(String url) throws Exception {
        if (url == null || url.trim().isEmpty()) {
            throw new Exception("Map has no URL specified and no local image files were found.");
        }

        int configuredTimeout = ImageFrameMod.instance != null ? ImageFrameMod.instance.getMaxProcessingTime() : 60;
        int timeout = (configuredTimeout > 0 ? configuredTimeout : 30) * 1000;
        long maxFileSize = ImageFrameMod.instance != null ? ImageFrameMod.instance.getMaxImageFileSize() : 52428800L;
        long effectiveLimit = maxFileSize > 0 ? maxFileSize : Long.MAX_VALUE;

        URLConnection conn = openImageConnection(url, timeout);
        String contentType = conn.getContentType();

        // Resolve HTML pages (e.g. Imgur/Tenor links) via OpenGraph or first <img>
        if (contentType != null && contentType.toLowerCase().contains("text/html")) {
            String resolvedUrl = null;
            try (InputStream htmlIn = conn.getInputStream()) {
                Document doc = Jsoup.parse(htmlIn, null, url);
                Element ogImage = doc.selectFirst("meta[property=og:image]");
                if (ogImage != null) {
                    resolvedUrl = ogImage.absUrl("content");
                    if (resolvedUrl.isEmpty()) {
                        resolvedUrl = ogImage.attr("content");
                    }
                }
                if (resolvedUrl == null || resolvedUrl.isEmpty()) {
                    Element img = doc.selectFirst("img[src]");
                    if (img != null) {
                        resolvedUrl = img.absUrl("src");
                    }
                }
            }
            if (resolvedUrl != null && !resolvedUrl.trim().isEmpty()) {
                String cleanResolved = resolvedUrl.trim();
                if (!isUrlAllowed(cleanResolved)) {
                    throw new Exception("Resolved image URL is restricted or unsupported.");
                }
                conn = openImageConnection(cleanResolved, timeout);
                contentType = conn.getContentType();
            } else {
                conn = openImageConnection(url, timeout);
            }
        }

        long len = conn.getContentLengthLong();
        if (len > 0 && maxFileSize > 0 && len > maxFileSize) {
            throw new Exception("Image file size (" + len + " bytes) exceeds configured limit (" + maxFileSize + " bytes).");
        }

        byte[] rawBytes;
        try (InputStream in = conn.getInputStream()) {
            SizeLimitedByteArrayOutputStream buffer = new SizeLimitedByteArrayOutputStream(effectiveLimit);
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, n);
            }
            rawBytes = buffer.toByteArray();
        }

        boolean isGif = isGifData(rawBytes, contentType);
        List<BufferedImage> images = new ArrayList<>();
        List<Integer> delays = new ArrayList<>();

        if (isGif) {
            try {
                List<GifReader.ImageFrame> frames = GifReader.readGif(new ByteArrayInputStream(rawBytes), effectiveLimit).get();
                if (frames != null) {
                    for (GifReader.ImageFrame f : frames) {
                        if (f.getImage() != null) {
                            images.add(f.getImage());
                            delays.add(f.getDelay());
                        }
                    }
                }
            } catch (Exception ignored) {
                images.clear();
                delays.clear();
            }
        }

        if (images.isEmpty()) {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(rawBytes));
            if (img != null) {
                images.add(img);
                delays.add(0);
            }
        }

        if (images.isEmpty()) {
            throw new Exception("Could not load any frames from the image.");
        }

        return new DownloadedImage(images, delays, isGif && images.size() > 1);
    }

    private boolean isGifData(byte[] rawBytes, String contentType) {
        if (rawBytes.length >= 6
                && rawBytes[0] == 'G' && rawBytes[1] == 'I' && rawBytes[2] == 'F'
                && rawBytes[3] == '8' && (rawBytes[4] == '7' || rawBytes[4] == '9') && rawBytes[5] == 'a') {
            return true;
        }
        if (contentType != null && contentType.toLowerCase().contains("gif")) {
            return true;
        }
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(rawBytes))) {
            if (iis != null) {
                Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
                if (readers.hasNext()) {
                    ImageReader reader = readers.next();
                    try {
                        return "gif".equalsIgnoreCase(reader.getFormatName());
                    } finally {
                        reader.dispose();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private BufferedImage scaleTo(BufferedImage source, int width, int height) {
        if (source.getWidth() == width && source.getHeight() == height) {
            return source;
        }
        BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return scaled;
    }

    /**
     * Refunds the empty maps consumed by a failed creation (Spigot parity).
     */
    private void refundConsumedEmptyMaps(FabricImageMap map, ServerPlayer player) {
        int count = map.consumedEmptyMaps;
        map.consumedEmptyMaps = 0;
        if (count <= 0) {
            return;
        }
        runSync(() -> {
            net.minecraft.server.players.PlayerList pl = playerListSource();
            ServerPlayer livePlayer = (player != null && pl != null) ? pl.getPlayer(player.getUUID()) : null;
            if (livePlayer == null) {
                ImageFrameMod.LOGGER.warn("[ImageFrame] Could not refund " + count + " empty map(s) for failed map \"" + map.name + "\" (player offline or unavailable).");
                return;
            }
            FabricMapHelper.giveEmptyMapsOrDrop(livePlayer, count);
            livePlayer.sendSystemMessage(Component.literal("§7[ImageFrame] Returned " + count + " empty map(s)."));
        });
    }

    /**
     * Fills empty item frames with the map tiles (Spigot parity: occupied frames are skipped
     * and their map item is given to the player instead).
     */
    public void fillItemFrames(ServerPlayer player, List<ItemFrame> frames, FabricImageMap map) {
        if (FabricMapHelper.fillItemFrames(player, frames, map)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.item_frame_occupied")));
        }
    }

    public void fillItemFrames(ServerPlayer player, List<ItemFrame> frames, FabricImageMap map, int rotation) {
        if (FabricMapHelper.fillItemFrames(player, frames, map, rotation)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.item_frame_occupied")));
        }
    }

    /**
     * Re-downloads and re-renders an existing image map in place (same name, size and map IDs).
     * Optionally points the map at a new URL. Failed refreshes restore the previous URL.
     */
    public boolean refreshMap(FabricImageMap map, ServerPlayer player, String newUrl) {
        if (map == null || map.deleted) {
            return false;
        }

        String targetUrl = (newUrl != null && !newUrl.trim().isEmpty()) ? newUrl.trim() : map.url;
        if (targetUrl == null || targetUrl.trim().isEmpty()) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.not_an_image_map")));
            return false;
        }
        if (!isHttpOrHttpsUrl(targetUrl)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] Only http:// and https:// URLs are allowed."));
            return false;
        }
        if (!isUrlAllowed(targetUrl)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.url_restricted")));
            return false;
        }

        player.sendSystemMessage(Component.literal("§e[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.image_map_processing")));
        Scheduler.runTaskAsynchronously(null, () -> refreshMapAsync(map, player, targetUrl));
        return true;
    }

    private void refreshMapAsync(FabricImageMap map, ServerPlayer player, String targetUrl) {
        try {
            List<BufferedImage> images = downloadAndProcessFrames(map, targetUrl);
            if (map.deleted) {
                return;
            }
            map.url = targetUrl;
            saveLocalPNGFiles(map, images);
            if (map.deleted) {
                return;
            }
            saveMapData(map);

            runSync(() -> {
                if (map.deleted) {
                    return;
                }
                applyInitialFrameToMaps(map, player, true);
                net.minecraft.server.players.PlayerList pl = playerListSource();
                if (map.isAnimated && pl != null) {
                    updateVisibleMapsCache(pl.getServer());
                }
                notifyPlayerIfOnline(player, "§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.image_map_refreshed"));
                try {
                    com.loohp.imageframe.fabric.network.ImageFrameNetworkHandler.broadcastImageUpdate(map);
                } catch (Exception ex) {
                    ImageFrameMod.LOGGER.debug("[ImageFrame] Could not broadcast HD update after refresh: " + ex.getMessage());
                }
            });
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error refreshing image for " + map.name + ": ", e);
            String error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            runSync(() -> notifyPlayerIfOnline(player, "§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.unable_to_load_map") + " (" + error + ")"));
        }
    }

    private void notifyPlayerIfOnline(ServerPlayer player, String message) {
        net.minecraft.server.players.PlayerList pl = playerListSource();
        ServerPlayer livePlayer = (player != null && pl != null) ? pl.getPlayer(player.getUUID()) : null;
        if (livePlayer == null) {
            return;
        }
        livePlayer.sendSystemMessage(Component.literal(message));
    }

    /**
     * Creates an overlay image map on top of existing vanilla maps (the map in the
     * player's hand, or the maps inside the selected item frames). The existing map
     * IDs are reused instead of reserving new ones, and no empty maps are consumed.
     */
    public boolean createOverlayMap(String name, String url, ServerPlayer player, boolean useSelection) {
        ServerLevel overworld = ((ServerLevel) player.level()).getServer().getLevel(Level.OVERWORLD);
        if (overworld == null) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.unknown_error")));
            return false;
        }

        List<Integer> targetMapIds = new ArrayList<>();
        int width;
        int height;

        if (useSelection) {
            PlayerSelection sel = selections.get(player.getUUID());
            if (sel == null || sel.corner1 == null || sel.corner2 == null) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.no_selection")));
                return false;
            }
            List<ItemFrame> frames = getSelectedFrames(player, sel.corner1, sel.corner2);
            if (frames.isEmpty()) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.selection.invalid")));
                return false;
            }
            width = getSelectionWidth(player, frames);
            height = getSelectionHeight(player, frames);
            for (ItemFrame frame : frames) {
                ItemStack item = frame.getItem();
                MapId id = (!item.isEmpty() && item.is(Items.FILLED_MAP)) ? item.get(net.minecraft.core.component.DataComponents.MAP_ID) : null;
                if (id == null) {
                    player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_overlay_map")));
                    return false;
                }
                targetMapIds.add(id.id());
            }
        } else {
            ItemStack hand = player.getMainHandItem();
            if (hand.isEmpty() || !hand.is(Items.FILLED_MAP)) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.not_an_image_map")));
                return false;
            }
            MapId id = hand.get(net.minecraft.core.component.DataComponents.MAP_ID);
            if (id == null) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_overlay_map")));
                return false;
            }
            width = 1;
            height = 1;
            targetMapIds.add(id.id());
        }

        if (targetMapIds.size() != width * height || new HashSet<>(targetMapIds).size() != targetMapIds.size()) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_overlay_map")));
            return false;
        }
        for (int id : targetMapIds) {
            if (getMapByMapId(id) != null) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.invalid_overlay_map")));
                return false;
            }
        }

        if (maps.containsKey(name.toLowerCase())) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.duplicate_map_name")));
            return false;
        }

        int maxSize = ImageFrameMod.instance.getMaxSize();
        if (maxSize > 0 && (width > maxSize || height > maxSize)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.oversize", maxSize)));
            return false;
        }

        if (!isHttpOrHttpsUrl(url)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] Only http:// and https:// URLs are allowed."));
            return false;
        }
        if (!isUrlAllowed(url)) {
            player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.url_restricted")));
            return false;
        }

        int creationLimit = ImageFrameMod.instance.getPlayerCreationLimit(player);
        if (creationLimit >= 0) {
            long existingCount = maps.values().stream().filter(m -> m.owner.equals(player.getUUID())).count();
            if (existingCount >= creationLimit) {
                player.sendSystemMessage(Component.literal("§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.player_creation_limit_reached", creationLimit)));
                return false;
            }
        }

        // Snapshot the base vanilla map colors on the main thread
        byte[][] baseColors = new byte[targetMapIds.size()][];
        for (int i = 0; i < targetMapIds.size(); i++) {
            MapItemSavedData data = overworld.getMapData(new MapId(targetMapIds.get(i)));
            baseColors[i] = data != null && data.colors != null ? data.colors.clone() : null;
        }

        player.sendSystemMessage(Component.literal("§e[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.image_map_processing")));

        FabricImageMap map = new FabricImageMap();
        map.index = allocateNextIndex();
        map.name = name;
        map.url = url;
        map.width = width;
        map.height = height;
        map.mapIds = new ArrayList<>(targetMapIds);
        map.owner = player.getUUID();
        map.dithering = "floyd-steinberg";
        map.isCombined = false;
        map.creationDate = System.currentTimeMillis();
        map.isAnimated = false;
        map.frameCount = 1;
        maps.put(name.toLowerCase(), map);
        saveMapData(map);

        Scheduler.runTaskAsynchronously(null, () -> createOverlayMapAsync(map, player, baseColors));
        return true;
    }

    private void createOverlayMapAsync(FabricImageMap map, ServerPlayer player, byte[][] baseColors) {
        try {
            int width = map.width;
            int height = map.height;
            DownloadedImage downloaded = downloadImage(map.url);
            if (map.deleted) {
                return;
            }
            BufferedImage overlay = scaleTo(downloaded.images.get(0), width * 128, height * 128);

            byte[][] tileColors = new byte[map.mapIds.size()][16384];
            BufferedImage composite = new BufferedImage(width * 128, height * 128, BufferedImage.TYPE_INT_ARGB);

            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int tileIndex = y * width + x;
                    byte[] out = tileColors[tileIndex];
                    byte[] base = baseColors[tileIndex];

                    for (int px = 0; px < 128; px++) {
                        for (int py = 0; py < 128; py++) {
                            int rx = x * 128 + px;
                            int ry = y * 128 + py;

                            int overlayArgb = overlay.getRGB(rx, ry);
                            int oa = (overlayArgb >>> 24) & 0xFF;

                            int baseArgb = 0;
                            boolean hasBase = false;
                            if (base != null) {
                                int packed = base[py * 128 + px] & 0xFF;
                                if (packed != 0) {
                                    baseArgb = net.minecraft.world.level.material.MapColor.getColorFromPackedId(packed);
                                    hasBase = (baseArgb >>> 24) != 0;
                                }
                            }

                            int outRgb;
                            if (oa == 0) {
                                outRgb = hasBase ? (0xFF000000 | (baseArgb & 0xFFFFFF)) : 0;
                            } else if (!hasBase || oa >= 255) {
                                outRgb = 0xFF000000 | (overlayArgb & 0xFFFFFF);
                            } else {
                                int br = (baseArgb >> 16) & 0xFF;
                                int bg = (baseArgb >> 8) & 0xFF;
                                int bb = baseArgb & 0xFF;
                                int r = ((overlayArgb >> 16) & 0xFF) * oa / 255 + br * (255 - oa) / 255;
                                int g = ((overlayArgb >> 8) & 0xFF) * oa / 255 + bg * (255 - oa) / 255;
                                int b = (overlayArgb & 0xFF) * oa / 255 + bb * (255 - oa) / 255;
                                outRgb = 0xFF000000 | (r << 16) | (g << 8) | b;
                            }

                            byte index;
                            int packedRgb;
                            if (outRgb == 0) {
                                index = 0;
                                packedRgb = 0;
                            } else {
                                index = FabricMapColorPalette.getClosestColorIndex((outRgb >> 16) & 0xFF, (outRgb >> 8) & 0xFF, outRgb & 0xFF, 255);
                                packedRgb = 0xFF000000 | (net.minecraft.world.level.material.MapColor.getColorFromPackedId(index & 0xFF) & 0xFFFFFF);
                            }
                            out[py * 128 + px] = index;
                            composite.setRGB(rx, ry, packedRgb);
                        }
                    }
                }
            }

            if (map.deleted) {
                return;
            }
            map.framesDelays = new ArrayList<>();
            map.framesDelays.add(0);
            map.framesColors = new CopyOnWriteArrayList<>();
            map.framesColors.add(tileColors);

            saveLocalPNGFiles(map, new ArrayList<>(java.util.Collections.singletonList(composite)));
            if (map.deleted) {
                return;
            }
            saveMapData(map);

            runSync(() -> {
                if (map.deleted) {
                    return;
                }
                applyInitialFrameToMaps(map, player, true);
                notifyPlayerIfOnline(player, "§a[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.image_map_created"));
                try {
                    com.loohp.imageframe.fabric.network.ImageFrameNetworkHandler.broadcastImageUpdate(map);
                } catch (Exception ex) {
                    ImageFrameMod.LOGGER.debug("[ImageFrame] Could not broadcast HD update after overlay: " + ex.getMessage());
                }
            });
        } catch (Exception e) {
            ImageFrameMod.LOGGER.error("[ImageFrame] Error creating overlay map \"" + map.name + "\": ", e);
            if (!map.deleted) {
                map.deleted = true;
                maps.remove(map.name.toLowerCase(), map);
                deleteMapFolder(map);
                String error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                runSync(() -> notifyPlayerIfOnline(player, "§c[ImageFrame] " + FabricLanguageManager.getInstance().get("imageframe.messages.unable_to_load_map") + " (" + error + ")"));
            }
        }
    }

    private void applyInitialFrameToMaps(FabricImageMap map, ServerPlayer playerHint) {
        applyInitialFrameToMaps(map, playerHint, false);
    }

    /**
     * Writes the first processed frame into the Minecraft map data and optionally
     * pushes vanilla map packets to connected players immediately.
     * Must run on the server thread (called through {@link #runSync(Runnable)}).
     */
    private void applyInitialFrameToMaps(FabricImageMap map, ServerPlayer playerHint, boolean broadcastToPlayers) {
        if (map.framesColors == null || map.framesColors.isEmpty()) {
            return;
        }

        net.minecraft.server.players.PlayerList pl = playerListSource();
        ServerLevel level = playerHint != null ? (ServerLevel) playerHint.level() : null;
        if (level == null && pl != null) {
            level = pl.getServer().getLevel(Level.OVERWORLD);
        }
        if (level == null) {
            return;
        }

        byte[][] initialColors = map.framesColors.get(0);
        int tiles = Math.min(map.mapIds.size(), initialColors.length);
        for (int i = 0; i < tiles; i++) {
            int id = map.mapIds.get(i);
            MapItemSavedData savedData = getOrCreateMapData(level, id);
            FabricMapHelper.setColors(savedData, initialColors[i]);
            if (broadcastToPlayers && pl != null && initialColors[i] != null && initialColors[i].length == FabricMapHelper.COLOR_ARRAY_LENGTH) {
                ClientboundMapItemDataPacket packet = FabricMapHelper.createMapPacket(id, initialColors[i], Collections.emptyList());
                for (ServerPlayer online : pl.getPlayers()) {
                    FabricMapHelper.sendPacket(online, packet);
                }
            }
        }
    }

    public void sendCurrentFrame(FabricImageMap map) {
        net.minecraft.server.players.PlayerList pl = playerListSource();
        if (map == null || pl == null) {
            return;
        }
        if (playerVisibleMapsCache.isEmpty()) {
            updateVisibleMapsCache(pl.getServer());
        }
        List<byte[][]> frames = map.framesColors;
        int frameIndex = map.currentFrameIndex;
        if (frames != null && frameIndex >= 0 && frameIndex < frames.size()) {
            ServerLevel overworld = pl.getServer().getLevel(Level.OVERWORLD);
            if (overworld != null) {
                byte[][] frameColors = frames.get(frameIndex);
                int tiles = Math.min(map.mapIds.size(), frameColors.length);
                for (int i = 0; i < tiles; i++) {
                    MapItemSavedData savedData = overworld.getMapData(new MapId(map.mapIds.get(i)));
                    if (savedData != null) {
                        savedData.colors = frameColors[i];
                    }
                }
            }
        }
        updateAnimationMapDataAndSend(map);
    }

    /**
     * Runs a task on the server main thread. Falls back to inline execution if
     * the server is not available (e.g. very early startup).
     */
    private void runSync(Runnable task) {
        net.minecraft.server.players.PlayerList pl = playerListSource();
        net.minecraft.server.MinecraftServer server = pl != null ? pl.getServer() : null;
        if (server != null) {
            server.execute(task);
        } else {
            task.run();
        }
    }

    private void giveMapsToPlayer(ServerPlayer player, FabricImageMap map, List<ItemFrame> fillFrames, int rotation) {
        // Spigot parity: combined mode takes precedence over selection filling
        if (map.isCombined) {
            ItemStack combinedItem = FabricMapHelper.createCombinedMapItem(map);
            FabricMapHelper.giveItemOrDrop(player, combinedItem);
            player.sendSystemMessage(Component.literal("§a[ImageFrame] Image maps have been added to your inventory."));
            return;
        }

        // Link item frames if selection was used
        if (fillFrames != null && !fillFrames.isEmpty()) {
            fillItemFrames(player, fillFrames, map, rotation);
            return;
        }

        // Give all separate maps
        for (int i = 0; i < map.mapIds.size(); i++) {
            FabricMapHelper.giveItemOrDrop(player, FabricMapHelper.createMapItem(map, i));
        }
        player.sendSystemMessage(Component.literal("§a[ImageFrame] Image maps have been added to your inventory."));
    }

    public boolean hasAnimatedMaps() {
        for (FabricImageMap map : maps.values()) {
            if (map.isAnimated && !map.isPaused && map.framesColors != null && map.framesColors.size() > 1) {
                return true;
            }
        }
        return false;
    }

    private final Map<UUID, Set<Integer>> playerVisibleMapsCache = new ConcurrentHashMap<>();

    public void updateVisibleMapsCache(net.minecraft.server.MinecraftServer server) {
        List<ServerPlayer> currentPlayers = List.copyOf(server.getPlayerList().getPlayers());
        onlinePlayersSnapshot = currentPlayers;
        for (ServerPlayer player : currentPlayers) {
            Set<Integer> set = new HashSet<>();
            
            // 1. Check hands
            ItemStack main = player.getMainHandItem();
            if (!main.isEmpty() && main.is(Items.FILLED_MAP)) {
                MapId mId = main.get(net.minecraft.core.component.DataComponents.MAP_ID);
                if (mId != null) {
                    set.add(mId.id());
                }
            }
            ItemStack off = player.getOffhandItem();
            if (!off.isEmpty() && off.is(Items.FILLED_MAP)) {
                MapId mId = off.get(net.minecraft.core.component.DataComponents.MAP_ID);
                if (mId != null) {
                    set.add(mId.id());
                }
            }

            // 2. Check nearby ItemFrames within 64 blocks
            try {
                net.minecraft.world.phys.AABB box = player.getBoundingBox().inflate(64.0);
                List<ItemFrame> frames = player.level().getEntitiesOfClass(ItemFrame.class, box);
                for (ItemFrame frame : frames) {
                    ItemStack item = frame.getItem();
                    if (!item.isEmpty() && item.is(Items.FILLED_MAP)) {
                        MapId mId = item.get(net.minecraft.core.component.DataComponents.MAP_ID);
                        if (mId != null) {
                            set.add(mId.id());
                        }
                    }
                }
            } catch (Exception e) {
                // Prevent any minor race condition
            }
            playerVisibleMapsCache.put(player.getUUID(), set);
        }

        // Clean up offline players
        if (playerVisibleMapsCache.size() > currentPlayers.size()) {
            Set<UUID> onlineUuids = new HashSet<>();
            for (ServerPlayer player : currentPlayers) {
                onlineUuids.add(player.getUUID());
            }
            playerVisibleMapsCache.keySet().removeIf(uuid -> !onlineUuids.contains(uuid));
        }
    }

    private void runAnimationLoop() {
        while (true) {
            try {
                long now = System.currentTimeMillis();
                for (FabricImageMap map : maps.values()) {
                    if (!map.isAnimated || map.isPaused || map.framesColors == null || map.framesColors.size() <= 1) {
                        continue;
                    }

                    int frameIdx = map.currentFrameIndex;
                    int delay = (map.framesDelays != null && frameIdx >= 0 && frameIdx < map.framesDelays.size())
                            ? map.framesDelays.get(frameIdx) : 100;
                    if (delay <= 0) delay = 100; // Default to 100ms

                    if (now - map.lastFrameUpdate >= delay) {
                        map.currentFrameIndex = (frameIdx + 1) % map.framesColors.size();
                        map.lastFrameUpdate = now;

                        // Update MapItemSavedData in memory and send packets
                        updateAnimationMapDataAndSend(map);
                    }
                }
                Thread.sleep(10); // Sleep 10ms
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                ImageFrameMod.LOGGER.error("[ImageFrame] Error in animation loop: ", e);
            }
        }
    }

    private void updateAnimationMapDataAndSend(FabricImageMap map) {
        List<ServerPlayer> players = onlinePlayersSnapshot;
        if (players.isEmpty()) return;

        List<byte[][]> frames = map.framesColors;
        int frameIndex = map.currentFrameIndex;
        if (frames == null || frameIndex < 0 || frameIndex >= frames.size()) {
            return;
        }
        byte[][] frameColors = frames.get(frameIndex);
        int tiles = Math.min(map.mapIds.size(), frameColors.length);
        boolean disableBedrock = ImageFrameMod.instance != null && ImageFrameMod.instance.isDisableSmoothAnimationForBedrockPlayers();

        for (int i = 0; i < tiles; i++) {
            int id = map.mapIds.get(i);
            // Send the packet only to players who are watching this map
            ClientboundMapItemDataPacket packet = FabricMapHelper.createMapPacket(id, frameColors[i], null);
            for (ServerPlayer player : players) {
                if (disableBedrock && ImageFrameMod.instance.isBedrockPlayer(player.getUUID())) {
                    continue;
                }
                Set<Integer> visibleIds = playerVisibleMapsCache.get(player.getUUID());
                if (visibleIds != null && visibleIds.contains(id)) {
                    FabricMapHelper.sendPacket(player, packet);
                }
            }
        }

        // Broadcast frame update signal to HD clients for instant zero-lag HD animation
        com.loohp.imageframe.fabric.network.ImageFrameNetworkHandler.broadcastFrameUpdate(map, frameIndex);
    }

    private net.minecraft.server.players.PlayerList playerListSource() {
        return playerListSource;
    }

    private static volatile net.minecraft.server.players.PlayerList playerListSource;
    private static volatile List<ServerPlayer> onlinePlayersSnapshot = Collections.emptyList();

    public static void refreshOnlinePlayersSnapshot(net.minecraft.server.players.PlayerList pl) {
        onlinePlayersSnapshot = pl != null ? List.copyOf(pl.getPlayers()) : Collections.emptyList();
    }

    public static List<ServerPlayer> getOnlinePlayersSnapshot() {
        return onlinePlayersSnapshot;
    }

    public static void setPlayerListSource(net.minecraft.server.players.PlayerList source) {
        playerListSource = source;
        refreshOnlinePlayersSnapshot(source);
    }

    public static void onServerStopping() {
        playerListSource = null;
        onlinePlayersSnapshot = Collections.emptyList();
        if (instance != null) {
            instance.selections.clear();
            instance.playerVisibleMapsCache.clear();
        }
    }

    /**
     * Static accessor for the player list, used by ImageFrameNetworkHandler.
     */
    public static net.minecraft.server.players.PlayerList getPlayerListSourceStatic() {
        return playerListSource;
    }
}
