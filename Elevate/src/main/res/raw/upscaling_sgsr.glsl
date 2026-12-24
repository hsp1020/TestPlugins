//============================================================================================================
//
//
//                  Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved.
//                              SPDX-License-Identifier: BSD-3-Clause
//
//============================================================================================================

//!DESC SGSR 1 directional RGBA
//!HOOK MAIN
//!BIND MAIN
//!WIDTH OUTPUT.w
//!HEIGHT OUTPUT.h
// Elevate GLES 3.0 port of the official directional RGBA shader.
// Exact component-gather via clamped texelFetch permits ES 3.0 without a second shader backend.
#define OperationMode 1
#define UseEdgeDirection
#define EdgeThreshold (8.0/255.0)
#define EdgeSharpness 2.0
float greenAt(ivec2 p) {
    ivec2 bounds = ivec2(MAIN_size)-ivec2(1);
    return MAIN_fetch(clamp(p,ivec2(0),bounds)).g;
}
vec4 gatherGreen(vec2 uv) {
    ivec2 p=ivec2(floor(uv*MAIN_size+0.001));
    return vec4(greenAt(p+ivec2(-1,0)),greenAt(p),greenAt(p+ivec2(0,-1)),greenAt(p+ivec2(-1,-1)));
}
float fastLanczos2(float x)
{
	float wA = x-4.0;
	float wB = x*wA-wA;
	wA *= wA;
	return wB*wA;
}

#if defined(UseEdgeDirection)
vec2 weightY(float dx, float dy, float c, vec3 data)
#else
vec2 weightY(float dx, float dy, float c, float data)
#endif
{
#if defined(UseEdgeDirection)
	float std = data.x;
	vec2 dir = data.yz;

	float edgeDis = ((dx*dir.y)+(dy*dir.x));
	float x = (((dx*dx)+(dy*dy))+((edgeDis*edgeDis)*((clamp(((c*c)*std),0.0,1.0)*0.7)+-1.0)));
#else
	float std = data;
	float x = ((dx*dx)+(dy* dy))* 0.55 + clamp(abs(c)*std, 0.0, 1.0);
#endif

	float w = fastLanczos2(x);
	return vec2(w, w * c);
}

vec2 edgeDirection(vec4 left, vec4 right)
{
	vec2 dir;
	float RxLz = (right.x + (-left.z));
	float RwLy = (right.w + (-left.y));
	vec2 delta;
	delta.x = (RxLz + RwLy);
	delta.y = (RxLz + (-RwLy));
	float lengthInv = inversesqrt((delta.x * delta.x+ 3.075740e-05) + (delta.y * delta.y));
	dir.x = (delta.x * lengthInv);
	dir.y = (delta.y * lengthInv);
	return dir;
}

vec4 hook()
{
	vec4 color;
	if(OperationMode == 1)
		color.xyz = MAIN_tex(MAIN_pos).xyz;
	else
		color.xyzw = MAIN_tex(MAIN_pos).xyzw;

	highp float xCenter;
	xCenter = abs(MAIN_pos.x+-0.5);
	highp float yCenter;
	yCenter = abs(MAIN_pos.y+-0.5);

	//todo: config the SR region based on needs
	//if ( OperationMode!=4 && xCenter*xCenter+yCenter*yCenter<=0.4 * 0.4)
	if ( OperationMode!=4)
	{
		highp vec2 imgCoord = ((MAIN_pos*MAIN_size)+vec2(-0.5,0.5));
		highp vec2 imgCoordPixel = floor(imgCoord);
		highp vec2 coord = (imgCoordPixel*MAIN_pt);
		vec2 pl = (imgCoord+(-imgCoordPixel));
		vec4  left = gatherGreen(coord);

		float edgeVote = abs(left.z - left.y) + abs(color[OperationMode] - left.y)  + abs(color[OperationMode] - left.z) ;
		if(edgeVote > EdgeThreshold)
		{
			coord.x += MAIN_pt.x;

			vec4 right = gatherGreen(coord + vec2(MAIN_pt.x, 0.0));
			vec4 upDown;
			upDown.xy = gatherGreen(coord + vec2(0.0, -MAIN_pt.y)).wz;
			upDown.zw  = gatherGreen(coord+ vec2(0.0, MAIN_pt.y)).yx;

			float mean = (left.y+left.z+right.x+right.w)*0.25;
			left = left - vec4(mean);
			right = right - vec4(mean);
			upDown = upDown - vec4(mean);
			color.w =color[OperationMode] - mean;

			float sum = (((((abs(left.x)+abs(left.y))+abs(left.z))+abs(left.w))+(((abs(right.x)+abs(right.y))+abs(right.z))+abs(right.w)))+(((abs(upDown.x)+abs(upDown.y))+abs(upDown.z))+abs(upDown.w)));
			float sumMean = 1.014185e+01/max(sum, 1e-6);
			float std = (sumMean*sumMean);

#if defined(UseEdgeDirection)
			vec3 data = vec3(std, edgeDirection(left, right));
#else
			float data = std;
#endif
			vec2 aWY = weightY(pl.x, pl.y+1.0, upDown.x,data);
			aWY += weightY(pl.x-1.0, pl.y+1.0, upDown.y,data);
			aWY += weightY(pl.x-1.0, pl.y-2.0, upDown.z,data);
			aWY += weightY(pl.x, pl.y-2.0, upDown.w,data);
			aWY += weightY(pl.x+1.0, pl.y-1.0, left.x,data);
			aWY += weightY(pl.x, pl.y-1.0, left.y,data);
			aWY += weightY(pl.x, pl.y, left.z,data);
			aWY += weightY(pl.x+1.0, pl.y, left.w,data);
			aWY += weightY(pl.x-1.0, pl.y-1.0, right.x,data);
			aWY += weightY(pl.x-2.0, pl.y-1.0, right.y,data);
			aWY += weightY(pl.x-2.0, pl.y, right.z,data);
			aWY += weightY(pl.x-1.0, pl.y, right.w,data);

			float finalY = aWY.y/(abs(aWY.x)>1e-6 ? aWY.x : 1.0);
			float maxY = max(max(left.y,left.z),max(right.x,right.w));
			float minY = min(min(left.y,left.z),min(right.x,right.w));
			float deltaY = clamp(EdgeSharpness*finalY, minY, maxY) -color.w;

			//smooth high contrast input
			deltaY = clamp(deltaY, -23.0 / 255.0, 23.0 / 255.0);

			color.x = clamp((color.x+deltaY),0.0,1.0);
			color.y = clamp((color.y+deltaY),0.0,1.0);
			color.z = clamp((color.z+deltaY),0.0,1.0);
		}
	}

	color.w = 1.0;  //assume alpha channel is not used
	return color;
}
