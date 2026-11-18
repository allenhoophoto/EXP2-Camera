attribute vec4 aPosition;
attribute vec2 aTexCoord;

uniform vec2 uQuadScale;
uniform mat4 uTexMatrix;
uniform float uRotation;
uniform float uMirror;
uniform float uFlipV;

varying vec2 vCamUV;
varying vec2 vOverlayUV;

vec2 rotateUv(vec2 uv, float rad) {
    vec2 c = uv - 0.5;
    float s = sin(rad);
    float co = cos(rad);
    return vec2(c.x * co - c.y * s, c.x * s + c.y * co) + 0.5;
}

void main() {
    // 相机/底图纹理在 GL 中是上下颠倒的，这里统一翻转一次
    gl_Position = vec4(aPosition.x * uQuadScale.x, -aPosition.y * uQuadScale.y, 0.0, 1.0);

    vec2 uv = rotateUv(aTexCoord, uRotation);
    vec4 camUv = uTexMatrix * vec4(uv, 0.0, 1.0);
    vCamUV = camUv.xy;
    if (uMirror > 0.5) {
        vCamUV.x = 1.0 - vCamUV.x;
    }
    // 前置摄像头需要再竖直翻转一次，取景方向才与成片一致
    if (uFlipV > 0.5) {
        vCamUV.y = 1.0 - vCamUV.y;
    }
    // 底图是普通 2D 纹理，上传后行序与 GL 的 v 方向相反，这里翻转一次与相应对齐
    vOverlayUV = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
}
