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
    // V1 水汽：未加载区域（mist=1）叠加按高度变化、近乎无色的雾团。
    float mistHaze = 0.0;
    if (TmxMistOn > 0.5) {
        vec2 mUv = clamp(mistUv, 0.0, 1.0);
        float vapor = texture(Sampler3, mUv).r;
        float heightFactor = clamp(1.15 - (worldY - 50.0) / 180.0, 0.12, 1.0);
        // 边缘融入：vapor 用 1.5 次幂加重边缘权重，再按高度让低处/远处更浓，快速遮住生硬边。
        float edge = pow(max(vapor, 0.0), 1.5);
        mistHaze = 1.0 - exp(-d / 2000.0 * edge * heightFactor * 2.2);
        // 偏里面一点的轻高度雾：低处/远处才有，避免整片发白。
        float low = clamp((140.0 - worldY) / 110.0, 0.0, 1.0);
        float innerHaze = 1.0 - exp(-max(d - 128.0, 0.0) / 7000.0 * low * 0.4);
        haze = 1.0 - (1.0 - haze) * (1.0 - clamp(innerHaze, 0.0, 1.0));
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
