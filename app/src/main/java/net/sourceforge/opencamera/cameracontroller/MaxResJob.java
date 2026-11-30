package net.sourceforge.opencamera.cameracontroller;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.location.Location;
import android.os.Build;
import android.util.Pair;
import android.util.Rational;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

/** A maximum resolution photo that has been captured, and is waiting to be processed (turned into a JPEG and/or DNG and saved).
 *  <p>
 *  When the shutter is pressed, the (packed) RAW data is written straight to a file, together with this record (as JSON) holding
 *  everything needed to finish the job later - camera calibration, the capture result values, and the options that applied when
 *  the photo was taken. So processing doesn't depend on the camera, or the activity, still being around - it can happen in a
 *  background service, and survives the app being closed.
 */
public class MaxResJob {
    public String id;
    public long created_ms;

    // the stored RAW data
    public int width;
    public int height;
    public int format; // ImageFormat.RAW10 or ImageFormat.RAW_SENSOR
    public int row_stride;
    public int cfa;
    public int remosaic_mode;

    // sensor
    public int [] black_level = new int[]{0, 0, 0, 0}; // raster order of the 2x2 cell
    /** The black level of this frame (SENSOR_DYNAMIC_BLACK_LEVEL, which varies with gain and temperature), if the camera reported it. */
    public float [] black_level_dyn;

    /** The black level to use for the given position in the 2x2 cell (raster order). */
    public float blackLevel(int pos) {
        if( black_level_dyn != null && black_level_dyn.length >= 4 && black_level_dyn[pos] > 0.0f )
            return black_level_dyn[pos];
        return black_level[pos];
    }
    public int white_level = 1023;

    // for developing the JPEG
    public float [] wb_gains = new float[]{1, 1, 1, 1}; // R, G_even, G_odd, B
    public float [] ccm = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}; // row-major, white balanced sensor RGB to linear sRGB

    // for the DNG
    public double [] color_matrix1;
    public double [] color_matrix2;
    public double [] calibration1;
    public double [] calibration2;
    public double [] forward_matrix1;
    public double [] forward_matrix2;
    public int illuminant1 = -1; // -1 for not present
    public int illuminant2 = -1;
    public double [] as_shot_neutral;
    public double [] noise_profile; // for R, G, B

    // image metadata
    public int orientation = 1; // TIFF/EXIF orientation
    public String make = Build.MANUFACTURER;
    public String model = Build.MODEL;
    public boolean has_location;
    public double latitude;
    public double longitude;
    public boolean has_altitude;
    public double altitude;
    public long exposure_time_ns;
    public int iso;
    public float f_number;
    public float focal_length;

    // options
    public int jpeg_quality = 90;
    public boolean want_jpeg = true;
    public boolean want_dng = false;
    public float desqueeze = 1.0f;
    public String suffix = ""; // filename suffix (e.g., for photos in a burst)

    // multi-frame photos: photos taken together (HDR, noise reduction, bracketing, bursts) have the same group_id
    public static final int MERGE_NONE = 0; // each frame is processed and saved separately
    public static final int MERGE_HDR = 1; // frames with different exposures are merged into one HDR photo
    public static final int MERGE_NR = 2; // frames with the same exposure are merged into one, less noisy, photo
    public static final int MERGE_DRO = 3; // single frame, with its shadows lifted
    public String group_id = "";
    public int group_size = 1;
    public int group_index;
    public int merge_mode = MERGE_NONE;
    public String look_id = ""; // the look (see the looks package) selected when the photo was taken, or empty for none

    /** For DNGs of merged frames, whose brightness has been scaled to fit in 16 bits (NaN if not present).
     */
    public double baseline_exposure = Double.NaN;

    // progress, so that nothing is saved twice if processing is interrupted and resumed
    public boolean jpeg_done;
    public boolean dng_done;
    public int attempts;

    public MaxResJob() {
    }

    public File rawFile(File queue_dir) {
        return new File(queue_dir, id + ".raw");
    }

    public File jsonFile(File queue_dir) {
        return new File(queue_dir, id + ".json");
    }

    /** Collects the data for a job from the camera's characteristics and the capture result.
     * @param chars  Characteristics of the camera the RAW image came from.
     * @param result The capture result for the image.
     * @param cfa    Colour filter arrangement of the (remosaiced, if necessary) pixel data.
     */
    public static MaxResJob fromCapture(String id, CameraCharacteristics chars, CaptureResult result, int width, int height, int format, int row_stride, int cfa, Location location) {
        MaxResJob job = new MaxResJob();
        job.id = id;
        job.created_ms = System.currentTimeMillis();
        job.width = width;
        job.height = height;
        job.format = format;
        job.row_stride = row_stride;
        job.cfa = cfa;
        Integer white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if( white != null )
            job.white_level = white;
        BlackLevelPattern pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        if( pattern != null ) {
            for(int y=0;y<2;y++) {
                for(int x=0;x<2;x++) {
                    job.black_level[y*2 + x] = pattern.getOffsetForIndex(x, y);
                }
            }
        }
        float [] dyn = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if( dyn != null && dyn.length >= 4 )
            job.black_level_dyn = new float[]{dyn[0], dyn[1], dyn[2], dyn[3]};
        RggbChannelVector gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        if( gains != null )
            job.wb_gains = new float[]{gains.getRed(), gains.getGreenEven(), gains.getGreenOdd(), gains.getBlue()};
        ColorSpaceTransform transform = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        double [] ccm = elements(transform);
        if( ccm != null ) {
            for(int i=0;i<9;i++)
                job.ccm[i] = (float)ccm[i];
        }
        job.color_matrix1 = elements(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1));
        job.color_matrix2 = elements(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2));
        job.calibration1 = elements(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1));
        job.calibration2 = elements(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2));
        job.forward_matrix1 = elements(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1));
        job.forward_matrix2 = elements(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2));
        Integer illuminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1);
        if( illuminant1 != null )
            job.illuminant1 = illuminant1;
        Byte illuminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);
        if( illuminant2 != null )
            job.illuminant2 = illuminant2 & 0xFF;
        Rational [] neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        if( neutral != null && neutral.length == 3 ) {
            job.as_shot_neutral = new double[]{ neutral[0].doubleValue(), neutral[1].doubleValue(), neutral[2].doubleValue() };
        }
        Pair<Double, Double> [] noise = result.get(CaptureResult.SENSOR_NOISE_PROFILE);
        int [] pattern_colours = MaxResJpeg.bayerPattern(cfa);
        if( noise != null && noise.length >= 4 && pattern_colours != null ) {
            // one (S, O) pair for each position of the 2x2 cell: combine into R, G, B (averaging the greens)
            double [] s = new double[3];
            double [] o = new double[3];
            int [] n = new int[3];
            for(int pos=0;pos<4;pos++) {
                int colour = pattern_colours[pos];
                s[colour] += noise[pos].first;
                o[colour] += noise[pos].second;
                n[colour]++;
            }
            job.noise_profile = new double[6];
            for(int c=0;c<3;c++) {
                job.noise_profile[c*2] = n[c] > 0 ? s[c] / n[c] : 0.0;
                job.noise_profile[c*2 + 1] = n[c] > 0 ? o[c] / n[c] : 0.0;
            }
        }
        if( location != null ) {
            job.has_location = true;
            job.latitude = location.getLatitude();
            job.longitude = location.getLongitude();
            job.has_altitude = location.hasAltitude();
            job.altitude = location.getAltitude();
        }
        Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if( exposure != null )
            job.exposure_time_ns = exposure;
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if( iso != null )
            job.iso = iso;
        Float aperture = result.get(CaptureResult.LENS_APERTURE);
        if( aperture != null )
            job.f_number = aperture;
        Float focal = result.get(CaptureResult.LENS_FOCAL_LENGTH);
        if( focal != null )
            job.focal_length = focal;
        return job;
    }

    private static double [] elements(ColorSpaceTransform transform) {
        if( transform == null )
            return null;
        Rational [] elements = new Rational[9];
        transform.copyElements(elements, 0);
        double [] result = new double[9];
        for(int i=0;i<9;i++)
            result[i] = elements[i].doubleValue();
        return result;
    }

    /** A copy (so that fields can be changed without affecting the original).
     */
    public MaxResJob copy() {
        try {
            return fromJson(toJson());
        }
        catch(JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // JSON

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("created_ms", created_ms);
        o.put("width", width);
        o.put("height", height);
        o.put("format", format);
        o.put("row_stride", row_stride);
        o.put("cfa", cfa);
        o.put("remosaic_mode", remosaic_mode);
        o.put("black_level", ints(black_level));
        if( black_level_dyn != null )
            o.put("black_level_dyn", floats(black_level_dyn));
        o.put("white_level", white_level);
        o.put("wb_gains", floats(wb_gains));
        o.put("ccm", floats(ccm));
        putDoubles(o, "color_matrix1", color_matrix1);
        putDoubles(o, "color_matrix2", color_matrix2);
        putDoubles(o, "calibration1", calibration1);
        putDoubles(o, "calibration2", calibration2);
        putDoubles(o, "forward_matrix1", forward_matrix1);
        putDoubles(o, "forward_matrix2", forward_matrix2);
        o.put("illuminant1", illuminant1);
        o.put("illuminant2", illuminant2);
        putDoubles(o, "as_shot_neutral", as_shot_neutral);
        putDoubles(o, "noise_profile", noise_profile);
        o.put("orientation", orientation);
        o.put("make", make);
        o.put("model", model);
        o.put("has_location", has_location);
        o.put("latitude", latitude);
        o.put("longitude", longitude);
        o.put("has_altitude", has_altitude);
        o.put("altitude", altitude);
        o.put("exposure_time_ns", exposure_time_ns);
        o.put("iso", iso);
        o.put("f_number", f_number);
        o.put("focal_length", focal_length);
        o.put("jpeg_quality", jpeg_quality);
        o.put("want_jpeg", want_jpeg);
        o.put("want_dng", want_dng);
        o.put("desqueeze", desqueeze);
        o.put("suffix", suffix);
        o.put("group_id", group_id);
        o.put("group_size", group_size);
        o.put("group_index", group_index);
        o.put("merge_mode", merge_mode);
        o.put("look_id", look_id);
        if( !Double.isNaN(baseline_exposure) )
            o.put("baseline_exposure", baseline_exposure);
        o.put("jpeg_done", jpeg_done);
        o.put("dng_done", dng_done);
        o.put("attempts", attempts);
        return o;
    }

    public static MaxResJob fromJson(JSONObject o) throws JSONException {
        MaxResJob job = new MaxResJob();
        job.id = o.getString("id");
        job.created_ms = o.getLong("created_ms");
        job.width = o.getInt("width");
        job.height = o.getInt("height");
        job.format = o.getInt("format");
        job.row_stride = o.getInt("row_stride");
        job.cfa = o.getInt("cfa");
        job.remosaic_mode = o.getInt("remosaic_mode");
        job.black_level = readInts(o.getJSONArray("black_level"));
        if( o.has("black_level_dyn") )
            job.black_level_dyn = readFloats(o.getJSONArray("black_level_dyn"));
        job.white_level = o.getInt("white_level");
        job.wb_gains = readFloats(o.getJSONArray("wb_gains"));
        job.ccm = readFloats(o.getJSONArray("ccm"));
        job.color_matrix1 = readDoubles(o, "color_matrix1");
        job.color_matrix2 = readDoubles(o, "color_matrix2");
        job.calibration1 = readDoubles(o, "calibration1");
        job.calibration2 = readDoubles(o, "calibration2");
        job.forward_matrix1 = readDoubles(o, "forward_matrix1");
        job.forward_matrix2 = readDoubles(o, "forward_matrix2");
        job.illuminant1 = o.optInt("illuminant1", -1);
        job.illuminant2 = o.optInt("illuminant2", -1);
        job.as_shot_neutral = readDoubles(o, "as_shot_neutral");
        job.noise_profile = readDoubles(o, "noise_profile");
        job.orientation = o.optInt("orientation", 1);
        job.make = o.optString("make", Build.MANUFACTURER);
        job.model = o.optString("model", Build.MODEL);
        job.has_location = o.optBoolean("has_location", false);
        job.latitude = o.optDouble("latitude", 0.0);
        job.longitude = o.optDouble("longitude", 0.0);
        job.has_altitude = o.optBoolean("has_altitude", false);
        job.altitude = o.optDouble("altitude", 0.0);
        job.exposure_time_ns = o.optLong("exposure_time_ns", 0L);
        job.iso = o.optInt("iso", 0);
        job.f_number = (float)o.optDouble("f_number", 0.0);
        job.focal_length = (float)o.optDouble("focal_length", 0.0);
        job.jpeg_quality = o.optInt("jpeg_quality", 90);
        job.want_jpeg = o.optBoolean("want_jpeg", true);
        job.want_dng = o.optBoolean("want_dng", false);
        job.desqueeze = (float)o.optDouble("desqueeze", 1.0);
        job.suffix = o.optString("suffix", "");
        job.group_id = o.optString("group_id", "");
        job.group_size = o.optInt("group_size", 1);
        job.group_index = o.optInt("group_index", 0);
        job.merge_mode = o.optInt("merge_mode", MERGE_NONE);
        job.look_id = o.optString("look_id", "");
        job.baseline_exposure = o.has("baseline_exposure") ? o.optDouble("baseline_exposure", Double.NaN) : Double.NaN;
        job.jpeg_done = o.optBoolean("jpeg_done", false);
        job.dng_done = o.optBoolean("dng_done", false);
        job.attempts = o.optInt("attempts", 0);
        return job;
    }

    private static JSONArray ints(int [] values) throws JSONException {
        JSONArray a = new JSONArray();
        for(int v : values)
            a.put(v);
        return a;
    }

    private static JSONArray floats(float [] values) throws JSONException {
        JSONArray a = new JSONArray();
        for(float v : values)
            a.put((double)v);
        return a;
    }

    private static void putDoubles(JSONObject o, String key, double [] values) throws JSONException {
        if( values == null )
            return;
        JSONArray a = new JSONArray();
        for(double v : values)
            a.put(v);
        o.put(key, a);
    }

    private static int [] readInts(JSONArray a) throws JSONException {
        int [] result = new int[a.length()];
        for(int i=0;i<result.length;i++)
            result[i] = a.getInt(i);
        return result;
    }

    private static float [] readFloats(JSONArray a) throws JSONException {
        float [] result = new float[a.length()];
        for(int i=0;i<result.length;i++)
            result[i] = (float)a.getDouble(i);
        return result;
    }

    private static double [] readDoubles(JSONObject o, String key) throws JSONException {
        JSONArray a = o.optJSONArray(key);
        if( a == null )
            return null;
        double [] result = new double[a.length()];
        for(int i=0;i<result.length;i++)
            result[i] = a.getDouble(i);
        return result;
    }
}
