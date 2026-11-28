package com.lodview.data;

import java.util.Objects;

import com.lodview.core.ColumnView;

/**
 * 兜底链：按顺序取第一个 {@link ColumnView#present()} 的结果，全都没有则返回 {@link ColumnView#NONE}。
 *
 * <p>旧的 {@code client.LodSources} 把“region → GEN/GEN2”写死在 client 包里；
 * P3 起同一条链改用本类表达，顺序由调用方给，数据层不再知道具体来源。
 * 顺序有意义：越靠前越准（LIVE/REGION 优先于 GEN）。
 */
public final class ChainSupplier implements ColumnSupplier {

    private final ColumnSupplier[] chain;

    /** 按优先级从高到低给数据源；空链合法（永远 NONE），null 元素非法。 */
    public ChainSupplier(ColumnSupplier... chain) {
        Objects.requireNonNull(chain, "chain");
        this.chain = new ColumnSupplier[chain.length];
        for (int i = 0; i < chain.length; i++) {
            this.chain[i] = Objects.requireNonNull(chain[i], "chain[" + i + "]");
        }
    }

    @Override
    public ColumnView column(int wx, int wz) {
        for (ColumnSupplier source : chain) {
            final ColumnView view = source.column(wx, wz);
            if (view != null && view.present()) {
                return view;
            }
        }
        return ColumnView.NONE;
    }

    /** 链长度（测试/统计用）。 */
    public int size() {
        return chain.length;
    }
}
