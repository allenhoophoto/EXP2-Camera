#extension GL_OES_EGL_image_external : require
precision mediump float;

uniform samplerExternalOES uTexCamera;
uniform sampler2D uTexOverlay;
uniform float uHasOverlay;
uniform float uAlpha;
uniform float uBlendMode;
uniform vec2 uTexel;
uniform float uZoom;
uniform float uPreviewZoom;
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
        vec3 denom = max(b, vec3(0.004));
        return clamp(1.0 - (1.0 - o) / denom, 0.0, 1.0);   // 颜色加深
    } else if (mode < 8.5) {
        // 强光：以底图为基准，底图过半个区提亮、过暗半区压暗
        vec3 lo = 2.0 * o * b;
        vec3 hi = 1.0 - 2.0 * (1.0 - o) * (1.0 - b);
        return mix(lo, hi, step(0.5, o));
    } else if (mode < 9.5) {
        // 加法（胶片累积）：第二张先按 -1EV 折半，再亮度相加，高光截白
        return clamp(b + o * 0.5, 0.0, 1.0);
    } else {
        // 平均
        return (b + o) * 0.5;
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

float lumaMask(vec3 c) {
    float L = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float t = clamp((L - 0.55) / 0.40, 0.0, 1.0);
    float s = t * t * (3.0 - 2.0 * t);
    return 1.0 - 0.65 * s;
}

// 取景只用不锐化的原始采样，保证预览与成片是同一份像素
vec3 plainSample(vec2 uv) {
    if (uBlur <= 0.01) return texture2D(uTexCamera, uv).rgb;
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
    vec2 cuv = (vCamUV - 0.5) / max(uPreviewZoom, 1.0) + 0.5;

    if (uHasOverlay > 0.5) {
        // uTexOverlay 存的是第一张（成片里的底图 base），实时画面是第二张。
        // 成片是 mix(底图, 第二张)，预览必须同序：底=第一张，源=第二张，蒙版也按第一张算。
        vec3 live = plainSample(cuv);
        vec2 ouv = (vOverlayUV - 0.5 - uOffset) / uZoom + 0.5;
        if (ouv.x >= 0.0 && ouv.x <= 1.0 && ouv.y >= 0.0 && ouv.y <= 1.0) {
            vec3 baseShot = texture2D(uTexOverlay, ouv).rgb;
            gl_FragColor = vec4(mix(baseShot,
                                   blendColor(uBlendMode, baseShot, live),
                                   uAlpha * lumaMask(baseShot)), 1.0);
            return;
        }
        gl_FragColor = vec4(live, 1.0);
        return;
    }

    gl_FragColor = vec4(blurSample(cuv), 1.0);
}
