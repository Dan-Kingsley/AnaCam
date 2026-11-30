package net.sourceforge.opencamera.cameracontroller;

import android.util.Log;
import android.util.Rational;

import net.sourceforge.opencamera.MyDebug;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import static net.sourceforge.opencamera.cameracontroller.TiffBuilder.*;

/** Writes a DNG file for a maximum resolution image.
 *  <p>
 *  Android's DngCreator only accepts images with the dimensions of the camera's normal (binned) pixel array, so can't be
 *  used for maximum resolution images (it throws an AssertionError). This writes a basic DNG (a single IFD with
 *  uncompressed 16-bit CFA data, little endian), taking the colour calibration from the job (which got it from the camera's
 *  characteristics and capture result, in the same way as DngCreator).
 */
public class MaxResDng {
    private static final String TAG = "MaxResDng";

    private static final int ROWS_PER_STRIP = 512;

    /** Writes the DNG.
     * @param pixels Tightly packed little endian 16-bit CFA data (width*height*2 bytes), see MaxResRaw.convert().
     */
    public static void write(OutputStream output, ByteBuffer pixels, int width, int height, MaxResJob job) throws IOException {
        int [] pattern = MaxResJpeg.bayerPattern(job.cfa);
        if( pattern == null )
            throw new IOException("unsupported CFA " + job.cfa);
        final int n_strips = (height + ROWS_PER_STRIP - 1) / ROWS_PER_STRIP;
        final long data_size = (long)width * height * 2;

        // Layout: header (8), IFD0, IFD0's values, [GPS IFD, its values], then the image data (so everything else can be sized first)
        List<Entry> gps = job.has_location ? gpsEntries(job.latitude, job.longitude, job.has_altitude, job.altitude) : null;

        List<Entry> ifd = new ArrayList<>();
        ifd.add(longs(254, 0)); // NewSubfileType: main image
        ifd.add(longs(256, width));
        ifd.add(longs(257, height));
        ifd.add(shorts(258, 16));
        ifd.add(shorts(259, 1)); // uncompressed
        ifd.add(shorts(262, 32803)); // CFA
        ifd.add(ascii(271, job.make));
        ifd.add(ascii(272, job.model));
        // 273 StripOffsets: filled in below
        ifd.add(shorts(274, job.orientation));
        ifd.add(shorts(277, 1));
        ifd.add(longs(278, ROWS_PER_STRIP));
        long [] strip_byte_counts = new long[n_strips];
        for(int i=0;i<n_strips;i++) {
            int rows = Math.min(ROWS_PER_STRIP, height - i * ROWS_PER_STRIP);
            strip_byte_counts[i] = (long)rows * width * 2;
        }
        ifd.add(longs(279, strip_byte_counts));
        ifd.add(shorts(284, 1)); // chunky
        ifd.add(ascii(305, "Open Pixel"));
        SimpleDateFormat date_format = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        date_format.setTimeZone(TimeZone.getDefault());
        ifd.add(ascii(306, date_format.format(new Date(job.created_ms))));
        ifd.add(shorts(33421, 2, 2)); // CFARepeatPatternDim
        ifd.add(bytes(33422, pattern[0], pattern[1], pattern[2], pattern[3])); // CFAPattern (0 = red, 1 = green, 2 = blue)
        ifd.add(bytes(50706, 1, 4, 0, 0)); // DNGVersion
        ifd.add(bytes(50707, 1, 1, 0, 0)); // DNGBackwardVersion
        ifd.add(ascii(50708, job.make + " " + job.model)); // UniqueCameraModel
        ifd.add(bytes(50710, 0, 1, 2)); // CFAPlaneColor
        ifd.add(shorts(50711, 1)); // CFALayout: rectangular
        ifd.add(shorts(50713, 2, 2)); // BlackLevelRepeatDim
        ifd.add(rationals(50714, false, toRationals(new double[]{job.blackLevel(0), job.blackLevel(1), job.blackLevel(2), job.blackLevel(3)})));
        ifd.add(longs(50717, job.white_level));
        ifd.add(longs(50719, 0, 0)); // DefaultCropOrigin
        ifd.add(longs(50720, width, height)); // DefaultCropSize
        if( job.color_matrix1 != null )
            ifd.add(rationals(50721, true, toRationals(job.color_matrix1)));
        if( job.color_matrix2 != null )
            ifd.add(rationals(50722, true, toRationals(job.color_matrix2)));
        if( job.calibration1 != null )
            ifd.add(rationals(50723, true, toRationals(job.calibration1)));
        if( job.calibration2 != null )
            ifd.add(rationals(50724, true, toRationals(job.calibration2)));
        if( job.as_shot_neutral != null && job.as_shot_neutral.length == 3 )
            ifd.add(rationals(50728, false, toRationals(job.as_shot_neutral)));
        if( job.illuminant1 >= 0 )
            ifd.add(shorts(50778, job.illuminant1));
        if( job.illuminant2 >= 0 )
            ifd.add(shorts(50779, job.illuminant2));
        ifd.add(longs(50829, 0, 0, height, width)); // ActiveArea: top, left, bottom, right
        if( job.forward_matrix1 != null )
            ifd.add(rationals(50964, true, toRationals(job.forward_matrix1)));
        if( job.forward_matrix2 != null )
            ifd.add(rationals(50965, true, toRationals(job.forward_matrix2)));
        if( job.noise_profile != null )
            ifd.add(doubles(51041, job.noise_profile));
        if( !Double.isNaN(job.baseline_exposure) )
            ifd.add(rationals(50730, true, toRational(job.baseline_exposure))); // BaselineExposure
        if( job.desqueeze != 1.0f ) {
            // anamorphic desqueeze: as for DngTagEditor, set the pixel aspect ratio, both as a TIFF tag and in the XMP
            Rational aspect = pixelAspectRatio(job.desqueeze);
            ifd.add(rationals(50289, false, aspect));
            ifd.add(undefined(700, xmpForDesqueeze(aspect).getBytes(StandardCharsets.UTF_8)));
        }
        if( gps != null )
            ifd.add(longs(34853, 0)); // GPS IFD pointer: patched below

        // sizing: the entry count, and the offsets of the values and image data, depend on each other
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

    /** The pixel aspect ratio for the desqueeze factor, as DngTagEditor writes it.
     */
    private static Rational pixelAspectRatio(float factor) {
        if( Math.abs(factor - 1.33f) < 0.001f )
            return new Rational(4, 3);
        else if( Math.abs(factor - 1.55f) < 0.001f )
            return new Rational(31, 20);
        return new Rational(Math.round(factor * 1000.0f), 1000);
    }

    private static String xmpForDesqueeze(Rational aspect) {
        return "<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
                " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
                "  <rdf:Description rdf:about=\"\"\n" +
                "    xmlns:aux=\"http://ns.adobe.com/exif/1.0/\"\n" +
                "    aux:PixelAspectRatio=\"" + aspect.getNumerator() + "/" + aspect.getDenominator() + "\"/>\n" +
                " </rdf:RDF>\n" +
                "</x:xmpmeta>\n" +
                "<?xpacket end=\"w\"?>";
    }
}
