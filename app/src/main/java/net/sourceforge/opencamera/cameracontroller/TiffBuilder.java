package net.sourceforge.opencamera.cameracontroller;

import android.util.Rational;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Minimal helpers for writing little endian TIFF structures (used for DNG files and EXIF data).
 */
public class TiffBuilder {
    public static final int TYPE_BYTE = 1;
    public static final int TYPE_ASCII = 2;
    public static final int TYPE_SHORT = 3;
    public static final int TYPE_LONG = 4;
    public static final int TYPE_RATIONAL = 5;
    public static final int TYPE_UNDEFINED = 7;
    public static final int TYPE_SRATIONAL = 10;
    public static final int TYPE_DOUBLE = 12;

    /** An IFD entry.
     */
    public static class Entry {
        final int tag;
        final int type;
        final int count;
        final byte [] value; // little endian encoded

        Entry(int tag, int type, int count, byte [] value) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.value = value;
        }

        public int getTag() {
            return tag;
        }
    }

    public static Entry shorts(int tag, int ... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for(int v : values)
            b.putShort((short)v);
        return new Entry(tag, TYPE_SHORT, values.length, b.array());
    }

    public static Entry longs(int tag, long ... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for(long v : values)
            b.putInt((int)v);
        return new Entry(tag, TYPE_LONG, values.length, b.array());
    }

    public static Entry bytes(int tag, int ... values) {
        byte [] b = new byte[values.length];
        for(int i=0;i<values.length;i++)
            b[i] = (byte)values[i];
        return new Entry(tag, TYPE_BYTE, values.length, b);
    }

    /** UNDEFINED type, e.g., for the EXIF version.
     */
    public static Entry undefined(int tag, byte [] value) {
        return new Entry(tag, TYPE_UNDEFINED, value.length, value);
    }

    public static Entry ascii(int tag, String value) {
        byte [] chars = (value == null ? "" : value).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte [] b = new byte[chars.length + 1]; // null terminated
        System.arraycopy(chars, 0, b, 0, chars.length);
        return new Entry(tag, TYPE_ASCII, b.length, b);
    }

    public static Entry rationals(int tag, boolean signed, Rational ... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for(Rational r : values) {
            b.putInt(r.getNumerator());
            b.putInt(r.getDenominator());
        }
        return new Entry(tag, signed ? TYPE_SRATIONAL : TYPE_RATIONAL, values.length, b.array());
    }

    public static Entry doubles(int tag, double [] values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 8).order(ByteOrder.LITTLE_ENDIAN);
        for(double v : values)
            b.putDouble(v);
        return new Entry(tag, TYPE_DOUBLE, values.length, b.array());
    }

    /** Converts to a rational, with the largest denominator that still fits.
     */
    public static Rational toRational(double value) {
        double abs = Math.abs(value);
        int denominator = 1000000;
        while( denominator > 1 && abs * denominator > 2000000000.0 )
            denominator /= 10;
        return new Rational((int)Math.round(value * denominator), denominator);
    }

    public static Rational [] toRationals(double [] values) {
        Rational [] result = new Rational[values.length];
        for(int i=0;i<values.length;i++)
            result[i] = toRational(values[i]);
        return result;
    }

    /** Size of an IFD itself: entry count, the entries, and the next IFD pointer.
     */
    public static int ifdSize(List<Entry> entries) {
        return 2 + entries.size() * 12 + 4;
    }

    /** Size of the out-of-line values of the IFD entries (each word aligned).
     */
    public static int valuesSize(List<Entry> entries) {
        int size = 0;
        for(Entry e : entries) {
            if( e.value.length > 4 )
                size += (e.value.length + 1) & ~1;
        }
        return size;
    }

    /** Writes the IFD (entries sorted by tag) at the buffer's current position; out-of-line values are written from values_offset.
     *  The buffer's position afterwards is the end of the IFD itself (not the values).
     */
    public static void writeIfd(ByteBuffer out, List<Entry> entries, int values_offset) {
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

    /** Replaces the entry with the same tag (or adds it).
     */
    public static void replace(List<Entry> entries, Entry entry) {
        for(int i=0;i<entries.size();i++) {
            if( entries.get(i).tag == entry.tag ) {
                entries.set(i, entry);
                return;
            }
        }
        entries.add(entry);
    }

    private static Rational [] dms(double degrees) {
        int d = (int)degrees;
        double minutes_full = (degrees - d) * 60.0;
        int m = (int)minutes_full;
        double s = (minutes_full - m) * 60.0;
        return new Rational[]{ new Rational(d, 1), new Rational(m, 1), new Rational((int)Math.round(s * 10000.0), 10000) };
    }

    /** Builds the GPS IFD entries for a location.
     */
    public static List<Entry> gpsEntries(double lat, double lon, boolean has_altitude, double alt) {
        List<Entry> entries = new ArrayList<>();
        entries.add(bytes(0, 2, 3, 0, 0)); // GPSVersionID
        entries.add(ascii(1, lat >= 0 ? "N" : "S"));
        entries.add(rationals(2, false, dms(Math.abs(lat))));
        entries.add(ascii(3, lon >= 0 ? "E" : "W"));
        entries.add(rationals(4, false, dms(Math.abs(lon))));
        if( has_altitude ) {
            entries.add(bytes(5, alt < 0 ? 1 : 0));
            entries.add(rationals(6, false, toRational(Math.abs(alt))));
        }
        return entries;
    }

    /** Builds a standalone TIFF structure (as used inside an EXIF APP1 segment): IFD0, an Exif IFD, and optionally a GPS IFD.
     */
    public static byte [] buildExifTiff(List<Entry> ifd0, List<Entry> exif, List<Entry> gps) {
        ifd0.add(longs(34665, 0)); // Exif IFD pointer, patched below
        if( gps != null )
            ifd0.add(longs(34853, 0)); // GPS IFD pointer, patched below
        int ifd0_offset = 8;
        int ifd0_values = ifd0_offset + ifdSize(ifd0);
        int exif_offset = (ifd0_values + valuesSize(ifd0) + 1) & ~1;
        int exif_values = exif_offset + ifdSize(exif);
        int gps_offset = (exif_values + valuesSize(exif) + 1) & ~1;
        int gps_values = gps != null ? gps_offset + ifdSize(gps) : gps_offset;
        int total = gps != null ? gps_values + valuesSize(gps) : gps_offset;
        replace(ifd0, longs(34665, exif_offset));
        if( gps != null )
            replace(ifd0, longs(34853, gps_offset));

        ByteBuffer out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        out.put((byte)'I').put((byte)'I');
        out.putShort((short)42);
        out.putInt(ifd0_offset);
        writeIfd(out, ifd0, ifd0_values);
        out.position(exif_offset);
        writeIfd(out, exif, exif_values);
        if( gps != null ) {
            out.position(gps_offset);
            writeIfd(out, gps, gps_values);
        }
        return out.array();
    }
}
