package com.ae2toolkit.module.builder;

/**
 * 多方块构筑动画三档兼容模式（按视觉精细度由高到低自动探测并按需安全降级）：
 * <ol>
 *   <li>{@link #SUB_BLOCK_RISE}：精细子方块自底向上平滑浮现（每层内部随激光扫描面从底至顶逐像素生长，达顶无缝移交真实方块）；</li>
 *   <li>{@link #LAYER_SCAN}：逐层水平激光扫描动画（跳过客户端模型采集，整层方块随扫描面同步具现，兼容复杂动态 BER 模组）；</li>
 *   <li>{@link #INSTANT_NO_ANIM}：无动画、单 tick 同步原子放置（兼容对分批放置敏感的特殊多方块/仪式或运行期异常回退）。</li>
 * </ol>
 */
public enum BuildAnimationMode {
    SUB_BLOCK_RISE(0),
    LAYER_SCAN(1),
    INSTANT_NO_ANIM(2);

    private final int id;

    BuildAnimationMode(int id) {
        this.id = id;
    }

    public int id() {
        return this.id;
    }

    public static BuildAnimationMode fromId(int id) {
        return switch (id) {
            case 0 -> SUB_BLOCK_RISE;
            case 1 -> LAYER_SCAN;
            default -> INSTANT_NO_ANIM;
        };
    }

    /**
     * 向下一级安全降级：SUB_BLOCK_RISE -> LAYER_SCAN -> INSTANT_NO_ANIM。
     */
    public BuildAnimationMode downgrade() {
        return switch (this) {
            case SUB_BLOCK_RISE -> LAYER_SCAN;
            case LAYER_SCAN, INSTANT_NO_ANIM -> INSTANT_NO_ANIM;
        };
    }
}
