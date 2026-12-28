package com.xetmusic.render

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLUtils

object Shaders {
    const val FULLSCREEN_VS = """#version 300 es
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

    /** Latar: sama persis dengan shader versi web, tanpa dither (dither dipasang pada resolusi penuh di COMP_FS). */
    const val BG_FS = """#version 300 es
precision highp float;
uniform vec2 uResolution;
uniform float uTime;
uniform float uSpeed;
uniform float uSat;
uniform float uBri;
uniform vec3 uColors[5];
uniform vec2 uAud;
uniform float uStyle;
uniform float uSrc;
uniform vec3 uAdj;
out vec4 fragColor;

vec3 permute(vec3 x) { return mod(((x * 34.0) + 1.0) * x, 289.0); }
float snoise(vec2 v) {
    const vec4 C = vec4(0.211324865405187, 0.366025403784439, -0.577350269189626, 0.024390243902439);
    vec2 i = floor(v + dot(v, C.yy));
    vec2 x0 = v - i + dot(i, C.xx);
    vec2 i1;
    i1 = (x0.x > x0.y) ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
    vec4 x12 = x0.xyxy + C.xxzz;
    x12.xy -= i1;
    i = mod(i, 289.0);
    vec3 p = permute(permute(i.y + vec3(0.0, i1.y, 1.0)) + i.x + vec3(0.0, i1.x, 1.0));
    vec3 m = max(0.5 - vec3(dot(x0, x0), dot(x12.xy, x12.xy), dot(x12.zw, x12.zw)), 0.0);
    m = m * m;
    m = m * m;
    vec3 x = 2.0 * fract(p * C.www) - 1.0;
    vec3 h = abs(x) - 0.5;
    vec3 ox = floor(x + 0.5);
    vec3 a0 = x - ox;
    m *= 1.79284291400159 - 0.85373472095314 * (a0 * a0 + h * h);
    vec3 g;
    g.x = a0.x * x0.x + h.x * x0.y;
    g.yz = a0.yz * x12.xz + h.yz * x12.yw;
    return 130.0 * dot(m, g);
}
vec3 dk(vec3 c) {
    float gm = step(max(c.r, c.b), c.g);
    c.r *= 1.0 - 0.3 * gm;
    c.b *= 1.0 + 0.1 * gm;
    float m = max(max(c.r, c.g), c.b);
    c *= 0.45 / max(m, 0.2);
    return mix(vec3(dot(c, vec3(0.299, 0.587, 0.114))), c, 1.6);
}
void main() {
    vec2 uv = gl_FragCoord.xy / uResolution.xy;
    float time = uTime * 0.15 * uSpeed;
    float n1 = snoise(uv * 0.5 + vec2(time * 0.1, time * 0.2));
    float n2 = snoise(uv * 1.2 - vec2(time * 0.2, time * 0.1));
    vec2 distUV = uv + vec2(n1, n2) * (0.2 + uAud.x * 0.25);
    float mask1 = snoise(distUV * 0.5 + vec2(time * 0.1, 0.0)) * 0.5 + 0.5;
    float mask2 = snoise(distUV * 0.6 + vec2(0.0, time * 0.15) + 10.0) * 0.5 + 0.5;
    float mask3 = snoise(distUV * 0.4 - vec2(time * 0.1, time * 0.1) + 20.0) * 0.5 + 0.5;
    float mask4 = snoise(distUV * 0.7 + vec2(time * 0.15, -time * 0.1) + 30.0) * 0.5 + 0.5;
    vec3 c = uColors[0];
    float k = 0.6 + uAud.y * 0.4;
    c = mix(c, uColors[1], mask1 * k);
    c = mix(c, uColors[2], mask2 * k);
    c = mix(c, uColors[3], mask3 * 0.5);
    c = mix(c, uColors[4], mask4 * 0.4);
    if (uSrc > 0.5) {
        float t = time * 1.2;
        float kk = 6.5 - uAud.x * 2.0;
        vec2 q0 = uv + (distUV - uv) * 0.6;
        vec2 d0 = q0 - vec2(0.12 + 0.1 * sin(t * 0.8), 0.55 + 0.15 * cos(t * 0.6));
        vec2 d1 = q0 - vec2(0.25 + 0.1 * cos(t * 0.7), 0.4 + 0.12 * sin(t * 0.9 + 1.0));
        vec2 d2 = q0 - vec2(0.95 + 0.05 * cos(t * 0.7), 0.35 + 0.15 * sin(t * 0.9 + 1.0));
        vec2 d3 = q0 - vec2(0.3 + 0.15 * sin(t * 0.5 + 2.0), 0.22 + 0.1 * cos(t * 0.8));
        vec2 d5 = q0 - vec2(0.9 + 0.05 * sin(t * 0.6), 0.68 + 0.1 * cos(t * 0.7));
        vec2 d4 = q0 - vec2(0.3 + 0.2 * cos(t * 0.6), 0.93);
        vec2 d6 = q0 - vec2(0.85 + 0.1 * sin(t * 0.5), 0.05);
        float w0 = exp(-dot(d0, d0) * kk);
        float w1 = exp(-dot(d1, d1) * kk);
        float w2 = exp(-dot(d2, d2) * kk);
        float w3 = exp(-dot(d3, d3) * kk);
        float w5 = exp(-dot(d5, d5) * kk);
        float w4 = exp(-dot(d4, d4) * kk) + exp(-dot(d6, d6) * kk);
        c = (dk(uColors[2]) * w0 + dk(uColors[1]) * w1 + dk(uColors[0]) * w2
            + dk(uColors[3]) * (0.89 * w3 + w5) + dk(uColors[4]) * 0.375 * w4)
            / (w0 + w1 + w2 + w3 + w5 + w4 * 1.5 + 0.14);
    }
    vec2 q = uv - 0.5;
    q.x *= uResolution.x / uResolution.y;
    float r = length(q);
    if (uStyle > 0.5 && uStyle < 1.5) {
        float w = sin(r * 18.0 - time * 8.0) * 0.5 + 0.5;
        c += uColors[1] * w * (0.06 + uAud.x * 0.3) * (1.0 - r);
    } else if (uStyle > 1.5) {
        c += uColors[2] * exp(-r * r * (4.0 - uAud.x * 2.5)) * (0.15 + uAud.x * 0.5);
    }
    c *= exp2(uAdj.x);
    c = (c - 0.5) * (1.0 + uAdj.y) + 0.5;
    c = clamp(c, 0.0, 1.0);
    float lum = dot(c, vec3(0.299, 0.587, 0.114));
    c = mix(vec3(lum), c, uSat);
    c = mix(vec3(dot(c, vec3(0.299, 0.587, 0.114))), c,
        1.0 + uAdj.z * (1.0 - (max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b))));
    c = uBri < 0.0 ? c * (1.0 + uBri) : mix(c, vec3(1.0), uBri);
    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

    /** Lintasan akhir: ambil latar (bilinear) lalu pasang dither segitiga tiap frame pada resolusi penuh. */
    const val COMP_FS = """#version 300 es
precision highp float;
uniform sampler2D uBg;
uniform vec2 uRes;
uniform float uTime;
out vec4 fragColor;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 c = texture(uBg, uv).rgb;
    vec2 gp = gl_FragCoord.xy + fract(uTime * 17.0) * vec2(137.0, 91.0);
    float d1 = fract(52.9829189 * fract(dot(gp, vec2(0.06711056, 0.00583715))));
    float d2 = fract(52.9829189 * fract(dot(gp + vec2(47.0, 13.0), vec2(0.00583715, 0.06711056))));
    c += (d1 + d2 - 1.0) * (2.5 / 255.0);
    fragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

    const val SPRITE_VS = """#version 300 es
uniform vec2 uView;
uniform vec4 uBox;
uniform float uRot;
out vec2 vUv;
void main() {
    vec2 c = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1));
    vUv = c;
    vec2 l = (c - 0.5) * 2.0 * uBox.zw;
    float cs = cos(uRot);
    float sn = sin(uRot);
    vec2 p = vec2(l.x * cs - l.y * sn, l.x * sn + l.y * cs) + uBox.xy;
    gl_Position = vec4(p.x / uView.x * 2.0 - 1.0, 1.0 - p.y / uView.y * 2.0, 0.0, 1.0);
}
"""

    /** uP = (alphaRedup, alphaTerang, progres, mode). mode 0 = rata (pakai uP.y), mode 1 = sapuan kata. */
    const val SPRITE_FS = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform float uMul;
uniform float uLod;
uniform vec4 uP;
uniform vec2 uSpan;
uniform vec4 uClip;
uniform float uClipOn;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec4 t = textureLod(uTex, vUv, uLod);
    float a = uP.y;
    if (uP.w > 0.5) {
        float pp = uP.z;
        float f = 0.4;
        float u = pp * (1.0 + f);
        if (pp <= 0.0) {
            a = uP.x;
        } else if (pp >= 1.0) {
            a = uP.y;
        } else {
            float x = (vUv.x - uSpan.x) / uSpan.y;
            float s0 = clamp(u - f, 0.0, 1.0);
            float s1 = clamp(u, 0.0, 1.0);
            a = x <= s0 ? uP.y : (x >= s1 ? uP.x : mix(uP.y, uP.x, (x - s0) / max(s1 - s0, 0.0001)));
        }
    }
    fragColor = t * (a * uMul);
    if (uClipOn > 0.5) {
        float fx = gl_FragCoord.x;
        float m = 1.0 - smoothstep(uClip.y - uClip.w, uClip.y, fx);
        if (uClip.z > 0.0) m *= smoothstep(uClip.x, uClip.x + uClip.z, fx);
        fragColor *= m;
    }
}
"""

    /** RGB -> plane Y (BT.709 limited), 4 piksel dikemas per texel RGBA; baris 0 hasil baca = baris atas gambar. */
    const val Y_FS = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSrc;
uniform ivec2 uSize;
out vec4 o;
float yv(ivec2 p) {
    vec3 c = texelFetch(uSrc, p, 0).rgb;
    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
    return (16.0 + 219.0 * y) / 255.0;
}
void main() {
    ivec2 f = ivec2(gl_FragCoord.xy);
    int x = f.x * 4;
    int row = uSize.y - 1 - f.y;
    o = vec4(yv(ivec2(x, row)), yv(ivec2(x + 1, row)), yv(ivec2(x + 2, row)), yv(ivec2(x + 3, row)));
}
"""

    /** RGB -> plane UV interleaved (NV12): satu texel = U0 V0 U1 V1, rata-rata blok 2x2. */
    const val UV_FS = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uSrc;
uniform ivec2 uSize;
out vec4 o;
vec3 avg(int cx, int cy) {
    int px = cx * 2;
    int r0 = uSize.y - 1 - cy * 2;
    int r1 = r0 - 1;
    return (texelFetch(uSrc, ivec2(px, r0), 0).rgb + texelFetch(uSrc, ivec2(px + 1, r0), 0).rgb
        + texelFetch(uSrc, ivec2(px, r1), 0).rgb + texelFetch(uSrc, ivec2(px + 1, r1), 0).rgb) * 0.25;
}
vec2 cbcr(vec3 c) {
    float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float cb = 128.0 + 224.0 * (c.b - y) / 1.8556;
    float cr = 128.0 + 224.0 * (c.r - y) / 1.5748;
    return vec2(cb, cr) / 255.0;
}
void main() {
    ivec2 f = ivec2(gl_FragCoord.xy);
    vec2 a = cbcr(avg(f.x * 2, f.y));
    vec2 b = cbcr(avg(f.x * 2 + 1, f.y));
    o = vec4(a.x, a.y, b.x, b.y);
}
"""

    const val SOLID_FS = """#version 300 es
precision highp float;
uniform vec4 uC;
out vec4 fragColor;
void main() { fragColor = uC; }
"""
}

object Gl {
    fun program(vs: String, fs: String): Int {
        val v = shader(GLES30.GL_VERTEX_SHADER, vs)
        val f = shader(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        val st = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("Link program gagal: " + GLES30.glGetProgramInfoLog(p))
        return p
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val st = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) throw RuntimeException("Compile shader gagal: " + GLES30.glGetShaderInfoLog(s))
        return s
    }

    fun texture(bmp: Bitmap, mip: Boolean): Int {
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
            if (mip) GLES30.GL_LINEAR_MIPMAP_LINEAR else GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        if (mip) GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        return id[0]
    }

    fun deleteTexture(t: Int) {
        if (t != 0) GLES30.glDeleteTextures(1, intArrayOf(t), 0)
    }
}
