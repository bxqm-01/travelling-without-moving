#version 150

in vec3 Position;
in vec4 Color;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform float DepthA;
uniform float DepthB;
uniform vec2 TmxMistOrigin;
uniform float TmxMistSpan;

out vec4 vertexColor;
out float vertexDistance;
out vec2 mistUv;
out float worldY;

void main() {
    vec4 viewPos = ModelViewMat * vec4(Position, 1.0);
    gl_Position = ProjMat * viewPos;
    // Depth-only remap: vanilla far is short (render distance * 16). Keep x/y and
    // the bob inside ProjMat untouched, only stretch clip-space z.
    gl_Position.z = DepthA * gl_Position.z + DepthB * gl_Position.w;
    vertexColor = Color;
    vertexDistance = length(viewPos.xyz);
    mistUv = (Position.xz - TmxMistOrigin) / max(TmxMistSpan, 1.0);
    worldY = Position.y;
}
