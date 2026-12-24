// EWA Lanczos Sharp; radial Jinc-windowed Jinc with Robidoux's blur factor.
// The 1024-sample weight table is calculated from the analytic kernel.
//!DESC EWA Lanczos Sharp
//!HOOK MAIN
//!BIND MAIN
//!BIND ewa_lut
//!WIDTH OUTPUT.w
//!HEIGHT OUTPUT.h
const float radius = 3.177598959115311;
float weight(float d) {
    if (d >= radius) return 0.0;
    float i = floor(d/radius*1023.0+0.5);
    return ewa_lut_tex(vec2((i+0.5)/1024.0, 0.5)).r;
}
vec4 hook() {
    vec2 p = MAIN_pos*MAIN_size-0.5;
    vec2 b=floor(p), f=fract(p);
    vec3 sum=vec3(0.0); float total=0.0;
    for(int y=-3;y<=4;y++) for(int x=-3;x<=4;x++){
        vec2 o=vec2(float(x),float(y));
        float w=weight(length(o-f));
        if(w!=0.0) {sum+=MAIN_tex((b+o+0.5)*MAIN_pt).rgb*w; total+=w;}
    }
    return vec4(clamp(sum/max(total,1e-6),0.0,1.0),1.0);
}
