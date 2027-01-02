package com.ae2toolkit.network;

import com.ae2toolkit.Ae2Toolkit;
import com.ae2toolkit.module.builder.BuildAnimationCompat;
import com.ae2toolkit.module.builder.BuildAnimationMode;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * S2C：同步多方块平滑建造动画的 3D 全息激光扫描与（在兼容模式下）精细子方块自底向上浮现特效。
 */
public record BuildAnimationPayload(
        ResourceLocation dimension,
        BlockPos minPos,
        int sizeX,
        int sizeY,
        int sizeZ,
        int buildTicks,
        int formDelayTicks,
        boolean cancelled,
        boolean reverse,
        int animModeId,
        String blueprintModId,
        List<BlockState> statePalette,
        List<PackedCell> cells
) implements CustomPacketPayload {

    public static final int MAX_PALETTE_SIZE = 1024;
    public static final int MAX_CELL_COUNT = BuildAnimationCompat.MAX_SUB_BLOCK_TOTAL;

    public record PackedCell(int dx, int dy, int dz, int paletteIdx) {
    }

    /**
     * 轻量构造方法：用于 {@link BuildAnimationMode#LAYER_SCAN} 或取消通知（零额外方块负载）。
     */
    public BuildAnimationPayload(
            ResourceLocation dimension,
            BlockPos minPos,
            int sizeX,
            int sizeY,
            int sizeZ,
            int buildTicks,
            int formDelayTicks,
            boolean cancelled
    ) {
        this(
                dimension, minPos, sizeX, sizeY, sizeZ, buildTicks, formDelayTicks, cancelled, false,
                BuildAnimationMode.LAYER_SCAN.id(), "", List.of(), List.of()
        );
    }

    public BuildAnimationMode animMode() {
        return BuildAnimationMode.fromId(this.animModeId);
    }

    public static final Type<BuildAnimationPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(Ae2Toolkit.MOD_ID, "build_animation")
    );

    public static final StreamCodec<RegistryFriendlyByteBuf, BuildAnimationPayload> STREAM_CODEC =
            new StreamCodec<>() {
                @Override
                public BuildAnimationPayload decode(RegistryFriendlyByteBuf buf) {
                    ResourceLocation dim = buf.readResourceLocation();
                    BlockPos min = buf.readBlockPos();
                    int sx = Math.max(1, buf.readVarInt());
                    int sy = Math.max(1, buf.readVarInt());
                    int sz = Math.max(1, buf.readVarInt());
                    int buildTicks = Math.max(1, buf.readVarInt());
                    int formDelayTicks = Math.max(0, buf.readVarInt());
                    boolean cancelled = buf.readBoolean();
                    boolean reverse = buf.readBoolean();
                    int animModeId = buf.readVarInt();
                    String modId = buf.readUtf(64);

                    int palSize = Math.max(0, Math.min(MAX_PALETTE_SIZE, buf.readVarInt()));
                    List<BlockState> palette = new ArrayList<>(palSize);
                    for (int i = 0; i < palSize; i++) {
                        BlockState st = Block.stateById(buf.readVarInt());
                        palette.add(st != null ? st : Blocks.AIR.defaultBlockState());
                    }

                    int cellCount = Math.max(0, Math.min(MAX_CELL_COUNT, buf.readVarInt()));
                    List<PackedCell> cells = new ArrayList<>(cellCount);
                    for (int i = 0; i < cellCount; i++) {
                        int dx = buf.readVarInt();
                        int dy = buf.readVarInt();
                        int dz = buf.readVarInt();
                        int pidx = buf.readVarInt();
                        if (pidx >= 0 && pidx < palSize) {
                            cells.add(new PackedCell(dx, dy, dz, pidx));
                        }
                    }

                    return new BuildAnimationPayload(
                            dim, min, sx, sy, sz, buildTicks, formDelayTicks, cancelled, reverse,
                            animModeId, modId, List.copyOf(palette), List.copyOf(cells)
                    );
                }

                @Override
                public void encode(RegistryFriendlyByteBuf buf, BuildAnimationPayload v) {
                    buf.writeResourceLocation(v.dimension);
                    buf.writeBlockPos(v.minPos);
                    buf.writeVarInt(Math.max(1, v.sizeX));
                    buf.writeVarInt(Math.max(1, v.sizeY));
                    buf.writeVarInt(Math.max(1, v.sizeZ));
                    buf.writeVarInt(Math.max(1, v.buildTicks));
                    buf.writeVarInt(Math.max(0, v.formDelayTicks));
                    buf.writeBoolean(v.cancelled);
                    buf.writeBoolean(v.reverse);
                    buf.writeVarInt(v.animModeId);
                    buf.writeUtf(v.blueprintModId != null ? v.blueprintModId : "", 64);

                    boolean sendBlocks = !v.cancelled
                            && v.animModeId == BuildAnimationMode.SUB_BLOCK_RISE.id()
                            && v.statePalette != null && !v.statePalette.isEmpty()
                            && v.cells != null && !v.cells.isEmpty();

                    if (!sendBlocks) {
                        buf.writeVarInt(0);
                        buf.writeVarInt(0);
                        return;
                    }

                    int palSize = Math.min(MAX_PALETTE_SIZE, v.statePalette.size());
                    buf.writeVarInt(palSize);
                    for (int i = 0; i < palSize; i++) {
                        BlockState st = v.statePalette.get(i);
                        buf.writeVarInt(Block.getId(st != null ? st : Blocks.AIR.defaultBlockState()));
                    }

                    int cellCount = Math.min(MAX_CELL_COUNT, v.cells.size());
                    buf.writeVarInt(cellCount);
                    for (int i = 0; i < cellCount; i++) {
                        PackedCell c = v.cells.get(i);
                        buf.writeVarInt(Math.max(0, c.dx()));
                        buf.writeVarInt(Math.max(0, c.dy()));
                        buf.writeVarInt(Math.max(0, c.dz()));
                        buf.writeVarInt(Math.max(0, Math.min(palSize - 1, c.paletteIdx())));
                    }
                }
            };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
