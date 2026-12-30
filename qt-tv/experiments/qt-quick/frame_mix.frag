#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {mat4 qt_Matrix;float qt_Opacity;float blendAmount;vec2 elementSize;float cornerRadius;};
layout(binding=1) uniform sampler2D source;
layout(binding=2) uniform sampler2D source2;
void main(){vec4 c=mix(texture(source2,qt_TexCoord0),texture(source,qt_TexCoord0),blendAmount);vec2 q=abs((qt_TexCoord0-.5)*elementSize)-(elementSize*.5-cornerRadius);float d=length(max(q,0.))+min(max(q.x,q.y),0.)-cornerRadius;float mask=1.-smoothstep(-.5,.5,d);fragColor=vec4(c.rgb*.72,c.a)*mask*qt_Opacity;}
