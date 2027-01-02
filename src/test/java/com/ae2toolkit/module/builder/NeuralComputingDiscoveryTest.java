package com.ae2toolkit.module.builder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校验 Neural Computing 多方块动态发现、三档+自定义未来尺寸结构生成、
 * 棱边禁玻璃校验、以及与官方 {@code ComputeCoreBlockEntity.validateStructure()} 的 4 方向旋转完全一致性。
 */
class NeuralComputingDiscoveryTest {

    /** 模拟未来任意新增 CoreTier 对象，验证反射读取器零硬编码能力。 */
    @SuppressWarnings("unused")
    private static final class MockFutureTier {
        public String getId() { return "lv4"; }
        public int getLevel() { return 4; }
        public int getHalfWidth() { return 3; }
        public int getBelowY() { return 2; }
        public int getAboveY() { return 3; }
        public int getDepth() { return 7; }
        public int getMinVents() { return 12; }
        public double getBaseCooling() { return 64.0; }
    }

    @Test
    void modNameResolvesAndDegradesSafelyWithoutMod() {
        assertEquals("神经算力网络", MultiblockCatalog.resolveModDisplayName(NeuralComputingDiscovery.MOD_ID));
        assertFalse(NeuralComputingDiscovery.isLoaded());
        assertNull(NeuralComputingDiscovery.scanForDismantle(null, BlockPos.ZERO));
        assertDoesNotThrow(() -> NeuralComputingDiscovery.tryAutoForm(null, List.of()));
    }

    @Test
    void reflectionReadsArbitraryFutureCoreTierSpecs() {
        NeuralComputingDiscovery.TierSpec spec = NeuralComputingDiscovery.readTierSpec(new MockFutureTier());
        assertNotNull(spec);
        assertEquals("lv4", spec.id());
        assertEquals(4, spec.level());
        assertEquals(7, spec.width());
        assertEquals(6, spec.height());
        assertEquals(7, spec.safeDepth());
        assertEquals(12, spec.minVents());
        assertEquals(64.0, spec.baseCooling(), 1e-6);
        // 7*6*7 - 5*4*5 = 294 - 100 = 194
        assertEquals(194, spec.totalShellBlocks());
    }

    @Test
    void allThreeOfficialTiersAndFutureTierPassExactValidateStructureInAllRotations() {
        List<NeuralComputingDiscovery.TierSpec> tiers = List.of(
                new NeuralComputingDiscovery.TierSpec("lv1", 1, 1, 1, 1, 3, 1, 8.0),   // 3x3x3
                new NeuralComputingDiscovery.TierSpec("lv2", 2, 1, 1, 2, 3, 4, 16.0),  // 3x4x3
                new NeuralComputingDiscovery.TierSpec("lv3", 3, 2, 1, 2, 5, 8, 32.0),  // 5x4x5
                new NeuralComputingDiscovery.TierSpec("lv4", 4, 3, 2, 3, 7, 12, 64.0)  // 7x6x7 future tier
        );

        for (NeuralComputingDiscovery.TierSpec tier : tiers) {
            int[][] configs = {
                    {tier.minVents(), 1, 1, 1, 0},
                    {tier.minVents(), 0, 0, 0, 0},
                    {tier.maxUsefulVents(), 1, 2, 2, 2},
                    {tier.minVents() + 3, 1, 4, 4, 1}
            };
            for (int[] cfg : configs) {
                Map<BlockPos, NeuralComputingDiscovery.ShellRole> layout = NeuralComputingDiscovery.planShellLayout(
                        tier, cfg[0], cfg[1] == 1,
                        true, cfg[2],
                        true, cfg[3],
                        true, cfg[4]
                );
                assertEquals(tier.totalShellBlocks(), layout.size(),
                        "Shell block count mismatch for " + tier.id());

                for (Rotation rot : Rotation.values()) {
                    verifyAgainstOfficialValidateStructure(tier, layout, rot);
                }
            }
        }
    }

    @Test
    void edgePosClassifierDistinguishesEdgesFromFaceCenters() {
        // 3x3x3
        assertTrue(NeuralComputingDiscovery.isEdgePos(0, 0, 0, 3, 3, 3));  // corner
        assertTrue(NeuralComputingDiscovery.isEdgePos(1, 0, 0, 3, 3, 3));  // edge
        assertFalse(NeuralComputingDiscovery.isEdgePos(1, 1, 0, 3, 3, 3)); // front face center
        assertFalse(NeuralComputingDiscovery.isEdgePos(0, 1, 1, 3, 3, 3)); // left face center
        assertFalse(NeuralComputingDiscovery.isEdgePos(1, 2, 1, 3, 3, 3)); // top face center

        // 5x4x5
        assertTrue(NeuralComputingDiscovery.isEdgePos(4, 3, 2, 5, 4, 5));  // top-right edge
        assertFalse(NeuralComputingDiscovery.isEdgePos(2, 2, 4, 5, 4, 5)); // back face interior
        assertFalse(NeuralComputingDiscovery.isEdgePos(1, 1, 0, 5, 4, 5)); // front wall non-edge
    }

    @Test
    void schemeASymmetricVentPlacementAvoidsLopsidedCornerCasing() {
        // Lv3 (5x4x5, minVents=8): 顶面内区 3x3 共 9 格，方案 A 应填满外圈 8 格散热口并让正中 (2,3,2) 留为外壳
        var lv3 = new NeuralComputingDiscovery.TierSpec("lv3", 3, 2, 1, 2, 5, 8, 32.0);
        Map<BlockPos, NeuralComputingDiscovery.ShellRole> lv3Layout = NeuralComputingDiscovery.planShellLayout(
                lv3, 8, true, true, 1, true, 1, true, 0);
        assertEquals(NeuralComputingDiscovery.ShellRole.CASING, lv3Layout.get(new BlockPos(2, 3, 2)),
                "Lv3 top center (2,3,2) should stay CASING for perfect 8-vent ring symmetry");
        for (int x = 1; x <= 3; x++) {
            for (int z = 1; z <= 3; z++) {
                if (x == 2 && z == 2) continue;
                assertEquals(NeuralComputingDiscovery.ShellRole.VENT, lv3Layout.get(new BlockPos(x, 3, z)),
                        "Lv3 top inner ring cell (" + x + ",3," + z + ") should be VENT");
            }
        }

        // Lv2 (3x4x3, minVents=4): 顶面四条棱中点对称放 4 个散热口，正中 (1,3,1) 留为外壳
        var lv2 = new NeuralComputingDiscovery.TierSpec("lv2", 2, 1, 1, 2, 3, 4, 16.0);
        Map<BlockPos, NeuralComputingDiscovery.ShellRole> lv2Layout = NeuralComputingDiscovery.planShellLayout(
                lv2, 4, true, true, 1, true, 1, true, 0);
        assertEquals(NeuralComputingDiscovery.ShellRole.CASING, lv2Layout.get(new BlockPos(1, 3, 1)),
                "Lv2 top center (1,3,1) should stay CASING for 4-vent cross symmetry");
        for (BlockPos p : List.of(
                new BlockPos(1, 3, 0), new BlockPos(1, 3, 2),
                new BlockPos(0, 3, 1), new BlockPos(2, 3, 1))) {
            assertEquals(NeuralComputingDiscovery.ShellRole.VENT, lv2Layout.get(p),
                    "Lv2 top edge midpoint " + p + " should be VENT");
        }

        // Lv1 (3x3x3, minVents=1): 奇数 1 个散热口放于顶面正中 (1,2,1)
        var lv1 = new NeuralComputingDiscovery.TierSpec("lv1", 1, 1, 1, 1, 3, 1, 8.0);
        Map<BlockPos, NeuralComputingDiscovery.ShellRole> lv1Layout = NeuralComputingDiscovery.planShellLayout(
                lv1, 1, true, true, 1, true, 1, true, 0);
        assertEquals(NeuralComputingDiscovery.ShellRole.VENT, lv1Layout.get(new BlockPos(1, 2, 1)));
    }

    /**
     * 精确复现 {@code com.neuralcomputing.block.entity.ComputeCoreBlockEntity.validateStructure()} 算法，
     * 校验旋转后的蓝图在游戏内 100% 通过官方多方块成型检查。
     */
    private static void verifyAgainstOfficialValidateStructure(
            NeuralComputingDiscovery.TierSpec tier,
            Map<BlockPos, NeuralComputingDiscovery.ShellRole> layout,
            Rotation rot
    ) {
        int sx = tier.width();
        int sz = tier.safeDepth();
        Map<BlockPos, NeuralComputingDiscovery.ShellRole> world = new HashMap<>(layout.size());
        BlockPos corePos = null;

        for (Map.Entry<BlockPos, NeuralComputingDiscovery.ShellRole> e : layout.entrySet()) {
            BlockPos rp = MultiblockBlueprint.rotateRelPos(e.getKey(), sx, sz, rot);
            assertNull(world.put(rp, e.getValue()), "Duplicate position after rotation " + rot + " at " + rp);
            if (e.getValue() == NeuralComputingDiscovery.ShellRole.CORE) {
                assertNull(corePos, "Duplicate core block");
                corePos = rp;
            }
        }
        assertNotNull(corePos, "Missing core block");

        Direction facing = rot.rotate(Direction.NORTH);
        Direction back = facing.getOpposite();
        Direction left = facing.getCounterClockWise();

        int ventCount = 0;
        int checkedShell = 0;
        for (int d = 0; d < tier.safeDepth(); d++) {
            for (int dy = -tier.belowY(); dy <= tier.aboveY(); dy++) {
                for (int dx = -tier.halfWidth(); dx <= tier.halfWidth(); dx++) {
                    BlockPos pos = corePos.relative(left, dx).relative(Direction.UP, dy).relative(back, d);
                    if (pos.equals(corePos)) {
                        checkedShell++;
                        continue;
                    }
                    boolean onX = (dx == -tier.halfWidth() || dx == tier.halfWidth());
                    boolean onY = (dy == -tier.belowY() || dy == tier.aboveY());
                    boolean onZ = (d == 0 || d == tier.safeDepth() - 1);
                    int boundary = (onX ? 1 : 0) + (onY ? 1 : 0) + (onZ ? 1 : 0);
                    boolean isShell = boundary >= 1;
                    boolean isEdge = boundary >= 2;

                    NeuralComputingDiscovery.ShellRole role = world.get(pos);
                    if (!isShell) {
                        assertNull(role, "Interior pos " + pos + " must be air for " + tier.id() + " rot=" + rot);
                    } else {
                        assertNotNull(role, "Missing shell block at " + pos + " for " + tier.id() + " rot=" + rot);
                        assertNotEquals(NeuralComputingDiscovery.ShellRole.CORE, role, "Duplicate core at " + pos);
                        boolean valid = (role == NeuralComputingDiscovery.ShellRole.CASING
                                || role == NeuralComputingDiscovery.ShellRole.VENT
                                || role == NeuralComputingDiscovery.ShellRole.ENERGY_HATCH
                                || role == NeuralComputingDiscovery.ShellRole.COOLANT_HATCH
                                || role == NeuralComputingDiscovery.ShellRole.SUPERNODE_BUS)
                                || (!isEdge && role == NeuralComputingDiscovery.ShellRole.GLASS);
                        assertTrue(valid, "Invalid shell role " + role + " at " + pos + " (isEdge=" + isEdge + ")");
                        if (role == NeuralComputingDiscovery.ShellRole.VENT) {
                            ventCount++;
                        }
                        checkedShell++;
                    }
                }
            }
        }
        assertEquals(world.size(), checkedShell, "Blueprint has blocks outside official bounds for " + tier.id());
        assertTrue(ventCount >= tier.minVents(),
                "Not enough vents: " + ventCount + " < " + tier.minVents() + " for " + tier.id());
    }
}
