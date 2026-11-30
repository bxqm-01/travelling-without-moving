package com.lodview.core;

/**
 * 执行层：只做 GL（上传 / 绘制 / 释放），不取数、不建 mesh。
 */
public interface RenderBackend {

    void upload(int tx, int tz, Mesh mesh);

    void draw(FrustumInfo frustum, float partialTick);

    void dispose(int tx, int tz);
}
