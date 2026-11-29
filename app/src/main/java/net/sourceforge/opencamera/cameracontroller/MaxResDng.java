package net.sourceforge.opencamera.cameracontroller;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.location.Location;
import android.os.Build;
import android.util.Log;
import android.util.Pair;
import android.util.Rational;

import net.sourceforge.opencamera.MyDebug;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** Writes a DNG file for a maximum resolution image.
 *  <p>
 *  Android's DngCreator only accepts images with the dimensions of the camera's normal (binned) pixel array, so can't be
 *  used for maximum resolution images (it throws an AssertionError). This writes a basic DNG (a single IFD with
 *  uncompressed 16-bit CFA data, little endian), taking the colour calibration from the camera's characteristics and
 *  capture result in the same way as DngCreator.
 */
public class MaxResDng {
    private static final String TAG = "MaxResDng";

    private static final int TYPE_BYTE = 1;
    private static final int TYPE_ASCII = 2;
    private static final int TYPE_SHORT = 3;
    private static final int TYPE_LONG = 4;
    private static final int TYPE_RATIONAL = 5;
    private static final int TYPE_SRATIONAL = 10;
    private static final int TYPE_DOUBLE = 12;

    private static final int ROWS_PER_STRIP = 512;

    /** The metadata to put in the DNG, collected when the photo is taken (when the camera characteristics and capture result
     *  are to hand).
     */
    public static class Metadata {
        int cfa;
        int [] black_level = new int[]{0, 0, 0, 0}; // raster order of the 2x2 cell
        int white_level = 1023;
        int orientation = 1; // TIFF/EXIF orientation
        Rational [] color_matrix1;
        Rational [] color_matrix2;
        Rational [] calibration1;
        Rational [] calibration2;
        Rational [] forward_matrix1;
        Rational [] forward_matrix2;
        Integer illuminant1;
        Integer illuminant2;
        Rational [] as_shot_neutral;
        double [] noise_profile; // for R, G, B
        String make = Build.MANUFACTURER;
        String model = Build.MODEL;
        Location location;
        long time_ms = System.currentTimeMillis();

        /** Collects the metadata.
         * @param chars       Characteristics of the camera the RAW image came from.
         * @param result      The capture result for the image.
         * @param cfa         Colour filter arrangement of the (remosaiced, if necessary) pixel data.
         * @param orientation EXIF orientation value.
         */
        public Metadata(CameraCharacteristics chars, CaptureResult result, int cfa, int orientation, Location location) {
            this.cfa = cfa;
            this.orientation = orientation;
            this.location = location;
            Integer white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            if( white != null )
                this.white_level = white;
            BlackLevelPattern pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            if( pattern != null ) {
                for(int y=0;y<2;y++) {
                    for(int x=0;x<2;x++) {
                        this.black_level[y*2 + x] = pattern.getOffsetForIndex(x, y);
                    }
                }
            }
            color_matrix1 = elements(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1));
            color_matrix2 = elements(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2));
            calibration1 = elements(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1));
            calibration2 = elements(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2));
            forward_matrix1 = elements(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1));
            forward_matrix2 = elements(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2));
            illuminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1);
            Byte reference_illuminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);
            illuminant2 = reference_illuminant2 != null ? Integer.valueOf(reference_illuminant2 & 0xFF) : null;
            as_shot_neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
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
                noise_profile = new double[6];
                for(int c=0;c<3;c++) {
                    noise_profile[c*2] = n[c] > 0 ? s[c] / n[c] : 0.0;
                    noise_profile[c*2 + 1] = n[c] > 0 ? o[c] / n[c] : 0.0;
                }
            }
        }

        private static Rational [] elements(ColorSpaceTransform transform) {
            if( transform == null )
                return null;
            Rational [] elements = new Rational[9];
            transform.copyElements(elements, 0);
            return elements;
        }
    }

    private static class Entry {
        final int tag;
        final int type;
        final int count;
        final byte [] value; // little endian encoded
        int value_offset; // set for values over 4 bytes

        Entry(int tag, int type, int count, byte [] value) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.value = value;
        }
    }

    private static Entry shorts(int tag, int ... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for(int v : values)
            b.putShort((short)v);
        return new Entry(tag, TYPE_SHORT, values.length, b.array());
    }

    private static Entry longs(int tag, long ... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for(long v : values)
            b.putInt((int)v);
        return new Entry(tag, TYPE_LONG, values.length, b.array());
    }

    private static Entry bytes(int tag, int ... values) {
        byte [] b = new byte[values.length];
        for(int i=0;i<values.length;i++)
            b[i] = (byte)values[i];
        return new Entry(tag, TYPE_BYTE, values.length, b);
    }

    private static Entry ascii(int tag, String value) {
        byte [] chars = (value == null ? "" : value).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte [] b = new byte[chars.length + 1]; // null terminated
        System.arraycopy(chars, 0, b, 0, chars.length);
        return new Entry(tag, TYPE_ASCII, b.length, b);
    }

    private static Entry rationals(int tag, boolean signed, Rational [] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for(Rational r : values) {
            b.putInt(r.getNumerator());
            b.putInt(r.getDenominator());
        }
        return new Entry(tag, signed ? TYPE_SRATIONAL : TYPE_RATIONAL, values.length, b.array());
    }

    private static Entry doubles(int tag, double [] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for(double v : values)
            b.putDouble(v);
        return new Entry(tag, TYPE_DOUBLE, values.length, b.array());
    }

    private static Rational unsignedRational(double value) {
        return new Rational((int)Math.round(value * 1000000.0), 1000000);
    }

    /** Builds the GPS IFD entries for the location.
     */
    private static List<Entry> gpsEntries(Location location) {
        List<Entry> entries = new ArrayList<>();
        entries.add(bytes(0, 2, 3, 0, 0)); // GPSVersionID
        double lat = location.getLatitude();
        double lon = location.getLongitude();
        entries.add(ascii(1, lat >= 0 ? "N" : "S"));
        entries.add(rationals(2, false, dms(Math.abs(lat))));
        entries.add(ascii(3, lon >= 0 ? "E" : "W"));
        entries.add(rationals(4, false, dms(Math.abs(lon))));
        if( location.hasAltitude() ) {
            double alt = location.getAltitude();
            entries.add(bytes(5, alt < 0 ? 1 : 0));
            entries.add(rationals(6, false, new Rational[]{ unsignedRational(Math.abs(alt)) }));
        }
        return entries;
    }

    private static Rational [] dms(double degrees) {
        int d = (int)degrees;
        double minutes_full = (degrees - d) * 60.0;
        int m = (int)minutes_full;
        double s = (minutes_full - m) * 60.0;
        return new Rational[]{ new Rational(d, 1), new Rational(m, 1), new Rational((int)Math.round(s * 10000.0), 10000) };
    }

    /** Sizes an IFD: header (2 byte count + 12 per entry + 4 byte next pointer) and out-of-line values.
     */
    private static int ifdSize(List<Entry> entries) {
        return 2 + entries.size() * 12 + 4;
    }

    private static int valuesSize(List<Entry> entries) {
        int size = 0;
        for(Entry e : entries) {
            if( e.value.length > 4 )
                size += (e.value.length + 1) & ~1; // keep word aligned
        }
        return size;
    }

    /** Writes the IFD (entries sorted by tag) at the buffer's current position; out-of-line values are written from values_offset.
     */
    private static void writeIfd(ByteBuffer out, List<Entry> entries, int values_offset) {
        Collections.sort(entries, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return Integer.compare(a.tag, b.tag);
            }
        });
        int offset = values_offset;
        out.putShort((short)entries.size());
        int [] value_positions = new int[entries.size()];
        for(int i=0;i<entries.size();i++) {
            Entry e = entries.get(i);
            out.putShort((short)e.tag);
            out.putShort((short)e.type);
            out.putInt(e.count);
            if( e.value.length <= 4 ) {
                byte [] padded = new byte[4];
                System.arraycopy(e.value, 0, padded, 0, e.value.length);
                out.put(padded);
            }
            else {
                out.putInt(offset);
                value_positions[i] = offset;
                offset += (e.value.length + 1) & ~1;
            }
        }
        out.putInt(0); // no next IFD
        int end = out.position();
        for(int i=0;i<entries.size();i++) {
            Entry e = entries.get(i);
            if( e.value.length > 4 ) {
                out.position(value_positions[i]);
                out.put(e.value);
            }
        }
        out.position(end);
    }

    /** Writes the DNG.
     * @param pixels Tightly packed little endian 16-bit CFA data (width*height*2 bytes), see MaxResRaw.convert().
     */
    public static void write(OutputStream output, ByteBuffer pixels, int width, int height, Metadata md) throws IOException {
        int [] pattern = MaxResJpeg.bayerPattern(md.cfa);
        if( pattern == null )
            throw new IOException("unsupported CFA " + md.cfa);
        final int n_strips = (height + ROWS_PER_STRIP - 1) / ROWS_PER_STRIP;
        final long data_size = (long)width * height * 2;

        // Layout: header (8), IFD0, IFD0's values, [GPS IFD, its values], then the image data (so everything else can be sized first)
        List<Entry> gps = md.location != null ? gpsEntries(md.location) : null;

        List<Entry> ifd = new ArrayList<>();
        ifd.add(longs(254, 0)); // NewSubfileType: main image
        ifd.add(longs(256, width));
        ifd.add(longs(257, height));
        ifd.add(shorts(258, 16));
        ifd.add(shorts(259, 1)); // uncompressed
        ifd.add(shorts(262, 32803)); // CFA
        ifd.add(ascii(271, md.make));
        ifd.add(ascii(272, md.model));
        // 273 StripOffsets: filled in below
        ifd.add(shorts(274, md.orientation));
        ifd.add(shorts(277, 1));
        ifd.add(longs(278, ROWS_PER_STRIP));
        long [] strip_byte_counts = new long[n_strips];
        for(int i=0;i<n_strips;i++) {
            int rows = Math.min(ROWS_PER_STRIP, height - i * ROWS_PER_STRIP);
            strip_byte_counts[i] = (long)rows * width * 2;
        }
        ifd.add(longs(279, strip_byte_counts));
        ifd.add(shorts(284, 1)); // chunky
        ifd.add(ascii(305, "AnaCam"));
        SimpleDateFormat date_format = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        date_format.setTimeZone(TimeZone.getDefault());
        ifd.add(ascii(306, date_format.format(new Date(md.time_ms))));
        ifd.add(shorts(33421, 2, 2)); // CFARepeatPatternDim
        ifd.add(bytes(33422, pattern[0], pattern[1], pattern[2], pattern[3])); // CFAPattern (0 = red, 1 = green, 2 = blue)
        ifd.add(bytes(50706, 1, 4, 0, 0)); // DNGVersion
        ifd.add(bytes(50707, 1, 1, 0, 0)); // DNGBackwardVersion
        ifd.add(ascii(50708, md.make + " " + md.model)); // UniqueCameraModel
        ifd.add(bytes(50710, 0, 1, 2)); // CFAPlaneColor
        ifd.add(shorts(50711, 1)); // CFALayout: rectangular
        ifd.add(shorts(50713, 2, 2)); // BlackLevelRepeatDim
        ifd.add(shorts(50714, md.black_level[0], md.black_level[1], md.black_level[2], md.black_level[3]));
        ifd.add(longs(50717, md.white_level));
        ifd.add(longs(50719, 0, 0)); // DefaultCropOrigin
        ifd.add(longs(50720, width, height)); // DefaultCropSize
        if( md.color_matrix1 != null )
            ifd.add(rationals(50721, true, md.color_matrix1));
        if( md.color_matrix2 != null )
            ifd.add(rationals(50722, true, md.color_matrix2));
        if( md.calibration1 != null )
            ifd.add(rationals(50723, true, md.calibration1));
        if( md.calibration2 != null )
            ifd.add(rationals(50724, true, md.calibration2));
        if( md.as_shot_neutral != null && md.as_shot_neutral.length == 3 )
            ifd.add(rationals(50728, false, md.as_shot_neutral));
        if( md.illuminant1 != null )
            ifd.add(shorts(50778, md.illuminant1));
        if( md.illuminant2 != null )
            ifd.add(shorts(50779, md.illuminant2));
        ifd.add(longs(50829, 0, 0, height, width)); // ActiveArea: top, left, bottom, right
        if( md.forward_matrix1 != null )
            ifd.add(rationals(50964, true, md.forward_matrix1));
        if( md.forward_matrix2 != null )
            ifd.add(rationals(50965, true, md.forward_matrix2));
        if( md.noise_profile != null )
            ifd.add(doubles(51041, md.noise_profile));
        if( gps != null )
            ifd.add(longs(34853, 0)); // GPS IFD pointer: patched below

        // two passes: first to size things (the entry count, and the offsets of the values and image data, depend on each other)
        ifd.add(longs(273, new long[n_strips])); // StripOffsets, placeholder of the right size
        int ifd0_offset = 8;
        int ifd0_values_offset = ifd0_offset + ifdSize(ifd);
        int gps_ifd_offset = (ifd0_values_offset + valuesSize(ifd) + 1) & ~1;
        int gps_values_offset = gps != null ? gps_ifd_offset + ifdSize(gps) : gps_ifd_offset;
        int header_end = gps != null ? gps_values_offset + valuesSize(gps) : gps_ifd_offset;
        long data_offset = (header_end + 3L) & ~3L;
        if( data_offset + data_size > 0xFFFFFFFFL )
            throw new IOException("image too large for a (non-BigTIFF) DNG");

        // now replace the placeholders with the real offsets
        long [] strip_offsets = new long[n_strips];
        long position = data_offset;
        for(int i=0;i<n_strips;i++) {
            strip_offsets[i] = position;
            position += strip_byte_counts[i];
        }
        replace(ifd, longs(273, strip_offsets));
        if( gps != null )
            replace(ifd, longs(34853, gps_ifd_offset));

        ByteBuffer header = ByteBuffer.allocate((int)data_offset).order(ByteOrder.LITTLE_ENDIAN);
        header.put((byte)'I').put((byte)'I');
        header.putShort((short)42);
        header.putInt(ifd0_offset);
        writeIfd(header, ifd, ifd0_values_offset);
        if( gps != null ) {
            header.position(gps_ifd_offset);
            writeIfd(header, gps, gps_values_offset);
        }
        output.write(header.array(), 0, (int)data_offset);

        // the image data is already little endian, so stream it out as is
        ByteBuffer src = pixels.duplicate();
        src.rewind();
        byte [] chunk = new byte[1 << 20];
        while( src.hasRemaining() ) {
            int n = Math.min(chunk.length, src.remaining());
            src.get(chunk, 0, n);
            output.write(chunk, 0, n);
        }
        if( MyDebug.LOG )
            Log.d(TAG, "wrote " + width + "x" + height + " DNG, data offset " + data_offset);
    }

    private static void replace(List<Entry> entries, Entry entry) {
        for(int i=0;i<entries.size();i++) {
            if( entries.get(i).tag == entry.tag ) {
                entries.set(i, entry);
                return;
            }
        }
        entries.add(entry);
    }
}
