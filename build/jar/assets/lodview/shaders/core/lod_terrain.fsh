#version 150

uniform vec4 ColorModulator;
uniform sampler2D Sampler2;

in vec4 vertexColor;
in float vertexDistance;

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

    fragColor = vec4(vertexColor.rgb * light.rgb * ColorModulator.rgb, 1.0);
}
