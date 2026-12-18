package com.boshys.bteutils.overlay;

import com.boshys.bteutils.BoshysBTEUtils;
import com.boshys.bteutils.rendering.CustomParticleRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderPassRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class OverlayRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(OverlayRenderer.class);
    public static final Identifier OVERLAY_PHASE = Identifier.fromNamespaceAndPath("boshysbteutils", "overlay");

    // Default density cap: maximum pixels allowed per 1x1 block
    private static final int DEFAULT_MAX_PIXELS_PER_BLOCK = 10;
    private static final double TILE_SIZE_BLOCKS = 16.0;

    private final OverlayStorage storage;
    private final OverlayTextureManager textureManager;
    private final Set<String> loggedOverlays = new HashSet<>();

    private static class CachedMesh {
        final long meshKey;
        final List<MergedQuad> quads;
        final Vec3 normalOffset;

        CachedMesh(long meshKey, List<MergedQuad> quads, Vec3 normalOffset) {
            this.meshKey = meshKey;
            this.quads = quads;
            this.normalOffset = normalOffset;
        }
    }

    private static class MergedQuad {
        final Vec3 wTL, wTR, wBR, wBL;
        final Vec3 wCenter;
        final float r, g, b, a;

        MergedQuad(Vec3 wTL, Vec3 wTR, Vec3 wBR, Vec3 wBL, Vec3 wCenter, float r, float g, float b, float a) {
            this.wTL = wTL;
            this.wTR = wTR;
            this.wBR = wBR;
            this.wBL = wBL;
            this.wCenter = wCenter;
            this.r = r;
            this.g = g;
            this.b = b;
            this.a = a;
        }
    }

    private final Map<String, CachedMesh> meshCache = new HashMap<>();

    private record PixelQuadState(
            Vec3 pTL, Vec3 pTR, Vec3 pBR, Vec3 pBL,
            Vec3 normalOffset,
            float r, float g, float b, float a,
            double distSq
    ) {}

    private List<PixelQuadState> sortedQuads = List.of();
    private CustomParticleRenderer.PreparedQuadMesh preparedOverlayMesh;

    public OverlayRenderer(OverlayStorage storage, OverlayTextureManager textureManager) {
        this.storage = storage;
        this.textureManager = textureManager;
    }

    public static void register(OverlayStorage storage, OverlayTextureManager textureManager) {
        OverlayRenderer renderer = new OverlayRenderer(storage, textureManager);
        LevelExtractionEvents.END_EXTRACTION.register(renderer::extract);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.register(OVERLAY_PHASE, renderer::render);
    }

    /**
     * Sequence:
     * - dist <= 10.0 blocks: LOD Level 0 (divisor 1.0)
     * - 10.0 < dist <= 17.5: LOD Level 1 (divisor 1.5)
     * - 17.5 < dist <= 25.0: LOD Level 2 (divisor 1.5^2 = 2.25)
     * - Every 7.5 blocks after 10.0, divides by 1.5 again.
     */
    public static int getLodLevel(double dist) {
        if (dist <= 10.0) {
            return 0;
        }
        return (int) Math.floor((dist - 10.0) / 7.5) + 1;
    }

    public static double getLodDivisor(int lodLevel) {
        if (lodLevel <= 0) {
            return 1.0;
        }
        return Math.pow(1.5, lodLevel);
    }

    private void clearPreparedMesh() {
        if (preparedOverlayMesh != null) {
            preparedOverlayMesh.close();
            preparedOverlayMesh = null;
        }
    }

    public void extract(LevelExtractionContext context) {
        clearPreparedMesh();
        sortedQuads = List.of();

        Minecraft client = Minecraft.getInstance();
        if (client.level == null || client.player == null) return;

        Map<String, OverlayData.ImageOverlay> overlays = storage.getLoadedOverlays();
        if (overlays.isEmpty()) return;

        Vec3 camPos = context.levelState().cameraRenderState.pos;

        FrustumIntersection frustum = null;
        if (context.levelState() != null && context.levelState().cameraRenderState != null) {
            Matrix4f projection = context.levelState().cameraRenderState.projectionMatrix;
            Matrix4f modelView = new Matrix4f().rotation(new Quaternionf(context.levelState().cameraRenderState.orientation).conjugate());

            if (projection != null) {
                Matrix4f mvp = new Matrix4f(projection).mul(modelView);
                frustum = new FrustumIntersection(mvp);
            }
        }

        int renderDistanceChunks = BoshysBTEUtils.getConfig().overlayRenderDistance;
        if (renderDistanceChunks < 0) {
            renderDistanceChunks = (client.options != null) ? client.options.getEffectiveRenderDistance() : 16;
        }

        double cullDist = (renderDistanceChunks == 0) ? Double.MAX_VALUE : renderDistanceChunks * 16.0;
        double cullDistSq = cullDist * cullDist;

        List<PixelQuadState> candidateQuads = new ArrayList<>();

        for (Map.Entry<String, OverlayData.ImageOverlay> entry : overlays.entrySet()) {
            String overlayKey = entry.getKey();
            OverlayData.ImageOverlay overlay = entry.getValue();

            if (!overlay.visible) continue;
            if (storage.getTempHiddenOverlays().contains(OverlayData.toSafeFilename(overlay.displayName))) continue;
            if (overlay.corners == null || overlay.corners.length < 4) continue;

            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
            double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;

            for (Vec3 corner : overlay.corners) {
                if (corner == null) continue;
                minX = Math.min(minX, corner.x);
                minY = Math.min(minY, corner.y);
                minZ = Math.min(minZ, corner.z);
                maxX = Math.max(maxX, corner.x);
                maxY = Math.max(maxY, corner.y);
                maxZ = Math.max(maxZ, corner.z);
            }
            if (minX > maxX || minY > maxY || minZ > maxZ) continue;

            double distToX = Math.max(0, Math.max(minX - camPos.x, camPos.x - maxX));
            double distToY = Math.max(0, Math.max(minY - camPos.y, camPos.y - maxY));
            double distToZ = Math.max(0, Math.max(minZ - camPos.z, camPos.z - maxZ));
            double overlayClosestDistSq = distToX * distToX + distToY * distToY + distToZ * distToZ;

            if (overlayClosestDistSq > cullDistSq) continue;

            if (!isBoxInFrustum(frustum, minX - camPos.x, minY - camPos.y, minZ - camPos.z,
                    maxX - camPos.x, maxY - camPos.y, maxZ - camPos.z)) {
                continue;
            }

            OverlayTextureManager.PixelData pixelData = textureManager.getPixelData(overlay.imageFilename);
            if (pixelData == null || pixelData.pixels == null || pixelData.width <= 0 || pixelData.height <= 0) {
                if (loggedOverlays.add("missing:" + overlayKey + ":" + overlay.imageFilename)) {
                    LOGGER.warn("Overlay '{}' missing pixelData for image '{}'", overlay.displayName, overlay.imageFilename);
                }
                continue;
            }

            Vec3 c0 = overlay.corners[0];
            Vec3 c1 = overlay.corners[1];
            Vec3 c2 = overlay.corners[2];
            Vec3 c3 = overlay.corners[3];
            if (c0 == null || c1 == null || c2 == null || c3 == null) continue;

            double fullWorldWidth = Math.max(c1.distanceTo(c0), c2.distanceTo(c3));
            double fullWorldHeight = Math.max(c3.distanceTo(c0), c2.distanceTo(c1));

            int numTilesX = Math.max(1, (int) Math.ceil(fullWorldWidth / TILE_SIZE_BLOCKS));
            int numTilesY = Math.max(1, (int) Math.ceil(fullWorldHeight / TILE_SIZE_BLOCKS));

            long overlayBaseKey = computeMeshKey(overlay, pixelData, fullWorldWidth, fullWorldHeight);
            int beforeOverlayQuads = candidateQuads.size();

            for (int ty = 0; ty < numTilesY; ty++) {
                double v0 = (double) ty / numTilesY;
                double v1 = (double) (ty + 1) / numTilesY;

                for (int tx = 0; tx < numTilesX; tx++) {
                    double u0 = (double) tx / numTilesX;
                    double u1 = (double) (tx + 1) / numTilesX;

                    Vec3 t0 = bilinearInterpolate(c0, c1, c2, c3, u0, v0);
                    Vec3 t1 = bilinearInterpolate(c0, c1, c2, c3, u1, v0);
                    Vec3 t2 = bilinearInterpolate(c0, c1, c2, c3, u1, v1);
                    Vec3 t3 = bilinearInterpolate(c0, c1, c2, c3, u0, v1);

                    double tileMinX = Math.min(Math.min(t0.x, t1.x), Math.min(t2.x, t3.x));
                    double tileMaxX = Math.max(Math.max(t0.x, t1.x), Math.max(t2.x, t3.x));
                    double tileMinY = Math.min(Math.min(t0.y, t1.y), Math.min(t2.y, t3.y));
                    double tileMaxY = Math.max(Math.max(t0.y, t1.y), Math.max(t2.y, t3.y));
                    double tileMinZ = Math.min(Math.min(t0.z, t1.z), Math.min(t2.z, t3.z));
                    double tileMaxZ = Math.max(Math.max(t0.z, t1.z), Math.max(t2.z, t3.z));

                    if (!isBoxInFrustum(frustum, tileMinX - camPos.x, tileMinY - camPos.y, tileMinZ - camPos.z,
                            tileMaxX - camPos.x, tileMaxY - camPos.y, tileMaxZ - camPos.z)) {
                        continue;
                    }

                    double tileCenterX = (tileMinX + tileMaxX) * 0.5;
                    double tileCenterY = (tileMinY + tileMaxY) * 0.5;
                    double tileCenterZ = (tileMinZ + tileMaxZ) * 0.5;

                    double tileDistSq = (tileCenterX - camPos.x) * (tileCenterX - camPos.x)
                            + (tileCenterY - camPos.y) * (tileCenterY - camPos.y)
                            + (tileCenterZ - camPos.z) * (tileCenterZ - camPos.z);

                    if (tileDistSq > cullDistSq) continue;

                    double tileDist = Math.sqrt(tileDistSq);
                    int lodLevel = getLodLevel(tileDist);

                    String cacheTileKey = overlayKey + "_t_" + tx + "_" + ty + "_lod_" + lodLevel;

                    CachedMesh cached = meshCache.get(cacheTileKey);

                    if (cached == null || cached.meshKey != overlayBaseKey) {
                        int srcX0 = (int) Math.floor(u0 * pixelData.width);
                        int srcX1 = (int) Math.min(pixelData.width, Math.ceil(u1 * pixelData.width));
                        int srcY0 = (int) Math.floor(v0 * pixelData.height);
                        int srcY1 = (int) Math.min(pixelData.height, Math.ceil(v1 * pixelData.height));

                        int tileW = Math.max(1, srcX1 - srcX0);
                        int tileH = Math.max(1, srcY1 - srcY0);
                        int[] tilePixels = new int[tileW * tileH];

                        for (int py = 0; py < tileH; py++) {
                            int srcY = Math.min(pixelData.height - 1, srcY0 + py);
                            int srcRow = srcY * pixelData.width;
                            int dstRow = py * tileW;
                            for (int px = 0; px < tileW; px++) {
                                int srcX = Math.min(pixelData.width - 1, srcX0 + px);
                                tilePixels[dstRow + px] = pixelData.pixels[srcRow + srcX];
                            }
                        }

                        Vec3[] tileCorners = new Vec3[]{t0, t1, t2, t3};
                        cached = buildGreedyMesh(tileCorners, tileW, tileH, tilePixels,
                                overlay.imageOpacity, lodLevel, fullWorldWidth, fullWorldHeight, overlayBaseKey);
                        meshCache.put(cacheTileKey, cached);
                    }

                    for (MergedQuad quad : cached.quads) {
                        Vec3 relCenter = quad.wCenter.subtract(camPos);
                        double distSq = relCenter.lengthSqr();

                        Vec3 pTL = quad.wTL.subtract(camPos);
                        Vec3 pTR = quad.wTR.subtract(camPos);
                        Vec3 pBR = quad.wBR.subtract(camPos);
                        Vec3 pBL = quad.wBL.subtract(camPos);

                        candidateQuads.add(new PixelQuadState(
                                pTL, pTR, pBR, pBL,
                                cached.normalOffset,
                                quad.r, quad.g, quad.b, quad.a,
                                distSq
                        ));
                    }
                }
            }

            if (loggedOverlays.add("stats:" + overlayKey + ":" + overlay.imageFilename)) {
                LOGGER.info("Overlay '{}' ({}) built {} quads, imageOpacity={}, size={}x{}",
                        overlay.displayName, overlay.imageFilename,
                        candidateQuads.size() - beforeOverlayQuads,
                        overlay.imageOpacity, pixelData.width, pixelData.height);
            }
        }

        if (candidateQuads.isEmpty()) return;

        candidateQuads.sort(Comparator.comparingDouble(PixelQuadState::distSq));
        sortedQuads = candidateQuads;

        PoseStack poseStack = new PoseStack();
        Matrix4f matrix = poseStack.last().pose();
        preparedOverlayMesh = CustomParticleRenderer.prepareQuads("boshysbteutils_overlay_vertices", buffer -> {
            for (PixelQuadState quad : sortedQuads) {
                build2DQuad(buffer, matrix, quad.pTL, quad.pTR, quad.pBR, quad.pBL,
                        quad.normalOffset, quad.r, quad.g, quad.b, quad.a);
            }
        });
    }

    private static boolean isBoxInFrustum(FrustumIntersection frustum, double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (frustum == null) return true;
        float fMinX = (float) Math.min(minX, maxX);
        float fMaxX = (float) Math.max(minX, maxX);
        float fMinY = (float) Math.min(minY, maxY);
        float fMaxY = (float) Math.max(minY, maxY);
        float fMinZ = (float) Math.min(minZ, maxZ);
        float fMaxZ = (float) Math.max(minZ, maxZ);
        return frustum.testAab(fMinX, fMinY, fMinZ, fMaxX, fMaxY, fMaxZ);
    }

    private static Vec3 bilinearInterpolate(Vec3 c0, Vec3 c1, Vec3 c2, Vec3 c3, double u, double v) {
        double topX = c0.x + u * (c1.x - c0.x);
        double topY = c0.y + u * (c1.y - c0.y);
        double topZ = c0.z + u * (c1.z - c0.z);

        double botX = c3.x + u * (c2.x - c3.x);
        double botY = c3.y + u * (c2.y - c3.y);
        double botZ = c3.z + u * (c2.z - c3.z);

        return new Vec3(
                topX + v * (botX - topX),
                topY + v * (botY - topY),
                topZ + v * (botZ - topZ)
        );
    }

    private static CachedMesh buildGreedyMesh(Vec3[] tileCorners, int tileW, int tileH, int[] tilePixels,
                                              float overlayOpacity, int lodLevel,
                                              double fullWorldWidth, double fullWorldHeight, long meshKey) {
        Vec3 t0 = tileCorners[0];
        Vec3 t1 = tileCorners[1];
        Vec3 t2 = tileCorners[2];
        Vec3 t3 = tileCorners[3];

        double tileSpanX = Math.max(t1.distanceTo(t0), t2.distanceTo(t3));
        double tileSpanY = Math.max(t3.distanceTo(t0), t2.distanceTo(t1));

        double lodDivisor = getLodDivisor(lodLevel);
        double effectivePixelsPerBlock = Math.max(0.25, DEFAULT_MAX_PIXELS_PER_BLOCK / lodDivisor);

        int targetW = Math.max(1, (int) Math.ceil(tileSpanX * effectivePixelsPerBlock));
        int targetH = Math.max(1, (int) Math.ceil(tileSpanY * effectivePixelsPerBlock));

        int w = tileW;
        int h = tileH;
        int[] pixels = tilePixels;

        if (w > targetW || h > targetH) {
            int downW = Math.min(w, targetW);
            int downH = Math.min(h, targetH);
            int[] downscaled = new int[downW * downH];

            for (int dy = 0; dy < downH; dy++) {
                int srcY = (dy * h) / downH;
                int dstRow = dy * downW;
                int srcRow = srcY * w;
                for (int dx = 0; dx < downW; dx++) {
                    int srcX = (dx * w) / downW;
                    downscaled[dstRow + dx] = pixels[srcRow + srcX];
                }
            }

            w = downW;
            h = downH;
            pixels = downscaled;
        }

        Vec3 diag1 = t2.subtract(t0);
        Vec3 diag2 = t3.subtract(t1);
        Vec3 overlayNormal = diag1.cross(diag2);
        Vec3 normalOffset;
        if (overlayNormal.lengthSqr() > 1e-6) {
            normalOffset = overlayNormal.normalize().scale(0.002);
        } else {
            normalOffset = new Vec3(0, 0.002, 0);
        }

        BitSet visited = new BitSet(w * h);
        List<MergedQuad> quads = new ArrayList<>();

        for (int imgY = 0; imgY < h; imgY++) {
            int rowOffset = imgY * w;
            for (int imgX = 0; imgX < w; imgX++) {
                int idx = rowOffset + imgX;
                if (visited.get(idx)) continue;

                int argb = pixels[idx];
                int alpha = (argb >> 24) & 0xFF;

                if (alpha <= 0 || (alpha / 255.0f) * overlayOpacity <= 0.001f) {
                    visited.set(idx);
                    continue;
                }

                int rectW = 1;
                while (imgX + rectW < w
                        && !visited.get(rowOffset + imgX + rectW)
                        && pixels[rowOffset + imgX + rectW] == argb) {
                    rectW++;
                }

                int rectH = 1;
                while (imgY + rectH < h) {
                    boolean canExtendRow = true;
                    int nextRowOffset = (imgY + rectH) * w;
                    for (int k = 0; k < rectW; k++) {
                        int checkIdx = nextRowOffset + imgX + k;
                        if (visited.get(checkIdx) || pixels[checkIdx] != argb) {
                            canExtendRow = false;
                            break;
                        }
                    }
                    if (!canExtendRow) break;
                    rectH++;
                }

                for (int dy = 0; dy < rectH; dy++) {
                    int markRowOffset = (imgY + dy) * w;
                    for (int dx = 0; dx < rectW; dx++) {
                        visited.set(markRowOffset + imgX + dx);
                    }
                }

                float r = ((argb >> 16) & 0xFF) / 255.0f;
                float g = ((argb >> 8) & 0xFF) / 255.0f;
                float b = (argb & 0xFF) / 255.0f;
                float a = (alpha / 255.0f) * overlayOpacity;

                double lu0 = (double) imgX / w;
                double lu1 = (double) (imgX + rectW) / w;
                double lv0 = (double) imgY / h;
                double lv1 = (double) (imgY + rectH) / h;

                Vec3 wTL = bilinearInterpolate(t0, t1, t2, t3, lu0, lv0);
                Vec3 wTR = bilinearInterpolate(t0, t1, t2, t3, lu1, lv0);
                Vec3 wBR = bilinearInterpolate(t0, t1, t2, t3, lu1, lv1);
                Vec3 wBL = bilinearInterpolate(t0, t1, t2, t3, lu0, lv1);
                Vec3 wCenter = bilinearInterpolate(t0, t1, t2, t3,
                        (lu0 + lu1) * 0.5, (lv0 + lv1) * 0.5);

                quads.add(new MergedQuad(wTL, wTR, wBR, wBL, wCenter, r, g, b, a));
            }
        }

        return new CachedMesh(meshKey, quads, normalOffset);
    }

    private static long computeMeshKey(OverlayData.ImageOverlay overlay, OverlayTextureManager.PixelData pixelData,
                                       double fullWorldWidth, double fullWorldHeight) {
        long result = 1;
        if (overlay.corners != null) {
            for (Vec3 c : overlay.corners) {
                if (c == null) continue;
                result = 31 * result + Double.doubleToLongBits(c.x);
                result = 31 * result + Double.doubleToLongBits(c.y);
                result = 31 * result + Double.doubleToLongBits(c.z);
            }
        }
        result = 31 * result + Double.doubleToLongBits(fullWorldWidth);
        result = 31 * result + Double.doubleToLongBits(fullWorldHeight);
        result = 31 * result + Float.floatToIntBits(overlay.imageOpacity);
        result = 31 * result + (overlay.imageFilename != null ? overlay.imageFilename.hashCode() : 0);
        if (pixelData != null) {
            result = 31 * result + pixelData.width;
            result = 31 * result + pixelData.height;
            result = 31 * result + System.identityHashCode(pixelData.pixels);
        }
        return result;
    }

    public void render(LevelRenderPassRenderContext context) {
        if (preparedOverlayMesh == null) return;

        RenderType renderType = getOverlayRenderType();
        if (renderType == null) return;

        CustomParticleRenderer.drawPreparedMesh(context, renderType, preparedOverlayMesh);
    }

    private static RenderType getOverlayRenderType() {
        return CustomParticleRenderer.getMarkerRenderType();
    }

    private static void build2DQuad(VertexConsumer builder, Matrix4f matrix,
                                    Vec3 pTL, Vec3 pTR, Vec3 pBR, Vec3 pBL,
                                    Vec3 offset, float r, float g, float b, float a) {
        CustomParticleRenderer.quad(
                builder,
                matrix,
                pTL.x + offset.x, pTL.y + offset.y, pTL.z + offset.z,
                pTR.x + offset.x, pTR.y + offset.y, pTR.z + offset.z,
                pBR.x + offset.x, pBR.y + offset.y, pBR.z + offset.z,
                pBL.x + offset.x, pBL.y + offset.y, pBL.z + offset.z,
                r, g, b, a
        );
    }

    public void close() {
        clearPreparedMesh();
        meshCache.clear();
        sortedQuads = List.of();
        loggedOverlays.clear();
    }
}