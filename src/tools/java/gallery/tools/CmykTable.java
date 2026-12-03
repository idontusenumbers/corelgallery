package gallery.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds CorelDRAW's CMYK to RGB conversion ({@code src/main/resources/gallery/codec/cmyk-coreldraw.tsv}) from the
 * output of {@link ColourSamples}.  CorelDRAW drew the previews soft-proofed (its colour manager: Kodak SWOP Proofer
 * CMYK - Coated Stock, on a generic gamma 2.2 monitor, per the Gallery viewer's profiles.ccm), so RGB colours are
 * altered in them too (pure red shows as 222,47,43).  To keep CMYK and RGB shapes consistent, two models are fitted:
 * <ul>
 *   <li>G: RGB to preview colour, multilinear on a 5x5x5 grid, least squares with a second-difference smoothness
 *   penalty, samples weighted by log(1 + pixels), the colours seen on more than 50,000 pixels 60 times more (they pin
 *   black, white and the primaries);</li>
 *   <li>F: CMYK to preview colour, multilinear on a grid with nodes at 0, 0.15, 0.5, 1 per ink (light tints drop
 *   fast: 10% black already shows as 221), same fitting.</li>
 * </ul>
 * The table holds, on a 9-per-ink grid, F's preview colour mapped back through G's tone curve per channel (G along
 * the grey axis, inverted).  Inverting G in full amplifies noise near black, where the previews compress tones (it
 * turned 100% black brown); the per-channel inverse stays stable.  Checked by holding out half of the colours: F
 * predicts them with mean error 12.8 (the simple formula: 32.2; the previews reproduce even RGB colours only to about
 * 12 under the same weighting), and the table, seen through G, reproduces all previews to 13.2.
 * <p>
 * Args: ColourSamples output file.  Prints the table.
 */
public final class CmykTable {
    static final int LUT = 9;

    public static void main(String[] args) throws Exception {
        List<double[]> rgb = new ArrayList<>(), cmyk = new ArrayList<>();   // inputs (0..1)..., r, g, b (0..255), weight
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            String[] f = line.trim().split(" ");
            if (f[0].equals("5")) {
                int p = Integer.parseInt(f[4], 16), px = Integer.parseInt(f[5]);
                rgb.add(new double[]{Integer.parseInt(f[1]) / 255.0, Integer.parseInt(f[2]) / 255.0, Integer.parseInt(f[3]) / 255.0,
                        p >> 16 & 255, p >> 8 & 255, p & 255, Math.log(1 + px) * (px > 50000 ? 60 : 1)});
            } else if (f[0].equals("2")) {
                int p = Integer.parseInt(f[5], 16), px = Integer.parseInt(f[6]);
                cmyk.add(new double[]{Integer.parseInt(f[1]) / 100.0, Integer.parseInt(f[2]) / 100.0, Integer.parseInt(f[3]) / 100.0,
                        Integer.parseInt(f[4]) / 100.0, p >> 16 & 255, p >> 8 & 255, p & 255, Math.log(1 + px)});
            }
        }
        Grid g = new Grid(3, new double[]{0, .25, .5, .75, 1}).fit(rgb, 0.1);
        Grid f = new Grid(4, new double[]{0, .15, .5, 1}).fit(cmyk, 0.3);
        // G's tone curve per channel along the grey axis, made monotone, for inverting
        double[][] tone = new double[3][256];
        for (int v = 0; v < 256; v++) {
            double[] o = g.at(new double[]{v / 255.0, v / 255.0, v / 255.0});
            for (int ch = 0; ch < 3; ch++) tone[ch][v] = v == 0 ? o[ch] : Math.max(o[ch], tone[ch][v - 1] + 1e-6);
        }
        System.out.println("# CorelDRAW's CMYK to RGB, as its previews show it relative to RGB colours: a " + LUT + "x" + LUT + "x" + LUT + "x" + LUT
                + " grid (C slowest, then M, Y, K;");
        System.out.println("# ink 0, 1/8 .. 1), RGB hex, interpolated multilinearly.  Written by the CmykTable tool from ColourSamples");
        System.out.println("# (" + cmyk.size() + " CMYK and " + rgb.size() + " RGB colours measured from the previews); see that tool and STATUS.md.");
        StringBuilder row = new StringBuilder();
        for (int c = 0; c < LUT; c++)
            for (int m = 0; m < LUT; m++)
                for (int y = 0; y < LUT; y++) {
                    row.setLength(0);
                    for (int k = 0; k < LUT; k++) {
                        double[] p = f.at(new double[]{c / (LUT - 1.0), m / (LUT - 1.0), y / (LUT - 1.0), k / (LUT - 1.0)});
                        int out = 0;
                        for (int ch = 0; ch < 3; ch++) out = out << 8 | invert(tone[ch], p[ch]);
                        row.append(k > 0 ? "\t" : "").append(String.format("%06x", out));
                    }
                    System.out.println(row);
                }
    }

    /** The input level 0..255 whose tone is {@code y}. */
    private static int invert(double[] t, double y) {
        if (y <= t[0]) return 0;
        if (y >= t[255]) return 255;
        int lo = 0;
        while (t[lo + 1] < y) lo++;
        return (int) Math.round(lo + (y - t[lo]) / (t[lo + 1] - t[lo]));
    }

    /** Multilinear interpolation on a grid with the same nodes on every axis over [0,1]^d, fitted per output channel. */
    static final class Grid {
        final int d, n, size;
        final double[] knots;
        double[][] vals;

        Grid(int d, double[] knots) {
            this.d = d;
            this.knots = knots;
            this.n = knots.length;
            int s = 1;
            for (int i = 0; i < d; i++) s *= n;
            this.size = s;
        }

        /** Grid nodes and their weights for point {@code x}. */
        int weights(double[] x, int[] nodes, double[] w) {
            int[] idx = new int[d];
            double[] fr = new double[d];
            for (int a = 0; a < d; a++) {
                double v = Math.min(1, Math.max(0, x[a]));
                int i = 0;
                while (i < n - 2 && v > knots[i + 1]) i++;
                idx[a] = i;
                fr[a] = (v - knots[i]) / (knots[i + 1] - knots[i]);
            }
            int count = 0;
            for (int corner = 0; corner < 1 << d; corner++) {
                double wt = 1;
                int node = 0;
                for (int a = 0; a < d; a++) {
                    int bit = corner >> (d - 1 - a) & 1;
                    wt *= bit == 1 ? fr[a] : 1 - fr[a];
                    node = node * n + idx[a] + bit;
                }
                if (wt > 0) { nodes[count] = node; w[count++] = wt; }
            }
            return count;
        }

        /** Least squares on {@code data} (d inputs, 3 outputs 0..255, weight) with a second-difference penalty. */
        Grid fit(List<double[]> data, double smooth) {
            vals = new double[3][];
            int[] nodes = new int[1 << d];
            double[] w = new double[1 << d];
            for (int ch = 0; ch < 3; ch++) {
                double[][] a = new double[size][size];
                double[] b = new double[size];
                for (double[] s : data) {
                    int k = weights(s, nodes, w);
                    double ww = s[d + 3];
                    for (int i = 0; i < k; i++) {
                        b[nodes[i]] += ww * w[i] * s[d + ch] / 255;
                        for (int j = 0; j < k; j++) a[nodes[i]][nodes[j]] += ww * w[i] * w[j];
                    }
                }
                for (int node = 0; node < size; node++) {
                    int t = node;
                    int[] co = new int[d];
                    for (int ax = d - 1; ax >= 0; ax--) { co[ax] = t % n; t /= n; }
                    for (int ax = 0; ax < d; ax++) {
                        if (co[ax] == 0 || co[ax] == n - 1) continue;
                        int st = 1;
                        for (int q = ax + 1; q < d; q++) st *= n;
                        int[] tri = {node - st, node, node + st};
                        double[] cf = {1, -2, 1};
                        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) a[tri[i]][tri[j]] += smooth * cf[i] * cf[j];
                    }
                }
                for (int i = 0; i < size; i++) a[i][i] += 1e-6;
                vals[ch] = solve(a, b);
            }
            return this;
        }

        /** The fitted colour at {@code x}, 0..255 per channel. */
        double[] at(double[] x) {
            int[] nodes = new int[1 << d];
            double[] w = new double[1 << d];
            int k = weights(x, nodes, w);
            double[] o = new double[3];
            for (int ch = 0; ch < 3; ch++) for (int i = 0; i < k; i++) o[ch] += 255 * w[i] * vals[ch][nodes[i]];
            return o;
        }

        private static double[] solve(double[][] a, double[] b) {
            int n = b.length;
            for (int c = 0; c < n; c++) {
                int p = c;
                for (int r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[p][c])) p = r;
                double[] tr = a[c]; a[c] = a[p]; a[p] = tr;
                double tb = b[c]; b[c] = b[p]; b[p] = tb;
                if (Math.abs(a[c][c]) < 1e-12) continue;
                for (int r = 0; r < n; r++) {
                    if (r == c || a[r][c] == 0) continue;
                    double f = a[r][c] / a[c][c];
                    for (int k = c; k < n; k++) a[r][k] -= f * a[c][k];
                    b[r] -= f * b[c];
                }
            }
            double[] x = new double[n];
            for (int i = 0; i < n; i++) x[i] = Math.abs(a[i][i]) > 1e-12 ? b[i] / a[i][i] : 0;
            return x;
        }
    }
}
