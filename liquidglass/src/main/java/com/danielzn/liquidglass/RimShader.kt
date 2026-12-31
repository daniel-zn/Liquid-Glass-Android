package com.danielzn.liquidglass

/**
 * The lens of [GlassLensRenderer] for glass over a live video: the rim only (refraction, dispersion,
 * rim light) and the clear inside's veil, from a picture that comes softened. One text in the types
 * AGSL and GLSL ES share, for [LiveRim] (drawn in the window) and [GlassRimRenderer] (a layer of its own).
 *
 * The text before it defines `vec3 behind(vec2 s)`: what is behind the glass at a point of the window.
 */
internal object RimShader {

    const val CORE = """
            uniform vec2 size;
            uniform vec4 shape;
            uniform vec4 radii;
            uniform float bevel; uniform float refractPx; uniform float falloff; uniform float refractDir;
            uniform float dispersion; uniform vec2 lightDir; uniform float specStrength; uniform float rimBandMax;
            uniform float satFactor; uniform float dimAmount; uniform float clearInterior; uniform float clearVeil;
            uniform float convex;
            uniform float alpha;

            float lensSDF(vec2 at) {
                vec2 p = at - shape.xy;
                float rx = (p.x > 0.0) ? ((p.y > 0.0) ? radii.z : radii.y) : ((p.y > 0.0) ? radii.w : radii.x);
                vec2 q = abs(p) - shape.zw + rx;
                return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - rx;
            }

            // GlassGeometry.snellShift. Fifth-power bezel, slope capped at 1.15.
            float snellShift(float t, float thick, float bev) {
                float u = 1.0 - clamp(t, 0.0, 1.0);
                float u2 = u * u;
                float slope = min(u2 * u2 * u * 2.0 * (thick / max(bev, 1.0)), 1.15);
                float th1 = atan(slope);
                float th2 = asin(clamp(sin(th1) / 1.5, -1.0, 1.0));
                return thick * tan(th1 - th2);
            }

            // The glass at p (its own pixels), premultiplied; its top-left corner is at origin in the window.
            vec4 rim(vec2 p, vec2 origin) {
                if (p.x < 0.0 || p.y < 0.0 || p.x > size.x || p.y > size.y) return vec4(0.0);
                float d = lensSDF(p);
                float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
                if (cov * alpha <= 0.004) return vec4(0.0);
                float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);
                float lip = convex > 0.5 ? bevel * 0.55 : bevel;
                bool interior = -d > max(lip, 3.0 + bandW) + 1.0;
                if (interior && clearInterior > 0.5) {
                    float veil = clearVeil * cov * alpha;
                    return vec4(vec3(0.5 * veil), veil);
                }
                float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
                float slope = 0.0;
                float shift = 0.0;
                float spec = 0.0;
                vec3 col;
                float lum;
                if (interior) {
                    col = behind(origin + p);
                    lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
                } else {
                    vec2 n = vec2(lensSDF(p + vec2(1.0, 0.0)) - lensSDF(p - vec2(1.0, 0.0)),
                                  lensSDF(p + vec2(0.0, 1.0)) - lensSDF(p - vec2(0.0, 1.0)));
                    float nl = length(n);
                    n = nl > 0.0001 ? n / nl : vec2(0.0, -1.0);
                    if (convex > 0.5) {
                        shift = snellShift(t, refractPx, bevel);
                        slope = shift / max(refractPx, 1.0);
                    } else if (falloff > 0.001) {
                        float gB = pow(5.0, -falloff);
                        slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);
                        shift = refractDir * slope * refractPx;
                    } else {
                        slope = (1.0 - t) * (1.0 - t);
                        shift = refractDir * slope * refractPx;
                    }
                    vec2 s = origin + p;
                    vec2 off = n * shift;
                    col = behind(s + off);
                    float spread = dispersion * slope;
                    if (spread * abs(shift) > 0.004) {
                        col.r = behind(s + off * (1.0 - spread)).r;
                        col.b = behind(s + off * (1.0 + spread)).b;
                    }
                    lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    // lightDir points at the light, so (0, -1) lights the top edge.
                    float facing = dot(n, lightDir);
                    float lobeF = pow(max(facing, 0.0), 4.5);
                    float lobeB = pow(max(-facing, 0.0), 4.5);
                    float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
                    float glow = glowIn * pow(clamp(1.0 - (-d - 2.0) / bandW, 0.0, 1.0), 1.5) * cov;
                    float hair = clamp(1.0 - abs(d + 1.0) / 1.15, 0.0, 1.0) * cov;
                    float sheen = 0.65 + 0.55 * lum;
                    spec = (hair * (0.42 * lobeF + 0.16 * lobeB) + glow * 0.08 * lobeF) * sheen * specStrength;
                }
                if (satFactor <= 1.0) col = mix(vec3(lum), col, satFactor);
                else {
                    float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));
                    float room = 1.0 - smoothstep(0.2, 0.85, satNow);
                    float hl = 1.0 - smoothstep(0.75, 0.98, lum);
                    col = clamp(mix(vec3(lum), col, 1.0 + (satFactor - 1.0) * mix(0.3, 1.0, room * hl)), 0.0, 1.0);
                }
                col *= 1.0 - dimAmount;
                if (convex > 0.5) col *= 1.0 - 0.14 * smoothstep(0.12, 0.55, slope);
                col = clamp(col + vec3(spec), 0.0, 1.0);
                if (clearInterior > 0.5) {
                    float a = convex > 0.5 ? smoothstep(0.4, 1.8, shift) : (1.0 - smoothstep(0.35, 1.0, t));
                    float v = clearVeil * (1.0 - a);
                    vec3 rgb = clamp((col - vec3(spec)) * a + vec3(0.5 * v) + vec3(spec), 0.0, 1.0);
                    return vec4(rgb, clamp(a + v + spec, 0.0, 1.0)) * (cov * alpha);
                }
                return vec4(col, 1.0) * (cov * alpha);
            }
"""
}
