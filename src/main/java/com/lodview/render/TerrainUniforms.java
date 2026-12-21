package com.lodview.render;

import com.lodview.core.FogCurve;
import com.lodview.core.MistField;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;

/**
 * 地形 shader 的 uniform 绑定（与顶点存储、剔除、绘制分派分离）。
 *
 * <p>职责：按 ShaderInstance 身份缓存 Uniform 对象，每帧写入深度重映射、雾与水汽参数；
 * 不管理 GL state / VBO / 绘制调用。{@code setDefaultUniforms} 与 {@code apply}
 * 仍由调用方按固定顺序执行（Sampler0..11 的默认绑定依赖它）。
 */
final class TerrainUniforms {

    private ShaderInstance shader;
    private Uniform depthAUniform;
    private Uniform depthBUniform;
    private Uniform fogColorUniform;
    private Uniform fogHUniform;
    private Uniform fogFarUniform;
    private Uniform mistOnUniform;
    private Uniform mistOriginUniform;
    private Uniform mistSpanUniform;

    void apply(ShaderInstance current, Minecraft mc, Matrix4f view, Matrix4f proj,
               float depthA, float depthB, float fogFar, boolean mistOn, MistField mist) {
        current.setDefaultUniforms(com.mojang.blaze3d.vertex.VertexFormat.Mode.TRIANGLES,
                view, proj, mc.getWindow());
        if (shader != current) {
            shader = current;
            depthAUniform = current.getUniform("DepthA");
            depthBUniform = current.getUniform("DepthB");
            fogColorUniform = current.getUniform("TmxFogColor");
            fogHUniform = current.getUniform("TmxFogH");
            fogFarUniform = current.getUniform("TmxFogFar");
            mistOnUniform = current.getUniform("TmxMistOn");
            mistOriginUniform = current.getUniform("TmxMistOrigin");
            mistSpanUniform = current.getUniform("TmxMistSpan");
        }
        if (depthAUniform != null) {
            depthAUniform.set(depthA);
        }
        if (depthBUniform != null) {
            depthBUniform.set(depthB);
        }
        // 雾色取原版当前帧的 shader fog color（昼夜/天气/群系自动同步）。
        if (fogColorUniform != null) {
            final float[] fc = RenderSystem.getShaderFogColor();
            fogColorUniform.set(fc[0], fc[1], fc[2], 1.0f);
        }
        if (fogHUniform != null) {
            fogHUniform.set(fogFar > 1.0f ? FogCurve.H : 1.0e30f);
        }
        if (fogFarUniform != null) {
            fogFarUniform.set(fogFar > 1.0f ? fogFar : 0.0f);
        }
        if (mistOnUniform != null) {
            mistOnUniform.set(mistOn ? 1.0f : 0.0f);
        }
        if (mistOn && mistOriginUniform != null) {
            mistOriginUniform.set((float) mist.originCellX() * MistField.CELL,
                    (float) mist.originCellZ() * MistField.CELL);
        }
        if (mistOn && mistSpanUniform != null) {
            mistSpanUniform.set((float) mist.spanCells() * MistField.CELL);
        }
    }
}
