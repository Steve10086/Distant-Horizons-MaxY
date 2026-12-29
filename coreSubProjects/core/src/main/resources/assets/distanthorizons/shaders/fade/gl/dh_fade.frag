#version 330 core

in vec2 texCoord;

out vec4 fragColor;

// inverted model view matrix and projection matrix
uniform mat4 uDhInvMvmProj;

uniform sampler2D uDhDepthTexture;
uniform sampler2D uMcColorTexture;
uniform sampler2D uDhColorTexture;

uniform float uStartFadeBlockDistance;
uniform float uEndFadeBlockDistance;

uniform bool uDepthIsZeroToPositiveOne;

// 3D volumetric GapFog distance field (ported directly from MaxY's FogControl.BOX_GLSL):
// R = distance to gaps with rendered terrain behind (ray-marched volumetric fog bodies),
// G = distance to gaps with only void behind (smooth 3D surface fade).
uniform sampler3D uDhGapField;
// xyz: lowest corner of the 3D field in camera-relative blocks; w: CAP (96.0), or 0.0 when inactive.
uniform vec4 uDhGapOrigin;
// xyz: size of the 3D field in blocks; w: time in seconds for organic world-locked flow.
uniform vec4 uDhGapSize;
// camera position modulo 4096 so 3D noise stays anchored in world space.
uniform vec3 uDhGapCamera;


// Blocks from camera-relative pos to the nearest gap of each kind.
// Stored per 16x16x16 section centre with trilinear filtering: 4 on a gap's face (really 0), 8 at neighbour's centre (really 8).
vec2 maxyGapDistance(vec3 pos)
{
    vec2 raw = texture(uDhGapField, (pos - uDhGapOrigin.xyz) / uDhGapSize.xyz).rg * uDhGapOrigin.w;
    return mix(max(2.0 * (raw - 4.0), vec2(0.0)), raw, step(vec2(8.0), raw));
}

float maxyGapHash(vec3 cell)
{
    return fract(sin(dot(cell, vec3(127.1, 311.7, 74.7))) * 43758.5453);
}

float maxyGapNoise(vec3 p)
{
    vec3 cell = floor(p);
    vec3 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(maxyGapHash(cell), maxyGapHash(cell + vec3(1.0, 0.0, 0.0)), f.x),
                   mix(maxyGapHash(cell + vec3(0.0, 1.0, 0.0)), maxyGapHash(cell + vec3(1.0, 1.0, 0.0)), f.x), f.y),
               mix(mix(maxyGapHash(cell + vec3(0.0, 0.0, 1.0)), maxyGapHash(cell + vec3(1.0, 0.0, 1.0)), f.x),
                   mix(maxyGapHash(cell + vec3(0.0, 1.0, 1.0)), maxyGapHash(cell + vec3(1.0, 1.0, 1.0)), f.x), f.y), f.z);
}

// Fog density at pos, gapDistance blocks from a gap: full at the gap, none past a flowing transition
// width of 12..36 blocks (median 24 = 1.5 sections), matching MaxY's GapFog exactly.
float maxyGapFade(vec3 pos, float gapDistance)
{
    if (gapDistance >= 36.0)
    {
        return 0.0;
    }
    vec3 world = pos + uDhGapCamera;
    float flow = uDhGapSize.w;
    float n = 0.65 * maxyGapNoise(world / 20.0 + vec3(0.11, 0.04, 0.07) * flow)
            + 0.35 * maxyGapNoise(world / 7.0  - vec3(0.05, 0.13, 0.09) * flow);
    return 1.0 - smoothstep(0.0, 24.0 * (0.5 + n), gapDistance);
}

// Evaluates both the ray-marched volumetric fog bodies (R channel) along the camera->pos ray
// and the local surface fade around void edges (G channel), returning vec2(body, around).
vec2 maxyGapBodyAndAround(vec3 pos)
{
    if (uDhGapOrigin.w <= 0.0)
    {
        return vec2(0.0);
    }
    float around = maxyGapFade(pos, maxyGapDistance(pos).g);
    float len = length(pos);
    vec3 dir = pos / max(len, 0.001);

    // Clip the line of sight to the 3D field's AABB: outside it no gap is near.
    vec3 inv = 1.0 / mix(vec3(1.0e-6), dir, greaterThan(abs(dir), vec3(1.0e-6)));
    vec3 t0 = uDhGapOrigin.xyz * inv;
    vec3 t1 = (uDhGapOrigin.xyz + uDhGapSize.xyz) * inv;
    vec3 tNear = min(t0, t1);
    vec3 tFar = max(t0, t1);
    float t = max(max(tNear.x, tNear.y), max(tNear.z, 0.0));
    float end = min(min(tFar.x, tFar.y), min(tFar.z, len));

    float depth = 0.0;
    for (int i = 0; i < 96 && t < end && depth < 8.0; i++)
    {
        float d = maxyGapDistance(dir * t).r;
        if (d >= 44.0)
        {
            // Past the widest transition: sphere-trace skip toward the nearest fog body.
            t += d - 40.0;
            continue;
        }
        float a = maxyGapFade(dir * t, d);
        // Half a unit of optical depth per block inside the body: a missing section is opaque.
        depth += a * a * a * 0.5 * min(2.0, end - t);
        t += 2.0;
    }
    float body = 1.0 - exp(-depth);
    return vec2(body, around);
}

/** 
 * this method is shared across several shaders,
 * if updated, make sure to update the other versions as well.
 */
vec3 calcViewPosition(float fragmentDepth, mat4 invMvmProj)
{
    // normalized device coordinates
    vec4 ndc = vec4(texCoord.xy, fragmentDepth, 1.0);
    if (uDepthIsZeroToPositiveOne)
    {
        // Z already in [0,1], don't remap
        ndc.xy = ndc.xy * 2.0 - 1.0;
    }
    else
    {
        // UV [0,1] -> NDC [-1,+1]
        ndc.xyz = ndc.xyz * 2.0 - 1.0;
    }

    vec4 eyeCoord = invMvmProj * ndc;
    return eyeCoord.xyz / eyeCoord.w;
}

/**
 * Combines per-surface cross-section fog (carried in dhColor.a, covering exposed vertical cut walls
 * and far-range surfaces beyond the 3D field) with MaxY's 3D volumetric ray-marched GapFog.
 */
void main() 
{
    // includes both the vanilla chunks as well as DH
    vec4 combinedMcDhColor = texture(uMcColorTexture, texCoord);
    // just the DH render pass
    vec4 dhColor = texture(uDhColorTexture, texCoord);

    float dhFragmentDepth = texture(uDhDepthTexture, texCoord).r;
    vec3 dhVertexWorldPos = calcViewPosition(dhFragmentDepth, uDhInvMvmProj);

    // ignore anything that DH hasn't drawn to
    if (dhColor.a == 0.0f)
    {
        // if not done vanilla clouds will render incorrectly at night
        dhColor = combinedMcDhColor;
    }
    else
    {
        float terrainFog = 0.0;
        if (dhColor.a < 0.999f)
        {
            float crossKeep = clamp((dhColor.a - 0.006f) / 0.994f, 0.0f, 1.0f);
            terrainFog = 1.0 - crossKeep;
        }

        float totalFog = terrainFog;
        if (terrainFog < 0.999 && uDhGapOrigin.w > 0.0)
        {
            vec2 gap = maxyGapBodyAndAround(dhVertexWorldPos);
            float surfaceFog = max(terrainFog, gap.y);
            totalFog = 1.0 - (1.0 - gap.x) * (1.0 - surfaceFog);
        }

        if (totalFog > 0.001)
        {
            dhColor.rgb = mix(dhColor.rgb, combinedMcDhColor.rgb, totalFog);
        }
    }
    
    
    float dhFragmentDistance = length(dhVertexWorldPos.xzy);
    
    
    float startFade = uEndFadeBlockDistance;
    float endFade = uStartFadeBlockDistance;
    
    // Smoothly transition between combinedMcDhColor and uDhColorTexture
    // as the depth increases from the camera
    float fadeStep = smoothstep(startFade, endFade, dhFragmentDistance);
    fragColor = mix(combinedMcDhColor, dhColor, fadeStep);
    fragColor.a = 1.0;
    
}
