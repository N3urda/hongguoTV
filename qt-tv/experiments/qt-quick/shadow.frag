#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {mat4 qt_Matrix;float qt_Opacity;vec2 elementSize;float radius;float strength;float sigma;};
void main(){
 vec2 p=qt_TexCoord0*(elementSize+vec2(64.))-vec2(32.);
 vec2 q=abs(p-elementSize*.5)-(elementSize*.5-radius);
 float d=max(0.,length(max(q,0.))+min(max(q.x,q.y),0.)-radius);
 float a=strength*exp(-d*d/(2.*sigma*sigma));
 fragColor=vec4(0.,0.,0.,a)*qt_Opacity;
}
