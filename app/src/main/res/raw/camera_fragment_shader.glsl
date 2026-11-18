#extension GL_OES_EGL_image_external : require
precision highp float;

uniform samplerExternalOES uTexCamera;
uniform sampler2D uTexOverlay;
uniform float uHasOverlay;
uniform float uAlpha;
uniform float uBlendMode;
uniform vec2 uTexel;
uniform float uZoom;
uniform float uBlur;
uniform vec2 uOffset;

varying vec2 vCamUV;
varying vec2 vOverlayUV;

vec3 blendColor(float mode, vec3 b, vec3 o) {
    if (mode < 0.5) {
        return o;
    } else if (mode < 1.5) {
        return 1.0 - (1.0 - b) * (1.0 - o);
    } else if (mode < 2.5) {
        return b * o;
    } else if (mode < 3.5) {
        return mix(2.0 * b * o + b * b * (1.0 - 2.0 * o),
                   sqrt(b) * (2.0 * o - 1.0) + 2.0 * b * (1.0 - o),
                   step(0.5, o));
    } else if (mode < 4.5) {
        vec3 lo = 2.0 * b * o;
        vec3 hi = 1.0 - 2.0 * (1.0 - b) * (1.0 - o);
        return mix(lo, hi, step(0.5, b));
    } else if (mode < 5.5) {
        return max(b, o);                       // 变亮
    } else if (mode < 6.5) {
        return min(b, o);                       // 深色
    } else if (mode < 7.5) {
        vec3 denom = max(b, vec3(0.06));
        return clamp(1.0 - (1.0 - o) / denom, 0.0, 1.0);   // 颜色加深
    } else {
        // 强光：以底图为基准，底图过半个区提亮、过暗半区压暗
        vec3 lo = 2.0 * o * b;
        vec3 hi = 1.0 - 2.0 * (1.0 - o) * (1.0 - b);
        return mix(lo, hi, step(0.5, o));
    }
}

vec3 sharpen(vec2 uv) {
    vec3 c = texture2D(uTexCamera, uv).rgb;
    vec3 n = texture2D(uTexCamera, uv + vec2(0.0, uTexel.y)).rgb
           + texture2D(uTexCamera, uv - vec2(0.0, uTexel.y)).rgb
           + texture2D(uTexCamera, uv + vec2(uTexel.x, 0.0)).rgb
           + texture2D(uTexCamera, uv - vec2(uTexel.x, 0.0)).rgb;
    return clamp(c + 0.35 * (c - n * 0.25), 0.0, 1.0);
}

vec3 blurSample(vec2 uv) {
    if (uBlur <= 0.01) return sharpen(uv);
    vec2 d = uTexel * uBlur;
    vec3 acc = texture2D(uTexCamera, uv).rgb;
    acc += texture2D(uTexCamera, uv + vec2(d.x, 0.0)).rgb;
    acc += texture2D(uTexCamera, uv - vec2(d.x, 0.0)).rgb;
    acc += texture2D(uTexCamera, uv + vec2(0.0, d.y)).rgb;
    acc += texture2D(uTexCamera, uv - vec2(0.0, d.y)).rgb;
    acc += texture2D(uTexCamera, uv + d).rgb;
    acc += texture2D(uTexCamera, uv - d).rgb;
    acc += texture2D(uTexCamera, uv + vec2(d.x, -d.y)).rgb;
    acc += texture2D(uTexCamera, uv + vec2(-d.x, d.y)).rgb;
    return acc / 9.0;
}

void main() {
    vec3 cam = blurSample(vCamUV);
    vec3 color = cam;

    if (uHasOverlay > 0.5) {
        vec2 ouv = (vOverlayUV - 0.5 - uOffset) / uZoom + 0.5;
        if (ouv.x >= 0.0 && ouv.x <= 1.0 && ouv.y >= 0.0 && ouv.y <= 1.0) {
            vec3 over = texture2D(uTexOverlay, ouv).rgb;
            // 方向与成品一致：底=第一张(over)，叠加=实时画面(cam)
            vec3 blended = blendColor(uBlendMode, over, cam);
            // 强度混合放到线性光里做：gamma 空间直接 mix 会把画面抹成灰雾
            vec3 camLin = pow(max(cam, 0.0), vec3(2.2));
            vec3 blnLin = pow(max(blended, 0.0), vec3(2.2));
            color = pow(mix(camLin, blnLin, clamp(uAlpha, 0.0, 1.0)), vec3(1.0 / 2.2));
        }
    }

    gl_FragColor = vec4(color, 1.0);
}
