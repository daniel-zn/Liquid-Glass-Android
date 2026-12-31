package com.danielzn.liquidglass

/**
 * The lens of [GlassLensRenderer] for glass over a live video: the rim only (refraction, dispersion,
 * rim light) and the clear inside's veil or frost, from a picture that comes softened. One text in the types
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
            uniform float convex; uniform float frost;
            uniform float alpha;

            float lensSDF(vec2 at) {
                vec2 p = at - shape.xy;
                float rx = (p.x > 0.0) ? ((p.y > 0.0) ? radii.z : radii.y) : ((p.y > 0.0) ? radii.w : radii.x);
                vec2 q = abs(p) - shape.zw + rx;
                return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - rx;
            }

            // Frosted glass: the soft picture behind, lifted toward white, more over dark pictures (glass
            // always reads lighter than what's behind it: over a night sky too, never a dark well).
            vec3 frosted(vec3 b) {
                float lum = dot(b, vec3(0.2126, 0.7152, 0.0722));
                return min(mix(b * 1.06, vec3(1.0), 0.14 + 0.16 * (1.0 - lum)), vec3(1.0));
            }

            // The clear inside, premultiplied: a light lift (clearVeil), or frost over the picture at s.
            vec4 clearInside(vec2 s) {
                vec3 soft = frost > 0.002 ? frosted(behind(s)) * frost : vec3(0.0);
                float lift = clearVeil * (1.0 - frost);
                return vec4(soft + vec3(0.96 * lift), frost + lift);
            }

            // The glass at p (its own pixels), premultiplied; its top-left corner is at origin in the window.
            vec4 rim(vec2 p, vec2 origin) {
                if (p.x < 0.0 || p.y < 0.0 || p.x > size.x || p.y > size.y) return vec4(0.0);
                float d = lensSDF(p);
                float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
                if (cov * alpha <= 0.004) return vec4(0.0);
                float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);
                // One piece of glass: t is the depth into the lip (0 at the outer edge, 1 at the bevel's depth)
                // and everything (the bend, the refracted copy's opacity, frost, tint) follows it continuously,
                // so no step or ring shows where the lip meets the inside. Past the bevel and the rim light it is
                // the same formula with the lip's weight at 0 (a shortcut, not a seam).
                bool interior = -d > max(bevel, 3.0 + bandW) + 1.0;
                if (interior && clearInterior > 0.5) return clearInside(origin + p) * (cov * alpha);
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
                    vec2 dir = n;
                    if (convex > 0.5) {
                        // Rounded lens edge (profile adapted from Kyant0/AndroidLiquidGlass, Apache-2.0, see
                        // THIRD_PARTY_NOTICES.txt): a circular cross-section, the bend strongest at the edge and
                        // easing to nothing at the lip's inner end, sampling inward by up to refractPx (it
                        // magnifies what's under the rim, the tvOS 27 look), tilted toward the centre (Kyant0's
                        // depth effect): the rim reads as rounded glass.
                        float x = 1.0 - t;
                        slope = 1.0 - sqrt(max(1.0 - x * x, 0.0));
                        shift = -slope * refractPx;
                        vec2 radial = p - shape.xy;
                        float rl = length(radial);
                        dir = normalize(n + 0.6 * (rl > 0.001 ? radial / rl : n));
                    } else if (falloff > 0.001) {
                        float gB = pow(5.0, -falloff);
                        slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);
                        shift = refractDir * slope * refractPx;
                    } else {
                        slope = (1.0 - t) * (1.0 - t);
                        shift = refractDir * slope * refractPx;
                    }
                    vec2 s = origin + p;
                    vec2 off = dir * shift;
                    col = behind(s + off);
                    float spread = dispersion * slope;
                    if (spread * abs(shift) > 0.004) {
                        col.r = behind(s + off * (1.0 - spread)).r;
                        col.b = behind(s + off * (1.0 + spread)).b;
                    }
                    lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    // lightDir points at the light, so (0, -1) lights the top edge.
                    float facing = dot(n, lightDir);
                    float lobeF = pow(max(facing, 0.0), 2.2);
                    float lobeB = pow(max(-facing, 0.0), 2.2);
                    float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
                    float glow = glowIn * pow(clamp(1.0 - (-d - 2.0) / bandW, 0.0, 1.0), 1.5) * cov;
                    float hair = clamp(1.0 - abs(d + 1.0) / 1.15, 0.0, 1.0) * cov;
                    float sheen = 0.65 + 0.55 * lum;
                    spec = (hair * (0.95 * lobeF + 0.6 * lobeB + 0.18) + glow * (0.32 * lobeF + 0.18 * lobeB)) * sheen * specStrength;
                }
                if (satFactor <= 1.0) col = mix(vec3(lum), col, satFactor);
                else {
                    float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));
                    float room = 1.0 - smoothstep(0.2, 0.85, satNow);
                    float hl = 1.0 - smoothstep(0.75, 0.98, lum);
                    col = clamp(mix(vec3(lum), col, 1.0 + (satFactor - 1.0) * mix(0.3, 1.0, room * hl)), 0.0, 1.0);
                }
                col *= 1.0 - dimAmount;
                // Frosted glass is frosted in the lip too (a small control is all lip): the bent picture, lifted
                // the same way, so it never reads as a dark ring over a dark picture.
                if (frost > 0.001) col = mix(col, frosted(col), frost);
                if (convex > 0.5) col = mix(col, vec3(1.0), 0.06 * smoothstep(0.12, 0.55, slope));
                if (clearInterior > 0.5) {
                    // The lip's refracted picture fades into the real picture over the whole depth of the lip with
                    // a smootherstep (no thin ring where the copy ends), and gets the same tint as the inside, so
                    // the two are one surface.
                    float a = 1.0 - t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
                    vec4 inner = clearInside(origin + p) * (1.0 - a);
                    vec3 rgb = mix(col, vec3(0.96), clearVeil) * a + inner.rgb + vec3(spec);
                    return vec4(clamp(rgb, 0.0, 1.0), clamp(a + inner.a + spec, 0.0, 1.0)) * (cov * alpha);
                }
                return vec4(clamp(col + vec3(spec), 0.0, 1.0), 1.0) * (cov * alpha);
            }
"""
}
