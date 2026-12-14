package com.loohp.imageframe.fabric.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Abstracts client HD texture registration and release across Minecraft 26.x versions:
 * <ul>
 *   <li>MC 26.4+ (RenderPearl): uploads {@link NativeImage} to {@link TextureResources} and
 *       registers an {@link ExternalTextureProvider}; tracks ownership so GPU resources are closed on release.</li>
 *   <li>MC 26.1.2–26.3 (legacy): uses {@code DynamicTexture} and {@code TextureManager.register} via reflection
 *       so a single JAR runs across all 26.1.2–26.4 clients.</li>
 * </ul>
 */
public final class HdTextureManager {

    private static final boolean HAS_RENDER_PEARL = checkRenderPearl();

    private HdTextureManager() {
    }

    private static boolean checkRenderPearl() {
        try {
            Class.forName("net.minecraft.client.renderer.texture.TextureResources", false, HdTextureManager.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    public static void register(Identifier id, NativeImage image) {
        if (HAS_RENDER_PEARL) {
            RenderPearlBackend.register(id, image);
        } else {
            LegacyBackend.register(id, image);
        }
    }

    public static void release(Identifier id) {
        if (HAS_RENDER_PEARL) {
            RenderPearlBackend.release(id);
        } else {
            LegacyBackend.release(id);
        }
    }

    private static final class RenderPearlBackend {

        private static final Map<Identifier, TextureResources> OWNED = new HashMap<>();

        static void register(Identifier id, NativeImage image) {
            TextureResources resources;
            try {
                resources = TextureResources.from2dImage(id::getPath, image);
            } finally {
                image.close();
            }

            try {
                Minecraft.getInstance().getTextureManager().registerProvider(id, new ExternalTextureProvider(resources));
            } catch (Throwable t) {
                closeQuietly(resources);
                throw t;
            }

            TextureResources previous = OWNED.put(id, resources);
            if (previous != null && previous != resources) {
                closeQuietly(previous);
            }
        }

        static void release(Identifier id) {
            Minecraft.getInstance().getTextureManager().release(id);
            TextureResources resources = OWNED.remove(id);
            if (resources != null) {
                closeQuietly(resources);
            }
        }

        private static void closeQuietly(TextureResources resources) {
            try {
                resources.close();
            } catch (Throwable t) {
                ImageFrameClientHandler.LOGGER.warn("[ImageFrame] Failed to close TextureResources: {}", t.getMessage());
            }
        }
    }

    private static final class LegacyBackend {

        private static final Constructor<?> DYNAMIC_TEXTURE_CTOR;
        private static final Method REGISTER_METHOD;
        private static final Method SET_PIXELS_METHOD;

        static {
            try {
                Class<?> dynamicTextureClass = Class.forName("net.minecraft.client.renderer.texture.DynamicTexture");
                Class<?> abstractTextureClass = Class.forName("net.minecraft.client.renderer.texture.AbstractTexture");
                DYNAMIC_TEXTURE_CTOR = dynamicTextureClass.getConstructor(Supplier.class, NativeImage.class);
                REGISTER_METHOD = TextureManager.class.getMethod("register", Identifier.class, abstractTextureClass);
                Method setPixels = null;
                try {
                    setPixels = dynamicTextureClass.getMethod("setPixels", NativeImage.class);
                } catch (NoSuchMethodException ignored) {
                }
                SET_PIXELS_METHOD = setPixels;
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        static void register(Identifier id, NativeImage image) {
            try {
                Supplier<String> nameSupplier = id::getPath;
                Object tex = DYNAMIC_TEXTURE_CTOR.newInstance(nameSupplier, image);
                REGISTER_METHOD.invoke(Minecraft.getInstance().getTextureManager(), id, tex);
                // Free the full-resolution CPU pixel buffer now that it is uploaded to the GPU,
                // keeping a 1x1 stub so DynamicTexture.close() remains safe.
                if (SET_PIXELS_METHOD != null) {
                    try {
                        SET_PIXELS_METHOD.invoke(tex, new NativeImage(1, 1, false));
                    } catch (Throwable ignored) {
                    }
                }
            } catch (ReflectiveOperationException e) {
                image.close();
                throw new RuntimeException("Failed to register legacy DynamicTexture for " + id, e);
            } catch (Throwable t) {
                image.close();
                throw t;
            }
        }

        static void release(Identifier id) {
            Minecraft.getInstance().getTextureManager().release(id);
        }
    }
}
