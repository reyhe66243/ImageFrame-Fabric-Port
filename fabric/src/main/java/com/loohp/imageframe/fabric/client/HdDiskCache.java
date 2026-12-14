package com.loohp.imageframe.fabric.client;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;

/**
 * Persistent per-server disk cache for static HD map PNGs.
 * Files are keyed by {@code <mapId>_<colorsHash>.png} so modified maps
 * automatically miss the cache when their vanilla {@code colors[]} bytes change.
 */
public final class HdDiskCache {

    public static final long NO_HASH = 0L;

    private static final long MAX_CACHE_BYTES = 256L * 1024L * 1024L;
    private static final long PRUNE_TARGET_BYTES = (MAX_CACHE_BYTES * 85L) / 100L;
    private static final int PRUNE_EVERY_WRITES = 32;

    private record CachedEntry(long colorsHash, Path file) {
    }

    private record PruneCandidate(Path file, long size, long modifiedMillis) {
    }

    private final Path baseDir = FabricLoader.getInstance().getGameDir().resolve("cache").resolve("imageframe");
    private final ConcurrentHashMap<Integer, CachedEntry> index = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ImageFrame-DiskCache");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger writesSincePrune = new AtomicInteger(0);

    private volatile Path activeServerDir;
    private volatile long openGeneration = 0L;

    /**
     * Computes a non-zero validation hash from a map's 128x128 vanilla color array.
     * Returns {@link #NO_HASH} when the array is null, empty, or completely blank.
     */
    public static long hashColors(byte[] colors) {
        if (colors == null || colors.length == 0) {
            return NO_HASH;
        }
        boolean hasContent = false;
        for (byte b : colors) {
            if (b != 0) {
                hasContent = true;
                break;
            }
        }
        if (!hasContent) {
            return NO_HASH;
        }
        CRC32C crc = new CRC32C();
        crc.update(colors, 0, colors.length);
        long hash = (crc.getValue() << 32) | (Arrays.hashCode(colors) & 0xFFFFFFFFL);
        return hash == NO_HASH ? 1L : hash;
    }

    /**
     * Resolves a stable, filesystem-safe folder key for the active world or server.
     */
    public static String resolveServerKey(Minecraft client) {
        if (client != null) {
            if (client.hasSingleplayerServer() && client.getSingleplayerServer() != null) {
                String levelName = client.getSingleplayerServer().getWorldData().getLevelName();
                if (levelName != null && !levelName.isBlank()) {
                    return "sp_" + sha256Hex16(levelName);
                }
            }
            if (client.getCurrentServer() != null && client.getCurrentServer().ip != null && !client.getCurrentServer().ip.isBlank()) {
                return "mp_" + sha256Hex16(client.getCurrentServer().ip.trim().toLowerCase(Locale.ROOT));
            }
        }
        return "default";
    }

    private static String sha256Hex16(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    public void openServer(String serverKey) {
        long gen = ++openGeneration;
        index.clear();
        Path dir = baseDir.resolve(serverKey);
        activeServerDir = dir;

        ioExecutor.execute(() -> {
            if (openGeneration != gen) {
                return;
            }
            if (Files.isDirectory(dir)) {
                try (DirectoryStream<Path> tmpStream = Files.newDirectoryStream(dir, "*.tmp")) {
                    for (Path tmpEntry : tmpStream) {
                        if (openGeneration != gen) {
                            return;
                        }
                        try {
                            Files.deleteIfExists(tmpEntry);
                        } catch (IOException ignored) {
                        }
                    }
                } catch (IOException ignored) {
                }

                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.png")) {
                    for (Path entry : stream) {
                        if (openGeneration != gen) {
                            return;
                        }
                        if (!Files.isRegularFile(entry)) {
                            continue;
                        }
                        String fileName = entry.getFileName().toString();
                        int underscore = fileName.indexOf('_');
                        int dot = fileName.lastIndexOf('.');
                        if (underscore <= 0 || dot != fileName.length() - 4 || dot - underscore - 1 != 16) {
                            continue;
                        }
                        try {
                            int mapId = Integer.parseInt(fileName.substring(0, underscore));
                            long hash = Long.parseUnsignedLong(fileName.substring(underscore + 1, dot), 16);
                            if (hash != NO_HASH) {
                                index.put(mapId, new CachedEntry(hash, entry));
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } catch (IOException e) {
                    ImageFrameClientHandler.LOGGER.debug("[ImageFrame] Failed to scan HD disk cache {}: {}", dir, e.getMessage());
                }
            }
            pruneIfNeeded();
        });
    }

    public void closeServer() {
        openGeneration++;
        index.clear();
        activeServerDir = null;
    }

    /**
     * O(1) lock-free lookup safe to invoke on the render thread.
     */
    public Path lookup(int mapId, long colorsHash) {
        if (colorsHash == NO_HASH) {
            return null;
        }
        CachedEntry entry = index.get(mapId);
        if (entry != null && entry.colorsHash == colorsHash) {
            return entry.file;
        }
        return null;
    }

    public void touchAsync(Path file) {
        if (file == null) {
            return;
        }
        ioExecutor.execute(() -> {
            try {
                if (Files.exists(file)) {
                    Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
                }
            } catch (IOException ignored) {
            }
        });
    }

    public void saveAsync(int mapId, long colorsHash, byte[] pngBytes) {
        if (colorsHash == NO_HASH || pngBytes == null || pngBytes.length == 0) {
            return;
        }
        Path dir = activeServerDir;
        long gen = openGeneration;
        if (dir == null) {
            return;
        }
        ioExecutor.execute(() -> {
            if (openGeneration != gen) {
                return;
            }
            Path tmp = null;
            try {
                Files.createDirectories(dir);
                String targetName = String.format(Locale.ROOT, "%d_%016x.png", mapId, colorsHash);
                Path target = dir.resolve(targetName);
                tmp = dir.resolve(targetName + ".tmp");
                Files.write(tmp, pngBytes);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                tmp = null;

                deleteMapFilesExcept(dir, mapId, targetName);
                if (openGeneration == gen) {
                    index.put(mapId, new CachedEntry(colorsHash, target));
                }
                if (writesSincePrune.incrementAndGet() >= PRUNE_EVERY_WRITES) {
                    writesSincePrune.set(0);
                    pruneIfNeeded();
                }
            } catch (IOException e) {
                ImageFrameClientHandler.LOGGER.debug("[ImageFrame] Failed to write HD disk cache for map {}: {}", mapId, e.getMessage());
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (IOException ignored) {
                    }
                }
            }
        });
    }

    public void invalidate(int mapId) {
        index.remove(mapId);
        Path dir = activeServerDir;
        if (dir == null) {
            return;
        }
        ioExecutor.execute(() -> deleteMapFilesExcept(dir, mapId, null));
    }

    public void deleteCorruptAsync(int mapId, Path file) {
        if (file == null) {
            return;
        }
        index.computeIfPresent(mapId, (k, existing) -> existing.file.equals(file) ? null : existing);
        ioExecutor.execute(() -> {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        });
    }

    private static void deleteMapFilesExcept(Path dir, int mapId, String keepFileName) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        String pattern = mapId + "_*.png";
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, pattern)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (keepFileName == null || !keepFileName.equals(name)) {
                    Files.deleteIfExists(entry);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void pruneIfNeeded() {
        if (!Files.isDirectory(baseDir)) {
            return;
        }
        List<PruneCandidate> candidates = new ArrayList<>();
        long totalBytes = 0L;
        try (DirectoryStream<Path> serverDirs = Files.newDirectoryStream(baseDir)) {
            for (Path subDir : serverDirs) {
                if (!Files.isDirectory(subDir)) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(subDir, "*.png")) {
                    for (Path file : files) {
                        if (!Files.isRegularFile(file)) {
                            continue;
                        }
                        long size = Files.size(file);
                        long mtime = Files.getLastModifiedTime(file).toMillis();
                        totalBytes += size;
                        candidates.add(new PruneCandidate(file, size, mtime));
                    }
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
            return;
        }

        if (totalBytes <= MAX_CACHE_BYTES) {
            return;
        }

        candidates.sort(Comparator.comparingLong(PruneCandidate::modifiedMillis));
        for (PruneCandidate candidate : candidates) {
            if (totalBytes <= PRUNE_TARGET_BYTES) {
                break;
            }
            try {
                if (Files.deleteIfExists(candidate.file)) {
                    totalBytes -= candidate.size;
                    Path currentDir = activeServerDir;
                    if (currentDir != null && currentDir.equals(candidate.file.getParent())) {
                        String name = candidate.file.getFileName().toString();
                        int underscore = name.indexOf('_');
                        if (underscore > 0) {
                            try {
                                int mapId = Integer.parseInt(name.substring(0, underscore));
                                index.computeIfPresent(mapId, (k, existing) -> existing.file.equals(candidate.file) ? null : existing);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }
}
