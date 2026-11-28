package com.lodview.core;

/**
 * 执行层：只做 GL（上传 / 绘制 / 释放），不取数、不建 mesh。
 */
public interface RenderBackend {

    void upload(int tx, int tz, Mesh mesh);

    void draw(FrustumInfo frustum, float partialTick);

    void dispose(int tx, int tz);

    /** 数据层版本已变，通知执行层丢弃旧 mesh（若已绘制）。 */
    void invalidate(int tx, int tz, int version);
}
