precision mediump float;

uniform sampler2D uTexBase;
uniform sampler2D uTexOverlay;
uniform float uAlpha;
uniform float uBlendMode;
uniform float uZoom;
uniform vec2 uOffset;
uniform float uHasOverlay;
varying vec2 vTexCoord;

vec3 blendColor(float mode, vec3 b, vec3 o) {
    if (mode < 0.5) {
        // 正常
        return o;
    } else if (mode < 1.5) {
        // 滤色：1 - (1-b)(1-o)，胶片双重曝光最常用
        return 1.0 - (1.0 - b) * (1.0 - o);
    } else if (mode < 2.5) {
        // 正片叠底
        return b * o;
    } else if (mode < 3.5) {
        // 柔光
        return mix(2.0 * b * o + b * b * (1.0 - 2.0 * o),
                   sqrt(b) * (2.0 * o - 1.0) + 2.0 * b * (1.0 - o),
                   step(0.5, o));
    } else if (mode < 5.5) {
        return max(b, o);
    } else if (mode < 6.5) {
        return min(b, o);
    } else if (mode < 8.5) {
        return mix(2.0 * b * o, 1.0 - 2.0 * (1.0 - b) * (1.0 - o), step(0.5, b));
    } else if (mode < 9.5) {
        return clamp(b + o * 0.5, 0.0, 1.0);
    } else {
        return (b + o) * 0.5;
    }
}

float lumaMask(vec3 c) {
    float L = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float t = clamp((L - 0.55) / 0.40, 0.0, 1.0);
    float s = t * t * (3.0 - 2.0 * t);
    return 1.0 - 0.65 * s;
}

void main() {
    vec3 base = texture2D(uTexBase, vTexCoord).rgb;

    if (uHasOverlay < 0.5) {
        gl_FragColor = vec4(base, 1.0);
        return;
    }

    // 叠加层的缩放 / 平移（uv 空间）
    vec2 ouv = (vTexCoord - 0.5 - uOffset) / uZoom + 0.5;
    if (ouv.x < 0.0 || ouv.x > 1.0 || ouv.y < 0.0 || ouv.y > 1.0) {
        gl_FragColor = vec4(base, 1.0);
        return;
    }

    vec3 over = texture2D(uTexOverlay, ouv).rgb;
    vec3 mixed = blendColor(uBlendMode, base, over);
    gl_FragColor = vec4(mix(base, mixed, uAlpha * lumaMask(base)), 1.0);
}
