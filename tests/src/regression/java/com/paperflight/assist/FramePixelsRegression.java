package com.paperflight.assist;

import java.nio.ByteBuffer;
import java.util.Arrays;

final class FramePixelsRegression {
    static void run() {
        checkLayout(8, 4);   // Tight rows
        checkLayout(16, 4);  // Whole-word padding
        checkLayout(11, 5);  // Pixel and unaligned row padding
    }

    private static void checkLayout(int rowStride, int pixelStride) {
        int start = 3;
        int width = 2, height = 3;
        int[] expected = new int[width * height];
        // The final row only extends through its final pixel, not trailing padding.
        ByteBuffer plane = ByteBuffer.allocateDirect(start + (height - 1) * rowStride
                + (width - 1) * pixelStride + 4);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                int offset = start + y * rowStride + x * pixelStride;
                int red = 190 + x, green = 110 + index, blue = 10 + y, alpha = 254;
                plane.put(offset, (byte) red);
                plane.put(offset + 1, (byte) green);
                plane.put(offset + 2, (byte) blue);
                plane.put(offset + 3, (byte) alpha);
                expected[index] = (alpha << 24) | (blue << 16) | (green << 8) | red;
            }
        }
        plane.position(start);
        int[] actual = new int[expected.length];
        FramePixels.copyRgba(plane, rowStride, pixelStride, width, height, actual);
        if (!Arrays.equals(expected, actual) || plane.position() != start) {
            throw new AssertionError("RGBA copy failed for row stride " + rowStride
                    + " and pixel stride " + pixelStride);
        }
    }
}
