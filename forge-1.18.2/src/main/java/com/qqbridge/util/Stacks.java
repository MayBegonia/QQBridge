package com.qqbridge.util;

import net.minecraft.world.item.ItemStack;

/**
 * ItemStack 小工具。
 * <p>
 * 1.18.2 没有 {@code copyWithCount}（1.19 才有），这里给个等价实现，
 * 让两份代码（1.18.2 / 1.20.1）写法保持一致。
 */
public final class Stacks {

    private Stacks() {
    }

    /** 复制一份并把数量设成 count。 */
    public static ItemStack counted(ItemStack stack, int count) {
        ItemStack copy = stack.copy();
        copy.setCount(Math.max(0, count));
        return copy;
    }
}
