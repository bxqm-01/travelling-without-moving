#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV1;
in ivec2 UV2;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;

out vec4 vertexColor;
out vec2 tileCoord;
out vec2 spriteOrigin;
out vec2 lightCoord;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color;
    tileCoord = UV0;
    spriteOrigin = vec2(UV1) / 32767.0;
    lightCoord = (vec2(UV2) / 16.0 + 0.5) / 16.0;
}
