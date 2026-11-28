package com.lodview.core;

/** 数据层变更通知；在数据层线程调用，监听方必须立即返回、不得做重活。 */
@FunctionalInterface
public interface TileListener {
    void onTileChanged(int tx, int tz, int version);
}
