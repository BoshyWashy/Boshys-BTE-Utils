package com.boshys.bteutils.rendering;

import com.boshys.bteutils.BoshysBTEUtils;
import com.boshys.bteutils.data.MarkerData;
import com.boshys.bteutils.overlay.OverlayData;
import com.boshys.bteutils.overlay.OverlayRenderer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderPassRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public class CustomParticleRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(CustomParticleRenderer.class);
    public static final Identifier MARKER_PHASE = Identifier.fromNamespaceAndPath("boshysbteutils", "marker");

    private static List<ConnectionRenderState> connectionStates = new ArrayList<>();
    private static List<MarkerRenderState> markerStates = new ArrayList<>();
    private static Vec3 cameraPos = Vec3.ZERO;
    private static RenderPipeline cachedQuadPipeline;
    private static RenderType cachedRenderType;
    private static PreparedQuadMesh preparedMarkerMesh;
    private static boolean loggedMissingRenderType = false;
    private static boolean loggedDrawError = false;
    private static boolean loggedEmptyMesh = false;

    public record PreparedQuadMesh(GpuBuffer vertexBuffer, int indexCount) {
        public void close() {
            if (vertexBuffer != null) {
                vertexBuffer.close();
            }
        }
    }

    private record ConnectionRenderState(
            double x1, double y1, double z1,
            double x2, double y2, double z2,
            float r, float g, float b, float a,
            float thickness,
            boolean isSelected
    ) {}

    private record MarkerRenderState(
            double x, double y, double z,
            float r, float g, float b, float a,
            float halfX, float halfY, float halfZ,
            boolean isSelected,
            double circleRadius,
            float cr, float cg, float cb, float ca,
            float circleThickness,
            float circleSegmentPercent
    ) {}

    public static void register() {
        LevelExtractionEvents.END_EXTRACTION.register(CustomParticleRenderer::extract);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.addPhaseOrdering(OverlayRenderer.OVERLAY_PHASE, MARKER_PHASE);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.register(MARKER_PHASE, CustomParticleRenderer::render);
        LOGGER.info("Registered CustomParticleRenderer on LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES");
    }

    public static void extract(LevelExtractionContext context) {
        clearPreparedMarkerMesh();

        Minecraft client = Minecraft.getInstance();
        if (client.level == null || client.player == null) {
            connectionStates = List.of();
            markerStates = List.of();
            return;
        }

        cameraPos = context.levelState().cameraRenderState.pos;

        List<ConnectionRenderState> connList = new ArrayList<>();
        if (BoshysBTEUtils.getConfig().enableMarkers && !BoshysBTEUtils.markerConnections.isEmpty()) {
            Color defaultLineColour = new Color(BoshysBTEUtils.getConfig().lineColour);
            float defaultR = defaultLineColour.getRed() / 255f;
            float defaultG = defaultLineColour.getGreen() / 255f;
            float defaultB = defaultLineColour.getBlue() / 255f;
            float defaultA = clamp01(BoshysBTEUtils.getConfig().lineOpacity);
            float defaultThickness = BoshysBTEUtils.getConfig().lineThickness;

            for (MarkerData.MarkerConnection conn : BoshysBTEUtils.markerConnections) {
                Vec3 pos1 = conn.marker1.position;
                Vec3 pos2 = conn.marker2.position;

                double x1 = pos1.x - cameraPos.x;
                double y1 = pos1.y - cameraPos.y;
                double z1 = pos1.z - cameraPos.z;
                double x2 = pos2.x - cameraPos.x;
                double y2 = pos2.y - cameraPos.y;
                double z2 = pos2.z - cameraPos.z;

                Color connColour = conn.lineColour >= 0 ? new Color(conn.lineColour) : defaultLineColour;
                float r = conn.lineColour >= 0 ? connColour.getRed() / 255f : defaultR;
                float g = conn.lineColour >= 0 ? connColour.getGreen() / 255f : defaultG;
                float b = conn.lineColour >= 0 ? connColour.getBlue() / 255f : defaultB;
                float a = conn.lineOpacity >= 0 ? clamp01(conn.lineOpacity) : defaultA;
                float thickness = conn.lineThickness >= 0 ? conn.lineThickness : defaultThickness;

                boolean isSelected = BoshysBTEUtils.selectedConnections.contains(conn);
                float renderR = r, renderG = g, renderB = b, renderA = a;
                float renderThickness = thickness * 0.08f;

                if (isSelected) {
                    renderR = Math.min(1.0f, r + 0.3f);
                    renderG = Math.min(1.0f, g + 0.3f);
                    renderB = Math.min(1.0f, b + 0.3f);
                    renderA = Math.max(renderA, 0.45f);
                    renderThickness *= 1.5f;
                }

                connList.add(new ConnectionRenderState(x1, y1, z1, x2, y2, z2,
                        renderR, renderG, renderB, renderA, renderThickness, isSelected));
            }
        }
        connectionStates = connList;

        List<MarkerRenderState> markerList = new ArrayList<>();

        if (BoshysBTEUtils.getConfig().enableMarkers && !BoshysBTEUtils.markers.isEmpty()) {
            for (MarkerData.TeleportMarker marker : BoshysBTEUtils.markers) {
                double distSq = marker.position.distanceToSqr(cameraPos);
                if (distSq > 1024 * 1024) continue;

                Color markerColour = new Color(marker.colour);
                float r = markerColour.getRed() / 255f;
                float g = markerColour.getGreen() / 255f;
                float b = markerColour.getBlue() / 255f;
                float a = clamp01(marker.opacity);

                double x = marker.position.x - cameraPos.x;
                double y = marker.position.y - cameraPos.y;
                double z = marker.position.z - cameraPos.z;

                float halfX = marker.scale;
                float halfY = marker.scale;
                float halfZ = marker.scale;
                boolean isSelected = BoshysBTEUtils.selectedMarkers.contains(marker);

                if (isSelected) {
                    halfX *= 1.2f;
                    halfY *= 1.2f;
                    halfZ *= 1.2f;
                    r = Math.min(1.0f, r + 0.3f);
                    g = Math.min(1.0f, g + 0.3f);
                    b = Math.min(1.0f, b + 0.3f);
                    a = Math.max(a, 0.55f);
                }

                float cr = 0, cg = 0, cb = 0, ca = 0, circleThickness = 0, circleSegmentPercent = 0;
                double circleRadius = 0;
                if (marker.circleRadius > 0) {
                    Color defaultCircleColor = new Color(BoshysBTEUtils.getConfig().circleColour);
                    cr = marker.circleColour >= 0
                            ? new Color(marker.circleColour).getRed() / 255f
                            : defaultCircleColor.getRed() / 255f;
                    cg = marker.circleColour >= 0
                            ? new Color(marker.circleColour).getGreen() / 255f
                            : defaultCircleColor.getGreen() / 255f;
                    cb = marker.circleColour >= 0
                            ? new Color(marker.circleColour).getBlue() / 255f
                            : defaultCircleColor.getBlue() / 255f;
                    ca = marker.circleOpacity >= 0
                            ? clamp01(marker.circleOpacity)
                            : clamp01(BoshysBTEUtils.getConfig().circleOpacity);
                    circleThickness = marker.circleThickness >= 0
                            ? marker.circleThickness
                            : BoshysBTEUtils.getConfig().circleThickness;
                    circleSegmentPercent = marker.circleSegmentPercent >= 0
                            ? marker.circleSegmentPercent
                            : BoshysBTEUtils.getConfig().circleSegmentPercent;
                    circleRadius = marker.circleRadius;
                }

                markerList.add(new MarkerRenderState(x, y, z, r, g, b, a, halfX, halfY, halfZ, isSelected,
                        circleRadius, cr, cg, cb, ca, circleThickness * 0.08f, circleSegmentPercent));
            }
        }

        if (BoshysBTEUtils.getOverlayStorage() != null) {
            Map<String, OverlayData.ImageOverlay> overlays = BoshysBTEUtils.getOverlayStorage().getLoadedOverlays();
            if (overlays != null && !overlays.isEmpty()) {
                float defaultScale = BoshysBTEUtils.getConfig().markerScale;

                for (OverlayData.ImageOverlay overlay : overlays.values()) {
                    if (!overlay.visible || !overlay.markersVisible) continue;
                    if (BoshysBTEUtils.getOverlayStorage().getTempHiddenOverlays().contains(OverlayData.toSafeFilename(overlay.displayName))) continue;

                    if (overlay.corners != null && overlay.corners.length >= 4) {
                        for (int i = 0; i < 4; i++) {
                            Vec3 cornerPos = overlay.corners[i];
                            if (cornerPos == null) continue;

                            double distSq = cornerPos.distanceToSqr(cameraPos);
                            if (distSq > 1024 * 1024) continue;

                            boolean isSelected = (BoshysBTEUtils.selectedOverlayCorner == overlay && BoshysBTEUtils.selectedCornerIndex == i);
                            float scale = isSelected ? defaultScale * 1.2f : defaultScale;
                            float alpha = isSelected ? 0.95f : 0.75f;

                            double x = cornerPos.x - cameraPos.x;
                            double y = cornerPos.y - cameraPos.y;
                            double z = cornerPos.z - cameraPos.z;

                            markerList.add(new MarkerRenderState(x, y, z, 1.0f, 1.0f, 1.0f, alpha,
                                    scale, scale, scale, isSelected,
                                    0, 0, 0, 0, 0, 0, 0));
                        }
                    }

                    if (overlay.anchor != null) {
                        Vec3 anchorPos = overlay.anchor;
                        double distSq = anchorPos.distanceToSqr(cameraPos);
                        if (distSq <= 1024 * 1024) {
                            boolean isSelected = (BoshysBTEUtils.selectedOverlayCorner == overlay && BoshysBTEUtils.selectedCornerIndex == 4);
                            float scale = isSelected ? defaultScale * 1.2f : defaultScale;
                            float alpha = isSelected ? 0.95f : 0.75f;

                            double x = anchorPos.x - cameraPos.x;
                            double y = anchorPos.y - cameraPos.y;
                            double z = anchorPos.z - cameraPos.z;

                            markerList.add(new MarkerRenderState(x, y, z, 1.0f, 1.0f, 1.0f, alpha,
                                    scale, scale, scale, isSelected,
                                    0, 0, 0, 0, 0, 0, 0));
                        }
                    }
                }
            }
        }

        markerStates = markerList;

        if (!connectionStates.isEmpty() || !markerStates.isEmpty()) {
            preparedMarkerMesh = prepareQuads("boshysbteutils_marker_vertices", buffer -> {
                PoseStack poseStack = new PoseStack();
                if (!connectionStates.isEmpty()) {
                    renderConnections(poseStack, buffer);
                }
                if (!markerStates.isEmpty()) {
                    renderMarkersAndCircles(poseStack, buffer);
                }
            });
        }
    }

    public static void render(LevelRenderPassRenderContext context) {
        if (preparedMarkerMesh == null) return;

        RenderType renderType = getMarkerRenderType();
        if (renderType == null) {
            if (!loggedMissingRenderType) {
                loggedMissingRenderType = true;
                LOGGER.warn("No 26.4 RenderType resolved for CustomParticleRenderer; markers/connections will not draw.");
            }
            return;
        }

        drawPreparedMesh(context, renderType, preparedMarkerMesh);
    }

    public static PreparedQuadMesh prepareQuads(String bufferName, Consumer<VertexConsumer> emitter) {
        ByteBufferBuilder localBuffer = new ByteBufferBuilder(2 * 1024 * 1024);
        try {
            BufferBuilder bufferBuilder = new BufferBuilder(
                    localBuffer,
                    PrimitiveTopology.QUADS,
                    DefaultVertexFormat.POSITION_COLOR
            );
            emitter.accept(bufferBuilder);
            MeshData meshData = bufferBuilder.build();
            if (meshData == null) {
                if (!loggedEmptyMesh) {
                    loggedEmptyMesh = true;
                    LOGGER.warn("prepareQuads({}) produced null MeshData", bufferName);
                }
                return null;
            }
            try {
                ByteBuffer vertexBytes = meshData.vertexBuffer();
                int indexCount = meshData.drawState().indexCount();
                if (vertexBytes == null || !vertexBytes.hasRemaining() || indexCount <= 0) {
                    if (!loggedEmptyMesh) {
                        loggedEmptyMesh = true;
                        LOGGER.warn("prepareQuads({}) produced empty mesh: bytes={}, indexCount={}",
                                bufferName, vertexBytes != null ? vertexBytes.remaining() : -1, indexCount);
                    }
                    return null;
                }

                var device = RenderSystem.getDevice();
                if (device == null) {
                    return null;
                }

                GpuBuffer vertexBuffer = device.createBuffer(
                        () -> bufferName,
                        GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                        vertexBytes.remaining()
                );
                device.createCommandEncoder().writeToBuffer(vertexBuffer.slice(), vertexBytes.duplicate());
                return new PreparedQuadMesh(vertexBuffer, indexCount);
            } finally {
                meshData.close();
            }
        } catch (Throwable t) {
            if (!loggedDrawError) {
                loggedDrawError = true;
                LOGGER.warn("26.4 quad buffer preparation failed for {}", bufferName, t);
            }
            return null;
        } finally {
            localBuffer.close();
        }
    }

    public static void drawPreparedMesh(LevelRenderPassRenderContext context, RenderType renderType, PreparedQuadMesh preparedMesh) {
        if (preparedMesh == null || preparedMesh.vertexBuffer() == null || preparedMesh.indexCount() <= 0) {
            return;
        }

        RenderPass pass = context != null ? context.renderPass() : null;
        if (pass == null) {
            if (!loggedDrawError) {
                loggedDrawError = true;
                LOGGER.warn("LevelRenderPassRenderContext.renderPass() returned null; cannot draw {}", renderType);
            }
            return;
        }

        try {
            RenderPipeline pipeline = getQuadPipeline();
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setVertexBuffer(0, preparedMesh.vertexBuffer().slice());

            var sequentialIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            GpuBuffer indexBuffer = sequentialIndices.getBuffer(preparedMesh.indexCount());
            var indexType = sequentialIndices.type();
            pass.getClass()
                    .getMethod("setIndexBuffer", GpuBuffer.class, indexType.getClass())
                    .invoke(pass, indexBuffer, indexType);
            pass.drawIndexed(preparedMesh.indexCount(), 1, 0, 0, 0);
        } catch (Throwable t) {
            if (!loggedDrawError) {
                loggedDrawError = true;
                LOGGER.warn("26.4 RenderPass draw failed for {}", renderType, t);
            }
        }
    }

    private static void clearPreparedMarkerMesh() {
        if (preparedMarkerMesh != null) {
            preparedMarkerMesh.close();
            preparedMarkerMesh = null;
        }
    }

    public static RenderPipeline getQuadPipeline() {
        if (cachedQuadPipeline == null) {
            cachedQuadPipeline = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                    .withLocation("pipeline/boshysbteutils_quads")
                    .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                    .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                    .withVertexShader("core/position_color")
                    .withFragmentShader("core/position_color")
                    .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                    .withPrimitiveTopology(PrimitiveTopology.QUADS)
                    .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                    .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                    .withCull(false)
                    .build();
        }
        return cachedQuadPipeline;
    }

    public static RenderType getMarkerRenderType() {
        if (cachedRenderType != null) {
            return cachedRenderType;
        }
        cachedRenderType = resolveRenderType();
        if (cachedRenderType != null) {
            LOGGER.info("Resolved marker RenderType: {}", cachedRenderType);
        }
        return cachedRenderType;
    }

    private static RenderType resolveRenderType() {
        String[] candidateClasses = {
                "net.minecraft.client.renderer.rendertype.RenderTypes",
                "net.minecraft.client.renderer.RenderType"
        };
        String[] candidateMethods = {
                "debugQuads",
                "translucentPositionColor",
                "positionColorTranslucent",
                "gui",
                "solid",
                "translucent"
        };

        for (String className : candidateClasses) {
            try {
                Class<?> clazz = Class.forName(className);
                for (String methodName : candidateMethods) {
                    try {
                        Method m = clazz.getMethod(methodName);
                        if (Modifier.isStatic(m.getModifiers()) && RenderType.class.isAssignableFrom(m.getReturnType())) {
                            Object result = m.invoke(null);
                            if (result instanceof RenderType rt) {
                                return rt;
                            }
                        }
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static void renderConnections(PoseStack poseStack, VertexConsumer builder) {
        if (builder == null) return;
        for (ConnectionRenderState conn : connectionStates) {
            renderLineAsRect(builder, poseStack,
                    conn.x1, conn.y1, conn.z1, conn.x2, conn.y2, conn.z2,
                    conn.r, conn.g, conn.b, conn.a, conn.thickness);
        }
    }

    private static void renderLineAsRect(VertexConsumer builder, PoseStack poseStack,
                                         double x1, double y1, double z1,
                                         double x2, double y2, double z2,
                                         float r, float g, float b, float a, float thickness) {
        PoseStack.Pose pose = poseStack.last();
        Matrix4f matrix = pose.pose();

        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (length == 0) return;

        double nx = dx / length;
        double ny = dy / length;
        double nz = dz / length;

        double arbitraryX = 0, arbitraryY = 1, arbitraryZ = 0;
        if (Math.abs(ny) > 0.99) {
            arbitraryY = 0;
            arbitraryZ = 1;
        }

        double perp1X = ny * arbitraryZ - nz * arbitraryY;
        double perp1Y = nz * arbitraryX - nx * arbitraryZ;
        double perp1Z = nx * arbitraryY - ny * arbitraryX;
        double perp1Len = Math.sqrt(perp1X * perp1X + perp1Y * perp1Y + perp1Z * perp1Z);
        perp1X /= perp1Len; perp1Y /= perp1Len; perp1Z /= perp1Len;

        double perp2X = ny * perp1Z - nz * perp1Y;
        double perp2Y = nz * perp1X - nx * perp1Z;
        double perp2Z = nx * perp1Y - ny * perp1X;
        double perp2Len = Math.sqrt(perp2X * perp2X + perp2Y * perp2Y + perp2Z * perp2Z);
        perp2X /= perp2Len; perp2Y /= perp2Len; perp2Z /= perp2Len;

        double hx = perp1X * thickness, hy = perp1Y * thickness, hz = perp1Z * thickness;
        double jx = perp2X * thickness, jy = perp2Y * thickness, jz = perp2Z * thickness;

        double s0x = x1 + hx + jx, s0y = y1 + hy + jy, s0z = z1 + hz + jz;
        double s1x = x1 + hx - jx, s1y = y1 + hy - jy, s1z = z1 + hz - jz;
        double s2x = x1 - hx - jx, s2y = y1 - hy - jy, s2z = z1 - hz - jz;
        double s3x = x1 - hx + jx, s3y = y1 - hy + jy, s3z = z1 - hz + jz;

        double e0x = x2 + hx + jx, e0y = y2 + hy + jy, e0z = z2 + hz + jz;
        double e1x = x2 + hx - jx, e1y = y2 + hy - jy, e1z = z2 + hz - jz;
        double e2x = x2 - hx - jx, e2y = y2 - hy - jy, e2z = z2 - hz - jz;
        double e3x = x2 - hx + jx, e3y = y2 - hy + jy, e3z = z2 - hz + jz;

        quad(builder, matrix, s0x, s0y, s0z, s1x, s1y, s1z, e1x, e1y, e1z, e0x, e0y, e0z, r, g, b, a);
        quad(builder, matrix, s2x, s2y, s2z, s3x, s3y, s3z, e3x, e3y, e3z, e2x, e2y, e2z, r, g, b, a);
        quad(builder, matrix, s1x, s1y, s1z, s2x, s2y, s2z, e2x, e2y, e2z, e1x, e1y, e1z, r, g, b, a);
        quad(builder, matrix, s3x, s3y, s3z, s0x, s0y, s0z, e0x, e0y, e0z, e3x, e3y, e3z, r, g, b, a);
        quad(builder, matrix, s0x, s0y, s0z, s3x, s3y, s3z, s2x, s2y, s2z, s1x, s1y, s1z, r, g, b, a);
        quad(builder, matrix, e0x, e0y, e0z, e1x, e1y, e1z, e2x, e2y, e2z, e3x, e3y, e3z, r, g, b, a);
    }

    public static void quad(VertexConsumer builder, Matrix4f matrix,
                            double x1, double y1, double z1,
                            double x2, double y2, double z2,
                            double x3, double y3, double z3,
                            double x4, double y4, double z4,
                            float r, float g, float b, float a) {
        vertex(builder, matrix, (float) x1, (float) y1, (float) z1, r, g, b, a);
        vertex(builder, matrix, (float) x2, (float) y2, (float) z2, r, g, b, a);
        vertex(builder, matrix, (float) x3, (float) y3, (float) z3, r, g, b, a);
        vertex(builder, matrix, (float) x4, (float) y4, (float) z4, r, g, b, a);
    }

    private static void renderMarkersAndCircles(PoseStack poseStack, VertexConsumer builder) {
        if (builder == null) return;
        for (MarkerRenderState marker : markerStates) {
            poseStack.pushPose();
            poseStack.translate(marker.x, marker.y, marker.z);

            buildCuboid(builder, poseStack, marker.halfX, marker.halfY, marker.halfZ,
                    marker.r, marker.g, marker.b, marker.a);

            float maxHalf = Math.max(marker.halfX, Math.max(marker.halfY, marker.halfZ));
            if (marker.isSelected && BoshysBTEUtils.selectedMarkers.size() > 1) {
                renderSelectionRing(builder, poseStack, maxHalf * 1.5f, marker.r, marker.g, marker.b, 0.5f);
            }

            poseStack.popPose();

            if (marker.circleRadius > 0) {
                renderCircleAsRects(builder, poseStack, marker.x, marker.y, marker.z, marker.circleRadius,
                        marker.cr, marker.cg, marker.cb, marker.ca, marker.circleThickness, marker.circleSegmentPercent);
            }
        }
    }

    private static void renderCircleAsRects(VertexConsumer builder, PoseStack poseStack,
                                            double cx, double cy, double cz,
                                            double radius, float r, float g, float b, float a,
                                            float thickness, float segmentPercent) {
        int segments = Math.max(3, Math.min(1000, (int) Math.round(100.0 / segmentPercent)));

        for (int i = 0; i < segments; i++) {
            double angle1 = (Math.PI * 2 * i) / segments;
            double angle2 = (Math.PI * 2 * (i + 1)) / segments;

            double x1 = cx + Math.cos(angle1) * radius;
            double z1 = cz + Math.sin(angle1) * radius;
            double x2 = cx + Math.cos(angle2) * radius;
            double z2 = cz + Math.sin(angle2) * radius;

            renderLineAsRect(builder, poseStack, x1, cy, z1, x2, cy, z2, r, g, b, a, thickness);
        }
    }

    private static void renderSelectionRing(VertexConsumer builder, PoseStack poseStack, float scale, float r, float g, float b, float a) {
        PoseStack.Pose pose = poseStack.last();
        Matrix4f matrix = pose.pose();

        int segments = 16;
        float innerRadius = scale * 0.95f;
        float outerRadius = scale * 1.05f;

        for (int i = 0; i < segments; i++) {
            double angle1 = (Math.PI * 2 * i) / segments;
            double angle2 = (Math.PI * 2 * (i + 1)) / segments;

            float x1_in = (float) (Math.cos(angle1) * innerRadius);
            float z1_in = (float) (Math.sin(angle1) * innerRadius);
            float x1_out = (float) (Math.cos(angle1) * outerRadius);
            float z1_out = (float) (Math.sin(angle1) * outerRadius);

            float x2_in = (float) (Math.cos(angle2) * innerRadius);
            float z2_in = (float) (Math.sin(angle2) * innerRadius);
            float x2_out = (float) (Math.cos(angle2) * outerRadius);
            float z2_out = (float) (Math.sin(angle2) * outerRadius);

            quad(builder, matrix,
                    x1_in, 0, z1_in,
                    x2_in, 0, z2_in,
                    x2_out, 0, z2_out,
                    x1_out, 0, z1_out,
                    r, g, b, a);
        }
    }

    private static void buildCuboid(VertexConsumer builder, PoseStack poseStack,
                                    float hx, float hy, float hz,
                                    float r, float g, float b, float a) {
        PoseStack.Pose pose = poseStack.last();
        Matrix4f matrix = pose.pose();

        quad(builder, matrix, -hx, -hy, hz, hx, -hy, hz, hx, hy, hz, -hx, hy, hz, r, g, b, a);
        quad(builder, matrix, hx, -hy, -hz, -hx, -hy, -hz, -hx, hy, -hz, hx, hy, -hz, r, g, b, a);
        quad(builder, matrix, -hx, hy, hz, hx, hy, hz, hx, hy, -hz, -hx, hy, -hz, r, g, b, a);
        quad(builder, matrix, -hx, -hy, -hz, hx, -hy, -hz, hx, -hy, hz, -hx, -hy, hz, r, g, b, a);
        quad(builder, matrix, hx, -hy, hz, hx, -hy, -hz, hx, hy, -hz, hx, hy, hz, r, g, b, a);
        quad(builder, matrix, -hx, -hy, -hz, -hx, -hy, hz, -hx, hy, hz, -hx, hy, -hz, r, g, b, a);
    }

    private static void vertex(VertexConsumer builder, Matrix4f matrix, float x, float y, float z, float r, float g, float b, float a) {
        builder.addVertex(matrix, x, y, z)
                .setColor(r, g, b, a);
    }

    public static void close() {
        clearPreparedMarkerMesh();
        connectionStates = List.of();
        markerStates = List.of();
    }
}