package com.ae2toolkit.network;

import com.ae2toolkit.Ae2Toolkit;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * S2C：同步多方块平滑建造动画的 3D 全息激光扫描与进度特效（完全独立于目标模组自身成型动画）。
 */
public record BuildAnimationPayload(
        ResourceLocation dimension,
        BlockPos minPos,
        int sizeX,
        int sizeY,
        int sizeZ,
        int buildTicks,
        int formDelayTicks,
        boolean cancelled
) implements CustomPacketPayload {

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
                    return new BuildAnimationPayload(dim, min, sx, sy, sz, buildTicks, formDelayTicks, cancelled);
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
                }
            };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
