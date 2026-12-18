package com.boshys.bteutils.overlay;

import com.boshys.bteutils.BoshysBTEUtils;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderPassRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Caches and provides raw ARGB pixel grid data along with OpenGL/RenderPearl handles.
 */
public class OverlayTextureManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(OverlayTextureManager.class);
    private static final String NAMESPACE = "boshysbteutils";
    private final Map<String, Identifier> textureCache = new HashMap<>();
    private final Map<String, PixelData> pixelDataCache = new HashMap<>();

    public static class PixelData {
        public final int width;
        public final int height;
        public final int[] pixels; // ARGB pixel values (0xAARRGGBB)

        public PixelData(int width, int height, int[] pixels) {
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }
    }

    public OverlayTextureManager() {}

    /**
     * Processes texture creation and pixel data caching during client tick.
     */
    public void tick(OverlayStorage storage) {
        if (storage == null) return;
        for (OverlayData.ImageOverlay overlay : storage.getLoadedOverlays().values()) {
            if (overlay.imageFilename != null && !pixelDataCache.containsKey(overlay.imageFilename)) {
                loadAndUploadTexture(overlay.imageFilename);
            }
        }
    }

    /**
     * Retrieves the cached raw ARGB pixel grid data for an image overlay.
     * Auto-loads synchronously if not already cached.
     */
    public PixelData getPixelData(String imageFilename) {
        if (imageFilename == null) return null;
        if (!pixelDataCache.containsKey(imageFilename)) {
            loadAndUploadTexture(imageFilename);
        }
        return pixelDataCache.get(imageFilename);
    }

    public Identifier getTexture(String imageFilename) {
        return textureCache.get(imageFilename);
    }

    public GpuTextureView getTextureView(String imageFilename) {
        Identifier id = textureCache.get(imageFilename);
        if (id == null) return null;
        Object texture = Minecraft.getInstance().getTextureManager().getTexture(id);
        if (texture == null) return null;
        if (texture instanceof GpuTextureView view) {
            return view;
        }
        try {
            Method m = texture.getClass().getMethod("getTextureView");
            return (GpuTextureView) m.invoke(texture);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void loadAndUploadTexture(String imageFilename) {
        Path imagesDir = OverlayStorage.getImagesPath();
        File imageFile = imagesDir.resolve(imageFilename).toFile();
        if (!imageFile.exists()) {
            LOGGER.warn("Overlay image not found: {} (looked in {})", imageFilename, imagesDir.toAbsolutePath());
            textureCache.put(imageFilename, null);
            pixelDataCache.put(imageFilename, null);
            return;
        }

        try {
            String lower = imageFilename.toLowerCase();
            NativeImage nativeImage;
            int width, height;
            int[] argbPixels;

            if (lower.endsWith(".png")) {
                try (InputStream is = new FileInputStream(imageFile)) {
                    nativeImage = NativeImage.read(is);
                    width = nativeImage.getWidth();
                    height = nativeImage.getHeight();
                    argbPixels = new int[width * height];
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            int pixel = nativeImage.getPixel(x, y);
                            int a = (pixel >> 24) & 0xFF;
                            int r = (pixel >> 16) & 0xFF;
                            int g = (pixel >> 8) & 0xFF;
                            int b = pixel & 0xFF;
                            argbPixels[y * width + x] = (a << 24) | (r << 16) | (g << 8) | b;
                        }
                    }
                }
            } else {
                BufferedImage buffered = ImageIO.read(imageFile);
                if (buffered == null) {
                    LOGGER.warn("ImageIO returned null for overlay image: {}", imageFile.getAbsolutePath());
                    textureCache.put(imageFilename, null);
                    pixelDataCache.put(imageFilename, null);
                    return;
                }
                width = buffered.getWidth();
                height = buffered.getHeight();
                argbPixels = new int[width * height];
                buffered.getRGB(0, 0, width, height, argbPixels, 0, width);

                nativeImage = new NativeImage(NativeImage.Format.RGBA, width, height, false);
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        int argb = argbPixels[y * width + x];
                        int a = (argb >> 24) & 0xFF;
                        int r = (argb >> 16) & 0xFF;
                        int g = (argb >> 8) & 0xFF;
                        int b = argb & 0xFF;
                        int abgr = (a << 24) | (b << 16) | (g << 8) | r;
                        nativeImage.setPixel(x, y, abgr);
                    }
                }
            }

            pixelDataCache.put(imageFilename, new PixelData(width, height, argbPixels));

            String safeName = imageFilename.toLowerCase().replaceAll("[^a-z0-9_./]", "_");
            Identifier id = Identifier.fromNamespaceAndPath(NAMESPACE, "overlays/" + safeName);
            registerNativeImage(id, imageFilename, nativeImage);
            textureCache.put(imageFilename, id);
        } catch (Exception e) {
            LOGGER.warn("Failed to load overlay image '{}'", imageFile.getAbsolutePath(), e);
            textureCache.put(imageFilename, null);
            pixelDataCache.put(imageFilename, null);
        }
    }

    private void registerNativeImage(Identifier id, String imageFilename, NativeImage nativeImage) {
        try {
            Class<?> dynTexClass = Class.forName("net.minecraft.client.renderer.texture.DynamicTexture");
            Object dynTex;
            try {
                dynTex = dynTexClass.getConstructor(java.util.function.Supplier.class, NativeImage.class)
                        .newInstance((java.util.function.Supplier<String>) () -> "boshysbteutils/overlay/" + imageFilename, nativeImage);
            } catch (NoSuchMethodException e) {
                dynTex = dynTexClass.getConstructor(NativeImage.class).newInstance(nativeImage);
            }
            Method registerMethod = Minecraft.getInstance().getTextureManager().getClass()
                    .getMethod("register", Identifier.class, Class.forName("net.minecraft.client.renderer.texture.AbstractTexture"));
            registerMethod.invoke(Minecraft.getInstance().getTextureManager(), id, dynTex);
        } catch (Throwable ignored) {
            nativeImage.close();
        }
    }

    public void evict(String imageFilename) {
        pixelDataCache.remove(imageFilename);
        Identifier id = textureCache.remove(imageFilename);
        if (id != null) {
            Minecraft.getInstance().getTextureManager().release(id);
        }
    }

    public void evictAll() {
        pixelDataCache.clear();
        for (Map.Entry<String, Identifier> entry : textureCache.entrySet()) {
            if (entry.getValue() != null) {
                Minecraft.getInstance().getTextureManager().release(entry.getValue());
            }
        }
        textureCache.clear();
    }
}