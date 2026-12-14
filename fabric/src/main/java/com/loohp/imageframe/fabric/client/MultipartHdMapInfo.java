package com.loohp.imageframe.fabric.client;

import it.unimi.dsi.fastutil.ints.Int2ObjectArrayMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.atomic.AtomicInteger;

public class MultipartHdMapInfo {

    private final byte[] EMPTY_ARRAY = new byte[0];

    private final Int2ObjectMap<byte[]> buffer;
    private final AtomicInteger lastIndex;
    private final int frameIndex;
    private final int totalFrames;
    private final long sessionId;
    private final int mapGeneration;

    public MultipartHdMapInfo() {
        this(0, 1, 0L, 0);
    }

    public MultipartHdMapInfo(int frameIndex, int totalFrames) {
        this(frameIndex, totalFrames, 0L, 0);
    }

    public MultipartHdMapInfo(int frameIndex, int totalFrames, long sessionId, int mapGeneration) {
        this.buffer = new Int2ObjectArrayMap<>();
        this.lastIndex = new AtomicInteger(0);
        this.frameIndex = frameIndex;
        this.totalFrames = totalFrames;
        this.sessionId = sessionId;
        this.mapGeneration = mapGeneration;
    }

    public int getFrameIndex() {
        return frameIndex;
    }

    public int getTotalFrames() {
        return totalFrames;
    }

    public long getSessionId() {
        return sessionId;
    }

    public int getMapGeneration() {
        return mapGeneration;
    }

    public void put(int index, byte[] data) {
        this.buffer.put(index, data);
    }

    public void setLastIndex(int index) {
        this.lastIndex.set(index);
    }

    public boolean isCompleted() {
        int max = lastIndex.get();
        if (max <= 0) {
            return false;
        }
        for (int i = 0; i <= max; i++) {
            if (!buffer.containsKey(i)) {
                return false;
            }
        }
        return true;
    }

    public byte[] complete() {
        int max = lastIndex.get();
        int length = buffer.values().stream().mapToInt(b -> b.length).sum();
        ByteArrayOutputStream out = new ByteArrayOutputStream(length);
        for (int i = 0; i <= max; i++) {
            out.writeBytes(buffer.getOrDefault(i, EMPTY_ARRAY));
        }
        return out.toByteArray();
    }
}
