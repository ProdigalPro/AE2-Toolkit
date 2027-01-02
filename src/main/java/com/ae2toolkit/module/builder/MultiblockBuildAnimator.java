package com.ae2toolkit.module.builder;

import appeng.api.networking.security.IActionSource;
import appeng.api.storage.MEStorage;
import com.ae2toolkit.Ae2Toolkit;
import com.ae2toolkit.network.BuildAnimationPayload;
import com.ae2toolkit.network.BuilderActionPayload;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

/**
 * 服务端平滑渐进式多方块建造动画调度器（独立于任何模组自身的成型动画）：
 * <ul>
 *   <li>玩家点击一键构筑关闭界面后立即启动，材料已提前原子扣除，绝无刷物或吞料风险；</li>
 *   <li>按「非主控自底向上逐层环扫 → 最终主控核心落位」的平滑缓动节奏逐 tick 放置真实方块，
 *       同步向周边玩家下发 {@link BuildAnimationPayload} 渲染 60+ FPS 全息激光扫描面与晶振音效；</li>
 *   <li>全部方块放置完毕后，短暂定格 4 tick 让玩家看到完整未成型结构，随后再广播邻居更新、触发目标模组自身自动成型动画、
 *       无线 AE 自动入网与开放 API PostBuildHook；</li>
 *   <li>关服/退档时自动同步冲刷完成全部进行中任务，确保零半成品与零材料丢失。</li>
 * </ul>
 */
public final class MultiblockBuildAnimator {
    public static final int DEFAULT_FORM_DELAY_TICKS = 4;
    private static final int EXACT_PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private static final int MAX_PARTICLES_PER_TICK = 6;

    private static final MultiblockBuildAnimator INSTANCE = new MultiblockBuildAnimator();

    public record PlacementStep(BlockPos worldPos, BlockState targetState, boolean isReorient) {
    }

    private static final class BuildJob {
        final ServerLevel level;
        final UUID playerId;
        final ItemStack toolSnapshot;
        final BuilderActionPayload payload;
        final MultiblockBlueprint blueprint;
        final BlockPos origin;
        final BlockPos minPos;
        final int sizeX;
        final int sizeY;
        final int sizeZ;
        final List<PlacementStep> steps;
        final List<BlockPos> allWorldPositions;
        final Map<BlockPos, BlockState> originalStatesForRollback;
        final Set<BlockPos> occupiedPositions;
        final boolean creative;
        final @Nullable MEStorage aeStorage;
        final IActionSource actionSource;
        final Map<Item, Long> extractedFromAe;
        final Map<Item, Integer> extractedFromInv;
        final RequiredBuilderRegistry.OccultismChalkCheck chalkCheck;

        final int buildTicks;
        final int formDelayTicks;
        final List<BlockPos> newlyPlacedPositions = new ArrayList<>();
        final List<BlockPos> reorientedPositions = new ArrayList<>();
        final List<BlockPos> placedPositions = new ArrayList<>();

        int cursor = 0;
        int elapsedTicks = 0;
        int postBuildDelay = 0;
        boolean blocksDone = false;

        BuildJob(
                ServerLevel level,
                ServerPlayer player,
                ItemStack toolSnapshot,
                BuilderActionPayload payload,
                MultiblockBlueprint blueprint,
                BlockPos origin,
                BlockPos minPos,
                int sizeX,
                int sizeY,
                int sizeZ,
                List<PlacementStep> steps,
                List<BlockPos> allWorldPositions,
                Map<BlockPos, BlockState> originalStatesForRollback,
                boolean creative,
                @Nullable MEStorage aeStorage,
                IActionSource actionSource,
                Map<Item, Long> extractedFromAe,
                Map<Item, Integer> extractedFromInv,
                RequiredBuilderRegistry.OccultismChalkCheck chalkCheck
        ) {
            this.level = level;
            this.playerId = player.getUUID();
            this.toolSnapshot = toolSnapshot.copy();
            this.payload = payload;
            this.blueprint = blueprint;
            this.origin = origin.immutable();
            this.minPos = minPos.immutable();
            this.sizeX = Math.max(1, sizeX);
            this.sizeY = Math.max(1, sizeY);
            this.sizeZ = Math.max(1, sizeZ);
            this.steps = steps;
            this.allWorldPositions = allWorldPositions;
            this.originalStatesForRollback = originalStatesForRollback;
            this.occupiedPositions = new HashSet<>(allWorldPositions.size());
            for (BlockPos p : allWorldPositions) {
                this.occupiedPositions.add(p.immutable());
            }
            this.creative = creative;
            this.aeStorage = aeStorage;
            this.actionSource = actionSource;
            this.extractedFromAe = extractedFromAe;
            this.extractedFromInv = extractedFromInv;
            this.chalkCheck = chalkCheck;
            this.buildTicks = computeDurationTicks(steps.size());
            this.formDelayTicks = DEFAULT_FORM_DELAY_TICKS;
        }
    }

    private final List<BuildJob> activeJobs = new ArrayList<>();

    private MultiblockBuildAnimator() {
    }

    public static MultiblockBuildAnimator getInstance() {
        return INSTANCE;
    }

    public int getActiveJobCount() {
        return this.activeJobs.size();
    }

    /**
     * 自适应平滑建造总时长（tick）：小型结构约 1.1~1.5s，中型结构约 1.7~2.5s，超大型结构封顶 4.0s。
     */
    public static int computeDurationTicks(int totalOps) {
        if (totalOps <= 1) {
            return 12;
        }
        return Math.max(16, Math.min(80, (int) Math.round(14.0 + Math.sqrt(totalOps) * 2.2)));
    }

    /**
     * 平滑缓入缓出曲线（0.25 线性 + 0.75 smoothstep），保证起止柔和且中段丝滑匀速。
     */
    public static double computeEasedProgress(double normalizedTime) {
        double p = Math.max(0.0, Math.min(1.0, normalizedTime));
        double smooth = p * p * (3.0 - 2.0 * p);
        return 0.25 * p + 0.75 * smooth;
    }

    /**
     * 计算第 {@code elapsedTick} tick 结束时累计应放置的方块总数（单调递增，末帧必达 {@code totalOps}）。
     */
    public static int computeEasedTargetCount(int elapsedTick, int totalTicks, int totalOps) {
        if (totalOps <= 0) {
            return 0;
        }
        if (totalTicks <= 1 || elapsedTick >= totalTicks) {
            return totalOps;
        }
        if (elapsedTick <= 0) {
            return 0;
        }
        double eased = computeEasedProgress((double) elapsedTick / (double) totalTicks);
        return Math.max(1, Math.min(totalOps, (int) Math.ceil(eased * totalOps)));
    }

    /**
     * 按「非主控自底向上逐层环扫 → 最终主控核心落位」对放置列表排序，
     * 同层内先实体支撑块再附着异形块，并按围绕结构中心的方位角环扫，呈现出平滑的 3D 打印建造感。
     */
    public static void sortStepsForSmoothBuild(
            List<PlacementStep> steps,
            double centerX,
            double centerZ
    ) {
        steps.sort(Comparator
                .comparingInt((PlacementStep s) -> isControllerPhase(s.targetState()) ? 1 : 0)
                .thenComparingInt(s -> s.worldPos().getY())
                .thenComparingInt(s -> isAttachableSubTier(s.targetState()) ? 1 : 0)
                .thenComparingDouble(s -> Math.atan2(
                        (s.worldPos().getZ() + 0.5) - centerZ,
                        (s.worldPos().getX() + 0.5) - centerX
                ))
                .thenComparingInt(s -> s.worldPos().getZ())
                .thenComparingInt(s -> s.worldPos().getX()));
    }

    private static boolean isControllerPhase(BlockState state) {
        return MultiblockBuilderService.isLikelyControllerBlock(state.getBlock());
    }

    private static boolean isAttachableSubTier(BlockState state) {
        Block block = state.getBlock();
        return block instanceof StairBlock
                || block instanceof SlabBlock
                || block instanceof TrapDoorBlock
                || block instanceof LadderBlock;
    }

    /**
     * 检查目标区域是否已有正在播放建造动画的重叠任务，防止玩家连点导致双任务碰撞。
     */
    public boolean isRegionBusy(ServerLevel level, List<BlockPos> targetPositions) {
        if (this.activeJobs.isEmpty() || targetPositions.isEmpty()) {
            return false;
        }
        ResourceLocation dim = level.dimension().location();
        for (BuildJob job : this.activeJobs) {
            if (!job.level.dimension().location().equals(dim)) {
                continue;
            }
            for (BlockPos p : targetPositions) {
                if (job.occupiedPositions.contains(p)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 启动一次平滑建造动画任务。
     */
    public void startBuild(
            ServerLevel level,
            ServerPlayer player,
            ItemStack tool,
            BuilderActionPayload payload,
            MultiblockBlueprint bp,
            BlockPos origin,
            List<MultiblockBlueprint.BlockEntry> toPlace,
            List<MultiblockBlueprint.BlockEntry> toReorient,
            List<BlockPos> allWorldPositions,
            Map<BlockPos, BlockState> originalStatesForRollback,
            boolean creative,
            @Nullable MEStorage aeStorage,
            IActionSource source,
            Map<Item, Long> extractedFromAe,
            Map<Item, Integer> extractedFromInv,
            RequiredBuilderRegistry.OccultismChalkCheck chalkCheck
    ) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockPos p : allWorldPositions) {
            if (p.getX() < minX) minX = p.getX();
            if (p.getY() < minY) minY = p.getY();
            if (p.getZ() < minZ) minZ = p.getZ();
            if (p.getX() > maxX) maxX = p.getX();
            if (p.getY() > maxY) maxY = p.getY();
            if (p.getZ() > maxZ) maxZ = p.getZ();
        }
        BlockPos minPos = (minX <= maxX) ? new BlockPos(minX, minY, minZ) : origin.immutable();
        int sizeX = (minX <= maxX) ? (maxX - minX + 1) : Math.max(1, bp.sizeX());
        int sizeY = (minY <= maxY) ? (maxY - minY + 1) : Math.max(1, bp.sizeY());
        int sizeZ = (minZ <= maxZ) ? (maxZ - minZ + 1) : Math.max(1, bp.sizeZ());

        List<PlacementStep> steps = new ArrayList<>(toPlace.size() + toReorient.size());
        for (MultiblockBlueprint.BlockEntry e : toPlace) {
            steps.add(new PlacementStep(e.relPos().immutable(), e.state(), false));
        }
        for (MultiblockBlueprint.BlockEntry e : toReorient) {
            steps.add(new PlacementStep(e.relPos().immutable(), e.state(), true));
        }

        double centerX = minPos.getX() + sizeX * 0.5;
        double centerZ = minPos.getZ() + sizeZ * 0.5;
        sortStepsForSmoothBuild(steps, centerX, centerZ);

        BuildJob job = new BuildJob(
                level, player, tool, payload, bp, origin, minPos, sizeX, sizeY, sizeZ,
                steps, allWorldPositions, originalStatesForRollback,
                creative, aeStorage, source, extractedFromAe, extractedFromInv, chalkCheck
        );
        this.activeJobs.add(job);

        // 下发客户端 60+ FPS 全息激光扫描框与平滑扫描面动画
        sendAnimationPacket(job, false);
        level.playSound(null, origin, SoundEvents.BEACON_POWER_SELECT, SoundSource.BLOCKS, 0.55F, 1.35F);
        player.displayClientMessage(Component.translatable(
                "ae2toolkit.builder.msg.building_started", bp.displayName(), steps.size()
        ).withStyle(ChatFormatting.AQUA), true);
    }

    /**
     * 每服务端 tick 推进所有进行中的平滑建造动画。
     */
    public void onServerTickPost() {
        if (this.activeJobs.isEmpty()) {
            return;
        }
        Iterator<BuildJob> it = this.activeJobs.iterator();
        while (it.hasNext()) {
            BuildJob job = it.next();
            try {
                boolean finished = stepJob(job);
                if (finished) {
                    it.remove();
                }
            } catch (Throwable t) {
                Ae2Toolkit.LOGGER.warn("[ae2toolkit] Animated multiblock build failed for {}: {}",
                        job.blueprint.id(), t.toString());
                rollbackJob(job);
                it.remove();
            }
        }
    }

    /**
     * 服务端停止或世界保存退出前同步冲刷所有未完成建造任务，确保绝不留下半成品或吞掉玩家材料。
     */
    public void flushAndClearOnServerStop() {
        if (this.activeJobs.isEmpty()) {
            return;
        }
        List<BuildJob> snapshot = new ArrayList<>(this.activeJobs);
        this.activeJobs.clear();
        for (BuildJob job : snapshot) {
            try {
                while (job.cursor < job.steps.size()) {
                    placeStep(job, job.steps.get(job.cursor++));
                }
                finalizeJob(job, false);
            } catch (Throwable t) {
                Ae2Toolkit.LOGGER.warn("[ae2toolkit] Failed to flush build job {} on server stop: {}",
                        job.blueprint.id(), t.toString());
                rollbackJob(job);
            }
        }
    }

    private boolean stepJob(BuildJob job) {
        if (!job.blocksDone) {
            job.elapsedTicks++;
            int targetCount = computeEasedTargetCount(job.elapsedTicks, job.buildTicks, job.steps.size());
            int placedThisTick = 0;
            int particlesThisTick = 0;
            BlockPos lastPlacedPos = null;

            while (job.cursor < targetCount && job.cursor < job.steps.size()) {
                PlacementStep step = job.steps.get(job.cursor++);
                placeStep(job, step);
                placedThisTick++;
                lastPlacedPos = step.worldPos();

                if (particlesThisTick < MAX_PARTICLES_PER_TICK
                        && (targetCount - job.cursor < MAX_PARTICLES_PER_TICK || placedThisTick == 1 || placedThisTick % 2 == 0)) {
                    BlockPos p = step.worldPos();
                    job.level.sendParticles(
                            ParticleTypes.END_ROD,
                            p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5,
                            1, 0.18, 0.18, 0.18, 0.01
                    );
                    particlesThisTick++;
                }
            }

            if (placedThisTick > 0 && lastPlacedPos != null && (job.elapsedTicks % 3 == 1 || job.cursor >= job.steps.size())) {
                float progress = (float) job.cursor / (float) Math.max(1, job.steps.size());
                float pitch = 0.85F + 0.65F * progress;
                job.level.playSound(null, lastPlacedPos, SoundEvents.AMETHYST_BLOCK_CHIME,
                        SoundSource.BLOCKS, 0.28F, pitch);
            }

            if (job.elapsedTicks % 4 == 0 && job.cursor < job.steps.size()) {
                ServerPlayer player = findOnlinePlayer(job);
                if (player != null) {
                    int pct = Math.min(99, (int) Math.round((job.cursor * 100.0) / Math.max(1, job.steps.size())));
                    player.displayClientMessage(Component.translatable(
                            "ae2toolkit.builder.msg.building_progress",
                            job.blueprint.displayName(), pct, job.cursor, job.steps.size()
                    ).withStyle(ChatFormatting.AQUA), true);
                }
            }

            if (job.cursor >= job.steps.size()) {
                job.blocksDone = true;
                job.postBuildDelay = job.formDelayTicks;
            }
            return false;
        }

        // 方块全部放置完毕后，短暂定格 4 tick 让全息扫光完成冲顶，随后触发多方块自身成型动画与回调
        if (job.postBuildDelay > 0) {
            job.postBuildDelay--;
            return false;
        }

        finalizeJob(job, true);
        return true;
    }

    private void placeStep(BuildJob job, PlacementStep step) {
        BlockPos pos = step.worldPos();
        if (!job.level.isInWorldBounds(pos) || !job.level.isLoaded(pos)) {
            throw new IllegalStateException("Chunk unloaded during animated build at " + pos);
        }
        if (!step.isReorient()) {
            BlockState cur = job.level.getBlockState(pos);
            if (!cur.isAir() && !cur.canBeReplaced() && cur.getBlock() != step.targetState().getBlock()) {
                throw new IllegalStateException("Position blocked mid-build at " + pos);
            }
        }
        if (!job.level.setBlock(pos, step.targetState(), EXACT_PLACE_FLAGS)) {
            throw new IllegalStateException("setBlock failed during animated build at " + pos);
        }
        if (step.isReorient()) {
            job.reorientedPositions.add(pos);
        } else {
            job.newlyPlacedPositions.add(pos);
        }
        job.placedPositions.add(pos);
    }

    private void finalizeJob(BuildJob job, boolean playEffects) {
        // 1. 所有方块均已就位，主动向主控方块与周边广播 neighborChanged
        int notified = 0;
        for (BlockPos pos : job.placedPositions) {
            if (!job.level.isLoaded(pos)) continue;
            BlockState st = job.level.getBlockState(pos);
            if (MultiblockBuilderService.isLikelyControllerBlock(st.getBlock()) || notified < 64) {
                job.level.updateNeighborsAt(pos, st.getBlock());
                notified++;
            }
        }

        ServerPlayer onlinePlayer = findOnlinePlayer(job);
        ItemStack activeTool = resolveActiveTool(onlinePlayer, job.toolSnapshot);

        // 2. 触发多方块自身成型动画 / 逻辑（与本构筑器建造动画完全分离，顺序衔接！）
        if (onlinePlayer != null) {
            MultiblockBuilderService.tryAutoFormPlacedMultiblock(
                    job.level, onlinePlayer, activeTool, job.blueprint,
                    job.allWorldPositions, job.origin, job.payload.rotation()
            );
            MultiblockBuilderService.triggerWirelessAeAutoConnectAndHooks(
                    job.level, onlinePlayer, activeTool, job.blueprint,
                    job.origin, job.payload.rotation(), job.placedPositions, job.allWorldPositions
            );
            if (!job.creative && job.chalkCheck.hasChalkGlyphs() && !job.chalkCheck.unlimitedTool()) {
                RequiredBuilderRegistry.consumeOccultismChalkDurability(
                        job.chalkCheck.requiredChalkUses(), activeTool, onlinePlayer
                );
            }
        } else {
            // 玩家中途下线时仍尽力触发不依赖玩家对象的成型逻辑（如 Neural Computing / Oritech / DE）
            MultiblockBuilderService.tryAutoFormPlacedMultiblock(
                    job.level, null, activeTool, job.blueprint,
                    job.allWorldPositions, job.origin, job.payload.rotation()
            );
        }

        // 3. 完工光效、提示与库存/投影自动清理同步
        if (playEffects) {
            double cx = job.minPos.getX() + job.sizeX * 0.5;
            double cy = job.minPos.getY() + job.sizeY * 0.5;
            double cz = job.minPos.getZ() + job.sizeZ * 0.5;
            job.level.sendParticles(
                    ParticleTypes.ELECTRIC_SPARK,
                    cx, cy, cz,
                    Math.min(36, 12 + job.sizeX + job.sizeY + job.sizeZ),
                    job.sizeX * 0.45, job.sizeY * 0.45, job.sizeZ * 0.45,
                    0.04
            );
            job.level.playSound(null, job.origin, SoundEvents.BEACON_ACTIVATE, SoundSource.BLOCKS, 0.85F, 1.15F);
        }

        if (onlinePlayer != null) {
            onlinePlayer.displayClientMessage(Component.translatable(
                    "ae2toolkit.builder.msg.built_success", job.blueprint.displayName(), job.placedPositions.size()
            ).withStyle(ChatFormatting.WHITE), true);
            MultiblockBuilderService.sendStockSnapshot(
                    onlinePlayer, activeTool, job.payload.blueprintId(), job.payload.configParams(),
                    job.payload.blockOverrides(), job.payload.posOverrides(), true
            );
        }
    }

    private void rollbackJob(BuildJob job) {
        sendAnimationPacket(job, true);
        for (int i = job.reorientedPositions.size() - 1; i >= 0; i--) {
            BlockPos rp = job.reorientedPositions.get(i);
            BlockState orig = job.originalStatesForRollback.get(rp);
            if (orig != null && job.level.isLoaded(rp)) {
                job.level.setBlock(rp, orig, EXACT_PLACE_FLAGS);
            }
        }
        for (int i = job.newlyPlacedPositions.size() - 1; i >= 0; i--) {
            BlockPos np = job.newlyPlacedPositions.get(i);
            if (job.level.isLoaded(np)) {
                job.level.removeBlock(np, false);
            }
        }
        ServerPlayer player = findOnlinePlayer(job);
        if (!job.creative && player != null) {
            MultiblockBuilderService.refundMaterials(
                    player, job.aeStorage, job.actionSource, job.extractedFromAe, job.extractedFromInv
            );
        }
        if (player != null) {
            player.displayClientMessage(Component.translatable("ae2toolkit.builder.msg.build_failed")
                    .withStyle(ChatFormatting.RED), true);
        }
    }

    private static void sendAnimationPacket(BuildJob job, boolean cancelled) {
        BuildAnimationPayload pkt = new BuildAnimationPayload(
                job.level.dimension().location(),
                job.minPos,
                job.sizeX,
                job.sizeY,
                job.sizeZ,
                job.buildTicks,
                job.formDelayTicks,
                cancelled
        );
        double cx = job.minPos.getX() + job.sizeX * 0.5;
        double cy = job.minPos.getY() + job.sizeY * 0.5;
        double cz = job.minPos.getZ() + job.sizeZ * 0.5;
        PacketDistributor.sendToPlayersNear(job.level, null, cx, cy, cz, 96.0, pkt);
    }

    @Nullable
    private static ServerPlayer findOnlinePlayer(BuildJob job) {
        MinecraftServer server = job.level.getServer();
        return server != null ? server.getPlayerList().getPlayer(job.playerId) : null;
    }

    private static ItemStack resolveActiveTool(@Nullable ServerPlayer player, ItemStack fallback) {
        if (player != null) {
            ItemStack held = MultiblockBuilderService.findHeldBuilder(player);
            if (!held.isEmpty()) {
                return held;
            }
        }
        return fallback;
    }
}
