#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {mat4 qt_Matrix;float qt_Opacity;vec2 elementSize;float radius;float strength;};
void main(){vec2 uv=qt_TexCoord0,p=uv*elementSize,q=abs(p-elementSize*.5)-(elementSize*.5-radius);float d=length(max(q,0.))+min(max(q.x,q.y),0.)-radius;
 float glow=exp(-dot((uv-vec2(.5,-.12))*vec2(.8,1.),(uv-vec2(.5,-.12))*vec2(.8,1.))*2.8);
 float rim=(1.-smoothstep(.25,1.15,abs(d+.6)))*(.13+.65*glow);float a=(.22*glow+rim*.4)*strength*(1.-smoothstep(-.6,.6,d));fragColor=vec4(vec3(a),a)*qt_Opacity;}
