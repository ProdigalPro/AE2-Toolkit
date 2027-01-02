package com.ae2toolkit.module.builder;

import com.ae2toolkit.Ae2Toolkit;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.neoforged.fml.ModList;
import org.jetbrains.annotations.Nullable;

/**
 * Neural Computing（神经算力网络，modId={@code neuralcomputing}）动态多方块适配中心：
 * <ol>
 *   <li><b>动态发现原理</b>：运行期扫描方块注册表中全部 {@code ComputeCoreBlock} 实例（及任何声明 {@code getTier()} 返回含尺寸/散热格栅约束的
 *       {@code CoreTier} 方块），自动读取 {@code halfWidth / belowY / aboveY / depth / minVents / baseCooling / level}，
 *       无需硬编码 Lv1/Lv2/Lv3，未来新增 Lv4 或自定义算力核心多方块均可自动检索并生成蓝图；</li>
 *   <li><b>参数化配置</b>：每个算力核心等级独立生成可配置蓝图，支持调整散热格栅数量（强制 ≥ minVents）、强化玻璃观察窗、
 *       能源输入仓、冷却液输入仓与超节点互联总线；</li>
 *   <li><b>位置感知可替换材料</b>：严格遵守 {@code ComputeCoreBlockEntity.isValidShellBlock(state, isEdge)} 校验规则——
 *       棱边与棱角（{@code boundary >= 2}）仅允许外壳/散热格栅/能源仓/冷却液仓/超节点总线（禁止玻璃），
 *       非棱边墙面（{@code boundary == 1}）额外允许强化玻璃；主核心固定不可替换；</li>
 *   <li><b>一键成型与防串联拆除</b>：放置后自动调用 {@code revalidateNow()} 立即成型；一键拆除优先读取 {@code getShellPositions()} /
 *       {@code SHELL_TO_CORE}，避免误拆相邻超节点集群中的其他多方块。</li>
 * </ol>
 */
public final class NeuralComputingDiscovery {
    public static final String MOD_ID = "neuralcomputing";
    public static final String SPECIAL_KIND = "neuralcomputing";

    private static final String CORE_BLOCK_CLASS = "com.neuralcomputing.block.ComputeCoreBlock";
    private static final String CORE_BE_CLASS = "com.neuralcomputing.block.entity.ComputeCoreBlockEntity";
    private static final String RACK_STRUCTURE_CLASS = "com.neuralcomputing.block.RackStructureBlock";
    private static final String RACK_GLASS_CLASS = "com.neuralcomputing.block.RackGlassBlock";
    private static final String ENERGY_HATCH_CLASS = "com.neuralcomputing.block.EnergyHatchBlock";
    private static final String COOLANT_HATCH_CLASS = "com.neuralcomputing.block.CoolantHatchBlock";

    public record TierSpec(
            String id,
            int level,
            int halfWidth,
            int belowY,
            int aboveY,
            int depth,
            int minVents,
            double baseCooling
    ) {
        public int width() {
            return Math.max(3, this.halfWidth * 2 + 1);
        }

        public int height() {
            return Math.max(3, this.belowY + this.aboveY + 1);
        }

        public int safeDepth() {
            return Math.max(3, this.depth);
        }

        public int totalShellBlocks() {
            int w = width();
            int h = height();
            int d = safeDepth();
            return (w * h * d) - Math.max(0, w - 2) * Math.max(0, h - 2) * Math.max(0, d - 2);
        }

        public int maxUsefulVents() {
            int nonCoreShell = Math.max(1, totalShellBlocks() - 1);
            int capForCooling = this.baseCooling > 0.0
                    ? (int) Math.ceil((this.baseCooling * 2.0) / 1.5)
                    : Math.max(this.minVents * 2, 8);
            int budgetWithHatches = Math.max(this.minVents, nonCoreShell - 10);
            return Math.max(this.minVents, Math.min(capForCooling, budgetWithHatches));
        }
    }

    public enum ShellRole {
        CORE,
        CASING,
        VENT,
        GLASS,
        ENERGY_HATCH,
        COOLANT_HATCH,
        SUPERNODE_BUS
    }

    public record ShellPalette(
            Block casing,
            Block vent,
            @Nullable Block glass,
            @Nullable Block energyHatch,
            @Nullable Block coolantHatch,
            @Nullable Block supernodeBus
    ) {
    }

    private record DiscoveredCore(ResourceLocation blockId, Block block, TierSpec tier) {
    }

    private NeuralComputingDiscovery() {
    }

    public static boolean isLoaded() {
        try {
            ModList list = ModList.get();
            return list != null && list.isLoaded(MOD_ID);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 动态扫描注册表中全部 Neural Computing 算力主核心多方块，并逐一注册为可配置蓝图。
     */
    public static void registerAll(Consumer<ConfigurableBlueprintFactory.Entry> registrar) {
        if (!isLoaded()) {
            return;
        }
        ShellPalette palette = resolveShellPalette();
        if (palette == null) {
            return;
        }
        List<DiscoveredCore> cores = discoverComputeCores();
        if (cores.isEmpty()) {
            return;
        }
        String modName = MultiblockCatalog.resolveModDisplayName(MOD_ID);
        for (DiscoveredCore core : cores) {
            TierSpec tier = core.tier();
            int nonCoreShell = Math.max(1, tier.totalShellBlocks() - 1);
            int maxVents = tier.maxUsefulVents();
            int maxHatches = Math.min(4, Math.max(0, (nonCoreShell - tier.minVents()) / 3));

            List<BlueprintConfig.ParamDef> schema = new ArrayList<>();
            if (maxVents > tier.minVents()) {
                schema.add(BlueprintConfig.ParamDef.intRange("vents", "散热格栅", tier.minVents(), tier.minVents(), maxVents, 1));
            }
            if (palette.glass() != null) {
                schema.add(BlueprintConfig.ParamDef.toggle("glass_walls", "强化玻璃窗", true));
            }
            if (palette.energyHatch() != null && maxHatches > 0) {
                schema.add(BlueprintConfig.ParamDef.intRange("energy_hatches", "能源输入仓", 1, 0, maxHatches, 1));
            }
            if (palette.coolantHatch() != null && maxHatches > 0) {
                schema.add(BlueprintConfig.ParamDef.intRange("coolant_hatches", "冷却液输入仓", 1, 0, maxHatches, 1));
            }
            if (palette.supernodeBus() != null && nonCoreShell - tier.minVents() >= 2) {
                schema.add(BlueprintConfig.ParamDef.intRange("supernode_bus", "超节点总线", 0, 0, 2, 1));
            }

            List<BlueprintConfig.ParamDef> frozenSchema = List.copyOf(schema);
            ResourceLocation bpId = core.blockId();
            Block coreBlock = core.block();

            registrar.accept(new ConfigurableBlueprintFactory.Entry(bpId, frozenSchema, cfg -> {
                int vents = cfg.getOrDefault("vents", tier.minVents());
                boolean glassWalls = cfg.getOrDefault("glass_walls", palette.glass() != null ? 1 : 0) == 1;
                int energyHatches = cfg.getOrDefault("energy_hatches", palette.energyHatch() != null ? 1 : 0);
                int coolantHatches = cfg.getOrDefault("coolant_hatches", palette.coolantHatch() != null ? 1 : 0);
                int supernodeBuses = cfg.getOrDefault("supernode_bus", 0);

                List<MultiblockBlueprint.BlockEntry> entries = buildShellEntries(
                        tier,
                        coreBlock.defaultBlockState(),
                        palette,
                        vents,
                        glassWalls,
                        energyHatches,
                        coolantHatches,
                        supernodeBuses
                );
                if (entries.isEmpty()) {
                    return null;
                }
                String displayName = resolveCoreDisplayName(coreBlock, bpId, tier);
                return new MultiblockBlueprint(
                        bpId,
                        MOD_ID,
                        modName,
                        displayName,
                        new ItemStack(coreBlock),
                        SPECIAL_KIND,
                        entries,
                        frozenSchema,
                        cfg
                );
            }));
        }
        Ae2Toolkit.LOGGER.info("[ae2toolkit] Dynamically discovered {} Neural Computing multiblock core(s)", cores.size());
    }

    /**
     * 纯几何规划器（零注册表依赖，便于单测验证）：生成与 {@code ComputeCoreBlockEntity.validateStructure()}
     * 100% 一致的中空外壳位置角色表。
     * <p>
     * 坐标系（当主核心 {@code FACING = NORTH} 时）：
     * <ul>
     *   <li>{@code x ∈ [0, width-1]}（沿东西方向，中心 {@code x = halfWidth}）</li>
     *   <li>{@code y ∈ [0, height-1]}（底部 {@code y = 0}，主核心 {@code y = belowY}，顶部 {@code y = belowY + aboveY}）</li>
     *   <li>{@code z ∈ [0, depth-1]}（正面 {@code z = 0} 为主核心所在面，向 {@code SOUTH} 延伸至背面 {@code z = depth - 1}）</li>
     *   <li>内部空腔（{@code boundary == 0}）严格留空；棱边与棱角（{@code boundary >= 2}）绝不放置强化玻璃。</li>
     * </ul>
     */
    public static Map<BlockPos, ShellRole> planShellLayout(
            TierSpec tier,
            int requestedVents,
            boolean glassWalls,
            boolean hasEnergyHatch,
            int requestedEnergyHatches,
            boolean hasCoolantHatch,
            int requestedCoolantHatches,
            boolean hasSupernodeBus,
            int requestedSupernodeBuses
    ) {
        int width = tier.width();
        int height = tier.height();
        int depth = tier.safeDepth();
        int halfWidth = width / 2;
        int coreY = Math.max(0, Math.min(height - 1, tier.belowY()));
        BlockPos corePos = new BlockPos(halfWidth, coreY, 0);

        Map<BlockPos, ShellRole> shell = new LinkedHashMap<>();
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < depth; z++) {
                for (int x = 0; x < width; x++) {
                    int boundary = boundaryCount(x, y, z, width, height, depth);
                    if (boundary == 0) {
                        continue; // 内部空腔必须保持空气
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    if (pos.equals(corePos)) {
                        shell.put(pos, ShellRole.CORE);
                    } else if (glassWalls && boundary == 1 && y > 0 && y < height - 1) {
                        shell.put(pos, ShellRole.GLASS);
                    } else {
                        shell.put(pos, ShellRole.CASING);
                    }
                }
            }
        }

        int totalNonCore = Math.max(0, shell.size() - 1);
        int targetVents = Math.max(tier.minVents(), Math.min(totalNonCore, requestedVents));
        int maxNonVentExtras = Math.max(0, totalNonCore - targetVents);

        Set<BlockPos> reserved = new HashSet<>();
        reserved.add(corePos);

        int extrasPlaced = 0;

        // 1. 能源输入仓（优先放置于底边左/背/角位置，方便底面拉线且不影响玻璃观察窗）
        if (hasEnergyHatch && requestedEnergyHatches > 0) {
            List<BlockPos> energyCandidates = List.of(
                    new BlockPos(0, 0, depth / 2),
                    new BlockPos(halfWidth, 0, depth - 1),
                    new BlockPos(0, 0, depth - 1),
                    new BlockPos(0, 0, 0)
            );
            int placed = 0;
            for (BlockPos cand : energyCandidates) {
                if (placed >= requestedEnergyHatches || extrasPlaced >= maxNonVentExtras) break;
                if (shell.containsKey(cand) && reserved.add(cand)) {
                    shell.put(cand, ShellRole.ENERGY_HATCH);
                    placed++;
                    extrasPlaced++;
                }
            }
        }

        // 2. 冷却液输入仓（对称放置于底边右/底中/背右位置，方便接入冷却液管道）
        if (hasCoolantHatch && requestedCoolantHatches > 0) {
            List<BlockPos> coolantCandidates = List.of(
                    new BlockPos(width - 1, 0, depth / 2),
                    new BlockPos(halfWidth, 0, depth / 2),
                    new BlockPos(width - 1, 0, depth - 1),
                    new BlockPos(width - 1, 0, 0)
            );
            int placed = 0;
            for (BlockPos cand : coolantCandidates) {
                if (placed >= requestedCoolantHatches || extrasPlaced >= maxNonVentExtras) break;
                if (shell.containsKey(cand) && reserved.add(cand)) {
                    shell.put(cand, ShellRole.COOLANT_HATCH);
                    placed++;
                    extrasPlaced++;
                }
            }
        }

        // 3. 超节点互联总线（放置于左右侧壁中轴，方便相邻超算直连或通过总线桥接为超节点）
        if (hasSupernodeBus && requestedSupernodeBuses > 0) {
            List<BlockPos> busCandidates = List.of(
                    new BlockPos(width - 1, coreY, depth / 2),
                    new BlockPos(0, coreY, depth / 2)
            );
            int placed = 0;
            for (BlockPos cand : busCandidates) {
                if (placed >= requestedSupernodeBuses || extrasPlaced >= maxNonVentExtras) break;
                if (shell.containsKey(cand) && reserved.add(cand)) {
                    shell.put(cand, ShellRole.SUPERNODE_BUS);
                    placed++;
                    extrasPlaced++;
                }
            }
        }

        // 4. 散热格栅（中心对称排布，方案 A：当偶数格栅恰好可铺满对称外环时保留正中为外壳，避免 3×3 缺一角或 3×4×3 顶边缺一边）
        List<BlockPos> ventSlots = new ArrayList<>();
        for (BlockPos p : shell.keySet()) {
            if (!reserved.contains(p)) {
                ventSlots.add(p);
            }
        }
        double centerX = (width - 1) / 2.0;
        double centerY = (height - 1) / 2.0;
        double centerZ = (depth - 1) / 2.0;
        boolean oddTopCenter = (width % 2 == 1) && (depth % 2 == 1);
        BlockPos topCenter = oddTopCenter ? new BlockPos(width / 2, height - 1, depth / 2) : null;
        int topInnerRingCount = 0;
        int topEdgeMidCount = 0;
        for (BlockPos p : ventSlots) {
            if (p.getY() != height - 1) continue;
            int b = boundaryCount(p.getX(), p.getY(), p.getZ(), width, height, depth);
            if (b == 1 && (topCenter == null || !p.equals(topCenter))) {
                topInnerRingCount++;
            } else if (b == 2 && isTopEdgeMidpoint(p, width, depth)) {
                topEdgeMidCount++;
            }
        }
        // 若目标格栅数为偶数且恰好能对称放入顶面内环（如 Lv3 5×4×5 的 8 格）或顶边中点环（如 Lv2 3×4×3 的 4 格），
        // 优先铺满对称外环并将正中 1 格延后，从而呈现完美的中心对称结构！
        boolean preferRingSkipCenter = topCenter != null
                && (targetVents % 2 == 0)
                && ((topInnerRingCount > 0 && targetVents <= topInnerRingCount)
                || (topInnerRingCount == 0 && topEdgeMidCount > 0 && targetVents <= topEdgeMidCount));

        final BlockPos skipCenterPos = preferRingSkipCenter ? topCenter : null;
        ventSlots.sort(Comparator
                .comparingInt((BlockPos p) -> ventPlacementPriority(p, shell.get(p), width, height, depth, skipCenterPos))
                .thenComparingDouble(p -> {
                    double dx = p.getX() - centerX;
                    double dy = p.getY() - centerY;
                    double dz = p.getZ() - centerZ;
                    return dx * dx + dy * dy + dz * dz;
                })
                .thenComparingInt(BlockPos::getY)
                .thenComparingInt(BlockPos::getZ)
                .thenComparingInt(BlockPos::getX));

        int placedVents = 0;
        for (BlockPos vp : ventSlots) {
            if (placedVents >= targetVents) break;
            shell.put(vp, ShellRole.VENT);
            placedVents++;
        }

        return shell;
    }

    /**
     * 将规划好的几何角色表实例化为 {@link MultiblockBlueprint.BlockEntry} 列表。
     */
    public static List<MultiblockBlueprint.BlockEntry> buildShellEntries(
            TierSpec tier,
            BlockState coreDefaultState,
            ShellPalette palette,
            int requestedVents,
            boolean glassWalls,
            int requestedEnergyHatches,
            int requestedCoolantHatches,
            int requestedSupernodeBuses
    ) {
        Map<BlockPos, ShellRole> layout = planShellLayout(
                tier,
                requestedVents,
                glassWalls && palette.glass() != null,
                palette.energyHatch() != null,
                requestedEnergyHatches,
                palette.coolantHatch() != null,
                requestedCoolantHatches,
                palette.supernodeBus() != null,
                requestedSupernodeBuses
        );
        BlockState coreState = MultiblockBlueprint.withFacing(coreDefaultState, Direction.NORTH);
        BlockState casingState = palette.casing().defaultBlockState();
        BlockState ventState = palette.vent().defaultBlockState();
        BlockState glassState = palette.glass() != null ? palette.glass().defaultBlockState() : casingState;
        BlockState energyState = palette.energyHatch() != null ? palette.energyHatch().defaultBlockState() : casingState;
        BlockState coolantState = palette.coolantHatch() != null ? palette.coolantHatch().defaultBlockState() : casingState;
        BlockState busState = palette.supernodeBus() != null ? palette.supernodeBus().defaultBlockState() : casingState;

        List<MultiblockBlueprint.BlockEntry> entries = new ArrayList<>(layout.size());
        for (Map.Entry<BlockPos, ShellRole> e : layout.entrySet()) {
            BlockState st = switch (e.getValue()) {
                case CORE -> coreState;
                case CASING -> casingState;
                case VENT -> ventState;
                case GLASS -> glassState;
                case ENERGY_HATCH -> energyState;
                case COOLANT_HATCH -> coolantState;
                case SUPERNODE_BUS -> busState;
            };
            entries.add(new MultiblockBlueprint.BlockEntry(e.getKey(), st));
        }
        return entries;
    }

    private static boolean isTopEdgeMidpoint(BlockPos p, int width, int depth) {
        int midX = width / 2;
        int midZ = depth / 2;
        boolean onXEdge = (p.getX() == 0 || p.getX() == width - 1) && p.getZ() == midZ;
        boolean onZEdge = (p.getZ() == 0 || p.getZ() == depth - 1) && p.getX() == midX;
        return onXEdge || onZEdge;
    }

    private static int ventPlacementPriority(
            BlockPos p,
            ShellRole current,
            int width,
            int height,
            int depth,
            @Nullable BlockPos deferredCenter
    ) {
        int b = boundaryCount(p.getX(), p.getY(), p.getZ(), width, height, depth);
        boolean isTop = p.getY() == height - 1;
        boolean isBack = p.getZ() == depth - 1;
        boolean isGlass = current == ShellRole.GLASS;
        if (deferredCenter != null && p.equals(deferredCenter)) {
            return 2; // 偶数对称外环满后再回填顶面中心
        }
        if (isTop && b == 1) return 0;      // 顶面内部排风区
        if (isTop && b == 2) return 1;      // 顶部棱边（不含四角）
        if (isBack && b == 1 && !isGlass) return 3; // 背面外壳
        if (!isGlass && b == 1) return 4;   // 其他非玻璃面
        if (!isGlass && b == 2) return 5;   // 其他棱边
        if (!isGlass) return 6;             // 棱角外壳
        if (isBack) return 7;               // 背面玻璃（仅在用户设置超高格栅数时回退）
        return 8;                           // 侧面玻璃
    }

    public static int boundaryCount(int x, int y, int z, int width, int height, int depth) {
        int onX = (x == 0 || x == width - 1) ? 1 : 0;
        int onY = (y == 0 || y == height - 1) ? 1 : 0;
        int onZ = (z == 0 || z == depth - 1) ? 1 : 0;
        return onX + onY + onZ;
    }

    /**
     * 判断相对坐标 {@code relPos} 是否位于蓝图包围盒的棱边或棱角（{@code boundary >= 2}）。
     * Neural Computing 严格禁止在棱边/棱角处放置强化玻璃。
     */
    public static boolean isEdgePos(int x, int y, int z, int sizeX, int sizeY, int sizeZ) {
        return boundaryCount(x, y, z, sizeX, sizeY, sizeZ) >= 2;
    }

    public static boolean isEdgePos(MultiblockBlueprint bp, BlockPos relPos) {
        return isEdgePos(relPos.getX(), relPos.getY(), relPos.getZ(), bp.sizeX(), bp.sizeY(), bp.sizeZ());
    }

    /**
     * 查询 Neural Computing 多方块在指定位置的合法替换方块列表：
     * - 主核心方块为固定部件，返回空列表；
     * - 棱边/棱角（{@code relPos != null && isEdgePos}）返回不含强化玻璃的 5+ 合法外壳组；
     * - 非棱边墙面（或未指定坐标的通用查询）返回包含强化玻璃的完整 6+ 合法外壳组。
     */
    public static List<Block> getAllowedReplacements(
            MultiblockBlueprint bp,
            Block currentBlock,
            @Nullable BlockPos relPos
    ) {
        if (bp == null || currentBlock == null || currentBlock == Blocks.AIR) {
            return List.of();
        }
        if (isComputeCoreBlock(currentBlock)) {
            return List.of(); // 算力主核心决定多方块尺寸与等级，不可通过替换面板改换
        }
        List<Block> fullShell = collectValidShellBlocks(true);
        if (!fullShell.contains(currentBlock)) {
            return List.of();
        }
        if (relPos != null && isEdgePos(bp, relPos)) {
            List<Block> edgeShell = collectValidShellBlocks(false);
            return edgeShell.size() > 1 ? edgeShell : List.of();
        }
        return fullShell.size() > 1 ? fullShell : List.of();
    }

    /**
     * 动态采集全部合法的 Neural Computing 外壳结构方块（自动兼容未来新增的 RackStructureBlock / Hatch / RackGlassBlock）。
     */
    public static List<Block> collectValidShellBlocks(boolean includeGlass) {
        Set<Block> blocks = new LinkedHashSet<>();
        // 1. 优先按标准顺序纳入已知官方外壳组件
        addBlockIfPresent(blocks, "neuralcomputing:rack_casing");
        addBlockIfPresent(blocks, "neuralcomputing:rack_vent");
        if (includeGlass) {
            addBlockIfPresent(blocks, "neuralcomputing:rack_glass");
        }
        addBlockIfPresent(blocks, "neuralcomputing:energy_hatch");
        addBlockIfPresent(blocks, "neuralcomputing:coolant_hatch");
        addBlockIfPresent(blocks, "neuralcomputing:supernode_bus");

        // 2. 动态扫描注册表：若未来模组版本新增 RackStructureBlock / Hatch / RackGlassBlock，自动纳入合法替换组
        Class<?> structCls = tryLoadClass(RACK_STRUCTURE_CLASS);
        Class<?> glassCls = tryLoadClass(RACK_GLASS_CLASS);
        Class<?> energyCls = tryLoadClass(ENERGY_HATCH_CLASS);
        Class<?> coolantCls = tryLoadClass(COOLANT_HATCH_CLASS);

        for (Block block : BuiltInRegistries.BLOCK) {
            if (block == Blocks.AIR || blocks.contains(block)) continue;
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
            if (id == null || !MOD_ID.equals(id.getNamespace())) continue;
            if (isComputeCoreBlock(block)) continue;

            if ((structCls != null && structCls.isInstance(block))
                    || (energyCls != null && energyCls.isInstance(block))
                    || (coolantCls != null && coolantCls.isInstance(block))) {
                blocks.add(block);
            } else if (includeGlass && glassCls != null && glassCls.isInstance(block)) {
                blocks.add(block);
            }
        }
        return List.copyOf(blocks);
    }

    /**
     * 一键构筑放置完成后立即触发 {@code ComputeCoreBlockEntity.revalidateNow()}，使多方块即刻成型、绑定输入仓并计算超节点加成。
     */
    public static void tryAutoForm(ServerLevel level, List<BlockPos> placedPositions) {
        if (level == null || placedPositions == null || placedPositions.isEmpty()) {
            return;
        }
        Class<?> coreBeCls = tryLoadClass(CORE_BE_CLASS);
        for (BlockPos pos : placedPositions) {
            if (!level.isLoaded(pos)) continue;
            BlockEntity be = level.getBlockEntity(pos);
            if (be == null) continue;
            boolean isCoreBe = (coreBeCls != null && coreBeCls.isInstance(be))
                    || be.getClass().getName().equals(CORE_BE_CLASS);
            if (!isCoreBe) continue;
            try {
                Method revalidate = be.getClass().getMethod("revalidateNow");
                revalidate.invoke(be);
                be.setChanged();
            } catch (Throwable t) {
                Ae2Toolkit.LOGGER.debug("[ae2toolkit] Neural Computing revalidateNow failed at {}: {}", pos, t.toString());
            }
        }
    }

    /**
     * 一键拆除精准扫描：
     * 1. 点击已成型主核心 / 能源仓 / 冷却液仓 / 外壳方块时，直接通过 {@code getShellPositions()} 或 {@code SHELL_TO_CORE}
     *    精确提取该单座多方块的全部坐标（绝不蔓延到相邻超节点多方块！）；
     * 2. 点击未成型主核心时，按该核心 {@code CoreTier} 与朝向计算精确包围盒并收集盒内已放置的 {@code neuralcomputing} 方块。
     */
    @Nullable
    public static MultiblockDismantleScanner.ScanResult scanForDismantle(ServerLevel level, BlockPos clickedPos) {
        if (level == null || clickedPos == null || !level.isLoaded(clickedPos)) {
            return null;
        }
        BlockState clickedState = level.getBlockState(clickedPos);
        Block clickedBlock = clickedState.getBlock();
        ResourceLocation clickedId = BuiltInRegistries.BLOCK.getKey(clickedBlock);
        if (clickedId == null || !MOD_ID.equals(clickedId.getNamespace())) {
            return null;
        }

        // 1. 解析所属主核心（直接点击主核心、点击已绑定输入仓、或通过 SHELL_TO_CORE 空间索引反查）
        BlockEntity coreBe = resolveOwningCoreBe(level, clickedPos);
        if (coreBe != null) {
            boolean formed = Boolean.TRUE.equals(invokeNoArg(coreBe, "isFormed"));
            if (formed) {
                Object shellObj = invokeNoArg(coreBe, "getShellPositions");
                if (shellObj instanceof Iterable<?> it) {
                    List<BlockPos> positions = new ArrayList<>();
                    Set<BlockPos> seen = new HashSet<>();
                    for (Object o : it) {
                        if (o instanceof BlockPos bp && level.isLoaded(bp) && !level.getBlockState(bp).isAir()) {
                            BlockPos imm = bp.immutable();
                            if (seen.add(imm)) {
                                positions.add(imm);
                            }
                        }
                    }
                    BlockPos corePos = coreBe.getBlockPos().immutable();
                    if (seen.add(corePos) && level.isLoaded(corePos) && !level.getBlockState(corePos).isAir()) {
                        positions.add(corePos);
                    }
                    if (!positions.isEmpty()) {
                        String name = coreBe.getBlockState().getBlock().getName().getString();
                        String modName = MultiblockCatalog.resolveModDisplayName(MOD_ID);
                        return MultiblockDismantleScanner.buildResult(level, name, modName, corePos, positions);
                    }
                }
            }

            // 2. 未成型主核心：按 CoreTier 包围盒精确扫描该核心所在结构内的 neuralcomputing 方块
            if (isComputeCoreBlock(coreBe.getBlockState().getBlock())) {
                List<BlockPos> unformedPositions = scanUnformedCoreBounds(level, coreBe.getBlockPos(), coreBe.getBlockState());
                if (!unformedPositions.isEmpty()) {
                    String name = coreBe.getBlockState().getBlock().getName().getString();
                    String modName = MultiblockCatalog.resolveModDisplayName(MOD_ID);
                    return MultiblockDismantleScanner.buildResult(
                            level, name, modName, coreBe.getBlockPos().immutable(), unformedPositions);
                }
            }
        }
        return null;
    }

    @Nullable
    public static BlockEntity resolveOwningCoreBe(ServerLevel level, BlockPos pos) {
        BlockEntity be = level.getBlockEntity(pos);
        Class<?> coreBeCls = tryLoadClass(CORE_BE_CLASS);
        if (be != null) {
            if ((coreBeCls != null && coreBeCls.isInstance(be)) || be.getClass().getName().equals(CORE_BE_CLASS)) {
                return be;
            }
            // EnergyHatchBlockEntity / CoolantHatchBlockEntity -> getMasterCore()
            Object master = invokeNoArg(be, "getMasterCore");
            if (master instanceof BlockEntity masterBe) {
                return masterBe;
            }
        }
        // 通过 ComputeCoreBlockEntity.SHELL_TO_CORE 静态索引反查该外壳坐标归属的主核心
        if (coreBeCls != null) {
            try {
                Field f = coreBeCls.getDeclaredField("SHELL_TO_CORE");
                f.setAccessible(true);
                Object mapObj = f.get(null);
                if (mapObj instanceof Map<?, ?> dimMap) {
                    Object posMapObj = dimMap.get(level.dimension().location());
                    if (posMapObj instanceof Map<?, ?> posMap) {
                        Object corePosObj = posMap.get(pos);
                        if (corePosObj instanceof BlockPos corePos && level.isLoaded(corePos)) {
                            BlockEntity found = level.getBlockEntity(corePos);
                            if (found != null && coreBeCls.isInstance(found)) {
                                return found;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // ignore reflection errors
            }
        }
        return null;
    }

    private static List<BlockPos> scanUnformedCoreBounds(ServerLevel level, BlockPos corePos, BlockState coreState) {
        TierSpec tier = readTierFromBlock(coreState.getBlock());
        if (tier == null) {
            return List.of(corePos.immutable());
        }
        Direction facing = Direction.NORTH;
        for (var prop : coreState.getProperties()) {
            if (prop instanceof DirectionProperty dp && "facing".equalsIgnoreCase(prop.getName())) {
                Direction d = coreState.getValue(dp);
                if (d.getAxis().isHorizontal()) {
                    facing = d;
                }
                break;
            }
        }
        Direction back = facing.getOpposite();
        Direction left = facing.getCounterClockWise();
        List<BlockPos> found = new ArrayList<>();
        for (int d = 0; d < tier.safeDepth(); d++) {
            for (int dy = -tier.belowY(); dy <= tier.aboveY(); dy++) {
                for (int dx = -tier.halfWidth(); dx <= tier.halfWidth(); dx++) {
                    BlockPos p = corePos.relative(left, dx).relative(Direction.UP, dy).relative(back, d).immutable();
                    if (!level.isLoaded(p)) continue;
                    BlockState st = level.getBlockState(p);
                    if (st.isAir()) continue;
                    ResourceLocation id = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                    if (id != null && MOD_ID.equals(id.getNamespace())) {
                        found.add(p);
                    }
                }
            }
        }
        return found;
    }

    private static List<DiscoveredCore> discoverComputeCores() {
        Class<?> coreBlockCls = tryLoadClass(CORE_BLOCK_CLASS);
        List<DiscoveredCore> found = new ArrayList<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            if (block == Blocks.AIR) continue;
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
            if (id == null) continue;
            boolean matchClass = coreBlockCls != null && coreBlockCls.isInstance(block);
            boolean matchNamespace = MOD_ID.equals(id.getNamespace());
            if (!matchClass && !matchNamespace) continue;

            TierSpec tier = readTierFromBlock(block);
            if (tier != null) {
                found.add(new DiscoveredCore(id, block, tier));
            }
        }
        found.sort(Comparator.comparingInt((DiscoveredCore c) -> c.tier().level())
                .thenComparing(c -> c.blockId().toString()));
        return found;
    }

    @Nullable
    public static TierSpec readTierFromBlock(Block block) {
        if (block == null) return null;
        Object tierObj = invokeNoArg(block, "getTier");
        if (tierObj == null) {
            return null;
        }
        return readTierSpec(tierObj);
    }

    @Nullable
    public static TierSpec readTierSpec(@Nullable Object tierObj) {
        if (tierObj == null) return null;
        Integer halfWidth = invokeInt(tierObj, "getHalfWidth");
        Integer belowY = invokeInt(tierObj, "getBelowY");
        Integer aboveY = invokeInt(tierObj, "getAboveY");
        Integer depth = invokeInt(tierObj, "getDepth");
        Integer minVents = invokeInt(tierObj, "getMinVents");
        if (halfWidth == null || belowY == null || aboveY == null || depth == null || minVents == null) {
            return null;
        }
        Integer level = invokeInt(tierObj, "getLevel");
        Object idObj = invokeNoArg(tierObj, "getId");
        String idStr = idObj instanceof String s ? s : tierObj.toString().toLowerCase(Locale.ROOT);
        Double baseCooling = invokeDouble(tierObj, "getBaseCooling");
        return new TierSpec(
                idStr,
                level != null ? level : 1,
                Math.max(1, halfWidth),
                Math.max(0, belowY),
                Math.max(0, aboveY),
                Math.max(3, depth),
                Math.max(0, minVents),
                baseCooling != null ? baseCooling : 8.0
        );
    }

    @Nullable
    private static ShellPalette resolveShellPalette() {
        Block casing = findBlock("neuralcomputing:rack_casing");
        Block vent = findBlock("neuralcomputing:rack_vent");
        if (casing == null || vent == null) {
            return null;
        }
        Block glass = findBlock("neuralcomputing:rack_glass");
        Block energy = findBlock("neuralcomputing:energy_hatch");
        Block coolant = findBlock("neuralcomputing:coolant_hatch");
        Block bus = findBlock("neuralcomputing:supernode_bus");
        return new ShellPalette(casing, vent, glass, energy, coolant, bus);
    }

    private static String resolveCoreDisplayName(Block coreBlock, ResourceLocation blockId, TierSpec tier) {
        String name = coreBlock.getName().getString();
        if (name != null && !name.isBlank() && !name.startsWith("block.")) {
            return name;
        }
        return MultiblockCatalog.resolveGenericMultiblockName(MOD_ID, blockId.getPath(), new ItemStack(coreBlock));
    }

    public static boolean isComputeCoreBlock(Block block) {
        if (block == null || block == Blocks.AIR) return false;
        Class<?> coreBlockCls = tryLoadClass(CORE_BLOCK_CLASS);
        if (coreBlockCls != null && coreBlockCls.isInstance(block)) {
            return true;
        }
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        return id != null && MOD_ID.equals(id.getNamespace()) && id.getPath().contains("compute_core");
    }

    private static void addBlockIfPresent(Set<Block> out, String idStr) {
        Block b = findBlock(idStr);
        if (b != null) {
            out.add(b);
        }
    }

    @Nullable
    private static Block findBlock(String idStr) {
        ResourceLocation rl = ResourceLocation.tryParse(idStr);
        if (rl == null) return null;
        Block b = BuiltInRegistries.BLOCK.get(rl);
        return (b != null && b != Blocks.AIR) ? b : null;
    }

    @Nullable
    private static Class<?> tryLoadClass(String name) {
        try {
            return Class.forName(name, false, NeuralComputingDiscovery.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Object invokeNoArg(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Integer invokeInt(Object target, String methodName) {
        Object o = invokeNoArg(target, methodName);
        return o instanceof Number n ? n.intValue() : null;
    }

    @Nullable
    private static Double invokeDouble(Object target, String methodName) {
        Object o = invokeNoArg(target, methodName);
        return o instanceof Number n ? n.doubleValue() : null;
    }
}
