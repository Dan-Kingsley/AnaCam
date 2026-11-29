package net.sourceforge.opencamera.looks;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.util.Log;
import android.view.View;

/** Shows the selected look in the viewfinder, by putting a GPU shader (AGSL, so Android 13+) on the camera preview view.
 *  The saved photo is processed separately (see LookApplier), using the same LUT and tone adjustment.
 */
public class LookPreview {
    private static final String TAG = "LookPreview";

    private static final String SHADER =
            "uniform shader input;\n" +
            "uniform shader lut;\n" +
            "uniform shader tone;\n" +
            "uniform float n;\n" +
            "uniform float intensity;\n" +
            "half3 L(float r, float g, float b) {\n" +
            "    return lut.eval(float2(b * n + r + 0.5, g + 0.5)).rgb;\n" +
            "}\n" +
            "float T(float v) {\n" +
            "    return tone.eval(float2(floor(v * 255.0 + 0.5) + 0.5, 0.5)).r;\n" +
            "}\n" +
            "half4 main(float2 xy) {\n" +
            "    half4 c = input.eval(xy);\n" +
            "    float3 v = clamp(float3(c.rgb), 0.0, 1.0);\n" +
            "    float3 t = float3(T(v.r), T(v.g), T(v.b));\n" +
            "    float s = n - 1.0;\n" +
            "    float3 p = t * s;\n" +
            "    float3 f0 = min(floor(p), s - 1.0);\n" +
            "    float3 fr = p - f0;\n" +
            "    float3 f1 = f0 + 1.0;\n" +
            "    half3 c000 = L(f0.r, f0.g, f0.b);\n" +
            "    half3 c100 = L(f1.r, f0.g, f0.b);\n" +
            "    half3 c010 = L(f0.r, f1.g, f0.b);\n" +
            "    half3 c110 = L(f1.r, f1.g, f0.b);\n" +
            "    half3 c001 = L(f0.r, f0.g, f1.b);\n" +
            "    half3 c101 = L(f1.r, f0.g, f1.b);\n" +
            "    half3 c011 = L(f0.r, f1.g, f1.b);\n" +
            "    half3 c111 = L(f1.r, f1.g, f1.b);\n" +
            "    half3 a0 = mix(mix(c000, c100, half(fr.r)), mix(c010, c110, half(fr.r)), half(fr.g));\n" +
            "    half3 a1 = mix(mix(c001, c101, half(fr.r)), mix(c011, c111, half(fr.r)), half(fr.g));\n" +
            "    half3 o = mix(a0, a1, half(fr.b));\n" +
            "    o = mix(half3(t), o, half(intensity));\n" +
            "    return half4(o, c.a);\n" +
            "}\n";

    private static Look applied_look;
    private static View applied_view;

    /** Sets (or, if look is null or the device is too old, clears) the viewfinder effect.
     */
    public static void update(View view, Look look) {
        if( view == null )
            return;
        if( look == applied_look && view == applied_view )
            return;
        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ) {
            return;
        }
        try {
            if( look == null ) {
                view.setRenderEffect(null);
            }
            else {
                view.setRenderEffect(createEffect(look));
            }
            applied_look = look;
            applied_view = view;
        }
        catch(Throwable e) {
            Log.e(TAG, "failed to set viewfinder look: " + e);
        }
    }

    /** Forces the effect to be set again next time (e.g., if the view has been recreated).
     */
    public static void reset() {
        applied_look = null;
        applied_view = null;
    }

    @androidx.annotation.RequiresApi(api = Build.VERSION_CODES.TIRAMISU)
    private static RenderEffect createEffect(Look look) {
        int n = look.size;
        int [] strip = new int[n * n * n];
        for(int b=0;b<n;b++) {
            for(int g=0;g<n;g++) {
                for(int r=0;r<n;r++) {
                    int src = ((b * n + g) * n + r) * 3;
                    int ir = Math.round(look.lut[src] * 255.0f);
                    int ig = Math.round(look.lut[src + 1] * 255.0f);
                    int ib = Math.round(look.lut[src + 2] * 255.0f);
                    // x = b*n + r, y = g
                    strip[g * (n * n) + b * n + r] = 0xFF000000 | (ir << 16) | (ig << 8) | ib;
                }
            }
        }
        Bitmap lut_bitmap = Bitmap.createBitmap(strip, n * n, n, Bitmap.Config.ARGB_8888);
        float [] tone = look.toneTable();
        int [] tone_pixels = new int[256];
        for(int i=0;i<256;i++) {
            int v = Math.round(tone[i] * 255.0f);
            tone_pixels[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        Bitmap tone_bitmap = Bitmap.createBitmap(tone_pixels, 256, 1, Bitmap.Config.ARGB_8888);
        RuntimeShader shader = new RuntimeShader(SHADER);
        shader.setInputShader("lut", new BitmapShader(lut_bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        shader.setInputShader("tone", new BitmapShader(tone_bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        shader.setFloatUniform("n", (float)n);
        shader.setFloatUniform("intensity", look.intensity);
        return RenderEffect.createRuntimeShaderEffect(shader, "input");
    }
}
