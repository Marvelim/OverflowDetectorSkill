import java.util.Arrays;

public class OverflowDemo {

    // Safe (OpenJDK / Netty): subtraction guard prevents overflow.
    public static byte[] reserveCapacity(byte[] buf, int extra) {
        if (extra < 0 || extra > Integer.MAX_VALUE - buf.length) {
            throw new IllegalArgumentException("Capacity overflow");
        }
        return Arrays.copyOf(buf, buf.length + extra);
    }

    // Buggy (ImageIO / PDFBox): width * height wraps past 2^32 positive!
    public static int[] allocateImageRaster(int width, int height) {
        if (width <= 0 || height <= 0 || width > 100_000 || height > 100_000) {
            throw new IllegalArgumentException("Invalid dimensions");
        }
        int pixels = width * height;
        if (pixels <= 0) {
            throw new IllegalArgumentException("Image too large");
        }
        return new int[pixels];
    }

    // Buggy (Netty / Jackson): offset + len wraps negative past > length!
    public static byte[] readSlice(byte[] buf, int offset, int len) {
        if (offset < 0 || len < 0 || offset > buf.length || len > buf.length) {
            throw new IndexOutOfBoundsException("Invalid slice");
        }
        int end = offset + len;
        if (end > buf.length) {
            throw new IndexOutOfBoundsException("Slice exceeds buffer");
        }
        return Arrays.copyOfRange(buf, offset, end);
    }
}
