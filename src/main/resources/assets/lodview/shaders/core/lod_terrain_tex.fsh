#version 150

uniform sampler2D Sampler0;
uniform sampler2D Sampler2;
uniform vec4 ColorModulator;
uniform float SpriteSize;

in vec4 vertexColor;
in vec2 tileCoord;
in vec2 spriteOrigin;
in vec2 lightCoord;

out vec4 fragColor;

void main() {
    // spriteOrigin.x < -0.5: this face has no sprite, use vertex color (map color fallback)
    if (spriteOrigin.x < -0.5) {
        vec4 light0 = texture(Sampler2, lightCoord);
        fragColor = vec4(vertexColor.rgb * light0.rgb * ColorModulator.rgb, 1.0);
        return;
    }
    vec4 tex = textureLod(Sampler0, tileCoord, 0.0);
    vec4 light = texture(Sampler2, lightCoord);
    vec3 tint = vertexColor.rgb;
    vec3 base = tint * 0.28;
    vec3 rgb = mix(base, tex.rgb * tint, tex.a);
    fragColor = vec4(rgb * light.rgb * ColorModulator.rgb, 1.0);
}
