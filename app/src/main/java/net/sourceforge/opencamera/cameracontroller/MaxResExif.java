package net.sourceforge.opencamera.cameracontroller;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import static net.sourceforge.opencamera.cameracontroller.TiffBuilder.*;

/** Builds the EXIF data for a JPEG developed from a maximum resolution RAW photo (see MaxResJpeg), so that it has the same kind of
 *  metadata as a photo from the camera: make/model, orientation, date, exposure, ISO, lens and location.
 */
public class MaxResExif {
    /** Returns a complete EXIF APP1 segment, ready to be inserted straight after the JPEG's SOI marker.
     * @param out_width  Width of the JPEG (after any desqueeze).
     * @param out_height Height of the JPEG.
     */
    public static byte [] buildApp1(MaxResJob job, int out_width, int out_height) {
        SimpleDateFormat date_format = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        String date = date_format.format(new Date(job.created_ms));

        List<Entry> ifd0 = new ArrayList<>();
        ifd0.add(ascii(271, job.make));
        ifd0.add(ascii(272, job.model));
        ifd0.add(shorts(274, job.orientation));
        ifd0.add(ascii(305, "Open Pixel"));
        ifd0.add(ascii(306, date));

        List<Entry> exif = new ArrayList<>();
        if( job.exposure_time_ns > 0 )
            exif.add(rationals(33434, false, toRational(job.exposure_time_ns / 1.0e9)));
        if( job.f_number > 0.0f )
            exif.add(rationals(33437, false, toRational(job.f_number)));
        if( job.iso > 0 )
            exif.add(shorts(34855, Math.min(job.iso, 65535)));
        exif.add(undefined(36864, new byte[]{'0', '2', '3', '1'})); // ExifVersion
        exif.add(ascii(36867, date)); // DateTimeOriginal
        exif.add(ascii(36868, date)); // DateTimeDigitized
        exif.add(undefined(37121, new byte[]{1, 2, 3, 0})); // ComponentsConfiguration: Y Cb Cr
        if( job.focal_length > 0.0f )
            exif.add(rationals(37386, false, toRational(job.focal_length)));
        exif.add(shorts(40961, 1)); // ColorSpace: sRGB
        exif.add(longs(40962, out_width)); // PixelXDimension
        exif.add(longs(40963, out_height)); // PixelYDimension

        List<Entry> gps = job.has_location ? gpsEntries(job.latitude, job.longitude, job.has_altitude, job.altitude) : null;

        byte [] tiff = buildExifTiff(ifd0, exif, gps);
        ByteBuffer segment = ByteBuffer.allocate(2 + 2 + 6 + tiff.length).order(ByteOrder.BIG_ENDIAN);
        segment.put((byte)0xFF).put((byte)0xE1); // APP1
        segment.putShort((short)(2 + 6 + tiff.length)); // segment length, including these two bytes
        segment.put(new byte[]{'E', 'x', 'i', 'f', 0, 0});
        segment.put(tiff);
        return segment.array();
    }
}
