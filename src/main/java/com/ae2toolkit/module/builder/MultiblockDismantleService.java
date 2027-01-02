package com.ae2toolkit.module.builder;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;
import appeng.api.storage.MEStorage;
import com.ae2toolkit.item.ModDataComponents;
import com.ae2toolkit.item.MultiblockBuilderItem;
import com.ae2toolkit.network.DismantleActionPayload;
import com.ae2toolkit.network.Ae2ToolkitNetwork;
import com.ae2toolkit.network.OpenDismantleScreenPayload;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

/**
 * 多方块一键拆除服务端核心服务：
 * - 支持右键控制器或无控制器多方块打开拆除确认页面，以及在构筑器放置页面直接触发拆除；
 * - 支持一键切换回收目标（AE 网络 / 玩家背包），拆除前自动安全提取容器/样板内物品，绝不吞任何道具！
 */
public final class MultiblockDismantleService {
    private static final double MAX_DISMANTLE_DISTANCE = 128.0;

    private MultiblockDismantleService() {
    }

    public static void registerNetworkHandler() {
        Ae2ToolkitNetwork.setServerDismantleActionHandler(MultiblockDismantleService::handleAction);
    }

    public static boolean isRecycleToAe(ItemStack builderTool) {
        if (builderTool == null || builderTool.isEmpty()) {
            return true;
        }
        Boolean pref = builderTool.get(ModDataComponents.DISMANTLE_TO_AE.get());
        return pref == null || pref;
    }

    public static void setRecycleToAe(ItemStack builderTool, boolean toAe) {
        if (builderTool != null && !builderTool.isEmpty()) {
            builderTool.set(ModDataComponents.DISMANTLE_TO_AE.get(), toAe);
        }
    }

    /**
     * 尝试识别指定坐标处的多方块并向玩家推送「一键拆除确认页面」；若该处不是多方块返回 false。
     */
    public static boolean tryOpenDismantleAtPos(ServerPlayer player, ServerLevel level, ItemStack builderTool, BlockPos pos) {
        MultiblockDismantleScanner.ScanResult scan = MultiblockDismantleScanner.scanAtClickedBlock(level, pos);
        if (scan == null || scan.positions().isEmpty()) {
            return false;
        }
        sendOpenDismantleScreen(player, builderTool, scan);
        return true;
    }

    private static void handleAction(ServerPlayer player, DismantleActionPayload payload) {
        ItemStack tool = findHeldBuilder(player);
        if (tool.isEmpty()) {
            return;
        }
        ServerLevel level = player.serverLevel();
        switch (payload.action()) {
            case SET_RECYCLE_TO_AE -> setRecycleToAe(tool, payload.recycleToAe());
            case SCAN_AT_POS -> {
                if (!tryOpenDismantleAtPos(player, level, tool, payload.anchorPos())) {
                    player.displayClientMessage(
                            Component.translatable("ae2toolkit.dismantle.msg.none_found").withStyle(ChatFormatting.YELLOW),
                            true
                    );
                }
            }
            case SCAN_PROJECTION -> {
                MultiblockBlueprint bp = MultiblockCatalog.resolve(
                        payload.blueprintId(), payload.configParams(), payload.blockOverrides(),
                        level, level.getServer().getResourceManager()
                );
                MultiblockDismantleScanner.ScanResult scan = bp != null
                        ? MultiblockDismantleScanner.scanBlueprintFootprint(level, bp, payload.anchorPos(), payload.rotation())
                        : null;
                if (scan == null) {
                    // 若投影锚点处无匹配蓝图，回退尝试扫描锚点/脚下或目标处已建多方块
                    scan = MultiblockDismantleScanner.scanAtClickedBlock(level, payload.anchorPos());
                }
                if (scan == null || scan.positions().isEmpty()) {
                    player.displayClientMessage(
                            Component.translatable("ae2toolkit.dismantle.msg.none_found").withStyle(ChatFormatting.YELLOW),
                            true
                    );
                    return;
                }
                sendOpenDismantleScreen(player, tool, scan);
            }
            case EXECUTE_DISMANTLE -> {
                setRecycleToAe(tool, payload.recycleToAe());
                executeDismantle(player, level, tool, payload.targetPositions(), payload.recycleToAe());
            }
        }
    }

    private static void sendOpenDismantleScreen(
            ServerPlayer player,
            ItemStack tool,
            MultiblockDismantleScanner.ScanResult scan
    ) {
        MultiblockBuilderService.EffectiveAeLink eff = MultiblockBuilderService.resolveEffectiveAeLink(player, tool);
        boolean linked = eff.pos() != null;
        boolean online = eff.grid() != null && !eff.grid().isEmpty();
        boolean prefToAe = isRecycleToAe(tool);

        PacketDistributor.sendToPlayer(player, new OpenDismantleScreenPayload(
                scan.structureName(),
                scan.modName(),
                scan.dimensionsText(),
                scan.anchorPos(),
                scan.positions(),
                scan.itemCounts(),
                linked,
                online,
                prefToAe
        ));
    }

    private static void executeDismantle(
            ServerPlayer player,
            ServerLevel level,
            ItemStack tool,
            List<BlockPos> rawPositions,
            boolean recycleToAe
    ) {
        if (!player.mayBuild() || player.isSpectator() || rawPositions == null || rawPositions.isEmpty()) {
            return;
        }
        List<BlockPos> immutableTargets = List.copyOf(rawPositions);
        for (com.ae2toolkit.api.Ae2ToolkitApi.DismantleHook hook : com.ae2toolkit.api.Ae2ToolkitApi.getDismantleHooks()) {
            try {
                var check = hook.allowDismantle(level, player, tool, immutableTargets);
                if (check != null && !check.allowed()) {
                    Component msg = check.denyMessage() != null
                            ? check.denyMessage()
                            : Component.translatable("ae2toolkit.dismantle.msg.denied_by_hook");
                    player.displayClientMessage(msg.copy().withStyle(ChatFormatting.RED), false);
                    return;
                }
            } catch (Throwable ignored) {
                // ignore broken third-party dismantle hook
            }
        }
        if (MultiblockBuildAnimator.getInstance().isRegionBusy(level, immutableTargets)) {
            player.displayClientMessage(
                    Component.translatable("ae2toolkit.dismantle.msg.dismantle_in_progress").withStyle(ChatFormatting.YELLOW),
                    true
            );
            return;
        }

        // 交由动画调度器按三档兼容探测自顶向下倒放拆解（不兼容模组自动降级为逐层扫描或同步瞬拆）
        MultiblockBuildAnimator.getInstance().startDismantle(
                level, player, tool, immutableTargets, recycleToAe
        );
    }

    /**
     * 将拆解回收的全部物品按目标策略存入 AE 网络或玩家背包（满或离线时自动安全回退，绝不吞物），
     * 并发送完成提示、播放音效与触发开放 API DismantleHook。
     */
    public static void finishDismantleDelivery(
            ServerLevel level,
            @Nullable ServerPlayer player,
            ItemStack tool,
            BlockPos fallbackDropPos,
            boolean recycleToAe,
            @Nullable MEStorage aeStorage,
            IActionSource source,
            List<ItemStack> recovered,
            List<BlockPos> removedPositions,
            boolean playEffects
    ) {
        int removedCount = removedPositions.size();
        if (removedCount == 0) {
            if (player != null) {
                player.displayClientMessage(
                        Component.translatable("ae2toolkit.dismantle.msg.nothing_removed").withStyle(ChatFormatting.YELLOW),
                        true
                );
            }
            return;
        }

        long toAeCount = 0L;
        long toInvCount = 0L;
        long droppedCount = 0L;
        for (ItemStack stack : recovered) {
            if (stack.isEmpty()) continue;
            ItemStack remaining = stack.copy();

            if (recycleToAe && aeStorage != null) {
                AEItemKey key = AEItemKey.of(remaining);
                if (key != null) {
                    long inserted = aeStorage.insert(key, remaining.getCount(), Actionable.MODULATE, source);
                    if (inserted > 0) {
                        toAeCount += inserted;
                        remaining.shrink((int) inserted);
                    }
                }
            }
            if (!remaining.isEmpty()) {
                if (player != null) {
                    int before = remaining.getCount();
                    if (player.getInventory().add(remaining)) {
                        toInvCount += before;
                    } else {
                        int moved = before - remaining.getCount();
                        toInvCount += Math.max(0, moved);
                        if (!remaining.isEmpty()) {
                            droppedCount += remaining.getCount();
                            player.drop(remaining, false);
                        }
                    }
                } else {
                    droppedCount += remaining.getCount();
                    net.minecraft.world.Containers.dropItemStack(
                            level,
                            fallbackDropPos.getX() + 0.5,
                            fallbackDropPos.getY() + 0.5,
                            fallbackDropPos.getZ() + 0.5,
                            remaining
                    );
                }
            }
        }

        if (playEffects) {
            BlockPos soundPos = player != null ? player.blockPosition() : fallbackDropPos;
            level.playSound(null, soundPos, SoundEvents.BEACON_DEACTIVATE, SoundSource.BLOCKS, 0.85F, 1.1F);
        }

        if (player != null) {
            String destLabel;
            if (toAeCount > 0 && toInvCount == 0 && droppedCount == 0) {
                destLabel = "AE 网络 (" + toAeCount + ")";
            } else if (toAeCount > 0) {
                destLabel = "AE 网络 (" + toAeCount + ") + 背包 (" + toInvCount + ")";
            } else if (droppedCount > 0) {
                destLabel = "背包 (" + toInvCount + ") + 地面 (" + droppedCount + ")";
            } else {
                destLabel = "玩家背包 (" + toInvCount + ")";
            }
            player.displayClientMessage(
                    Component.translatable("ae2toolkit.dismantle.msg.success", removedCount, destLabel)
                            .withStyle(ChatFormatting.WHITE),
                    true
            );

            List<BlockPos> removedReadOnly = List.copyOf(removedPositions);
            for (com.ae2toolkit.api.Ae2ToolkitApi.DismantleHook hook : com.ae2toolkit.api.Ae2ToolkitApi.getDismantleHooks()) {
                try {
                    hook.onDismantled(level, player, tool, removedReadOnly, recycleToAe);
                } catch (Throwable ignored) {
                    // ignore broken third-party dismantle hook
                }
            }
        }
    }

    public static void extractBlockEntityContents(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            List<ItemStack> out
    ) {
        if (be instanceof Container container) {
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack s = container.removeItemNoUpdate(i);
                if (!s.isEmpty()) {
                    out.add(s.copy());
                }
            }
            return;
        }
        try {
            IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
            if (handler != null) {
                for (int i = 0; i < handler.getSlots(); i++) {
                    ItemStack s = handler.extractItem(i, Integer.MAX_VALUE, false);
                    if (!s.isEmpty()) {
                        out.add(s.copy());
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore custom capability errors
        }
    }

    private static ItemStack findHeldBuilder(ServerPlayer player) {
        if (player.getMainHandItem().getItem() instanceof MultiblockBuilderItem) {
            return player.getMainHandItem();
        }
        if (player.getOffhandItem().getItem() instanceof MultiblockBuilderItem) {
            return player.getOffhandItem();
        }
        return ItemStack.EMPTY;
    }
}
