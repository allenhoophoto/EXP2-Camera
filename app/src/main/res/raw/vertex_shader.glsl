attribute vec4 aPosition;
attribute vec2 aTexCoord;
uniform vec2 uQuadScale;
varying vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition.x * uQuadScale.x, aPosition.y * uQuadScale.y, 0.0, 1.0);
    vTexCoord = aTexCoord;
}
