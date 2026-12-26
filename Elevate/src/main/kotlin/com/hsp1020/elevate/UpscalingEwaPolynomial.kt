package com.hsp1020.elevate

/**
 * Experimental full-radius EWA Lanczos Sharp approximation.
 *
 * Fits the original analytic radial Jinc-windowed Jinc weights as a factorized
 * polynomial in squared normalized distance. The two internal roots and double
 * zero at the original radius are retained. Four weights are evaluated together;
 * no phase texture, radial lookup, square root, or nested inner loop is needed.
 * This is an A/B candidate, not a device-validated replacement for stock EWA.
 */
internal object UpscalingEwaPolynomial {
    fun fragment(original: String): String {
        val start = original.indexOf("const float radius = 3.177598959115311;")
        val end = original.lastIndexOf("void main()")
        if (start < 0 || end <= start) return original
        return original.substring(0, start) + BODY + "\n" + original.substring(end)
    }

    private val BODY = """
        vec4 weight4(vec4 d2){vec4 z=min(vec4(1.0),d2/(3.177598959115311*3.177598959115311));vec4 edge=1.0-z;return edge*edge*(1.0-z/0.1418563873)*(1.0-z/0.4755451083)*((((1.7433586058*z+(-4.9172081779))*z+(5.8181929318))*z+(-3.6018712874))*z+(0.9998757552));}
        vec4 hook(){
        vec2 p=MAIN_pos*MAIN_size-0.5,b=floor(p),f=fract(p);
        vec2 dir=vec2(1.0);
        vec4 dx0=vec4(-3.,-2.,-1.,0.)-f.x,dx1=vec4(1.,2.,3.,4.)-f.x; dx0*=dx0;dx1*=dx1;
        vec3 sum=vec3(0.); float total=0.;
        for(int y=-3;y<=4;y++){float dy=float(y)-f.y;float yy=dy*dy;
        vec4 w0=weight4(dx0+yy),w1=weight4(dx1+yy);
        total+=dot(w0+w1,vec4(1.0));
        if(w0[0]!=0.) sum+=MAIN_tex((b+vec2(-3.0,float(y))*dir+0.5)*MAIN_pt).rgb*w0[0];
        if(w0[1]!=0.) sum+=MAIN_tex((b+vec2(-2.0,float(y))*dir+0.5)*MAIN_pt).rgb*w0[1];
        if(w0[2]!=0.) sum+=MAIN_tex((b+vec2(-1.0,float(y))*dir+0.5)*MAIN_pt).rgb*w0[2];
        if(w0[3]!=0.) sum+=MAIN_tex((b+vec2(0.0,float(y))*dir+0.5)*MAIN_pt).rgb*w0[3];
        if(w1[0]!=0.) sum+=MAIN_tex((b+vec2(1.0,float(y))*dir+0.5)*MAIN_pt).rgb*w1[0];
        if(w1[1]!=0.) sum+=MAIN_tex((b+vec2(2.0,float(y))*dir+0.5)*MAIN_pt).rgb*w1[1];
        if(w1[2]!=0.) sum+=MAIN_tex((b+vec2(3.0,float(y))*dir+0.5)*MAIN_pt).rgb*w1[2];
        if(w1[3]!=0.) sum+=MAIN_tex((b+vec2(4.0,float(y))*dir+0.5)*MAIN_pt).rgb*w1[3];
        }
        return vec4(clamp(sum/max(total,1.e-6),0.,1.),1.);}
    """.trimIndent()
}
