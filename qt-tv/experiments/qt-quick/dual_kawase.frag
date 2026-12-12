#version 440
layout(location=0) in vec2 qt_TexCoord0;
layout(location=0) out vec4 fragColor;
layout(std140,binding=0) uniform buf {
    mat4 qt_Matrix;
    float qt_Opacity;
    float upsample;
    vec2 texel;
};
layout(binding=1) uniform sampler2D source;

vec4 tap(vec2 offset) { return texture(source, qt_TexCoord0 + offset * texel); }

void main()
{
    vec4 color;
    if (upsample < .5) {
        color = (4. * tap(vec2(0.))
            + tap(vec2(-1.,-1.)) + tap(vec2(1.,-1.))
            + tap(vec2(-1.,1.)) + tap(vec2(1.,1.))) / 8.;
    } else {
        color = (tap(vec2(-2.,0.)) + tap(vec2(2.,0.))
            + tap(vec2(0.,-2.)) + tap(vec2(0.,2.))
            + 2. * (tap(vec2(-1.,-1.)) + tap(vec2(1.,-1.))
            + tap(vec2(-1.,1.)) + tap(vec2(1.,1.)))) / 12.;
    }
    fragColor = color * qt_Opacity;
}
