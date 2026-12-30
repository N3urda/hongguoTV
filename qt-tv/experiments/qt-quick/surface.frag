#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=1) in vec2 materialUV;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
 mat4 qt_Matrix;float qt_Opacity;vec2 elementSize;vec2 sampleOrigin;vec2 sampleXAxis;vec2 sampleYAxis;vec2 sceneSize;float radius;float materialMode;float blendAmount;float panelWeight;float effectPadding;vec2 interactionLayers;vec3 sheenY;float exteriorEffects;float dodgeGray;float sampleReady;
};
layout(binding=1) uniform sampler2D source;
layout(binding=2) uniform sampler2D source2;
// Integral of one smoothstep ramp, with a constant derivative of 1 past its end.
float rampIntegral(float x, float lo, float hi) {
 float t=clamp((x-lo)/(hi-lo),0.,1.);
 return (hi-lo)*t*t*t*(1.-.5*t)+max(0.,x-hi);
}
float filteredRamp(float lo, float hi, float x, float halfPixel) {
 return clamp((rampIntegral(x+halfPixel,lo,hi)-rampIntegral(x-halfPixel,lo,hi))/(2.*halfPixel),0.,1.);
}

void main(){
 vec2 p=qt_TexCoord0*elementSize,q=abs(p-elementSize*.5)-(elementSize*.5-radius);
 float d=length(max(q,0.))+min(max(q.x,q.y),0.)-radius;
 // Project one framebuffer pixel onto the local distance field. Compute
 // derivatives before branches so they are defined at all four quad lanes.
 float halfPixel=clamp(.5*fwidth(d),.01,2.5);
 float aa=materialMode>.5 ? halfPixel : .6;
 float coverage=1.-smoothstep(-aa,aa,d);
 // In shared-glass segments this extra geometry only resolves the
 // fractional edge. It must not cast its own rim or floating shadow.
 if(exteriorEffects<.5 && d>=aa) {
  fragColor=vec4(0.);
  return;
 }
 float shadow=0.;
 if(exteriorEffects>.5 && d> -aa) {
  // Broad ambient lift with a weaker directional contact lobe.
  // Evaluate the signed edge on both lobes so the exterior has no
  // constant-opacity shelf or dark band next to the hairline.
  float offset=mix(3.5,5.,panelWeight);
  vec2 sq=abs(p-vec2(0.,offset)-elementSize*.5)-(elementSize*.5-radius);
  float shifted=length(max(sq,0.))+min(max(sq.x,sq.y),0.)-radius;
  float ambient=mix(.065,.08,panelWeight)*(1.-smoothstep(-20.,27.,d));
  float contact=mix(.078,.085,panelWeight)*(1.-smoothstep(-8.,13.,shifted));
  shadow=ambient+contact*(1.-ambient);
  if(d>aa+2.) {
   fragColor=vec4(0.,0.,0.,shadow*qt_Opacity);
   return;
  }
 }
 vec3 c=vec3(28./255.);
 if(materialMode>.5){
  vec2 uv=materialUV;
  if(sampleReady>.5) {
   // Premultiplied captures can be empty during layer allocation or resize.
   vec4 a=texture(source2,uv),b=texture(source,uv);
   a.rgb+=c*(1.-a.a);
   b.rgb+=c*(1.-b.a);
   c=mix(a.rgb,b.rgb,blendAmount);
  }
  // Preserve the sampled background and avoid a colored veil. Panels
  // still separate from content more than smaller floating controls.
  vec3 tint=vec3(mix(42.,58.,panelWeight)/255.);
  float a=mix(.09,.24,panelWeight),y=clamp(dot(sheenY,vec3(qt_TexCoord0,1.)),0.,1.);
  // The fill picks up light only in the lower half. The separate
  // edge highlight below still follows the entire curved rim.
  float sheen=.06*smoothstep(.5,1.,y);
  c=mix(mix(c,tint,a),vec3(1.),sheen);
 }
 // Keep highlights in the sampled glass readable before applying state
 // layers. Focus white is intentionally never tone-mapped back to grey.
 if(materialMode>.5 && interactionLayers.y<1.) {
  float luma=sqrt(dot(c*c,vec3(.2126,.7152,.0722)));
  float selectedWeight=clamp(interactionLayers.x/.36,0.,1.);
  float knee=mix(.34,.24,selectedWeight),ceiling=mix(.405,.30,selectedWeight);
  float excess=max(0.,luma-knee),rolloff=ceiling-knee;
  c*=luma>knee ? (knee+excess*rolloff/(excess+rolloff))/luma : 1.;
 }
 vec3 dodged=min(vec3(1.),c/(1.-dodgeGray));
 c=mix(c,dodged,interactionLayers.x);
 c=mix(c,vec3(1.),interactionLayers.y);
 // Distances in the two rim profiles are now measured in 2/3-pixel
 // units. The surface coverage, tint, and the sheen are independent.
 float edgeD=d*1.5,edgePixel=halfPixel*1.5;
 // The material and its state tint sit below the original dielectric edge.
 if(materialMode>.5 && exteriorEffects>.5 && edgeD+edgePixel>-1.75 && edgeD-edgePixel<.55) {
  float y=qt_TexCoord0.y;
  // Integrate both sides of the narrow band over the pixel. Merely
  // widening a smoothstep can lose thin lines or make them look thicker.
  float rim=filteredRamp(-1.75,-.85,edgeD,edgePixel)-filteredRamp(-.35,.55,edgeD,edgePixel);
  float ra;vec3 rc;
  if(y<.28){ra=mix(.68,.06,y/.28);rc=vec3(1.);}
  else if(y<.66){float t=(y-.28)/.38;ra=mix(.06,.14,t);rc=mix(vec3(1.),vec3(0.),t);}
  else{float t=(y-.66)/.34;ra=mix(.14,.38,t);rc=mix(vec3(0.),vec3(1.),t);}
  c=mix(c,rc,rim*ra);
 }
 float outerAlpha=0.;
 if(exteriorEffects>.5 && edgeD+edgePixel>-.2 && edgeD-edgePixel<1.8){
  // Use distance from the actual curved outline, not a rectangular gradient.
  vec2 normal=normalize(max(q,0.)+vec2(1e-5));
  float sideWeight=pow(normal.x,1.5);
  float horizontalEdge=mix(.13,.23,smoothstep(.1,.9,qt_TexCoord0.y));
  outerAlpha=mix(horizontalEdge,.48,sideWeight)
      *(filteredRamp(-.2,.45,edgeD,edgePixel)-filteredRamp(.55,1.8,edgeD,edgePixel));
 }
 // Keep rim and glass above the shadow, even in antialiased edge pixels.
 float outer=outerAlpha+shadow*(1.-outerAlpha);
 fragColor=vec4(c*coverage,coverage+outer*(1.-coverage))*qt_Opacity;
}
