package net.sourceforge.opencamera.looks;

/** A "Look": a 3D LUT plus a few simple tone parameters, applied on top of the normal image processing when a photo is saved
 *  (and, on Android 13+, to the viewfinder). See LookManager for importing and storing looks.
 */
public class Look {
    public final String id;
    public final String name; // as shown to the user (may include emoji)
    public final long created_ms;
    public final float intensity; // 0..1: how much of the LUT to apply
    public final float contrast; // 1.0 for none
    public final float exposure_ev; // 0 for none
    public final int size; // LUT is size x size x size
    /** The LUT, as RGB triples, with red varying fastest (as in a .cube file), values 0..1.
     */
    public final float [] lut;

    private float [] tone_table;

    public Look(String id, String name, long created_ms, float intensity, float contrast, float exposure_ev, int size, float [] lut) {
        this.id = id;
        this.name = name;
        this.created_ms = created_ms;
        this.intensity = intensity;
        this.contrast = contrast;
        this.exposure_ev = exposure_ev;
        this.size = size;
        this.lut = lut;
    }

    /** A filename suffix identifying the look, e.g. "_Blue_Vibrant".
     */
    public String fileSuffix() {
        StringBuilder sb = new StringBuilder();
        for(int i=0;i<name.length();) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            if( Character.isLetterOrDigit(cp) )
                sb.appendCodePoint(cp);
            else if( cp == '-' || cp == '_' || cp == ' ' ) {
                if( sb.length() > 0 && sb.charAt(sb.length()-1) != '_' )
                    sb.append('_');
            }
        }
        while( sb.length() > 0 && sb.charAt(sb.length()-1) == '_' )
            sb.setLength(sb.length()-1);
        if( sb.length() == 0 )
            sb.append("Look");
        return "_" + sb;
    }

    /** Maps an 8 bit-normalised value (0..1, gamma encoded) through the exposure and contrast adjustments (applied before the LUT).
     */
    static float tone(float v, float exposure_ev, float contrast) {
        if( exposure_ev != 0.0f ) {
            double lin = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
            lin *= Math.pow(2.0, exposure_ev);
            lin = Math.min(1.0, Math.max(0.0, lin));
            v = (float)(lin <= 0.0031308 ? 12.92 * lin : 1.055 * Math.pow(lin, 1.0 / 2.4) - 0.055);
        }
        if( contrast != 1.0f ) {
            float c = Math.min(1.2f, Math.max(0.8f, contrast));
            float d = 2.0f * v - 1.0f;
            float d2 = d * d;
            // an S curve about mid grey which fades out towards black and white (so doesn't clip)
            v = v + (c - 1.0f) * (v - 0.5f) * (1.0f - d2 * d2);
        }
        return Math.min(1.0f, Math.max(0.0f, v));
    }

    /** 256 entries: the tone adjustment for each 8 bit value.
     */
    public synchronized float [] toneTable() {
        if( tone_table == null ) {
            float [] t = new float[256];
            for(int i=0;i<256;i++)
                t[i] = tone(i / 255.0f, exposure_ev, contrast);
            tone_table = t;
        }
        return tone_table;
    }
}
