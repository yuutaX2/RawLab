package android.graphics;

/** Test stub: an int-array ARGB bitmap with the subset of the API RawLab uses. */
public final class Bitmap {
    public enum Config { ARGB_8888, RGB_565, RGBA_F16 }
    public enum CompressFormat { JPEG, PNG, WEBP }

    private final int width, height;
    private final int[] px;

    private Bitmap(int w, int h) {
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("bad size");
        width = w; height = h; px = new int[w * h];
    }

    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public void recycle() {}
    public boolean isRecycled() { return false; }

    public static Bitmap createBitmap(int w, int h, Config config) { return new Bitmap(w, h); }

    public static Bitmap createBitmap(Bitmap src, int x, int y, int w, int h) {
        Bitmap out = new Bitmap(w, h);
        for (int yy = 0; yy < h; yy++)
            System.arraycopy(src.px, (y + yy) * src.width + x, out.px, yy * w, w);
        return out;
    }

    /** Axis-aligned transforms only (90 degree rotations and flips), like RawLab uses. */
    public static Bitmap createBitmap(Bitmap src, int x, int y, int w, int h, Matrix m, boolean filter) {
        double[][] corners = { m.map(0, 0), m.map(w, 0), m.map(0, h), m.map(w, h) };
        double minX = 1e18, minY = 1e18, maxX = -1e18, maxY = -1e18;
        for (double[] p : corners) {
            minX = Math.min(minX, p[0]); maxX = Math.max(maxX, p[0]);
            minY = Math.min(minY, p[1]); maxY = Math.max(maxY, p[1]);
        }
        int ow = (int) Math.round(maxX - minX), oh = (int) Math.round(maxY - minY);
        Bitmap out = new Bitmap(ow, oh);
        for (int oy = 0; oy < oh; oy++) {
            for (int ox = 0; ox < ow; ox++) {
                double[] s = m.inverseMap(ox + 0.5 + minX, oy + 0.5 + minY);
                int sx = (int) Math.floor(s[0]), sy = (int) Math.floor(s[1]);
                sx = Math.max(0, Math.min(w - 1, sx));
                sy = Math.max(0, Math.min(h - 1, sy));
                out.px[oy * ow + ox] = src.px[(y + sy) * src.width + x + sx];
            }
        }
        return out;
    }

    public static Bitmap createScaledBitmap(Bitmap src, int dw, int dh, boolean filter) {
        if (dw == src.width && dh == src.height) return src;
        Bitmap out = new Bitmap(dw, dh);
        for (int y = 0; y < dh; y++) {
            for (int x = 0; x < dw; x++) {
                double sx = (x + 0.5) * src.width / dw - 0.5, sy = (y + 0.5) * src.height / dh - 0.5;
                if (!filter) {
                    int ix = Math.min(src.width - 1, (int) ((x + 0.5) * src.width / dw));
                    int iy = Math.min(src.height - 1, (int) ((y + 0.5) * src.height / dh));
                    out.px[y * dw + x] = src.px[iy * src.width + ix];
                    continue;
                }
                int x0 = (int) Math.floor(sx), y0 = (int) Math.floor(sy);
                double fx = sx - x0, fy = sy - y0;
                int v = 0;
                for (int sh = 0; sh < 32; sh += 8) {
                    double acc = 0;
                    for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) {
                        int xx = Math.max(0, Math.min(src.width - 1, x0 + i));
                        int yy = Math.max(0, Math.min(src.height - 1, y0 + j));
                        double wgt = (i == 0 ? 1 - fx : fx) * (j == 0 ? 1 - fy : fy);
                        acc += wgt * ((src.px[yy * src.width + xx] >>> sh) & 0xFF);
                    }
                    v |= (Math.max(0, Math.min(255, (int) Math.round(acc)))) << sh;
                }
                out.px[y * dw + x] = v;
            }
        }
        return out;
    }

    public void getPixels(int[] dst, int offset, int stride, int x, int y, int w, int h) {
        for (int yy = 0; yy < h; yy++)
            System.arraycopy(px, (y + yy) * width + x, dst, offset + yy * stride, w);
    }

    public void setPixels(int[] src, int offset, int stride, int x, int y, int w, int h) {
        for (int yy = 0; yy < h; yy++)
            System.arraycopy(src, offset + yy * stride, px, (y + yy) * width + x, w);
    }

    public int getPixel(int x, int y) { return px[y * width + x]; }
}
