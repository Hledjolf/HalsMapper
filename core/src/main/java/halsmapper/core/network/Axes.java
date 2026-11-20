package halsmapper.core.network;

/**
 * Principal axes of a set of cells (V1.1 §2.3): the 3x3 covariance of the positions, its eigenvectors by
 * power iteration (fixed iteration count and start vector, so every run and every core language gets the same
 * axes), and the extent of the cells along each axis. Positions are summed as whole numbers; only the
 * eigenvector step uses fractions.
 */
final class Axes {
    /** Extents in blocks along the three axes, longest first. */
    final int[] extent = new int[3];
    /** The main axis as a unit vector. */
    final double[] main = new double[3];

    private long n, sx, sy, sz, sxx, syy, szz, sxy, sxz, syz;
    private int[] xs = new int[64], ys = new int[64], zs = new int[64];

    void add(int x, int y, int z) {
        if (n == xs.length) {
            xs = java.util.Arrays.copyOf(xs, xs.length * 2);
            ys = java.util.Arrays.copyOf(ys, ys.length * 2);
            zs = java.util.Arrays.copyOf(zs, zs.length * 2);
        }
        xs[(int) n] = x;
        ys[(int) n] = y;
        zs[(int) n] = z;
        n++;
        sx += x; sy += y; sz += z;
        sxx += (long) x * x; syy += (long) y * y; szz += (long) z * z;
        sxy += (long) x * y; sxz += (long) x * z; syz += (long) y * z;
    }

    int count() {
        return (int) n;
    }

    /** Computes the axes; call after the last {@link #add}. */
    Axes compute() {
        if (n == 0) return this;
        // n^2 * covariance, exact in longs.
        double cxx = n * sxx - sx * sx, cyy = n * syy - sy * sy, czz = n * szz - sz * sz;
        double cxy = n * sxy - sx * sy, cxz = n * sxz - sx * sz, cyz = n * syz - sy * sz;
        double[][] c = {{cxx, cxy, cxz}, {cxy, cyy, cyz}, {cxz, cyz, czz}};
        double[] v1 = power(c, new double[] {1, 0.5, 0.25});
        double l1 = rayleigh(c, v1);
        double[][] d = new double[3][3];
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++) d[i][j] = c[i][j] - l1 * v1[i] * v1[j];
        double[] v2 = power(d, orthoStart(v1));
        v2 = orthonormal(v2, v1);
        double[] v3 = {v1[1] * v2[2] - v1[2] * v2[1], v1[2] * v2[0] - v1[0] * v2[2], v1[0] * v2[1] - v1[1] * v2[0]};
        main[0] = v1[0];
        main[1] = v1[1];
        main[2] = v1[2];
        int[] e = {extent(v1), extent(v2), extent(v3)};
        java.util.Arrays.sort(e);
        extent[0] = e[2];
        extent[1] = e[1];
        extent[2] = e[0];
        return this;
    }

    /** Extent along the main axis in blocks (projection range + 1). */
    int length() {
        return extent(main);
    }

    private int extent(double[] v) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            double p = xs[i] * v[0] + ys[i] * v[1] + zs[i] * v[2];
            if (p < lo) lo = p;
            if (p > hi) hi = p;
        }
        return (int) Math.round(hi - lo) + 1;
    }

    private static double[] orthoStart(double[] v1) {
        double[] s = Math.abs(v1[0]) < 0.9 ? new double[] {1, 0, 0} : new double[] {0, 1, 0};
        return orthonormal(s, v1);
    }

    private static double[] orthonormal(double[] v, double[] against) {
        double dot = v[0] * against[0] + v[1] * against[1] + v[2] * against[2];
        double[] o = {v[0] - dot * against[0], v[1] - dot * against[1], v[2] - dot * against[2]};
        double len = Math.sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2]);
        if (len < 1e-12) {
            double[] alt = Math.abs(against[2]) < 0.9 ? new double[] {0, 0, 1} : new double[] {1, 0, 0};
            return orthonormal(alt, against);
        }
        return new double[] {o[0] / len, o[1] / len, o[2] / len};
    }

    private static double[] power(double[][] c, double[] start) {
        double[] v = start.clone();
        normalize(v);
        for (int it = 0; it < 64; it++) {
            double[] w = {
                c[0][0] * v[0] + c[0][1] * v[1] + c[0][2] * v[2],
                c[1][0] * v[0] + c[1][1] * v[1] + c[1][2] * v[2],
                c[2][0] * v[0] + c[2][1] * v[1] + c[2][2] * v[2]};
            double len = Math.sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]);
            if (len < 1e-12) return v;
            v = new double[] {w[0] / len, w[1] / len, w[2] / len};
        }
        return v;
    }

    private static double rayleigh(double[][] c, double[] v) {
        double s = 0;
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++) s += v[i] * c[i][j] * v[j];
        return s;
    }

    private static void normalize(double[] v) {
        double len = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (len < 1e-12) {
            v[0] = 1;
            v[1] = 0;
            v[2] = 0;
            return;
        }
        v[0] /= len;
        v[1] /= len;
        v[2] /= len;
    }
}
