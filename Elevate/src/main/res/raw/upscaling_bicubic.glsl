// Keys cubic interpolation (a = -0.5, Catmull-Rom).
// Merge the two positive central weights on each axis via hardware bilinear sampling:
// nine texture lookups are mathematically equivalent to the sixteen cubic taps.
//!DESC Bicubic
//!HOOK MAIN
//!BIND MAIN
//!WIDTH OUTPUT.w
//!HEIGHT OUTPUT.h
vec4 hook() {
    vec2 p = MAIN_pos * MAIN_size - 0.5;
    vec2 b = floor(p), f = fract(p);
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 lo = 0.5 * MAIN_pt, hi = 1.0 - lo;
    vec2 p0 = clamp((b - 0.5) * MAIN_pt, lo, hi);
    vec2 p12 = clamp((b + 0.5 + w2 / w12) * MAIN_pt, lo, hi);
    vec2 p3 = clamp((b + 2.5) * MAIN_pt, lo, hi);
    vec3 sum =
        (MAIN_tex(vec2(p0.x, p0.y)).rgb * w0.x +
         MAIN_tex(vec2(p12.x, p0.y)).rgb * w12.x +
         MAIN_tex(vec2(p3.x, p0.y)).rgb * w3.x) * w0.y +
        (MAIN_tex(vec2(p0.x, p12.y)).rgb * w0.x +
         MAIN_tex(p12).rgb * w12.x +
         MAIN_tex(vec2(p3.x, p12.y)).rgb * w3.x) * w12.y +
        (MAIN_tex(vec2(p0.x, p3.y)).rgb * w0.x +
         MAIN_tex(vec2(p12.x, p3.y)).rgb * w12.x +
         MAIN_tex(p3).rgb * w3.x) * w3.y;
    return vec4(clamp(sum, 0.0, 1.0), 1.0);
}
