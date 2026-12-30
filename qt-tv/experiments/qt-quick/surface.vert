#version 440
layout(location=0) in vec4 qt_Vertex;
layout(location=1) in vec2 qt_MultiTexCoord0;
layout(location=0) out vec2 qt_TexCoord0;
layout(location=1) out vec2 materialUV;
layout(std140,binding=0) uniform buf {
 mat4 qt_Matrix;float qt_Opacity;vec2 elementSize;vec2 sampleOrigin;vec2 sampleXAxis;vec2 sampleYAxis;vec2 sceneSize;float radius;float materialMode;float blendAmount;float panelWeight;float effectPadding;vec2 interactionLayers;vec3 sheenY;float exteriorEffects;float dodgeGray;float sampleReady;
};
void main(){
 // The quad extends for AA, and farther for the exterior rim or shadow.
 vec2 pad=vec2(effectPadding);
 qt_TexCoord0=(qt_MultiTexCoord0*(elementSize+2.*pad)-pad)/max(elementSize,vec2(1.));
 // Affine canvas mapping is evaluated at the vertices, then interpolated.
 materialUV=(sampleOrigin+qt_TexCoord0.x*sampleXAxis+qt_TexCoord0.y*sampleYAxis)/sceneSize;
 gl_Position=qt_Matrix*qt_Vertex;
}
