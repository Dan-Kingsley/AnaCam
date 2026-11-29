package net.sourceforge.opencamera.looks;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.preference.PreferenceManager;
import android.util.Log;

import net.sourceforge.opencamera.MyDebug;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Stores the user's looks, and keeps track of which one is selected.
 *  <p>
 *  Looks are imported from .zip files containing profiles (a ".json" file for each look, naming a ".cube" LUT, in the format
 *  used by AGC Camera) and the LUTs; a ".cube" file on its own also works. They're stored in the app's private storage, one folder
 *  per look.
 */
public class LookManager {
    private static final String TAG = "LookManager";

    private static final String FOLDER = "looks";
    public static final String SELECTED_KEY = "preference_look_id";

    private static final Object lock = new Object();
    private static List<Look> looks; // null until loaded
    private static String selected_id = "";
    private static Context app_context;

    public interface Listener {
        void onLooksChanged();
    }
    private static volatile Listener listener;

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void init(Context context) {
        synchronized( lock ) {
            app_context = context.getApplicationContext();
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app_context);
            selected_id = prefs.getString(SELECTED_KEY, "");
        }
    }

    private static File folder(Context context) {
        File dir = new File(context.getFilesDir(), FOLDER);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /** The looks, in the order they were imported. Doesn't include "Default" (no look).
     */
    public static List<Look> list(Context context) {
        synchronized( lock ) {
            if( looks == null ) {
                List<Look> result = new ArrayList<>();
                File [] dirs = folder(context).listFiles();
                if( dirs != null ) {
                    for(File dir : dirs) {
                        try {
                            Look look = read(dir);
                            if( look != null )
                                result.add(look);
                        }
                        catch(Exception e) {
                            Log.e(TAG, "failed to read look " + dir.getName() + ": " + e);
                        }
                    }
                }
                Collections.sort(result, new Comparator<Look>() {
                    @Override
                    public int compare(Look a, Look b) {
                        int c = Long.compare(a.created_ms, b.created_ms);
                        return c != 0 ? c : a.name.compareTo(b.name);
                    }
                });
                looks = result;
            }
            return new ArrayList<>(looks);
        }
    }

    public static Look get(Context context, String id) {
        if( id == null || id.isEmpty() )
            return null;
        for(Look look : list(context)) {
            if( look.id.equals(id) )
                return look;
        }
        return null;
    }

    public static String getSelectedId() {
        synchronized( lock ) {
            return selected_id;
        }
    }

    /** The selected look, or null if Default (or the selected look no longer exists).
     */
    public static Look getSelected() {
        Context context;
        String id;
        synchronized( lock ) {
            context = app_context;
            id = selected_id;
        }
        if( context == null )
            return null;
        return get(context, id);
    }

    public static void select(Context context, String id) {
        synchronized( lock ) {
            selected_id = id == null ? "" : id;
            SharedPreferences.Editor editor = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext()).edit();
            editor.putString(SELECTED_KEY, selected_id);
            editor.apply();
        }
        notifyChanged();
    }

    private static void notifyChanged() {
        Listener l = listener;
        if( l != null )
            l.onLooksChanged();
    }

    public static void remove(Context context, String id) {
        synchronized( lock ) {
            File dir = new File(folder(context), id);
            File [] files = dir.listFiles();
            if( files != null ) {
                for(File file : files) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
            looks = null;
            if( id.equals(selected_id) ) {
                selected_id = "";
                SharedPreferences.Editor editor = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext()).edit();
                editor.putString(SELECTED_KEY, "");
                editor.apply();
            }
        }
        notifyChanged();
    }

    // storage

    private static Look read(File dir) throws Exception {
        File json_file = new File(dir, "look.json");
        File lut_file = new File(dir, "lut.bin");
        if( !json_file.exists() || !lut_file.exists() )
            return null;
        JSONObject o = new JSONObject(new String(readAll(new FileInputStream(json_file)), StandardCharsets.UTF_8));
        int size = o.getInt("size");
        byte [] bytes = readAll(new FileInputStream(lut_file));
        if( bytes.length != size * size * size * 3 * 4 )
            throw new IOException("bad LUT size");
        float [] lut = new float[size * size * size * 3];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(lut);
        return new Look(dir.getName(), o.getString("name"), o.optLong("created", 0), (float)o.optDouble("intensity", 1.0),
                (float)o.optDouble("contrast", 1.0), (float)o.optDouble("exposure_ev", 0.0), size, lut);
    }

    private static void write(Context context, String id, String name, long created, float intensity, float contrast, float ev, CubeParser.Cube cube) throws Exception {
        File dir = new File(folder(context), id);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        ByteBuffer buf = ByteBuffer.allocate(cube.data.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        buf.asFloatBuffer().put(cube.data);
        FileOutputStream lut_out = new FileOutputStream(new File(dir, "lut.bin"));
        try {
            lut_out.write(buf.array());
        }
        finally {
            lut_out.close();
        }
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("created", created);
        o.put("intensity", intensity);
        o.put("contrast", contrast);
        o.put("exposure_ev", ev);
        o.put("size", cube.size);
        // written last, so a look is only valid once complete
        FileOutputStream json_out = new FileOutputStream(new File(dir, "look.json"));
        try {
            json_out.write(o.toString().getBytes(StandardCharsets.UTF_8));
        }
        finally {
            json_out.close();
        }
    }

    private static byte [] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte [] buffer = new byte[1 << 16];
            int n;
            while( (n = in.read(buffer)) > 0 )
                out.write(buffer, 0, n);
            return out.toByteArray();
        }
        finally {
            in.close();
        }
    }

    private static String baseName(String path) {
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static String stripExtension(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    /** An id that's the same for the same name (so re-importing a look replaces it).
     */
    private static String idFor(String name) {
        StringBuilder sb = new StringBuilder();
        for(int i=0;i<name.length() && sb.length() < 24;i++) {
            char c = name.charAt(i);
            if( (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') )
                sb.append(c);
            else if( sb.length() > 0 && sb.charAt(sb.length()-1) != '_' )
                sb.append('_');
        }
        return sb + "_" + Integer.toHexString(name.hashCode());
    }

    /** Imports looks from a .zip of profiles and LUTs (or a single .cube file). Slow - call on a background thread.
     * @return The number of looks imported.
     * @throws IOException if nothing could be imported.
     */
    public static int importFrom(Context context, Uri uri) throws IOException {
        byte [] data = readAll(new BufferedInputStream(context.getContentResolver().openInputStream(uri)));
        Map<String, CubeParser.Cube> cubes = new LinkedHashMap<>(); // by lower case base filename
        Map<String, JSONObject> profiles = new LinkedHashMap<>(); // by entry base name
        int n_bad = 0;
        if( data.length > 4 && data[0] == 'P' && data[1] == 'K' ) {
            ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data));
            try {
                ZipEntry entry;
                while( (entry = zip.getNextEntry()) != null ) {
                    if( entry.isDirectory() )
                        continue;
                    String base = baseName(entry.getName());
                    if( base.startsWith(".") || entry.getName().contains("__MACOSX") )
                        continue;
                    String lower = base.toLowerCase(java.util.Locale.ROOT);
                    if( lower.endsWith(".cube") ) {
                        try {
                            cubes.put(lower, CubeParser.parse(new NoCloseStream(zip)));
                        }
                        catch(IOException e) {
                            Log.e(TAG, "failed to parse " + base + ": " + e);
                            n_bad++;
                        }
                    }
                    else if( lower.endsWith(".json") ) {
                        try {
                            profiles.put(base, new JSONObject(new String(readAllKeepOpen(zip), StandardCharsets.UTF_8)));
                        }
                        catch(Exception e) {
                            Log.e(TAG, "failed to parse " + base + ": " + e);
                            n_bad++;
                        }
                    }
                }
            }
            finally {
                zip.close();
            }
        }
        else {
            String name = null;
            android.database.Cursor cursor = null;
            try {
                cursor = context.getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
                if( cursor != null && cursor.moveToFirst() )
                    name = cursor.getString(0);
            }
            catch(Exception e) {
                Log.e(TAG, "failed to get filename: " + e);
            }
            finally {
                if( cursor != null )
                    cursor.close();
            }
            cubes.put(name != null ? name.toLowerCase(java.util.Locale.ROOT) : "look.cube", CubeParser.parse(new ByteArrayInputStream(data)));
        }

        int count = 0;
        Set<String> used = new HashSet<>();
        long now = System.currentTimeMillis();
        List<Object[]> to_write = new ArrayList<>(); // name, intensity, contrast, ev, cube
        for(Map.Entry<String, JSONObject> p : profiles.entrySet()) {
            JSONObject o = p.getValue();
            JSONObject global = o.optJSONObject("photo") != null ? o.optJSONObject("photo").optJSONObject("global") : null;
            if( global == null )
                continue;
            String lut_path = global.optString("pref_lut_path_key", "");
            if( lut_path.isEmpty() )
                continue;
            String key = baseName(lut_path).toLowerCase(java.util.Locale.ROOT);
            CubeParser.Cube cube = cubes.get(key);
            if( cube == null ) {
                Log.e(TAG, "profile " + p.getKey() + " refers to missing LUT " + lut_path);
                n_bad++;
                continue;
            }
            used.add(key);
            String name = o.optString("_name", "");
            if( name.isEmpty() )
                name = stripExtension(p.getKey());
            to_write.add(new Object[]{name, (float)global.optDouble("pref_lut_intensity_key", 1.0), (float)global.optDouble("pref_contrast_strength_key", 1.0),
                    (float)global.optDouble("pref_exposure_ev_key", 0.0), cube});
        }
        for(Map.Entry<String, CubeParser.Cube> c : cubes.entrySet()) {
            if( !used.contains(c.getKey()) )
                to_write.add(new Object[]{stripExtension(baseName(c.getKey())), 1.0f, 1.0f, 0.0f, c.getValue()});
        }
        for(Object [] w : to_write) {
            String name = (String)w[0];
            try {
                write(context, idFor(name), name, now + count, Math.max(0.0f, Math.min(1.0f, (Float)w[1])), (Float)w[2], (Float)w[3], (CubeParser.Cube)w[4]);
                count++;
            }
            catch(Exception e) {
                Log.e(TAG, "failed to save look " + name + ": " + e);
                n_bad++;
            }
        }
        synchronized( lock ) {
            looks = null;
        }
        if( count == 0 )
            throw new IOException("no looks found in file" + (n_bad > 0 ? " (" + n_bad + " files couldn't be read)" : ""));
        if( MyDebug.LOG )
            Log.d(TAG, "imported " + count + " looks");
        notifyChanged();
        return count;
    }

    private static byte [] readAllKeepOpen(ZipInputStream zip) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte [] buffer = new byte[1 << 14];
        int n;
        while( (n = zip.read(buffer)) > 0 )
            out.write(buffer, 0, n);
        return out.toByteArray();
    }

    /** Stops the parser closing the zip stream.
     */
    private static class NoCloseStream extends java.io.FilterInputStream {
        NoCloseStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
        }
    }
}
