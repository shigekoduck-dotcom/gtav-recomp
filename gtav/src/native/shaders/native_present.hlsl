// gtav - native renderer: present scalers (guest front buffer -> swap chain), --gtav_native_scaler.
// Same pipeline layout and push constants as native_blit.hlsl (texture heap in set 0, samplers in
// set 3, descriptor indices as push constants); drawn with native_blit.hlsl's VSMain over the
// present viewport, so uv runs 0..1 across the picture.
//   Mode 0  bilinear (as PSMain in native_blit.hlsl)
//   Mode 1  nearest
//   Mode 2  AMD FidelityFX Super Resolution 1 EASU (edge-adaptive upscaling; ffx_fsr1.h, MIT,
//           fsr1/license.txt), single pass straight into the swap chain
//   Mode 3  bilinear with contrast-adaptive sharpening (Scale = sharpness, 0..1)
// The scalers follow 5Pocket-enhanced's presenter options (Scaler: FSR 1 / Bicubic / Nearest, FSR
// sharpness; GPL-3.0-or-later), reimplemented here for this renderer.

struct PushConstants {
    uint TextureIndex;
    uint SamplerIndex;
    int2 SourceMinusDest;  // unused here
    float Scale;           // Mode 3: sharpness 0..1
    uint Mode;
};

[[vk::push_constant]] ConstantBuffer<PushConstants> g_Push;
Texture2D<float4> g_Textures[] : register(t0, space0);
SamplerState g_Samplers[] : register(s0, space3);

#define A_GPU 1
#define A_HLSL 1
#include "fsr1/ffx_a.h"
#define FSR_EASU_F 1
#include "fsr1/ffx_fsr1.h"

AF4 FsrEasuRF(AF2 p) { return g_Textures[g_Push.TextureIndex].GatherRed(g_Samplers[g_Push.SamplerIndex], p); }
AF4 FsrEasuGF(AF2 p) { return g_Textures[g_Push.TextureIndex].GatherGreen(g_Samplers[g_Push.SamplerIndex], p); }
AF4 FsrEasuBF(AF2 p) { return g_Textures[g_Push.TextureIndex].GatherBlue(g_Samplers[g_Push.SamplerIndex], p); }

float3 Bilinear(float2 uv) {
    return g_Textures[g_Push.TextureIndex].SampleLevel(g_Samplers[g_Push.SamplerIndex], uv, 0).rgb;
}

float4 PSPresent(float4 position : SV_Position, float2 uv : TEXCOORD0) : SV_Target {
    float2 source_size;
    g_Textures[g_Push.TextureIndex].GetDimensions(source_size.x, source_size.y);
    // The viewport's size in pixels: uv advances by 1/size per pixel.
    float2 dest_size = round(1.0 / abs(float2(ddx(uv.x), ddy(uv.y))));
    if (g_Push.Mode == 1) {
        int2 texel = int2(min(uv * source_size, source_size - 1.0));
        return float4(g_Textures[g_Push.TextureIndex].Load(int3(texel, 0)).rgb, 1.0);
    }
    if (g_Push.Mode == 2) {
        AU4 con0, con1, con2, con3;
        FsrEasuCon(con0, con1, con2, con3, source_size.x, source_size.y, source_size.x, source_size.y,
                   dest_size.x, dest_size.y);
        AF3 c;
        FsrEasuF(c, AU2(min(uv * dest_size, dest_size - 1.0)), con0, con1, con2, con3);
        return float4(c, 1.0);
    }
    float3 c = Bilinear(uv);
    if (g_Push.Mode == 3 && g_Push.Scale > 0.0) {
        // Contrast-adaptive sharpening on a cross of source texels around the sample (the CAS / RCAS
        // idea: sharpen less where the neighbourhood is already near black or white, so no halos).
        float2 t = 1.0 / source_size;
        float3 n = Bilinear(uv + float2(0.0, -t.y));
        float3 s = Bilinear(uv + float2(0.0, t.y));
        float3 w = Bilinear(uv + float2(-t.x, 0.0));
        float3 e = Bilinear(uv + float2(t.x, 0.0));
        float3 mn = min(c, min(min(n, s), min(w, e)));
        float3 mx = max(c, max(max(n, s), max(w, e)));
        float3 amp = sqrt(saturate(min(mn, 1.0 - mx) / max(mx, 1.0 / 65536.0)));
        float peak = -1.0 / lerp(8.0, 5.0, saturate(g_Push.Scale));
        float3 wgt = amp * peak;
        c = saturate((c + (n + s + w + e) * wgt) / (1.0 + 4.0 * wgt));
    }
    return float4(c, 1.0);
}
