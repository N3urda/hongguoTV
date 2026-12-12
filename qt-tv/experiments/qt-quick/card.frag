#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
 mat4 qt_Matrix; float qt_Opacity; vec2 elementSize; float radius; float intensity; float lightX; float imageAspect; float watchFraction;
};
layout(binding=1) uniform sampler2D source;
void main(){
 vec2 uv=qt_TexCoord0,p=uv*elementSize;
 vec2 q=abs(p-elementSize*.5)-(elementSize*.5-radius);
 float d=length(max(q,0.))+min(max(q.x,q.y),0.)-radius;
 vec2 sampleUv=uv;
 if(imageAspect>0. && elementSize.y>0.) {
  float frameAspect=elementSize.x/elementSize.y;
  vec2 crop=min(vec2(1.),vec2(frameAspect/imageAspect,imageAspect/frameAspect));
  sampleUv=(uv-.5)*crop+.5;
 }
 vec4 c=texture(source,sampleUv);
 if (uv.x < watchFraction && p.y >= elementSize.y - 3.) c = vec4(1.);
 float glow=exp(-dot((uv-vec2(lightX,-.12))*vec2(.8,1.),(uv-vec2(lightX,-.12))*vec2(.8,1.))*2.8);
 c.rgb+=vec3(.16*intensity*glow);
 float rim=(1.-smoothstep(.2,1.2,abs(d+.7)))*intensity;
 c.rgb=mix(c.rgb,vec3(.85),rim*(.13+.65*glow));
 fragColor=c*(1.-smoothstep(-.6,.6,d))*qt_Opacity;
}
