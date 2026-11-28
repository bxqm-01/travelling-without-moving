#version 150

uniform sampler2D Sampler0; // LOD 颜色
uniform sampler2D Sampler1; // LOD 深度（wide projection）
uniform sampler2D Sampler2; // 原版深度（main framebuffer 拷贝）
uniform float LodNear;
uniform float LodFar;
uniform float VanNear;
uniform float VanFar;

in vec2 texCoord;
out vec4 fragColor;

// 标准 OpenGL 透视深度（0=near, 1=far）还原成视空间距离
float linearDepth(float d, float n, float f) {
    float z = d * 2.0 - 1.0;
    return (2.0 * n * f) / (f + n - z * (f - n));
}

void main() {
    vec4 color = texture(Sampler0, texCoord);
    if (color.a < 0.01) {
        discard;
    }
    float lodZ = texture(Sampler1, texCoord).r;
    float vanZ = texture(Sampler2, texCoord).r;
    float lodDist = linearDepth(lodZ, LodNear, LodFar);
    // 天空没有写深度（=1.0），当作无限远，LOD 可以画
    float vanDist = (vanZ >= 0.9999995) ? 1.0e9 : linearDepth(vanZ, VanNear, VanFar);
    // LOD 在真地形后面（或同距）就让位；只有真地形不存在/更远时才显示 LOD
    if (lodDist > vanDist - 0.5) {
        discard;
    }
    fragColor = vec4(color.rgb, 1.0);
}
