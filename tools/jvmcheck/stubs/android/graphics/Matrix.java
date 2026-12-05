package android.graphics;

/** Test stub: 2x3 affine matrix supporting postRotate / postScale. */
public class Matrix {
    // [a b c; d e f] maps (x, y) -> (a x + b y + c, d x + e y + f)
    double a = 1, b = 0, c = 0, d = 0, e = 1, f = 0;

    private void post(double na, double nb, double nd, double ne) {
        double a2 = na * a + nb * d, b2 = na * b + nb * e, c2 = na * c + nb * f;
        double d2 = nd * a + ne * d, e2 = nd * b + ne * e, f2 = nd * c + ne * f;
        a = a2; b = b2; c = c2; d = d2; e = e2; f = f2;
    }

    public boolean postRotate(float degrees) {
        double r = Math.toRadians(degrees);
        double cs = Math.rint(Math.cos(r) * 1e9) / 1e9, sn = Math.rint(Math.sin(r) * 1e9) / 1e9;
        post(cs, -sn, sn, cs);
        return true;
    }

    public boolean postScale(float sx, float sy) {
        post(sx, 0, 0, sy);
        return true;
    }

    double[] map(double x, double y) { return new double[] { a * x + b * y + c, d * x + e * y + f }; }

    double[] inverseMap(double x, double y) {
        double det = a * e - b * d;
        double xx = x - c, yy = y - f;
        return new double[] { (e * xx - b * yy) / det, (-d * xx + a * yy) / det };
    }
}
