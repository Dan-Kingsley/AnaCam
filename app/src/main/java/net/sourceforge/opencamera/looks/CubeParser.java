package net.sourceforge.opencamera.looks;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Parses 3D LUTs in the Adobe/Resolve .cube format.
 */
class CubeParser {
    static class Cube {
        int size;
        float [] data;
    }

    /** @throws IOException if the file isn't a (supported) 3D .cube file.
     */
    static Cube parse(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16);
        Cube cube = new Cube();
        int n = 0;
        String line;
        while( (line = reader.readLine()) != null ) {
            line = line.trim();
            if( line.isEmpty() || line.charAt(0) == '#' )
                continue;
            char c = line.charAt(0);
            if( (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '+' ) {
                if( cube.data == null )
                    throw new IOException("data before LUT_3D_SIZE");
                if( n + 3 > cube.data.length )
                    throw new IOException("too much data");
                // three floats
                int pos = 0;
                for(int k=0;k<3;k++) {
                    while( pos < line.length() && Character.isWhitespace(line.charAt(pos)) )
                        pos++;
                    int end = pos;
                    while( end < line.length() && !Character.isWhitespace(line.charAt(end)) )
                        end++;
                    if( end == pos )
                        throw new IOException("bad data line");
                    float v;
                    try {
                        v = Float.parseFloat(line.substring(pos, end));
                    }
                    catch(NumberFormatException e) {
                        throw new IOException("bad number");
                    }
                    cube.data[n++] = v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
                    pos = end;
                }
            }
            else if( line.startsWith("LUT_3D_SIZE") ) {
                String[] parts = line.split("\\s+");
                try {
                    cube.size = Integer.parseInt(parts[1]);
                }
                catch(RuntimeException e) {
                    throw new IOException("bad LUT_3D_SIZE");
                }
                if( cube.size < 2 || cube.size > 65 )
                    throw new IOException("unsupported LUT size " + cube.size);
                cube.data = new float[cube.size * cube.size * cube.size * 3];
            }
            else if( line.startsWith("LUT_1D_SIZE") ) {
                throw new IOException("1D LUTs aren't supported");
            }
            // TITLE, DOMAIN_MIN, DOMAIN_MAX: ignored (a 0..1 domain is assumed)
        }
        if( cube.data == null || n != cube.data.length )
            throw new IOException("incomplete LUT");
        return cube;
    }
}
