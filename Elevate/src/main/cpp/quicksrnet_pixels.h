#pragma once
#include <cstddef>
#include <cstdint>
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

// All conversions are exact byte rearrangements. Input/output rows are
// selected by the caller, which handles the OpenGL bottom-up orientation.
namespace quicksrnet_pixels {
inline void packRow(const uint8_t* rgba,uint8_t* dst,size_t pixel,size_t plane,int count,bool planar) {
    int x=0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    for(;x+16<=count;x+=16){
        const uint8x16x4_t v=vld4q_u8(rgba+4*x);
        if(planar){
            vst1q_u8(dst+pixel+x,v.val[0]);
            vst1q_u8(dst+plane+pixel+x,v.val[1]);
            vst1q_u8(dst+2*plane+pixel+x,v.val[2]);
        }else{
            const uint8x16x3_t rgb={{v.val[0],v.val[1],v.val[2]}};
            vst3q_u8(dst+3*(pixel+x),rgb);
        }
    }
#endif
    for(;x<count;++x){
        const size_t p=pixel+x;
        for(int c=0;c<3;++c)dst[planar?size_t(c)*plane+p:p*3+c]=rgba[4*x+c];
    }
}

inline void unpackRow(const uint8_t* packed,uint8_t* top,uint8_t* bottom,
                      size_t pixel,size_t plane,int count,bool planar) {
    int x=0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    if(planar){
        const uint8x16_t alpha=vdupq_n_u8(255);
        // CRD: each RGB channel has four consecutive planes (dy*2+dx).
        // Interleave the two horizontal subpixels and store 16 RGBA pixels
        // per vector group, twice for the corresponding output rows.
        for(;x+8<=count;x+=8){
            const size_t p=pixel+x;
            for(int dy=0;dy<2;++dy){
                uint8x16x4_t rgba;
                for(int c=0;c<3;++c){
                    const size_t channel=size_t(c*4+dy*2);
                    const uint8x8x2_t pair=vzip_u8(vld1_u8(packed+channel*plane+p),
                                                   vld1_u8(packed+(channel+1)*plane+p));
                    rgba.val[c]=vcombine_u8(pair.val[0],pair.val[1]);
                }
                rgba.val[3]=alpha;
                vst4q_u8((dy==0?top:bottom)+8*x,rgba);
            }
        }
    }
#endif
    for(;x<count;++x){
        const size_t p=pixel+x;
        for(int dy=0;dy<2;++dy)for(int dx=0;dx<2;++dx){
            auto* q=(dy==0?top:bottom)+8*x+4*dx;
            for(int c=0;c<3;++c){
                const size_t channel=size_t(c*4+dy*2+dx);
                q[c]=packed[planar?channel*plane+p:p*12+channel];
            }
            q[3]=255;
        }
    }
}
// Wider SIMD candidate, exact CRD byte arrangement; baseline remains unchanged.
inline void unpackRowWide(const uint8_t* packed,uint8_t* top,uint8_t* bottom,
                          size_t pixel,size_t plane,int count) {
    int x=0;
#if defined(__aarch64__)
    const uint8x16_t alpha=vdupq_n_u8(255);
    for(;x+16<=count;x+=16){
        const size_t p=pixel+x;
        for(int dy=0;dy<2;++dy){
            uint8x16x4_t lo,hi;
            for(int c=0;c<3;++c){
                const size_t channel=size_t(c*4+dy*2);
                const uint8x16_t a=vld1q_u8(packed+channel*plane+p);
                const uint8x16_t b=vld1q_u8(packed+(channel+1)*plane+p);
                lo.val[c]=vzip1q_u8(a,b);hi.val[c]=vzip2q_u8(a,b);
            }
            lo.val[3]=alpha;hi.val[3]=alpha;
            auto* row=(dy?bottom:top)+8*x;
            vst4q_u8(row,lo);vst4q_u8(row+64,hi);
        }
    }
#endif
    unpackRow(packed,top+8*x,bottom+8*x,pixel+x,plane,count-x,true);
}
}
