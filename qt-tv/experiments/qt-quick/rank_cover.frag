#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
    mat4 qt_Matrix;
    float qt_Opacity;
    vec2 elementSize;
    float cornerRadius;
    float imageAspect;
};
layout(binding=1) uniform sampler2D source;
void main() {
    vec2 size=max(elementSize,vec2(1.));
    float frameAspect=size.x/size.y;
    float sourceAspect=max(.01,imageAspect);
    vec2 crop=min(vec2(1.),vec2(frameAspect/sourceAspect,sourceAspect/frameAspect));
    vec2 q=abs((qt_TexCoord0-.5)*size)-(size*.5-cornerRadius);
    float dist=length(max(q,0.))+min(max(q.x,q.y),0.)-cornerRadius;
    fragColor=texture(source,(qt_TexCoord0-.5)*crop+.5)*(1.-smoothstep(-.55,.55,dist))*qt_Opacity;
}
