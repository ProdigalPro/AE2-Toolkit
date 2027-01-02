package com.ae2toolkit.module.builder;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.ae2toolkit.api.Ae2ToolkitApi;
import com.ae2toolkit.client.render.MultiblockProjectionManager;
import com.ae2toolkit.client.screen.DiagnosticTheme;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MultiblockBuilderTest {

    @Test
    void modNamesResolveToChinese() {
        assertEquals("应用能源2", MultiblockCatalog.resolveModDisplayName("ae2"));
        assertEquals("奥瑞科技", MultiblockCatalog.resolveModDisplayName("oritech"));
        assertEquals("沉浸工程", MultiblockCatalog.resolveModDisplayName("immersiveengineering"));
        assertEquals("通用机械", MultiblockCatalog.resolveModDisplayName("mekanism"));
        assertEquals("AE2 轮椅", MultiblockCatalog.resolveModDisplayName("ae2_lunyi"));
        assertEquals("龙之进化", MultiblockCatalog.resolveModDisplayName("draconicevolution"));
        assertEquals("神秘学", MultiblockCatalog.resolveModDisplayName("occultism"));
        assertEquals("扩展AE", MultiblockCatalog.resolveModDisplayName("extendedae"));
        assertEquals("万象构序：超限", MultiblockCatalog.resolveModDisplayName("molecularmanipulator"));
        assertEquals("AE2 引力科技", MultiblockCatalog.resolveModDisplayName("ae2_gvt"));
        assertEquals("AE2 闪电科技", MultiblockCatalog.resolveModDisplayName("ae2lt"));
        assertEquals("AE2 更多机器", MultiblockCatalog.resolveModDisplayName("ae2mm"));
        assertEquals("AE2 时空科技", MultiblockCatalog.resolveModDisplayName("ae2ts"));
        assertEquals("神经算力网络", MultiblockCatalog.resolveModDisplayName("neuralcomputing"));
        assertEquals("模块化机械：重生", MultiblockCatalog.resolveModDisplayName("modular_machinery_reborn"));
        assertEquals("未知模组", MultiblockCatalog.resolveModDisplayName(""));
    }

    @Test
    void blueprintConfigParamsClampAndStepCorrectly() {
        var sizeDef = BlueprintConfig.ParamDef.intRange("size", "边长", 5, 3, 7, 1);
        var tierDef = BlueprintConfig.ParamDef.choice("tier", "等级", 0, List.of("L4", "L6", "L9"));
        var toggleDef = BlueprintConfig.ParamDef.toggle("item_in", "物品输入口", true);

        assertEquals(3, sizeDef.clampValue(1));
        assertEquals(7, sizeDef.clampValue(99));
        assertEquals(6, sizeDef.stepValue(5, 1));
        assertEquals(2, tierDef.stepValue(0, -1)); // wrap-around
        assertEquals("L9", tierDef.formatValue(2));
        assertEquals("开", toggleDef.formatValue(1));
        assertEquals("关", toggleDef.formatValue(0));

        var schema = List.of(sizeDef, tierDef, toggleDef);
        var norm = BlueprintConfig.normalize(schema, java.util.Map.of("size", 99, "tier", 1));
        assertEquals(7, norm.get("size"));
        assertEquals(1, norm.get("tier"));
        assertEquals(1, norm.get("item_in"));
        String summary = BlueprintConfig.summarize(schema, norm);
        assertTrue(summary.contains("边长:7") && summary.contains("等级:L6") && summary.contains("物品输入口:开"));
    }

    @Test
    void relativeRotationKeepsCoordinatesInsideRotatedBounds() {
        int sx = 5;
        int sy = 4;
        int sz = 3;
        BlockPos[] samplePoints = {
                new BlockPos(0, 0, 0),
                new BlockPos(4, 0, 0),
                new BlockPos(0, 3, 2),
                new BlockPos(2, 1, 1),
                new BlockPos(4, 3, 2)
        };
        for (Rotation rot : Rotation.values()) {
            int rotSx = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? sz : sx;
            int rotSz = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? sx : sz;
            for (BlockPos p : samplePoints) {
                BlockPos r = MultiblockBlueprint.rotateRelPos(p, sx, sz, rot);
                assertTrue(r.getX() >= 0 && r.getX() < rotSx, "x out of bounds for " + rot + ": " + r);
                assertEquals(p.getY(), r.getY(), "y must stay unchanged");
                assertTrue(r.getZ() >= 0 && r.getZ() < rotSz, "z out of bounds for " + rot + ": " + r);
            }
        }
        // 四次顺时针 90° 旋转必须回到原点
        BlockPos start = new BlockPos(1, 2, 0);
        BlockPos cur = start;
        int curSx = sx;
        int curSz = sz;
        for (int i = 0; i < 4; i++) {
            cur = MultiblockBlueprint.rotateRelPos(cur, curSx, curSz, Rotation.CLOCKWISE_90);
            int tmp = curSx;
            curSx = curSz;
            curSz = tmp;
        }
        assertEquals(start, cur);
    }

    @Test
    void projectionManagerNudgeOriginAndClearWorkCleanly() {
        MultiblockBlueprint emptyBp = new MultiblockBlueprint(
                ResourceLocation.fromNamespaceAndPath("ae2toolkit", "test_mb"),
                "ae2toolkit", "测试模组", "测试多方块", null, List.of()
        );
        MultiblockProjectionManager mgr = MultiblockProjectionManager.getInstance();
        mgr.project(emptyBp, ResourceLocation.fromNamespaceAndPath("minecraft", "overworld"),
                new BlockPos(10, 64, -5), Rotation.NONE, -1, MultiblockBlueprint.PreviewMode.AFTER_BUILD);
        assertTrue(mgr.isActive());
        assertEquals(MultiblockBlueprint.PreviewMode.AFTER_BUILD, mgr.getPreviewMode());
        mgr.setPreviewMode(MultiblockBlueprint.PreviewMode.POWERED);
        assertEquals(MultiblockBlueprint.PreviewMode.POWERED, mgr.getPreviewMode());
        assertEquals(new BlockPos(11, 64, -5), mgr.nudgeOrigin(1, 0, 0));
        assertEquals(new BlockPos(11, 69, -5), mgr.nudgeOrigin(0, 5, 0));
        assertEquals(new BlockPos(11, 69, -6), mgr.nudgeOrigin(0, 0, -1));
        mgr.rotateClockwise();
        assertEquals(Rotation.CLOCKWISE_90, mgr.getActiveRotation());
        mgr.invalidateMesh();
        assertTrue(mgr.isActive());
        mgr.clear();
        assertFalse(mgr.isActive());
        assertNull(mgr.nudgeOrigin(1, 0, 0));
    }

    @Test
    void itemModelsAreValid3DModelsWithTextures() throws Exception {
        Set<Double> allowedAngles = Set.of(-45.0, -22.5, 0.0, 22.5, 45.0);
        // 1. 校验动态包装模型 multiblock_builder.json（BEWLR 手持动画入口）
        try (InputStream is = MultiblockBuilderTest.class.getResourceAsStream("/assets/ae2toolkit/models/item/multiblock_builder.json")) {
            assertNotNull(is);
            JsonObject root = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals("minecraft:builtin/entity", root.get("parent").getAsString());
            assertEquals("side", root.get("gui_light").getAsString());
            JsonObject display = root.getAsJsonObject("display");
            assertNotNull(display);
            assertTrue(display.has("gui") && display.has("firstperson_righthand") && display.has("thirdperson_righthand"));
            // 校验左右手持旋转符号一致（Minecraft ItemTransform.apply 内部会自动对左手镜像取反，禁止 JSON 预取反导致双负号）
            assertEquals(
                    display.getAsJsonObject("firstperson_righthand").getAsJsonArray("rotation"),
                    display.getAsJsonObject("firstperson_lefthand").getAsJsonArray("rotation"),
                    "firstperson_lefthand must match righthand rotation signs so MC mirrors symmetrically"
            );
            assertEquals(
                    display.getAsJsonObject("thirdperson_righthand").getAsJsonArray("rotation"),
                    display.getAsJsonObject("thirdperson_lefthand").getAsJsonArray("rotation"),
                    "thirdperson_lefthand must match righthand rotation signs so MC mirrors symmetrically"
            );
        }

        // 2. 校验全部 3D 几何子模型与纹理（含加长手柄校验）
        for (String modelName : List.of("diagnostic_tool", "multiblock_builder_base", "multiblock_builder_holo")) {
            String modelPath = "/assets/ae2toolkit/models/item/" + modelName + ".json";
            try (InputStream is = MultiblockBuilderTest.class.getResourceAsStream(modelPath)) {
                assertNotNull(is, "Missing item model: " + modelPath);
                JsonObject root = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
                assertEquals("side", root.get("gui_light").getAsString(), modelName + " must use 3D side GUI lighting");
                JsonObject textures = root.getAsJsonObject("textures");
                assertNotNull(textures, modelName + " must declare textures");
                for (var entry : textures.entrySet()) {
                    String ref = entry.getValue().getAsString();
                    assertTrue(ref.startsWith("ae2toolkit:item/"), "Unexpected texture ref: " + ref);
                    String pngPath = "/assets/ae2toolkit/textures/" + ref.substring("ae2toolkit:".length()) + ".png";
                    try (InputStream png = MultiblockBuilderTest.class.getResourceAsStream(pngPath)) {
                        assertNotNull(png, "Missing texture PNG: " + pngPath);
                        byte[] header = png.readNBytes(4);
                        assertEquals((byte) 0x89, header[0]);
                        assertEquals((byte) 'P', header[1]);
                        assertEquals((byte) 'N', header[2]);
                        assertEquals((byte) 'G', header[3]);
                    }
                }
                JsonArray elements = root.getAsJsonArray("elements");
                assertNotNull(elements, modelName + " must have 3D elements");
                assertTrue(elements.size() >= 10, modelName + " should have detailed 3D cuboid elements");
                double minY = Double.MAX_VALUE;
                for (JsonElement elemEl : elements) {
                    JsonObject elem = elemEl.getAsJsonObject();
                    JsonArray from = elem.getAsJsonArray("from");
                    JsonArray to = elem.getAsJsonArray("to");
                    minY = Math.min(minY, from.get(1).getAsDouble());
                    for (int i = 0; i < 3; i++) {
                        double a = from.get(i).getAsDouble();
                        double b = to.get(i).getAsDouble();
                        assertTrue(a >= -16.0 && a <= 32.0 && b >= -16.0 && b <= 32.0,
                                modelName + " element out of Minecraft [-16,32] bounds");
                        assertTrue(b >= a, modelName + " element to < from");
                    }
                    if (elem.has("rotation")) {
                        double angle = elem.getAsJsonObject("rotation").get("angle").getAsDouble();
                        assertTrue(allowedAngles.contains(angle), "Invalid MC rotation angle: " + angle);
                    }
                    JsonObject faces = elem.getAsJsonObject("faces");
                    assertNotNull(faces);
                    for (var fe : faces.entrySet()) {
                        JsonArray uv = fe.getValue().getAsJsonObject().getAsJsonArray("uv");
                        assertEquals(4, uv.size());
                        for (int i = 0; i < 4; i++) {
                            double v = uv.get(i).getAsDouble();
                            assertTrue(v >= 0.0 && v <= 16.0, "UV out of [0,16]: " + v);
                        }
                    }
                }
                if ("multiblock_builder_base".equals(modelName)) {
                    assertTrue(minY <= -8.0, "multiblock_builder_base must have further-elongated handle extending to y <= -8.0");
                }
            }
        }
    }

    @Test
    void builderRecipeUsesLogsAndSticks() throws Exception {
        try (InputStream is = MultiblockBuilderTest.class.getResourceAsStream("/data/ae2toolkit/recipe/multiblock_builder.json")) {
            assertNotNull(is, "Missing multiblock_builder recipe");
            JsonObject root = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject key = root.getAsJsonObject("key");
            assertEquals("minecraft:logs", key.getAsJsonObject("L").get("tag").getAsString());
            assertEquals("minecraft:stick", key.getAsJsonObject("S").get("item").getAsString());
        }
    }

    @Test
    void dismantleScannerDistinguishesMultiblocksFromVanillaTerrain() {
        assertTrue(MultiblockDismantleScanner.isKnownControllerlessMultiblockBlock(
                ResourceLocation.fromNamespaceAndPath("ae2", "crafting_storage_64k")));
        assertTrue(MultiblockDismantleScanner.isKnownControllerlessMultiblockBlock(
                ResourceLocation.fromNamespaceAndPath("ae2", "quantum_link")));
        assertTrue(MultiblockDismantleScanner.isKnownControllerlessMultiblockBlock(
                ResourceLocation.fromNamespaceAndPath("advanced_ae", "quantum_structure")));
        assertFalse(MultiblockDismantleScanner.isKnownControllerlessMultiblockBlock(
                ResourceLocation.fromNamespaceAndPath("minecraft", "stone")));
    }

    @Test
    void allUiThemesApplyAndCycleCleanly() {
        DiagnosticTheme.UiTheme initial = DiagnosticTheme.getCurrentTheme();
        try {
            assertEquals(6, DiagnosticTheme.UiTheme.values().length);
            for (DiagnosticTheme.UiTheme theme : DiagnosticTheme.UiTheme.values()) {
                DiagnosticTheme.applyTheme(theme);
                assertEquals(theme, DiagnosticTheme.getCurrentTheme());
                assertEquals(theme, DiagnosticTheme.UiTheme.byId(theme.id()));
                assertNotEquals(DiagnosticTheme.BG_PANEL, DiagnosticTheme.TEXT_PRIMARY,
                        "Panel background and primary text must contrast in theme " + theme.id());
            }
            DiagnosticTheme.applyTheme(DiagnosticTheme.UiTheme.OBSIDIAN_MONO);
            assertEquals(DiagnosticTheme.UiTheme.FROST_LIGHT, DiagnosticTheme.cycleTheme(1));
            assertEquals(DiagnosticTheme.UiTheme.OBSIDIAN_MONO, DiagnosticTheme.cycleTheme(-1));
            assertEquals(DiagnosticTheme.UiTheme.OBSIDIAN_MONO, DiagnosticTheme.UiTheme.byId("nonexistent_theme"));
        } finally {
            DiagnosticTheme.applyTheme(initial);
        }
    }

    @Test
    void wirelessCompatHelpersDegradeSafelyWithoutOptionalMods() {
        assertFalse(Ae2LtFrequencyCardCompat.isLoaded());
        assertFalse(LunyiScepterAeCompat.isLoaded());
        assertEquals(0, Ae2LtFrequencyCardCompat.tryAutoConnectPlacedBlocks(null, null, null, List.of(), List.of()));
        assertEquals(0, LunyiScepterAeCompat.tryAutoConnectPlacedAeBlocks(null, null, null, List.of(), List.of()));
    }

    @Test
    void publicApiHooksRegisterAndClearSafely() {
        Ae2ToolkitApi.clearAllForTesting();
        try {
            Ae2ToolkitApi.MultiblockBlueprintProvider bpProvider = (lvl, sink) -> {};
            Ae2ToolkitApi.BlockReplacementProvider palProvider = (bp, blk) -> List.of();
            Ae2ToolkitApi.PreviewStateTransformer previewTransformer = (st, mode) -> st;
            Ae2ToolkitApi.PreBuildValidator preBuildValidator = (lvl, pl, tool, bp, orig, rot) -> Ae2ToolkitApi.ValidationResult.allow();
            Ae2ToolkitApi.RequiredToolRule requiredToolRule = bp -> java.util.Optional.empty();
            Ae2ToolkitApi.WirelessAutoConnectHandler wirelessHandler = (lvl, pl, tool, bp, placed, all) -> 0;
            Ae2ToolkitApi.PostBuildHook postHook = (lvl, pl, tool, bp, orig, rot, placed, all) -> {};
            Ae2ToolkitApi.DismantleHook dismantleHook = new Ae2ToolkitApi.DismantleHook() {};
            Ae2ToolkitApi.MultiblockDiagnosticProvider diagProvider = (be, sec) -> java.util.Optional.empty();
            Ae2ToolkitApi.MachineDetailContributor contrib = (lvl, pos, be, mb, lines, secs) -> {};
            com.ae2toolkit.module.craft.StuckRule customStuckRule = new com.ae2toolkit.module.craft.StuckRule() {
                @Override
                public String id() {
                    return "test_custom_rule";
                }

                @Override
                public java.util.Optional<com.ae2toolkit.module.craft.Finding> check(com.ae2toolkit.module.craft.StuckContext ctx) {
                    return java.util.Optional.empty();
                }
            };

            Ae2ToolkitApi.registerMultiblockProvider(bpProvider);
            Ae2ToolkitApi.registerConfigurableMultiblock(
                    ResourceLocation.fromNamespaceAndPath("testmod", "param_machine"),
                    List.of(BlueprintConfig.ParamDef.intRange("size", "Size", 3, 1, 5, 1)),
                    cfg -> null
            );
            Ae2ToolkitApi.registerReplacementPaletteProvider(palProvider);
            Ae2ToolkitApi.registerBlockStatePreviewTransformer(previewTransformer);
            Ae2ToolkitApi.registerPreBuildValidator(preBuildValidator);
            Ae2ToolkitApi.registerRequiredToolRule(requiredToolRule);
            Ae2ToolkitApi.registerWirelessAutoConnectHandler(wirelessHandler);
            Ae2ToolkitApi.registerPostBuildHook(postHook);
            Ae2ToolkitApi.registerDismantleHook(dismantleHook);
            Ae2ToolkitApi.registerMultiblockDiagnosticProvider(diagProvider);
            Ae2ToolkitApi.registerMachineDetailContributor(contrib);
            Ae2ToolkitApi.registerCraftingStuckRule(customStuckRule);

            assertEquals(1, Ae2ToolkitApi.getBlueprintProviders().size());
            assertEquals(1, Ae2ToolkitApi.getConfigurableBlueprints().size());
            assertEquals(1, Ae2ToolkitApi.getReplacementProviders().size());
            assertEquals(1, Ae2ToolkitApi.getPreviewTransformers().size());
            assertEquals(1, Ae2ToolkitApi.getPreBuildValidators().size());
            assertEquals(1, Ae2ToolkitApi.getRequiredToolRules().size());
            assertEquals(1, Ae2ToolkitApi.getWirelessAutoConnectHandlers().size());
            assertEquals(1, Ae2ToolkitApi.getPostBuildHooks().size());
            assertEquals(1, Ae2ToolkitApi.getDismantleHooks().size());
            assertEquals(1, Ae2ToolkitApi.getDiagnosticProviders().size());
            assertEquals(1, Ae2ToolkitApi.getDetailContributors().size());
            assertTrue(com.ae2toolkit.module.craft.StuckAnalyzer.getInstance().getRules().contains(customStuckRule));
            assertFalse(Ae2ToolkitApi.ValidationResult.deny("denied").allowed());
            assertTrue(Ae2ToolkitApi.ValidationResult.allow().allowed());
        } finally {
            Ae2ToolkitApi.clearAllForTesting();
        }
        assertTrue(Ae2ToolkitApi.getBlueprintProviders().isEmpty());
        assertTrue(Ae2ToolkitApi.getConfigurableBlueprints().isEmpty());
        assertTrue(Ae2ToolkitApi.getPreBuildValidators().isEmpty());
        assertTrue(Ae2ToolkitApi.getDismantleHooks().isEmpty());
        assertEquals(11, com.ae2toolkit.module.craft.StuckAnalyzer.getInstance().getRules().size());
    }

    @Test
    void layerModeFiltersAllSingleAndCumulativeCorrectly() {
        var all = com.ae2toolkit.client.render.BlueprintMeshCompiler.LayerMode.ALL;
        var single = com.ae2toolkit.client.render.BlueprintMeshCompiler.LayerMode.SINGLE;
        var cum = com.ae2toolkit.client.render.BlueprintMeshCompiler.LayerMode.CUMULATIVE;

        assertTrue(all.matches(0, 0));
        assertTrue(all.matches(5, 2));

        assertFalse(single.matches(0, 2));
        assertTrue(single.matches(2, 2));
        assertFalse(single.matches(3, 2));

        assertTrue(cum.matches(0, 2));
        assertTrue(cum.matches(1, 2));
        assertTrue(cum.matches(2, 2));
        assertFalse(cum.matches(3, 2));
    }

    @Test
    void projectionOpacityClampsAndUpdatesCleanly() {
        int prev = com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionOpacity();
        try {
            assertEquals(10, com.ae2toolkit.config.Ae2ToolkitClientConfig.clampOpacity(-5));
            assertEquals(100, com.ae2toolkit.config.Ae2ToolkitClientConfig.clampOpacity(150));
            com.ae2toolkit.config.Ae2ToolkitClientConfig.setProjectionOpacity(60);
            assertEquals(60, com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionOpacity());

            com.ae2toolkit.config.Ae2ToolkitClientConfig.setAutoClearProjectionOnBuild(false);
            assertFalse(com.ae2toolkit.config.Ae2ToolkitClientConfig.isAutoClearProjectionOnBuild());
            com.ae2toolkit.config.Ae2ToolkitClientConfig.setProjectionHudPosition(0.25, 0.75);
            assertEquals(0.25, com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionHudXRatio(), 1e-6);
            assertEquals(0.75, com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionHudYRatio(), 1e-6);
            com.ae2toolkit.config.Ae2ToolkitClientConfig.setProjectionHudPosition(-2.0, 5.0);
            assertEquals(0.0, com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionHudXRatio(), 1e-6);
            assertEquals(1.0, com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionHudYRatio(), 1e-6);

            com.ae2toolkit.config.Ae2ToolkitClientConfig.resetAllToDefaults();
            assertTrue(com.ae2toolkit.config.Ae2ToolkitClientConfig.isAutoClearProjectionOnBuild());
            assertEquals(com.ae2toolkit.config.Ae2ToolkitClientConfig.DEFAULT_HUD_X_RATIO,
                    com.ae2toolkit.config.Ae2ToolkitClientConfig.getProjectionHudXRatio(), 1e-6);
        } finally {
            com.ae2toolkit.config.Ae2ToolkitClientConfig.resetAllToDefaults();
            com.ae2toolkit.config.Ae2ToolkitClientConfig.setProjectionOpacity(prev);
        }
    }

    @Test
    void buildAnimatorCurveIsMonotonicAndHitsExactTotal() {
        for (int total : new int[]{1, 10, 26, 34, 82, 250, 2000}) {
            int ticks = MultiblockBuildAnimator.computeDurationTicks(total);
            assertTrue(ticks >= 12 && ticks <= 80, "Unexpected duration for total=" + total + ": " + ticks);
            int prev = 0;
            for (int t = 1; t <= ticks; t++) {
                int target = MultiblockBuildAnimator.computeEasedTargetCount(t, ticks, total);
                assertTrue(target >= prev, "Target count must be monotonic at t=" + t);
                assertTrue(target <= total, "Target count must not exceed total");
                prev = target;
            }
            assertEquals(total, prev, "Must place all blocks by final tick for total=" + total);
        }

        // 逐层平面上升动画曲线与层编组校验
        for (int layers : new int[]{1, 3, 4, 5, 9, 18, 30}) {
            int ticks = MultiblockBuildAnimator.computeDurationTicksForLayers(layers);
            assertTrue(ticks >= 16 && ticks <= 80, "Unexpected layer duration for layers=" + layers + ": " + ticks);
            double prevY = 64.0;
            for (int t = 1; t <= ticks; t++) {
                double scanY = MultiblockBuildAnimator.computeScanY(64, layers, t, ticks);
                assertTrue(scanY >= prevY, "Scan plane Y must rise monotonically");
                assertTrue(scanY <= 64.0 + layers + 1e-6, "Scan plane Y must stay within bounds");
                prevY = scanY;
            }
            assertEquals(64.0 + layers, prevY, 1e-6, "Scan plane must hit exact top at final tick");
        }

        List<MultiblockBuildAnimator.PlacementStep> sampleSteps = List.of(
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(2, 66, 1), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 64, 0), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(1, 64, 2), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 65, 0), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(1, 66, 0), null, false)
        );
        List<MultiblockBuildAnimator.LayerSlice> grouped = MultiblockBuildAnimator.groupStepsByLayer(sampleSteps);
        assertEquals(3, grouped.size());
        assertEquals(64, grouped.get(0).y());
        assertEquals(2, grouped.get(0).steps().size());
        assertEquals(65, grouped.get(1).y());
        assertEquals(1, grouped.get(1).steps().size());
        assertEquals(66, grouped.get(2).y());
        assertEquals(2, grouped.get(2).steps().size());

        // 客户端动画状态生命周期校验
        var renderer = com.ae2toolkit.client.render.BuildAnimationRenderer.getInstance();
        ResourceLocation dim = ResourceLocation.fromNamespaceAndPath("minecraft", "overworld");
        BlockPos origin = new BlockPos(100, 64, 200);
        try {
            renderer.onPayload(new com.ae2toolkit.network.BuildAnimationPayload(dim, origin, 5, 4, 5, 20, 4, false));
            assertTrue(renderer.isAnimatingRegion(dim, origin));
            assertFalse(renderer.isAnimatingRegion(dim, new BlockPos(0, 64, 0)));
            renderer.onPayload(new com.ae2toolkit.network.BuildAnimationPayload(dim, origin, 5, 4, 5, 20, 4, true));
            assertFalse(renderer.isAnimatingRegion(dim, origin));
        } finally {
            renderer.clear();
        }
    }

    @Test
    void playerFacingRotationAlwaysOrientsFrontMasterBlockTowardPlayer() {
        // 蓝图自然正面朝 NORTH：无论玩家朝哪个方向看，旋转后正面都应朝向 playerFacing.getOpposite()
        for (net.minecraft.core.Direction playerDir : List.of(
                net.minecraft.core.Direction.NORTH,
                net.minecraft.core.Direction.SOUTH,
                net.minecraft.core.Direction.EAST,
                net.minecraft.core.Direction.WEST)) {
            Rotation rot = MultiblockBlueprint.rotationForFrontFacing(
                    net.minecraft.core.Direction.NORTH, playerDir.getOpposite());
            assertEquals(playerDir.getOpposite(), rot.rotate(net.minecraft.core.Direction.NORTH),
                    "Blueprint front must face toward player looking " + playerDir);
        }
        // 自然正面朝 EAST 的蓝图亦能正确转向面向玩家
        Rotation eastToSouth = MultiblockBlueprint.rotationForFrontFacing(
                net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.SOUTH);
        assertEquals(Rotation.CLOCKWISE_90, eastToSouth);

        // 四个朝向放置投影原点：始终居中落在玩家正前方且向远离玩家方向延伸，绝不跑到身后或偏到侧面
        BlockPos anchor = new BlockPos(10, 64, 20);
        // 玩家朝北 (-Z)：z ∈ [16..20]，x ∈ [8..12]（中心 x=10，正面 z=20 紧贴光标）
        assertEquals(new BlockPos(8, 64, 16),
                MultiblockBlueprint.computePlayerFacingOrigin(anchor, 5, 5, net.minecraft.core.Direction.NORTH));
        // 玩家朝南 (+Z)：z ∈ [20..24]，x ∈ [8..12]（中心 x=10，正面 z=20 紧贴光标）
        assertEquals(new BlockPos(8, 64, 20),
                MultiblockBlueprint.computePlayerFacingOrigin(anchor, 5, 5, net.minecraft.core.Direction.SOUTH));
        // 玩家朝东 (+X)：x ∈ [10..14]，z ∈ [18..22]（中心 z=20，正面 x=10 紧贴光标）
        assertEquals(new BlockPos(10, 64, 18),
                MultiblockBlueprint.computePlayerFacingOrigin(anchor, 5, 5, net.minecraft.core.Direction.EAST));
        // 玩家朝西 (-X)：x ∈ [6..10]，z ∈ [18..22]（中心 z=20，正面 x=10 紧贴光标）
        assertEquals(new BlockPos(6, 64, 18),
                MultiblockBlueprint.computePlayerFacingOrigin(anchor, 5, 5, net.minecraft.core.Direction.WEST));
    }

    @Test
    void buildAnimationCompatSelectsTiersAndCircuitBreaksCleanly() {
        BuildAnimationCompat.clearRuntimeStateForTesting();
        try {
            List<MultiblockBuildAnimator.PlacementStep> normalSteps = List.of(
                    new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 64, 0), null, false),
                    new MultiblockBuildAnimator.PlacementStep(new BlockPos(1, 64, 0), null, false),
                    new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 65, 0), null, false)
            );
            MultiblockBlueprint ncBp = new MultiblockBlueprint(
                    ResourceLocation.fromNamespaceAndPath("neuralcomputing", "compute_core_t3"),
                    "neuralcomputing", "神经算力网络", "算力核心 T3", null, List.of()
            );
            MultiblockBlueprint deBp = new MultiblockBlueprint(
                    ResourceLocation.fromNamespaceAndPath("draconicevolution", "energy_core"),
                    "draconicevolution", "龙之进化", "能量核心", null, List.of()
            );
            MultiblockBlueprint occBp = new MultiblockBlueprint(
                    ResourceLocation.fromNamespaceAndPath("occultism", "pentacle"),
                    "occultism", "神秘学", "五芒星", null, List.of()
            );

            // 常规安全模组 -> SUB_BLOCK_RISE；自定义 BER 模组 -> LAYER_SCAN；仪式模组 -> INSTANT_NO_ANIM
            assertEquals(BuildAnimationMode.SUB_BLOCK_RISE, BuildAnimationCompat.selectServerMode(ncBp, normalSteps));
            assertEquals(BuildAnimationMode.LAYER_SCAN, BuildAnimationCompat.selectServerMode(deBp, normalSteps));
            assertEquals(BuildAnimationMode.INSTANT_NO_ANIM, BuildAnimationCompat.selectServerMode(occBp, normalSteps));
            assertEquals(BuildAnimationMode.INSTANT_NO_ANIM,
                    BuildAnimationCompat.selectServerMode(ncBp, List.of(normalSteps.get(0))));

            // 运行期异常熔断：SUB_BLOCK_RISE -> LAYER_SCAN -> INSTANT_NO_ANIM
            assertEquals(BuildAnimationMode.LAYER_SCAN,
                    BuildAnimationCompat.recordServerFailure(ncBp.id(), ncBp.modId(), BuildAnimationMode.SUB_BLOCK_RISE));
            assertEquals(BuildAnimationMode.LAYER_SCAN, BuildAnimationCompat.selectServerMode(ncBp, normalSteps));
            assertEquals(BuildAnimationMode.INSTANT_NO_ANIM,
                    BuildAnimationCompat.recordServerFailure(ncBp.id(), ncBp.modId(), BuildAnimationMode.LAYER_SCAN));
            assertEquals(BuildAnimationMode.INSTANT_NO_ANIM, BuildAnimationCompat.selectServerMode(ncBp, normalSteps));

            // 客户端子方块黑名单熔断
            assertFalse(BuildAnimationCompat.isClientSubBlockBlacklisted("somemod", null));
            BuildAnimationCompat.recordClientSubBlockFailure("somemod",
                    ResourceLocation.fromNamespaceAndPath("somemod", "weird_block"));
            assertTrue(BuildAnimationCompat.isClientSubBlockBlacklisted("somemod", null));
        } finally {
            BuildAnimationCompat.clearRuntimeStateForTesting();
        }
    }

    @Test
    void subBlockHorizontalClipInterpolatesUvAndHeightExactly() {
        // 标准垂直侧面四边形 y∈[0,1]，底部 v=1.0，顶部 v=0.0
        var v0 = new com.ae2toolkit.client.render.BuildAnimationRenderer.ClipVertex(0F, 0F, 0F, 0F, 1F, 0xFFFFFFFF);
        var v1 = new com.ae2toolkit.client.render.BuildAnimationRenderer.ClipVertex(0F, 1F, 0F, 0F, 0F, 0xFFFFFFFF);
        var v2 = new com.ae2toolkit.client.render.BuildAnimationRenderer.ClipVertex(1F, 1F, 0F, 1F, 0F, 0xFFFFFFFF);
        var v3 = new com.ae2toolkit.client.render.BuildAnimationRenderer.ClipVertex(1F, 0F, 0F, 1F, 1F, 0xFFFFFFFF);
        var quad = new com.ae2toolkit.client.render.BuildAnimationRenderer.ClipVertex[]{v0, v1, v2, v3};

        // 在 h=0.4 处裁剪：保留 4 个顶点，顶部 y=0.4 且 v 精确插值为 0.6（零贴图拉伸）
        var clipped = com.ae2toolkit.client.render.BuildAnimationRenderer.clipPolygonMaxY(quad, 0.4F);
        assertEquals(4, clipped.length);
        float maxY = 0F;
        float minV = 1F;
        for (var cv : clipped) {
            maxY = Math.max(maxY, cv.y());
            minV = Math.min(minV, cv.v());
            assertTrue(cv.y() <= 0.4001F);
        }
        assertEquals(0.4F, maxY, 1e-4F);
        assertEquals(0.6F, minV, 1e-4F);

        // 在 h=1.0 时完全保留；在 h=-0.1 时全部裁掉
        assertEquals(4, com.ae2toolkit.client.render.BuildAnimationRenderer.clipPolygonMaxY(quad, 1.0F).length);
        assertEquals(0, com.ae2toolkit.client.render.BuildAnimationRenderer.clipPolygonMaxY(quad, -0.1F).length);
    }

    @Test
    void dismantleReverseAnimationDescendsTopToBottomAndRespectsCompatTiers() {
        // 1. 倒放扫描高度曲线：单调从 minY + sizeY 降至 minY
        for (int layers : new int[]{1, 3, 4, 5, 12}) {
            int ticks = MultiblockBuildAnimator.computeDurationTicksForLayers(layers, BuildAnimationMode.SUB_BLOCK_RISE);
            double prevY = 64.0 + layers;
            assertEquals(prevY, MultiblockBuildAnimator.computeScanY(64, layers, 0, ticks, true), 1e-6);
            for (int t = 1; t <= ticks; t++) {
                double scanY = MultiblockBuildAnimator.computeScanY(64, layers, t, ticks, true);
                assertTrue(scanY <= prevY + 1e-6, "Reverse scan Y must descend monotonically");
                assertTrue(scanY >= 64.0 - 1e-6, "Reverse scan Y must not drop below minY");
                prevY = scanY;
            }
            assertEquals(64.0, prevY, 1e-6, "Reverse scan must land on exact minY at final tick");
        }

        // 2. 自顶向下层编组严格按 Y 降序排列
        List<MultiblockBuildAnimator.PlacementStep> sampleSteps = List.of(
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 64, 0), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(1, 66, 0), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(0, 65, 0), null, false),
                new MultiblockBuildAnimator.PlacementStep(new BlockPos(2, 66, 1), null, false)
        );
        List<MultiblockBuildAnimator.LayerSlice> desc = MultiblockBuildAnimator.groupStepsByLayerDescending(sampleSteps);
        assertEquals(3, desc.size());
        assertEquals(66, desc.get(0).y());
        assertEquals(2, desc.get(0).steps().size());
        assertEquals(65, desc.get(1).y());
        assertEquals(64, desc.get(2).y());

        // 3. 拆除兼容三档探测与建造规则一致
        BuildAnimationCompat.clearRuntimeStateForTesting();
        try {
            assertEquals(BuildAnimationMode.SUB_BLOCK_RISE,
                    BuildAnimationCompat.selectServerModeForDismantle("neuralcomputing", sampleSteps));
            assertEquals(BuildAnimationMode.LAYER_SCAN,
                    BuildAnimationCompat.selectServerModeForDismantle("draconicevolution", sampleSteps));
            assertEquals(BuildAnimationMode.INSTANT_NO_ANIM,
                    BuildAnimationCompat.selectServerModeForDismantle("occultism", sampleSteps));
        } finally {
            BuildAnimationCompat.clearRuntimeStateForTesting();
        }
    }
}
