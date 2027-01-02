package com.ae2toolkit.client.render;

import com.ae2toolkit.module.builder.MultiblockBuildAnimator;
import com.ae2toolkit.network.BuildAnimationPayload;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * 客户端 60+ FPS 多方块平滑建造全息特效渲染器（独立于目标模组自身成型动画）：
 * <ul>
 *   <li>基于 {@code partialTick} 子帧插值，绘制围绕施工包围盒的发光全息施工框、自底向上平滑推进的激光扫描能量面、
 *       四角垂直进度柱与成型前一瞬的青翠完工脉冲环；</li>
 *   <li>全部通过 {@link HighlightRenderTypes} 渲染，零每帧世界查表，完美兼容 Sodium 与 Iris 光影；</li>
 *   <li>施工期间自动通知 {@link MultiblockProjectionManager} 暂时让位，避免静态投影遮挡正在逐层构建的真实方块。</li>
 * </ul>
 */
public final class BuildAnimationRenderer {
    private static final BuildAnimationRenderer INSTANCE = new BuildAnimationRenderer();
    private static final int FADE_OUT_TICKS = 10;

    private static final class ActiveEffect {
        final ResourceLocation dimension;
        final BlockPos minPos;
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final int buildTicks;
        final int formDelayTicks;
        int elapsedTicks = 0;

        ActiveEffect(BuildAnimationPayload p) {
            this.dimension = p.dimension();
            this.minPos = p.minPos().immutable();
            this.sizeX = Math.max(1, p.sizeX());
            this.sizeY = Math.max(1, p.sizeY());
            this.sizeZ = Math.max(1, p.sizeZ());
            this.buildTicks = Math.max(1, p.buildTicks());
            this.formDelayTicks = Math.max(0, p.formDelayTicks());
        }

        int totalLifetimeTicks() {
            return this.buildTicks + this.formDelayTicks + FADE_OUT_TICKS;
        }

        boolean matchesOrigin(ResourceLocation dim, BlockPos pos) {
            if (!this.dimension.equals(dim)) {
                return false;
            }
            return pos.getX() >= this.minPos.getX() - 1 && pos.getX() <= this.minPos.getX() + this.sizeX
                    && pos.getY() >= this.minPos.getY() - 1 && pos.getY() <= this.minPos.getY() + this.sizeY
                    && pos.getZ() >= this.minPos.getZ() - 1 && pos.getZ() <= this.minPos.getZ() + this.sizeZ;
        }
    }

    private final List<ActiveEffect> activeEffects = new ArrayList<>();

    private BuildAnimationRenderer() {
    }

    public static BuildAnimationRenderer getInstance() {
        return INSTANCE;
    }

    public void onPayload(BuildAnimationPayload payload) {
        if (payload == null) {
            return;
        }
        // 移除同位置旧动画
        this.activeEffects.removeIf(e ->
                e.dimension.equals(payload.dimension()) && e.minPos.equals(payload.minPos()));
        if (!payload.cancelled()) {
            this.activeEffects.add(new ActiveEffect(payload));
        }
    }

    public void onClientTick() {
        if (this.activeEffects.isEmpty()) {
            return;
        }
        Iterator<ActiveEffect> it = this.activeEffects.iterator();
        while (it.hasNext()) {
            ActiveEffect effect = it.next();
            effect.elapsedTicks++;
            if (effect.elapsedTicks >= effect.totalLifetimeTicks()) {
                it.remove();
            }
        }
    }

    public void clear() {
        this.activeEffects.clear();
    }

    public boolean isAnimatingRegion(@Nullable ResourceLocation dimension, @Nullable BlockPos origin) {
        if (dimension == null || origin == null || this.activeEffects.isEmpty()) {
            return false;
        }
        for (ActiveEffect effect : this.activeEffects) {
            if (effect.elapsedTicks < effect.buildTicks + effect.formDelayTicks + 2
                    && effect.matchesOrigin(dimension, origin)) {
                return true;
            }
        }
        return false;
    }

    public void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS
                || this.activeEffects.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        ResourceLocation currentDim = mc.level.dimension().location();
        boolean anyInDim = false;
        for (ActiveEffect e : this.activeEffects) {
            if (currentDim.equals(e.dimension)) {
                anyInDim = true;
                break;
            }
        }
        if (!anyInDim) {
            return;
        }

        float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);
        PoseStack poseStack = event.getPoseStack();
        Vec3 camPos = event.getCamera().getPosition();
        MultiBufferSource.BufferSource buffer = mc.renderBuffers().bufferSource();

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        PoseStack.Pose pose = poseStack.last();
        Matrix4f posMat = pose.pose();

        // 1. 先绘制扫描激光半透明能量面
        VertexConsumer faceConsumer = buffer.getBuffer(HighlightRenderTypes.getFaceOverlay());
        for (ActiveEffect e : this.activeEffects) {
            if (currentDim.equals(e.dimension)) {
                renderScanPlaneFace(e, partialTick, posMat, faceConsumer);
            }
        }
        buffer.endBatch(HighlightRenderTypes.getFaceOverlay());

        // 2. 再绘制全息施工外框、四角进度柱、激光扫描环与完工脉冲框
        VertexConsumer lineConsumer = buffer.getBuffer(HighlightRenderTypes.getLineVisible());
        for (ActiveEffect e : this.activeEffects) {
            if (currentDim.equals(e.dimension)) {
                renderHoloLines(e, partialTick, pose, lineConsumer);
            }
        }
        buffer.endBatch(HighlightRenderTypes.getLineVisible());

        poseStack.popPose();
    }

    private static void renderScanPlaneFace(
            ActiveEffect e,
            float partialTick,
            Matrix4f posMat,
            VertexConsumer consumer
    ) {
        double t = e.elapsedTicks + partialTick;
        double buildEnd = e.buildTicks;
        double fadeStart = e.buildTicks + e.formDelayTicks;
        double fadeEnd = fadeStart + FADE_OUT_TICKS;
        if (t >= fadeEnd) {
            return;
        }

        double fadeIn = Math.min(1.0, t / 3.0);
        double fadeOut = t <= fadeStart ? 1.0 : Math.max(0.0, 1.0 - (t - fadeStart) / FADE_OUT_TICKS);

        float minX = e.minPos.getX() - 0.02F;
        float maxX = e.minPos.getX() + e.sizeX + 0.02F;
        float minY = e.minPos.getY();
        float minZ = e.minPos.getZ() - 0.02F;
        float maxZ = e.minPos.getZ() + e.sizeZ + 0.02F;
        float scanY = (float) MultiblockBuildAnimator.computeScanY(e.minPos.getY(), e.sizeY, t, e.buildTicks);

        int alpha = clampAlpha(68.0 * fadeIn * fadeOut);
        if (alpha <= 0) {
            return;
        }
        boolean climax = t >= buildEnd;
        int r = climax ? 105 : 24;
        int g = climax ? 255 : 228;
        int b = climax ? 215 : 255;

        // 1. 水平扫描激光薄片（与服务端逐层平面具现精确同步）
        addQuad(consumer, posMat,
                minX, scanY, minZ,
                maxX, scanY, minZ,
                maxX, scanY, maxZ,
                minX, scanY, maxZ,
                r, g, b, alpha);

        // 2. 自底面升至 scanY 的极淡全息能量幕墙，强调“整平面自下而上构建”的体感
        int sheathAlpha = clampAlpha((climax ? 14.0 : 20.0) * fadeIn * fadeOut);
        if (sheathAlpha > 0 && scanY > minY + 0.01F) {
            addQuad(consumer, posMat, minX, minY, minZ, maxX, minY, minZ, maxX, scanY, minZ, minX, scanY, minZ, r, g, b, sheathAlpha);
            addQuad(consumer, posMat, maxX, minY, maxZ, minX, minY, maxZ, minX, scanY, maxZ, maxX, scanY, maxZ, r, g, b, sheathAlpha);
            addQuad(consumer, posMat, minX, minY, maxZ, minX, minY, minZ, minX, scanY, minZ, minX, scanY, maxZ, r, g, b, sheathAlpha);
            addQuad(consumer, posMat, maxX, minY, minZ, maxX, minY, maxZ, maxX, scanY, maxZ, maxX, scanY, minZ, r, g, b, sheathAlpha);
        }
    }

    private static void renderHoloLines(
            ActiveEffect e,
            float partialTick,
            PoseStack.Pose pose,
            VertexConsumer consumer
    ) {
        double t = e.elapsedTicks + partialTick;
        double buildEnd = e.buildTicks;
        double fadeStart = e.buildTicks + e.formDelayTicks;
        double fadeEnd = fadeStart + FADE_OUT_TICKS;
        if (t >= fadeEnd) {
            return;
        }

        double fadeIn = Math.min(1.0, t / 3.0);
        double fadeOut = t <= fadeStart ? 1.0 : Math.max(0.0, 1.0 - (t - fadeStart) / FADE_OUT_TICKS);
        boolean climax = t >= buildEnd;

        float expand = climax
                ? (0.03F + 0.07F * (float) Math.min(1.0, (t - buildEnd) / (e.formDelayTicks + FADE_OUT_TICKS)))
                : 0.02F;

        float minX = e.minPos.getX() - expand;
        float minY = e.minPos.getY() - expand;
        float minZ = e.minPos.getZ() - expand;
        float maxX = e.minPos.getX() + e.sizeX + expand;
        float maxY = e.minPos.getY() + e.sizeY + expand;
        float maxZ = e.minPos.getZ() + e.sizeZ + expand;

        // 1. 柔和外框（显示完整目标轮廓）
        int frameAlpha = clampAlpha((climax ? 235.0 : 120.0) * fadeIn * fadeOut);
        int fr = climax ? 105 : 40;
        int fg = climax ? 255 : 210;
        int fb = climax ? 210 : 255;
        drawBoxWireframe(consumer, pose, minX, minY, minZ, maxX, maxY, maxZ, fr, fg, fb, frameAlpha);

        // 2. 平滑上升的明亮激光扫描框（处于 scanY）
        if (!climax) {
            float scanY = (float) MultiblockBuildAnimator.computeScanY(e.minPos.getY(), e.sizeY, t, e.buildTicks);
            float scanPad = 0.04F;
            float sx0 = e.minPos.getX() - scanPad;
            float sx1 = e.minPos.getX() + e.sizeX + scanPad;
            float sz0 = e.minPos.getZ() - scanPad;
            float sz1 = e.minPos.getZ() + e.sizeZ + scanPad;
            int laserAlpha = clampAlpha(245.0 * fadeIn);

            addLine(consumer, pose, sx0, scanY, sz0, sx1, scanY, sz0, 150, 250, 255, laserAlpha);
            addLine(consumer, pose, sx1, scanY, sz0, sx1, scanY, sz1, 150, 250, 255, laserAlpha);
            addLine(consumer, pose, sx1, scanY, sz1, sx0, scanY, sz1, 150, 250, 255, laserAlpha);
            addLine(consumer, pose, sx0, scanY, sz1, sx0, scanY, sz0, 150, 250, 255, laserAlpha);

            // 四角垂直进度能柱（从底面平滑升至 scanY）
            int pillarAlpha = clampAlpha(220.0 * fadeIn);
            float baseY = e.minPos.getY();
            addLine(consumer, pose, sx0, baseY, sz0, sx0, scanY, sz0, 70, 235, 255, pillarAlpha);
            addLine(consumer, pose, sx1, baseY, sz0, sx1, scanY, sz0, 70, 235, 255, pillarAlpha);
            addLine(consumer, pose, sx1, baseY, sz1, sx1, scanY, sz1, 70, 235, 255, pillarAlpha);
            addLine(consumer, pose, sx0, baseY, sz1, sx0, scanY, sz1, 70, 235, 255, pillarAlpha);
        }
    }

    private static void drawBoxWireframe(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            int r, int g, int b, int a
    ) {
        if (a <= 0) return;
        addLine(consumer, pose, minX, minY, minZ, maxX, minY, minZ, r, g, b, a);
        addLine(consumer, pose, maxX, minY, minZ, maxX, minY, maxZ, r, g, b, a);
        addLine(consumer, pose, maxX, minY, maxZ, minX, minY, maxZ, r, g, b, a);
        addLine(consumer, pose, minX, minY, maxZ, minX, minY, minZ, r, g, b, a);

        addLine(consumer, pose, minX, maxY, minZ, maxX, maxY, minZ, r, g, b, a);
        addLine(consumer, pose, maxX, maxY, minZ, maxX, maxY, maxZ, r, g, b, a);
        addLine(consumer, pose, maxX, maxY, maxZ, minX, maxY, maxZ, r, g, b, a);
        addLine(consumer, pose, minX, maxY, maxZ, minX, maxY, minZ, r, g, b, a);

        addLine(consumer, pose, minX, minY, minZ, minX, maxY, minZ, r, g, b, a);
        addLine(consumer, pose, maxX, minY, minZ, maxX, maxY, minZ, r, g, b, a);
        addLine(consumer, pose, maxX, minY, maxZ, maxX, maxY, maxZ, r, g, b, a);
        addLine(consumer, pose, minX, minY, maxZ, minX, maxY, maxZ, r, g, b, a);
    }

    private static void addQuad(
            VertexConsumer consumer,
            Matrix4f posMat,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float x4, float y4, float z4,
            int r, int g, int b, int a
    ) {
        consumer.addVertex(posMat, x1, y1, z1).setColor(r, g, b, a);
        consumer.addVertex(posMat, x2, y2, z2).setColor(r, g, b, a);
        consumer.addVertex(posMat, x3, y3, z3).setColor(r, g, b, a);
        consumer.addVertex(posMat, x4, y4, z4).setColor(r, g, b, a);
    }

    private static void addLine(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            int r, int g, int b, int a
    ) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        float dz = z2 - z1;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-5F) {
            return;
        }
        float nx = dx / len;
        float ny = dy / len;
        float nz = dz / len;
        consumer.addVertex(pose, x1, y1, z1).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
        consumer.addVertex(pose, x2, y2, z2).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
    }

    private static int clampAlpha(double val) {
        return Math.max(0, Math.min(255, (int) Math.round(val)));
    }
}
