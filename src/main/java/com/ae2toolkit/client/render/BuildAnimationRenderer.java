package com.ae2toolkit.client.render;

import com.ae2toolkit.Ae2Toolkit;
import com.ae2toolkit.module.builder.BuildAnimationCompat;
import com.ae2toolkit.module.builder.BuildAnimationMode;
import com.ae2toolkit.module.builder.MultiblockBuildAnimator;
import com.ae2toolkit.network.BuildAnimationPayload;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * 客户端 60+ FPS 多方块平滑建造全息特效渲染器（独立于目标模组自身成型动画）：
 * <ul>
 *   <li><b>精细模式（{@link BuildAnimationMode#SUB_BLOCK_RISE}）</b>：每层方块在扫描面从 {@code y} 升至 {@code y+1}
 *       期间逐帧执行水平裁切面 {@code y ≤ h}（带精确 UV 插值与顶面平滑上浮），实现单层方块内部自下而上逐像素生长，
 *       达顶后与服务端真实方块零闪烁无缝交接；</li>
 *   <li><b>兼容降级（{@link BuildAnimationMode#LAYER_SCAN}）</b>：若客户端模型探测发现自定义 BER/空烘焙面/ModelData 异常或
 *       渲染期抛出任意异常，自动熔断并平滑回退为全息激光扫描平面动画，绝不崩溃；</li>
 *   <li>全部通过原版标准 Entity/Highlight RenderType 渲染，完美兼容 Sodium 与 Iris 光影。</li>
 * </ul>
 */
public final class BuildAnimationRenderer {
    private static final BuildAnimationRenderer INSTANCE = new BuildAnimationRenderer();
    private static final int FADE_OUT_TICKS = 10;

    /** 纯几何裁剪顶点（用于单测及每帧水平面裁剪）。 */
    public record ClipVertex(float x, float y, float z, float u, float v, int color) {
    }

    private record CapturedQuad(
            BlockPos worldPos,
            ClipVertex[] vertices,
            float nx,
            float ny,
            float nz,
            boolean topHorizontal
    ) {
    }

    private record LayerBake(
            int worldY,
            List<CapturedQuad> solidQuads,
            List<CapturedQuad> translucentQuads
    ) {
    }

    private static final class ActiveEffect {
        final ResourceLocation dimension;
        final BlockPos minPos;
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final int buildTicks;
        final int formDelayTicks;
        final boolean reverse;
        final String blueprintModId;
        final List<BlockState> statePalette;
        final List<BuildAnimationPayload.PackedCell> rawCells;

        BuildAnimationMode activeMode;
        boolean bakeAttempted = false;
        @Nullable Map<Integer, LayerBake> bakedLayers;
        int elapsedTicks = 0;

        ActiveEffect(BuildAnimationPayload p) {
            this.dimension = p.dimension();
            this.minPos = p.minPos().immutable();
            this.sizeX = Math.max(1, p.sizeX());
            this.sizeY = Math.max(1, p.sizeY());
            this.sizeZ = Math.max(1, p.sizeZ());
            this.buildTicks = Math.max(1, p.buildTicks());
            this.formDelayTicks = Math.max(0, p.formDelayTicks());
            this.reverse = p.reverse();
            this.blueprintModId = p.blueprintModId() != null ? p.blueprintModId() : "";
            this.statePalette = p.statePalette() != null ? p.statePalette() : List.of();
            this.rawCells = p.cells() != null ? p.cells() : List.of();
            this.activeMode = (p.animMode() == BuildAnimationMode.SUB_BLOCK_RISE
                    && !this.statePalette.isEmpty()
                    && !this.rawCells.isEmpty()
                    && !BuildAnimationCompat.isClientSubBlockBlacklisted(this.blueprintModId, null))
                    ? BuildAnimationMode.SUB_BLOCK_RISE
                    : BuildAnimationMode.LAYER_SCAN;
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

        void downgradeToLayerScan(@Nullable ResourceLocation badBlockId, String reason) {
            this.activeMode = BuildAnimationMode.LAYER_SCAN;
            this.bakedLayers = null;
            this.bakeAttempted = true;
            BuildAnimationCompat.recordClientSubBlockFailure(this.blueprintModId, badBlockId);
            Ae2Toolkit.LOGGER.debug("[ae2toolkit] BuildAnimationRenderer downgraded mod={} to LAYER_SCAN: {}",
                    this.blueprintModId, reason);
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
        if (this.activeEffects.isEmpty()) {
            return;
        }
        RenderLevelStageEvent.Stage stage = event.getStage();
        if (stage != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS
                && stage != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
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

        // 1. AFTER_CUTOUT_BLOCKS：绘制精细子方块上升的实心不透明裁剪层（严格深度写入，绝不穿模）
        if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            boolean drewAny = false;
            RenderType solidType = RenderType.entityCutoutNoCull(InventoryMenu.BLOCK_ATLAS);
            VertexConsumer solidConsumer = null;
            for (ActiveEffect e : this.activeEffects) {
                if (!currentDim.equals(e.dimension) || e.activeMode != BuildAnimationMode.SUB_BLOCK_RISE) {
                    continue;
                }
                ensureBakedLayersSafely(mc, e);
                if (e.activeMode != BuildAnimationMode.SUB_BLOCK_RISE || e.bakedLayers == null) {
                    continue;
                }
                if (solidConsumer == null) {
                    solidConsumer = buffer.getBuffer(solidType);
                }
                try {
                    if (renderRisingLayerQuads(mc.level, e, partialTick, poseStack, camPos, solidConsumer, false)) {
                        drewAny = true;
                    }
                } catch (Throwable t) {
                    e.downgradeToLayerScan(null, "solid render threw: " + t);
                }
            }
            if (drewAny) {
                buffer.endBatch(solidType);
            }
            return;
        }

        // 2. AFTER_TRANSLUCENT_BLOCKS：先绘制玻璃等半透明上升裁剪层，再绘制激光扫描面与全息外框
        boolean drewTrans = false;
        RenderType transType = RenderType.entityTranslucent(InventoryMenu.BLOCK_ATLAS);
        VertexConsumer transConsumer = null;
        for (ActiveEffect e : this.activeEffects) {
            if (!currentDim.equals(e.dimension) || e.activeMode != BuildAnimationMode.SUB_BLOCK_RISE) {
                continue;
            }
            ensureBakedLayersSafely(mc, e);
            if (e.activeMode != BuildAnimationMode.SUB_BLOCK_RISE || e.bakedLayers == null) {
                continue;
            }
            if (transConsumer == null) {
                transConsumer = buffer.getBuffer(transType);
            }
            try {
                if (renderRisingLayerQuads(mc.level, e, partialTick, poseStack, camPos, transConsumer, true)) {
                    drewTrans = true;
                }
            } catch (Throwable t) {
                e.downgradeToLayerScan(null, "translucent render threw: " + t);
            }
        }
        if (drewTrans) {
            buffer.endBatch(transType);
        }

        poseStack.pushPose();
        poseStack.translate(-camPos.x, -camPos.y, -camPos.z);
        PoseStack.Pose pose = poseStack.last();
        Matrix4f posMat = pose.pose();

        // 2a. 绘制水平扫描激光半透明能量面与上升能量幕墙
        VertexConsumer faceConsumer = buffer.getBuffer(HighlightRenderTypes.getFaceOverlay());
        for (ActiveEffect e : this.activeEffects) {
            if (currentDim.equals(e.dimension)) {
                renderScanPlaneFace(e, partialTick, posMat, faceConsumer);
            }
        }
        buffer.endBatch(HighlightRenderTypes.getFaceOverlay());

        // 2b. 绘制全息施工外框、四角进度柱与激光扫描框
        VertexConsumer lineConsumer = buffer.getBuffer(HighlightRenderTypes.getLineVisible());
        for (ActiveEffect e : this.activeEffects) {
            if (currentDim.equals(e.dimension)) {
                renderHoloLines(e, partialTick, pose, lineConsumer);
            }
        }
        buffer.endBatch(HighlightRenderTypes.getLineVisible());

        poseStack.popPose();
    }

    /**
     * 客户端首次安全模型探测与按层烘焙：
     * 按 Y 层分别构建局部虚拟世界（水平同层互遮剔除、顶底面完整保留以便上升封顶），
     * 全程隔离异常——遇到任意模组自定义模型崩溃或空面率过高时立即无感降级为 {@link BuildAnimationMode#LAYER_SCAN}。
     */
    private static void ensureBakedLayersSafely(Minecraft mc, ActiveEffect e) {
        if (e.bakeAttempted) {
            return;
        }
        e.bakeAttempted = true;
        if (e.activeMode != BuildAnimationMode.SUB_BLOCK_RISE) {
            return;
        }
        if (BuildAnimationCompat.isClientSubBlockBlacklisted(e.blueprintModId, null)) {
            e.activeMode = BuildAnimationMode.LAYER_SCAN;
            return;
        }

        try {
            // 先对调色板内全部 BlockState 做黑名单与 RenderShape 预检
            for (BlockState st : e.statePalette) {
                if (st == null || st.isAir()) continue;
                ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                if (BuildAnimationCompat.isClientSubBlockBlacklisted(e.blueprintModId, blockId)) {
                    e.activeMode = BuildAnimationMode.LAYER_SCAN;
                    return;
                }
            }

            // 按局部 dy 分组
            TreeMap<Integer, List<BuildAnimationPayload.PackedCell>> cellsByDy = new TreeMap<>();
            for (BuildAnimationPayload.PackedCell cell : e.rawCells) {
                cellsByDy.computeIfAbsent(cell.dy(), k -> new ArrayList<>()).add(cell);
            }

            BlockRenderDispatcher dispatcher = mc.getBlockRenderer();
            ModelBlockRenderer modelRenderer = dispatcher.getModelRenderer();
            RandomSource random = RandomSource.create(42L);
            BlockPos tintAnchor = e.minPos;
            Map<BlockState, BakedModel> modelCache = new IdentityHashMap<>();
            PoseStack bakePose = new PoseStack();

            Map<Integer, LayerBake> result = new TreeMap<>();
            int totalCells = 0;
            int emptyQuadCells = 0;

            ModelBlockRenderer.enableCaching();
            try {
                for (Map.Entry<Integer, List<BuildAnimationPayload.PackedCell>> layerEntry : cellsByDy.entrySet()) {
                    int dy = layerEntry.getKey();
                    int worldY = e.minPos.getY() + dy;
                    List<BuildAnimationPayload.PackedCell> layerCells = layerEntry.getValue();

                    // 构建“仅含本水平层”的虚拟世界：同层相邻实心面正常剔除，顶面与底面绝不被上/下层剔除，保证上升封顶实心无空洞
                    Map<BlockPos, BlockState> layerStateMap = new HashMap<>(layerCells.size() * 2);
                    for (BuildAnimationPayload.PackedCell c : layerCells) {
                        BlockState st = e.statePalette.get(c.paletteIdx());
                        if (st != null && !st.isAir()) {
                            layerStateMap.put(new BlockPos(c.dx(), 0, c.dz()), st);
                        }
                    }
                    BlueprintVirtualLevel virtualLevel = new BlueprintVirtualLevel(
                            layerStateMap, 0, 4, mc.level, tintAnchor
                    );

                    List<CapturedQuad> solidQuads = new ArrayList<>(layerCells.size() * 6);
                    List<CapturedQuad> transQuads = new ArrayList<>();

                    for (BuildAnimationPayload.PackedCell c : layerCells) {
                        BlockState state = e.statePalette.get(c.paletteIdx());
                        if (state == null || state.isAir()) {
                            continue;
                        }
                        totalCells++;
                        if (state.getRenderShape() != RenderShape.MODEL) {
                            emptyQuadCells++;
                            continue;
                        }

                        BlockPos localPos = new BlockPos(c.dx(), 0, c.dz());
                        BlockPos worldPos = e.minPos.offset(c.dx(), dy, c.dz()).immutable();
                        BakedModel model = modelCache.computeIfAbsent(state, dispatcher::getBlockModel);
                        if (model == null) {
                            emptyQuadCells++;
                            continue;
                        }

                        ModelData modelData = ModelData.EMPTY;
                        try {
                            modelData = model.getModelData(virtualLevel, localPos, state, ModelData.EMPTY);
                        } catch (Throwable t) {
                            ResourceLocation badId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                            e.downgradeToLayerScan(badId, "getModelData failed: " + t);
                            return;
                        }

                        int beforeCount = solidQuads.size() + transQuads.size();
                        bakePose.pushPose();
                        bakePose.translate(c.dx(), 0.0, c.dz());
                        try {
                            ChunkRenderTypeSet types = model.getRenderTypes(state, random, modelData);
                            if (types.isEmpty()) {
                                List<CapturedQuad> targetList = state.canOcclude() ? solidQuads : transQuads;
                                QuadCaptureConsumer capture = new QuadCaptureConsumer(worldPos, targetList);
                                modelRenderer.tesselateBlock(
                                        virtualLevel, model, state, localPos, bakePose, capture,
                                        true, random, state.getSeed(worldPos), OverlayTexture.NO_OVERLAY,
                                        modelData, null
                                );
                            } else {
                                for (RenderType rt : types) {
                                    boolean isTrans = (rt == RenderType.translucent() || rt == RenderType.tripwire());
                                    List<CapturedQuad> targetList = isTrans ? transQuads : solidQuads;
                                    QuadCaptureConsumer capture = new QuadCaptureConsumer(worldPos, targetList);
                                    modelRenderer.tesselateBlock(
                                            virtualLevel, model, state, localPos, bakePose, capture,
                                            true, random, state.getSeed(worldPos), OverlayTexture.NO_OVERLAY,
                                            modelData, rt
                                    );
                                }
                            }
                        } catch (Throwable t) {
                            bakePose.popPose();
                            ResourceLocation badId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                            e.downgradeToLayerScan(badId, "tesselateBlock failed: " + t);
                            return;
                        }
                        bakePose.popPose();

                        if (solidQuads.size() + transQuads.size() == beforeCount) {
                            emptyQuadCells++;
                        }
                    }

                    result.put(worldY, new LayerBake(worldY, solidQuads, transQuads));
                }
            } finally {
                ModelBlockRenderer.clearCache();
            }

            // 若超过半数方块无法采集出有效静态面（例如全为动态 BER 方块），优雅退化为逐层扫描动画
            if (totalCells == 0 || emptyQuadCells * 2 > totalCells) {
                e.downgradeToLayerScan(null, "insufficient static baked quads (" + emptyQuadCells + "/" + totalCells + " empty)");
                return;
            }
            e.bakedLayers = result;
        } catch (Throwable t) {
            e.downgradeToLayerScan(null, "bakeLayersSafely failed: " + t);
        }
    }

    /**
     * 绘制正在自底向上逐像素浮现的水平层以及刚达顶等待服务端回包衔接的缓冲层。
     */
    private static boolean renderRisingLayerQuads(
            Level level,
            ActiveEffect e,
            float partialTick,
            PoseStack poseStack,
            Vec3 camPos,
            VertexConsumer consumer,
            boolean translucentPass
    ) {
        if (e.bakedLayers == null || e.bakedLayers.isEmpty()) {
            return false;
        }
        double t = e.elapsedTicks + partialTick;
        if (t >= e.buildTicks + e.formDelayTicks + 2) {
            return false;
        }
        double scanY = MultiblockBuildAnimator.computeScanY(e.minPos.getY(), e.sizeY, t, e.buildTicks, e.reverse);
        boolean drewAny = false;

        for (LayerBake layer : e.bakedLayers.values()) {
            List<CapturedQuad> quads = translucentPass ? layer.translucentQuads() : layer.solidQuads();
            if (quads.isEmpty()) {
                continue;
            }
            int ly = layer.worldY();
            boolean activelyClipping;
            float maxLocalY;

            if (!e.reverse) {
                // 建造（自底向上）：尚未到达跳过；正在本层则按 scanY - ly 裁剪生长；已过本层仅补绘尚未收到同步包的空格
                if (scanY <= ly + 1.0E-4) {
                    continue;
                }
                activelyClipping = scanY < ly + 1.0 - 1.0E-4;
                maxLocalY = activelyClipping ? (float) Math.max(0.015, Math.min(1.0, scanY - ly)) : 1.0F;
            } else {
                // 拆除（自顶向下倒放）：扫描面未抵达本层时由真实方块显示；扫描面掠过本层（ly < scanY < ly+1）时将刚移除为空气的本层从顶到底逐像素溶解消散
                if (scanY >= ly + 1.0 - 1.0E-4 || scanY <= ly + 1.0E-4) {
                    continue;
                }
                activelyClipping = true;
                maxLocalY = (float) Math.max(0.015, Math.min(1.0, scanY - ly));
            }

            poseStack.pushPose();
            poseStack.translate(e.minPos.getX() - camPos.x, ly - camPos.y, e.minPos.getZ() - camPos.z);
            PoseStack.Pose pose = poseStack.last();
            Matrix4f posMat = pose.pose();

            for (int i = 0; i < quads.size(); i++) {
                CapturedQuad q = quads.get(i);
                // 建造时真实方块已落位即停绘；拆除时仅在真实方块已转为空气后才接管绘制溶解假体，避免双倍重绘与 Z-fighting
                BlockState realState = level.getBlockState(q.worldPos());
                if (!realState.isAir() && !realState.canBeReplaced()) {
                    continue;
                }
                emitClippedCapturedQuad(consumer, pose, posMat, q, maxLocalY, activelyClipping, e.reverse);
                drewAny = true;
            }

            poseStack.popPose();
        }
        return drewAny;
    }

    private static void emitClippedCapturedQuad(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            Matrix4f posMat,
            CapturedQuad q,
            float maxLocalY,
            boolean activelyRising,
            boolean reverse
    ) {
        if (!activelyRising || maxLocalY >= 0.999F) {
            emitQuadVertices(consumer, pose, posMat, q.vertices()[0], q.vertices()[1], q.vertices()[2], q.vertices()[3],
                    q.nx(), q.ny(), q.nz(), false, reverse);
            return;
        }
        // 顶面随激光扫描面平稳上浮/下沉封顶，防止俯视时看到空心立方体内部
        if (q.topHorizontal()) {
            ClipVertex[] vs = q.vertices();
            ClipVertex p0 = new ClipVertex(vs[0].x(), Math.min(vs[0].y(), maxLocalY), vs[0].z(), vs[0].u(), vs[0].v(), vs[0].color());
            ClipVertex p1 = new ClipVertex(vs[1].x(), Math.min(vs[1].y(), maxLocalY), vs[1].z(), vs[1].u(), vs[1].v(), vs[1].color());
            ClipVertex p2 = new ClipVertex(vs[2].x(), Math.min(vs[2].y(), maxLocalY), vs[2].z(), vs[2].u(), vs[2].v(), vs[2].color());
            ClipVertex p3 = new ClipVertex(vs[3].x(), Math.min(vs[3].y(), maxLocalY), vs[3].z(), vs[3].u(), vs[3].v(), vs[3].color());
            emitQuadVertices(consumer, pose, posMat, p0, p1, p2, p3, q.nx(), q.ny(), q.nz(), true, reverse);
            return;
        }

        // 其余侧面/斜面/底面：执行精确水平面裁剪 y <= maxLocalY（线性插值 UV，纹理逐像素生长/消散零拉伸！）
        ClipVertex[] clipped = clipPolygonMaxY(q.vertices(), maxLocalY);
        if (clipped.length < 3) {
            return;
        }
        if (clipped.length == 3) {
            emitQuadVertices(consumer, pose, posMat, clipped[0], clipped[1], clipped[2], clipped[2],
                    q.nx(), q.ny(), q.nz(), false, reverse);
        } else if (clipped.length == 4) {
            emitQuadVertices(consumer, pose, posMat, clipped[0], clipped[1], clipped[2], clipped[3],
                    q.nx(), q.ny(), q.nz(), false, reverse);
        } else {
            // 5 边形（斜切面）拆成 2 个四边形扇形输出
            emitQuadVertices(consumer, pose, posMat, clipped[0], clipped[1], clipped[2], clipped[3],
                    q.nx(), q.ny(), q.nz(), false, reverse);
            emitQuadVertices(consumer, pose, posMat, clipped[0], clipped[3], clipped[4], clipped[4],
                    q.nx(), q.ny(), q.nz(), false, reverse);
        }
    }

    private static void emitQuadVertices(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            Matrix4f posMat,
            ClipVertex v0,
            ClipVertex v1,
            ClipVertex v2,
            ClipVertex v3,
            float nx,
            float ny,
            float nz,
            boolean capTint,
            boolean reverse
    ) {
        emitSingleVertex(consumer, pose, posMat, v0, nx, ny, nz, capTint, reverse);
        emitSingleVertex(consumer, pose, posMat, v1, nx, ny, nz, capTint, reverse);
        emitSingleVertex(consumer, pose, posMat, v2, nx, ny, nz, capTint, reverse);
        emitSingleVertex(consumer, pose, posMat, v3, nx, ny, nz, capTint, reverse);
    }

    private static void emitSingleVertex(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            Matrix4f posMat,
            ClipVertex v,
            float nx,
            float ny,
            float nz,
            boolean capTint,
            boolean reverse
    ) {
        int argb = v.color();
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        if (a == 0) {
            a = 255;
        }
        if (capTint) {
            // 建造切面混入淡青激光辉光；拆除切面混入暖橙拆解激光辉光
            int tr = reverse ? 255 : 24;
            int tg = reverse ? 145 : 232;
            int tb = reverse ? 55 : 255;
            r = (int) (r * 0.84F + tr * 0.16F);
            g = (int) (g * 0.84F + tg * 0.16F);
            b = (int) (b * 0.84F + tb * 0.16F);
        }
        consumer.addVertex(posMat, v.x(), v.y(), v.z())
                .setColor(r, g, b, a)
                .setUv(v.u(), v.v())
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(LightTexture.FULL_BRIGHT)
                .setNormal(pose, nx, ny, nz);
    }

    /**
     * Sutherland-Hodgman 单平面精确裁剪（保留 {@code y <= maxY} 区域，对跨越边执行坐标、UV 与颜色线性插值）。
     */
    public static ClipVertex[] clipPolygonMaxY(ClipVertex[] poly, float maxY) {
        if (poly == null || poly.length < 3) {
            return new ClipVertex[0];
        }
        boolean allInside = true;
        boolean allOutside = true;
        for (ClipVertex v : poly) {
            if (v.y() > maxY + 1.0E-5F) {
                allInside = false;
            } else {
                allOutside = false;
            }
        }
        if (allInside) {
            return poly;
        }
        if (allOutside) {
            return new ClipVertex[0];
        }

        List<ClipVertex> out = new ArrayList<>(poly.length + 1);
        int n = poly.length;
        for (int i = 0; i < n; i++) {
            ClipVertex a = poly[i];
            ClipVertex b = poly[(i + 1) % n];
            boolean inA = a.y() <= maxY + 1.0E-5F;
            boolean inB = b.y() <= maxY + 1.0E-5F;
            if (inA && inB) {
                out.add(b);
            } else if (inA) {
                out.add(lerpToY(a, b, maxY));
            } else if (inB) {
                out.add(lerpToY(a, b, maxY));
                out.add(b);
            }
        }
        return out.toArray(new ClipVertex[0]);
    }

    private static ClipVertex lerpToY(ClipVertex a, ClipVertex b, float targetY) {
        float dy = b.y() - a.y();
        float t = Math.abs(dy) < 1.0E-6F ? 0.0F : Math.max(0.0F, Math.min(1.0F, (targetY - a.y()) / dy));
        float x = a.x() + (b.x() - a.x()) * t;
        float z = a.z() + (b.z() - a.z()) * t;
        float u = a.u() + (b.u() - a.u()) * t;
        float v = a.v() + (b.v() - a.v()) * t;
        int color = lerpArgb(a.color(), b.color(), t);
        return new ClipVertex(x, targetY, z, u, v, color);
    }

    private static int lerpArgb(int c0, int c1, float t) {
        int a0 = (c0 >>> 24) & 0xFF, r0 = (c0 >>> 16) & 0xFF, g0 = (c0 >>> 8) & 0xFF, b0 = c0 & 0xFF;
        int a1 = (c1 >>> 24) & 0xFF, r1 = (c1 >>> 16) & 0xFF, g1 = (c1 >>> 8) & 0xFF, b1 = c1 & 0xFF;
        int a = Math.round(a0 + (a1 - a0) * t);
        int r = Math.round(r0 + (r1 - r0) * t);
        int g = Math.round(g0 + (g1 - g0) * t);
        int b = Math.round(b0 + (b1 - b0) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * 轻量四边形采集器：从 {@link ModelBlockRenderer#tesselateBlock} 捕获每个面的 4 顶点几何与贴图 UV。
     */
    private static final class QuadCaptureConsumer implements VertexConsumer {
        private final BlockPos worldPos;
        private final List<CapturedQuad> target;

        private final ClipVertex[] buf = new ClipVertex[4];
        private int count = 0;

        private float curX, curY, curZ;
        private float curU, curV;
        private int curColor = 0xFFFFFFFF;
        private float curNx = 0.0F, curNy = 1.0F, curNz = 0.0F;
        private boolean pendingVertex = false;

        QuadCaptureConsumer(BlockPos worldPos, List<CapturedQuad> target) {
            this.worldPos = worldPos;
            this.target = target;
        }

        private void flushPendingVertex() {
            if (!this.pendingVertex) {
                return;
            }
            this.pendingVertex = false;
            pushCompleteVertex(this.curX, this.curY, this.curZ, this.curColor, this.curU, this.curV,
                    this.curNx, this.curNy, this.curNz);
        }

        private void pushCompleteVertex(
                float x, float y, float z, int color, float u, float v,
                float nx, float ny, float nz
        ) {
            this.buf[this.count++] = new ClipVertex(x, y, z, u, v, color);
            this.curNx = nx;
            this.curNy = ny;
            this.curNz = nz;
            if (this.count == 4) {
                boolean topHoriz = ny > 0.5F
                        && Math.abs(this.buf[0].y() - this.buf[1].y()) < 0.01F
                        && Math.abs(this.buf[1].y() - this.buf[2].y()) < 0.01F
                        && Math.abs(this.buf[2].y() - this.buf[3].y()) < 0.01F;
                this.target.add(new CapturedQuad(
                        this.worldPos,
                        new ClipVertex[]{this.buf[0], this.buf[1], this.buf[2], this.buf[3]},
                        nx, ny, nz, topHoriz
                ));
                this.count = 0;
            }
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            flushPendingVertex();
            this.curX = x;
            this.curY = y;
            this.curZ = z;
            this.curColor = 0xFFFFFFFF;
            this.curU = 0.0F;
            this.curV = 0.0F;
            this.pendingVertex = true;
            return this;
        }

        @Override
        public void addVertex(
                float x, float y, float z,
                int color, float u, float v,
                int packedOverlay, int packedLight,
                float normalX, float normalY, float normalZ
        ) {
            flushPendingVertex();
            pushCompleteVertex(x, y, z, color, u, v, normalX, normalY, normalZ);
        }

        @Override
        public VertexConsumer setColor(int red, int green, int blue, int alpha) {
            this.curColor = ((alpha & 0xFF) << 24) | ((red & 0xFF) << 16) | ((green & 0xFF) << 8) | (blue & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.curU = u;
            this.curV = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float normalX, float normalY, float normalZ) {
            this.curNx = normalX;
            this.curNy = normalY;
            this.curNz = normalZ;
            flushPendingVertex();
            return this;
        }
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
        float scanY = (float) MultiblockBuildAnimator.computeScanY(e.minPos.getY(), e.sizeY, t, e.buildTicks, e.reverse);

        int alpha = clampAlpha((e.activeMode == BuildAnimationMode.SUB_BLOCK_RISE ? 54.0 : 68.0) * fadeIn * fadeOut);
        if (alpha <= 0) {
            return;
        }
        boolean climax = t >= buildEnd;
        int r = e.reverse ? (climax ? 255 : 255) : (climax ? 105 : 24);
        int g = e.reverse ? (climax ? 198 : 138) : (climax ? 255 : 228);
        int b = e.reverse ? (climax ? 90 : 52) : (climax ? 215 : 255);

        // 1. 水平扫描激光薄片（与服务端逐层具现及客户端子方块生长切面精确重合）
        addQuad(consumer, posMat,
                minX, scanY, minZ,
                maxX, scanY, minZ,
                maxX, scanY, maxZ,
                minX, scanY, maxZ,
                r, g, b, alpha);

        // 2. 自底面升至 scanY 的极淡全息能量幕墙
        int sheathAlpha = clampAlpha((climax ? 12.0 : 18.0) * fadeIn * fadeOut);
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
        int fr = e.reverse ? (climax ? 255 : 245) : (climax ? 105 : 40);
        int fg = e.reverse ? (climax ? 190 : 135) : (climax ? 255 : 210);
        int fb = e.reverse ? (climax ? 85 : 55) : (climax ? 210 : 255);
        drawBoxWireframe(consumer, pose, minX, minY, minZ, maxX, maxY, maxZ, fr, fg, fb, frameAlpha);

        // 2. 平滑上升/下降的明亮激光扫描框（处于 scanY）
        if (!climax) {
            float scanY = (float) MultiblockBuildAnimator.computeScanY(e.minPos.getY(), e.sizeY, t, e.buildTicks, e.reverse);
            float scanPad = 0.04F;
            float sx0 = e.minPos.getX() - scanPad;
            float sx1 = e.minPos.getX() + e.sizeX + scanPad;
            float sz0 = e.minPos.getZ() - scanPad;
            float sz1 = e.minPos.getZ() + e.sizeZ + scanPad;
            int laserAlpha = clampAlpha(245.0 * fadeIn);
            int lr = e.reverse ? 255 : 150;
            int lg = e.reverse ? 185 : 250;
            int lb = e.reverse ? 95 : 255;

            addLine(consumer, pose, sx0, scanY, sz0, sx1, scanY, sz0, lr, lg, lb, laserAlpha);
            addLine(consumer, pose, sx1, scanY, sz0, sx1, scanY, sz1, lr, lg, lb, laserAlpha);
            addLine(consumer, pose, sx1, scanY, sz1, sx0, scanY, sz1, lr, lg, lb, laserAlpha);
            addLine(consumer, pose, sx0, scanY, sz1, sx0, scanY, sz0, lr, lg, lb, laserAlpha);

            // 四角垂直进度能柱（建造时自底升至 scanY，拆除时随 scanY 自顶回落至底面）
            int pillarAlpha = clampAlpha(220.0 * fadeIn);
            int pr = e.reverse ? 255 : 70;
            int pg = e.reverse ? 140 : 235;
            int pb = e.reverse ? 60 : 255;
            float baseY = e.minPos.getY();
            addLine(consumer, pose, sx0, baseY, sz0, sx0, scanY, sz0, pr, pg, pb, pillarAlpha);
            addLine(consumer, pose, sx1, baseY, sz0, sx1, scanY, sz0, pr, pg, pb, pillarAlpha);
            addLine(consumer, pose, sx1, baseY, sz1, sx1, scanY, sz1, pr, pg, pb, pillarAlpha);
            addLine(consumer, pose, sx0, baseY, sz1, sx0, scanY, sz1, pr, pg, pb, pillarAlpha);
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
