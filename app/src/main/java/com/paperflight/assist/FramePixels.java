package com.paperflight.assist;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/** Copies an RGBA_8888 plane to packed 0xAABBGGRR words without a full-frame channel swap. */
final class FramePixels {
    private FramePixels() {}

    static void copyRgba(ByteBuffer bytes, int rowStride, int pixelStride,
                         int width, int height, int[] destination) {
        bytes.order(ByteOrder.LITTLE_ENDIAN);
        if (pixelStride == Integer.BYTES && rowStride % Integer.BYTES == 0) {
            IntBuffer words = bytes.asIntBuffer();
            if (rowStride == width * Integer.BYTES) {
                words.get(destination, 0, width * height);
                return;
            }
            for (int y = 0; y < height; y++) {
                words.position(y * (rowStride / Integer.BYTES));
                words.get(destination, y * width, width);
            }
            return;
        }
        int start = bytes.position();
        for (int y = 0; y < height; y++) {
            int row = start + y * rowStride;
            for (int x = 0; x < width; x++) {
                destination[y * width + x] = bytes.getInt(row + x * pixelStride);
            }
        }
    }
}
