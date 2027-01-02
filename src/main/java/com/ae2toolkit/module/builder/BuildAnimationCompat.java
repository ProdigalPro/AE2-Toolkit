package com.ae2toolkit.module.builder;

import com.ae2toolkit.Ae2Toolkit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.jetbrains.annotations.Nullable;

/**
 * 构筑动画三档兼容性探测与运行期熔断器：
 * <ul>
 *   <li><b>事前静态探测（服务端）</b>：检测双格高方块、液体、悬空下落方块、脆弱仪式模组与自定义 BER 模组，
 *       自动在 {@link BuildAnimationMode#SUB_BLOCK_RISE} → {@link BuildAnimationMode#LAYER_SCAN}
 *       → {@link BuildAnimationMode#INSTANT_NO_ANIM} 三档之间选择最高安全档位；</li>
 *   <li><b>事前模型探测（客户端）</b>：在客户端首次构建上升网格时包裹完整异常隔离，遇到缺少 {@code ModelData}/自定义 BER/
 *       空烘焙面或渲染异常的方块自动无感降级为 {@link BuildAnimationMode#LAYER_SCAN}；</li>
 *   <li><b>事后运行期熔断</b>：若任意模组在某档动画中抛出非预期异常，立即自动记住该蓝图/模组的降级档位，防止二次崩溃。</li>
 * </ul>
 */
public final class BuildAnimationCompat {
    /** 精细子方块上升动画的安全规模上限（防止超巨型机器占用过高客户端顶点数与网络带宽）。 */
    public static final int MAX_SUB_BLOCK_TOTAL = 4096;
    public static final int MAX_SUB_BLOCK_PER_LAYER = 512;

    /** 已知在分 tick 放置期间易触发仪式/结构校验异常的模组：直接走无动画原子放置。 */
    private static final Set<String> PROGRESSIVE_UNSAFE_MODS = Set.of(
            "occultism"
    );

    /** 已知大量依赖动态 BlockEntityRenderer / Flywheel / GeckoLib 渲染的模组：优先回退至逐层扫描动画。 */
    private static final Set<String> SUB_BLOCK_UNSAFE_MODS = Set.of(
            "draconicevolution",
            "create",
            "valkyrienskies",
            "geckolib",
            "flywheel"
    );

    private static final Map<ResourceLocation, BuildAnimationMode> SERVER_BLUEPRINT_DOWNGRADES = new ConcurrentHashMap<>();
    private static final Map<String, BuildAnimationMode> SERVER_MOD_DOWNGRADES = new ConcurrentHashMap<>();
    private static final Map<String, Integer> SERVER_MOD_FAIL_COUNTS = new ConcurrentHashMap<>();

    private static final Set<String> CLIENT_SUB_BLOCK_MOD_BLACKLIST = ConcurrentHashMap.newKeySet();
    private static final Set<ResourceLocation> CLIENT_SUB_BLOCK_BLOCK_BLACKLIST = ConcurrentHashMap.newKeySet();

    private BuildAnimationCompat() {
    }

    /**
     * 服务端事前综合探测：为本次蓝图构筑选择最高安全兼容档位。
     */
    public static BuildAnimationMode selectServerMode(
            @Nullable MultiblockBlueprint bp,
            List<MultiblockBuildAnimator.PlacementStep> steps
    ) {
        ResourceLocation bpId = bp != null ? bp.id() : null;
        String modId = normalizeModId(bp != null ? bp.modId() : (bpId != null ? bpId.getNamespace() : ""));
        return selectServerModeInternal(bpId, modId, steps);
    }

    /**
     * 服务端拆除事前综合探测：按与建造相同的三档兼容规则选择自顶向下拆解动画档位。
     */
    public static BuildAnimationMode selectServerModeForDismantle(
            @Nullable String modId,
            List<MultiblockBuildAnimator.PlacementStep> steps
    ) {
        return selectServerModeInternal(null, normalizeModId(modId), steps);
    }

    private static BuildAnimationMode selectServerModeInternal(
            @Nullable ResourceLocation bpId,
            String modId,
            List<MultiblockBuildAnimator.PlacementStep> steps
    ) {
        if (steps == null || steps.size() <= 1) {
            return BuildAnimationMode.INSTANT_NO_ANIM;
        }

        // 1. 优先遵循运行期熔断记录与已知不可分批放置模组
        BuildAnimationMode ceiling = BuildAnimationMode.SUB_BLOCK_RISE;
        ceiling = stricter(ceiling, resolveRuntimeServerCeiling(bpId, modId));
        if (ceiling == BuildAnimationMode.INSTANT_NO_ANIM) {
            return BuildAnimationMode.INSTANT_NO_ANIM;
        }
        if (PROGRESSIVE_UNSAFE_MODS.contains(modId)) {
            return BuildAnimationMode.INSTANT_NO_ANIM;
        }

        // 2. 扫描待放置方块的几何/流体/双格高/下落特性与渲染形状
        Set<BlockPos> occupied = new HashSet<>(steps.size());
        for (MultiblockBuildAnimator.PlacementStep step : steps) {
            if (step != null && step.worldPos() != null) {
                occupied.add(step.worldPos());
            }
        }

        Map<Integer, Integer> perLayerCount = new HashMap<>();
        int nonModelRenderCount = 0;
        int checkedStates = 0;

        for (MultiblockBuildAnimator.PlacementStep step : steps) {
            if (step == null || step.worldPos() == null) {
                continue;
            }
            perLayerCount.merge(step.worldPos().getY(), 1, Integer::sum);

            BlockState state = step.targetState();
            if (state == null) {
                continue;
            }
            checkedStates++;

            // 若包含双格高（门/床/双格植物）、流体方块或悬空下落方块，跨 tick 拆分可能引发自毁/流动 -> 直接无动画原子放置
            if (isStateUnsafeForProgressive(state, step.worldPos(), occupied)) {
                return BuildAnimationMode.INSTANT_NO_ANIM;
            }

            try {
                if (state.getRenderShape() != RenderShape.MODEL) {
                    nonModelRenderCount++;
                }
            } catch (Throwable t) {
                // 某些特殊模组方块在非常规状态下查询 RenderShape 异常 -> 降级为逐层扫描
                ceiling = stricter(ceiling, BuildAnimationMode.LAYER_SCAN);
            }
        }

        // 3. 判定是否满足精细子方块上升动画的兼容性与预算门槛
        int maxLayerBlocks = 0;
        for (int c : perLayerCount.values()) {
            if (c > maxLayerBlocks) {
                maxLayerBlocks = c;
            }
        }
        if (SUB_BLOCK_UNSAFE_MODS.contains(modId)
                || steps.size() > MAX_SUB_BLOCK_TOTAL
                || maxLayerBlocks > MAX_SUB_BLOCK_PER_LAYER
                || (checkedStates > 0 && nonModelRenderCount * 2 >= checkedStates)) {
            ceiling = stricter(ceiling, BuildAnimationMode.LAYER_SCAN);
        }

        return ceiling;
    }

    /**
     * 判断单个方块状态在分 tick 逐层放置时是否存在自毁/截断/流动风险。
     */
    static boolean isStateUnsafeForProgressive(BlockState state, BlockPos pos, Set<BlockPos> plannedPositions) {
        try {
            Block block = state.getBlock();
            if (block instanceof LiquidBlock
                    || block instanceof DoorBlock
                    || block instanceof BedBlock
                    || block instanceof DoublePlantBlock) {
                return true;
            }
            if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    || state.hasProperty(BlockStateProperties.BED_PART)) {
                return true;
            }
            // 下落方块若正下方在蓝图中为空且并非底层，跨 tick 容易下落错位
            if (block instanceof FallingBlock && !plannedPositions.contains(pos.below())) {
                return true;
            }
        } catch (Throwable ignored) {
            return true;
        }
        return false;
    }

    /**
     * 服务端运行期异常熔断：自动记录降级档位，确保后续同蓝图/同模组绝不再触发相同崩溃。
     */
    public static BuildAnimationMode recordServerFailure(
            @Nullable ResourceLocation blueprintId,
            @Nullable String modId,
            BuildAnimationMode failedMode
    ) {
        BuildAnimationMode next = failedMode.downgrade();
        if (blueprintId != null) {
            SERVER_BLUEPRINT_DOWNGRADES.merge(blueprintId, next, BuildAnimationCompat::stricter);
        }
        String normMod = normalizeModId(modId);
        if (!normMod.isEmpty()) {
            int fails = SERVER_MOD_FAIL_COUNTS.merge(normMod, 1, Integer::sum);
            if (fails >= 2 || next == BuildAnimationMode.INSTANT_NO_ANIM) {
                SERVER_MOD_DOWNGRADES.merge(normMod, next, BuildAnimationCompat::stricter);
            }
        }
        Ae2Toolkit.LOGGER.warn(
                "[ae2toolkit] Build animation {} failed for {} (mod={}); automatically downgrading to {}",
                failedMode, blueprintId, normMod, next
        );
        return next;
    }

    /**
     * 客户端子方块模型采集/裁剪渲染熔断：该模组或方块后续自动改用逐层激光扫描动画。
     */
    public static void recordClientSubBlockFailure(@Nullable String modId, @Nullable ResourceLocation blockId) {
        String normMod = normalizeModId(modId);
        if (!normMod.isEmpty()) {
            CLIENT_SUB_BLOCK_MOD_BLACKLIST.add(normMod);
        }
        if (blockId != null) {
            CLIENT_SUB_BLOCK_BLOCK_BLACKLIST.add(blockId);
        }
        Ae2Toolkit.LOGGER.warn(
                "[ae2toolkit] Client sub-block rise animation disabled for mod={} block={}, falling back to LAYER_SCAN",
                normMod, blockId
        );
    }

    public static boolean isClientSubBlockBlacklisted(@Nullable String modId, @Nullable ResourceLocation blockId) {
        String normMod = normalizeModId(modId);
        if (!normMod.isEmpty() && CLIENT_SUB_BLOCK_MOD_BLACKLIST.contains(normMod)) {
            return true;
        }
        return blockId != null && CLIENT_SUB_BLOCK_BLOCK_BLACKLIST.contains(blockId);
    }

    public static BuildAnimationMode resolveRuntimeServerCeiling(@Nullable ResourceLocation bpId, @Nullable String modId) {
        BuildAnimationMode mode = BuildAnimationMode.SUB_BLOCK_RISE;
        if (bpId != null) {
            BuildAnimationMode bpMode = SERVER_BLUEPRINT_DOWNGRADES.get(bpId);
            if (bpMode != null) {
                mode = stricter(mode, bpMode);
            }
        }
        String normMod = normalizeModId(modId);
        if (!normMod.isEmpty()) {
            BuildAnimationMode modMode = SERVER_MOD_DOWNGRADES.get(normMod);
            if (modMode != null) {
                mode = stricter(mode, modMode);
            }
        }
        return mode;
    }

    public static BuildAnimationMode stricter(BuildAnimationMode a, BuildAnimationMode b) {
        return a.id() >= b.id() ? a : b;
    }

    public static void clearRuntimeStateForTesting() {
        SERVER_BLUEPRINT_DOWNGRADES.clear();
        SERVER_MOD_DOWNGRADES.clear();
        SERVER_MOD_FAIL_COUNTS.clear();
        CLIENT_SUB_BLOCK_MOD_BLACKLIST.clear();
        CLIENT_SUB_BLOCK_BLOCK_BLACKLIST.clear();
    }

    private static String normalizeModId(@Nullable String modId) {
        return modId == null ? "" : modId.trim().toLowerCase(Locale.ROOT);
    }
}
