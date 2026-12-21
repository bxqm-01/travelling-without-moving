#version 150

uniform vec4 ColorModulator;
uniform sampler2D Sampler2;
uniform sampler2D Sampler3;
uniform vec4 TmxFogColor;
uniform float TmxFogH;
uniform float TmxFogFar;
uniform float TmxMistOn;

in vec4 vertexColor;
in float vertexDistance;
in vec2 mistUv;
in float worldY;

out vec4 fragColor;

void main() {
    // alpha = (blockLight << 4) | skyLight
    // 注意：packed 是 GLSL 保留字（layout 限定符），变量名不能用
    float lightPacked = floor(vertexColor.a * 255.0 + 0.5);
    float blockLight = floor(lightPacked / 16.0);
    float skyLight = lightPacked - blockLight * 16.0;

    // 直接采原版 lightmap（16×16），昼夜、雨雷、失明、玩家亮度设置都与近处方块一致
    vec2 uv = (vec2(blockLight, skyLight) + 0.5) / 16.0;
    vec4 light = texture(Sampler2, uv);

    vec3 col = vertexColor.rgb * light.rgb * ColorModulator.rgb;

    // Stage C: atmospheric extinction + edge fog (same curve as core/FogCurve.java).
    float d = max(vertexDistance, 0.0);
    float haze = 1.0 - exp(-pow(d / max(TmxFogH, 1.0), 1.25));
    // V1 水汽：只有边缘附近（vapor>0）的地形才有雾，先判 0 省掉绝大部分像素的 pow/exp。
    float mistHaze = 0.0;
    if (TmxMistOn > 0.5) {
        float vapor = texture(Sampler3, clamp(mistUv, 0.0, 1.0)).r;
        if (vapor > 0.002) {
            float heightFactor = clamp(1.15 - (worldY - 50.0) / 180.0, 0.12, 1.0);
            // 边缘融入：vapor * sqrt(vapor) = vapor^1.5，加重边缘权重，低处/远处更浓。
            float edge = vapor * sqrt(vapor);
            mistHaze = 1.0 - exp(-d / 2000.0 * edge * heightFactor * 2.2);
        }
    }
    haze = 1.0 - (1.0 - haze) * (1.0 - clamp(mistHaze, 0.0, 1.0));
    if (TmxFogFar > 1.0) {
        float start = TmxFogFar * 0.88;
        float t = clamp((d - start) / max(TmxFogFar - start, 1.0), 0.0, 1.0);
        float edge = 1.0 - (t * t * (3.0 - 2.0 * t));
        haze = 1.0 - (1.0 - haze) * edge;
    }
    col = mix(col, TmxFogColor.rgb, clamp(haze, 0.0, 1.0));

    fragColor = vec4(col, 1.0);
}
