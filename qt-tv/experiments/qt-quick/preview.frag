#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
 mat4 qt_Matrix; float qt_Opacity; float reveal; float portrait; vec2 elementSize; float cornerRadius; float nativeSampling; float videoAspect; float rightFeather;
};
layout(binding=1) uniform sampler2D source;
void main(){
 vec2 uv=qt_TexCoord0;
 float feather=1.;
 vec2 q=abs((uv-.5)*elementSize)-(elementSize*.5-cornerRadius);
 float d=length(max(q,0.))+min(max(q.x,q.y),0.)-cornerRadius;
 feather*=1.-smoothstep(-.5,.5,d);
 vec2 sampleUV=uv;
 vec4 color=vec4(0.);
 if(nativeSampling>.5) {
  vec2 fitted=vec2(min(elementSize.x,elementSize.y*videoAspect),min(elementSize.y,elementSize.x/videoAspect));
  sampleUV=(uv*elementSize-(elementSize-fitted)*.5)/max(fitted,vec2(1.));
  // Feather the actual fitted video edges, not the surrounding canvas.
  // Outside the picture the home preview is transparent; the player can
  // still settle onto its existing letterbox during the fullscreen morph.
  if(portrait>.5) {
   float edge=min(mix(100.,.5,smoothstep(0.,1.,reveal)),fitted.x*.5);
   float right=mix(1.,smoothstep(0.,edge,(1.-sampleUV.x)*fitted.x),rightFeather);
   float mask=smoothstep(0.,edge,sampleUV.x*fitted.x)*right;
   if(sampleUV.y<0. || sampleUV.y>1.) mask=0.;
   feather*=mask;
  }
  if(all(greaterThanEqual(sampleUV,vec2(0.))) && all(lessThanEqual(sampleUV,vec2(1.)))) color=texture(source,sampleUV);
 } else color=texture(source,uv);
 fragColor=color*feather*qt_Opacity;
}
