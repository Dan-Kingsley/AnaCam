package net.sourceforge.opencamera.cameracontroller;

import java.nio.ShortBuffer;

/** Automatic tone mapping for maximum resolution photos.
 *  <p>
 *  A plain linear-to-sRGB conversion of the RAW data looks dark and flat compared with what the camera's normal pipeline produces: the
 *  sensor is exposed to protect the highlights, and the shadows are left for the processing to lift. This does that: it measures the
 *  scene's overall brightness and sets the exposure to suit, and then applies a smooth, low-resolution gain map that lifts the
 *  shadows (and holds back the highlights) by an amount that depends on how bright the surrounding area is. Because the gain varies slowly,
 *  fine detail and local contrast aren't flattened, and there are no hard halos. Highlights are finally rolled off with a soft knee
 *  instead of clipping.
 */
class MaxResTone {
    /** How strongly to lift shadows, etc. */
    static class Settings {
        final float strength_shadow; // 0 = shadows get no extra lift beyond the global exposure; 1 = fully flatten dark regions
        final float strength_highlight; // likewise for holding back bright regions
        final float target; // the brightness (linear) the scene's average is brought to
        final float exposure_max; // the most the scene may be brightened overall
        final float gain_local_max; // the most the local gain map may brighten a region
        final float gain_total_max; // the most any region may be brightened in total (limits noise amplification)
        final float contrast; // 0..1: strength of the S-curve applied to the final (sRGB) values
        final float black; // sRGB value (0..1) that is clipped to black, to keep the shadows deep

        Settings(float strength_shadow, float strength_highlight, float target, float exposure_max, float gain_local_max, float gain_total_max, float contrast, float black) {
            this.strength_shadow = strength_shadow;
            this.strength_highlight = strength_highlight;
            this.target = target;
            this.exposure_max = exposure_max;
            this.gain_local_max = gain_local_max;
            this.gain_total_max = gain_total_max;
            this.contrast = contrast;
            this.black = black;
        }
    }

    static final Settings STANDARD = new Settings(0.2f, 0.4f, 0.2f, 6.0f, 4.0f, 8.0f, 0.85f, 0.03f);
    static final Settings DRO = new Settings(0.25f, 0.5f, 0.2f, 6.0f, 4.0f, 8.0f, 0.85f, 0.03f);
    static final Settings HDR = new Settings(0.2f, 0.4f, 0.2f, 6.0f, 4.0f, 10.0f, 0.85f, 0.03f);

    private static final float EXPOSURE_MIN = 0.8f;
    private static final float DIM_KEY = 0.06f;
    private static final float WHITE = 0.96f; // brightest output value, as the camera app rarely produces pure white
    private static final float KNEE = 0.3f;
    private static final float SHOULDER_MAX = 8.0f; // values above this (after gain) all map to white
    private static final int SHOULDER_SIZE = 4096;
    private static final float [] shoulder = new float[SHOULDER_SIZE + 1];
    static {
        for(int i=0;i<=SHOULDER_SIZE;i++) {
            float x = KNEE + (SHOULDER_MAX - KNEE) * i / SHOULDER_SIZE;
            shoulder[i] = KNEE + (1.0f - KNEE) * (float)Math.tanh((x - KNEE) / (1.0f - KNEE));
        }
    }

    /** Rolls off values above the knee smoothly towards 1.0 (and leaves values below it alone). */
    static float shoulder(float x) {
        if( x <= KNEE )
            return x;
        if( x >= SHOULDER_MAX )
            return 1.0f;
        return shoulder[(int)((x - KNEE) * (SHOULDER_SIZE / (SHOULDER_MAX - KNEE)))];
    }

    /** The gain to apply, on a coarse grid (each cell covering "cell" x "cell" pixels). */
    static class Map {
        int cell;
        int gw, gh;
        float [] gain;

        /** The gain at the given pixel, by bilinear interpolation. */
        // (see developRows, which does this incrementally)
    }

    /** Analyses the image and builds the gain map.
     * @param lut Raw value to normalised, white balanced value, for each position in the 2x2 cell (see MaxResJpeg).
     */
    static Map build(ShortBuffer src, int width, int height, int [] pattern, float [][] lut, float [] ccm, Settings settings) {
        Map map = new Map();
        int cell = Math.max(8, ((width / 256) + 1) & ~1);
        map.cell = cell;
        map.gw = Math.max(1, width / cell);
        map.gh = Math.max(1, height / cell);
        final int gw = map.gw, gh = map.gh;
        final int lut_max = lut[0].length - 1;
        final int n = 6; // samples (2x2 Bayer cells) per axis per grid cell
        float [] y_cell = new float[gw * gh];
        // positions in the 2x2 cell of the red, blue, and the two greens
        int pos_r = 0, pos_b = 0, pos_g0 = -1, pos_g1 = 0;
        for(int pos=0;pos<4;pos++) {
            if( pattern[pos] == 0 )
                pos_r = pos;
            else if( pattern[pos] == 2 )
                pos_b = pos;
            else if( pos_g0 < 0 )
                pos_g0 = pos;
            else
                pos_g1 = pos;
        }
        final float m0 = ccm[0], m1 = ccm[1], m2 = ccm[2], m3 = ccm[3], m4 = ccm[4], m5 = ccm[5], m6 = ccm[6], m7 = ccm[7], m8 = ccm[8];
        for(int cy=0;cy<gh;cy++) {
            for(int cx=0;cx<gw;cx++) {
                double sum = 0.0;
                int count = 0;
                for(int sy=0;sy<n;sy++) {
                    int y = (cy * cell + (sy * cell) / n) & ~1;
                    if( y + 1 >= height )
                        continue;
                    for(int sx=0;sx<n;sx++) {
                        int x = (cx * cell + (sx * cell) / n) & ~1;
                        if( x + 1 >= width )
                            continue;
                        float r = sample(src, width, y, x, pos_r, lut, lut_max);
                        float b = sample(src, width, y, x, pos_b, lut, lut_max);
                        float g = 0.5f * (sample(src, width, y, x, pos_g0, lut, lut_max) + sample(src, width, y, x, pos_g1, lut, lut_max));
                        float lr = m0 * r + m1 * g + m2 * b;
                        float lg = m3 * r + m4 * g + m5 * b;
                        float lb = m6 * r + m7 * g + m8 * b;
                        sum += Math.max(0.0f, 0.2126f * lr + 0.7152f * lg + 0.0722f * lb);
                        count++;
                    }
                }
                y_cell[cy * gw + cx] = count > 0 ? (float)(sum / count) : 0.0f;
            }
        }
        // log luminance, and the scene's "key" (geometric mean, ignoring black and clipped areas)
        float [] log_y = new float[gw * gh];
        double key_sum = 0.0;
        int key_count = 0;
        for(int i=0;i<log_y.length;i++) {
            float y = y_cell[i];
            log_y[i] = (float)Math.log(Math.max(y, 1.0e-4f));
            if( y > 0.003f && y < 0.9f ) {
                key_sum += log_y[i];
                key_count++;
            }
        }
        float key = key_count > 0 ? (float)Math.exp(key_sum / key_count) : 0.18f;
        // dim scenes are brightened less, so they keep their mood (like the camera app) and don't amplify so much noise
        float target = settings.target;
        if( key < DIM_KEY )
            target *= (float)Math.pow(key / DIM_KEY, 0.3);
        float exposure = Math.min(settings.exposure_max, Math.max(EXPOSURE_MIN, target / key));
        // the "base" brightness: a heavily blurred version, so the gain varies slowly
        float [] blurred = blur(log_y, gw, gh, Math.max(1.0f, gw / 40.0f));
        map.gain = new float[gw * gh];
        for(int i=0;i<blurred.length;i++) {
            float base = (float)Math.exp(blurred[i]);
            float ratio = base / key;
            float local = (float)Math.pow(ratio, ratio < 1.0f ? -settings.strength_shadow : -settings.strength_highlight);
            local = Math.min(settings.gain_local_max, Math.max(0.1f, local));
            map.gain[i] = Math.min(settings.gain_total_max, exposure * local);
        }
        return map;
    }

    /** Applies the S-curve and black point to an sRGB value in [0,1]. */
    static float finish(float z, Settings settings) {
        float smooth = z * z * (3.0f - 2.0f * z);
        z += settings.contrast * (smooth - z);
        z = (z - settings.black) / (1.0f - settings.black);
        z = z < 0.0f ? 0.0f : (z > 1.0f ? 1.0f : z);
        return z * WHITE;
    }

    private static float sample(ShortBuffer src, int width, int y, int x, int pos, float [][] lut, int lut_max) {
        int yy = y + (pos >> 1);
        int xx = x + (pos & 1);
        int v = src.get(yy * width + xx) & 0xFFFF;
        return lut[pos][v > lut_max ? lut_max : v];
    }

    /** Separable Gaussian blur (clamped at the edges). */
    private static float [] blur(float [] in, int w, int h, float sigma) {
        int radius = Math.max(1, (int)Math.ceil(sigma * 3.0f));
        float [] kernel = new float[radius * 2 + 1];
        float total = 0.0f;
        for(int i=-radius;i<=radius;i++) {
            kernel[i + radius] = (float)Math.exp(-0.5 * i * i / (sigma * sigma));
            total += kernel[i + radius];
        }
        for(int i=0;i<kernel.length;i++)
            kernel[i] /= total;
        float [] tmp = new float[w * h];
        for(int y=0;y<h;y++) {
            for(int x=0;x<w;x++) {
                float sum = 0.0f;
                for(int k=-radius;k<=radius;k++) {
                    int xx = Math.min(w - 1, Math.max(0, x + k));
                    sum += kernel[k + radius] * in[y * w + xx];
                }
                tmp[y * w + x] = sum;
            }
        }
        float [] out = new float[w * h];
        for(int y=0;y<h;y++) {
            for(int x=0;x<w;x++) {
                float sum = 0.0f;
                for(int k=-radius;k<=radius;k++) {
                    int yy = Math.min(h - 1, Math.max(0, y + k));
                    sum += kernel[k + radius] * tmp[yy * w + x];
                }
                out[y * w + x] = sum;
            }
        }
        return out;
    }
}
