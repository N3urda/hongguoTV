#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
    mat4 qt_Matrix;
    float qt_Opacity;
    vec2 elementSize;
    vec2 sampleOffset;
    vec2 sceneSize;
    float radius;
    float materialMode;
    float blendAmount;
};
layout(binding=1) uniform sampler2D source;
layout(binding=2) uniform sampler2D source2;
void main() {
    vec2 p=qt_TexCoord0*elementSize;
    vec2 q=abs(p-elementSize*.5)-(elementSize*.5-radius);
    float d=length(max(q,0.))+min(max(q.x,q.y),0.)-radius;
    float coverage=1.-smoothstep(-.6,.6,d);
    vec3 glass=vec3(.12);
    if(materialMode>.5) {
        vec2 uv=(sampleOffset+p)/sceneSize;
        vec3 sampled=mix(texture(source2,uv).rgb,texture(source,uv).rgb,blendAmount);
        glass=mix(sampled,vec3(42./255.),.09);
    }
    float rim=1.-smoothstep(.35,1.15,abs(d+.75));
    float light=pow(abs(qt_TexCoord0.y*2.-1.),2.);
    glass=mix(glass,mix(vec3(.03),vec3(.9),light),rim*.65);
    fragColor=vec4(glass,1.)*coverage*qt_Opacity;
}
