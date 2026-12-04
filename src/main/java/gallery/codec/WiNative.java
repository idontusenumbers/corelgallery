package gallery.codec;

/**
 * Corel's .WI photos (Summus wavelet image) decoded in Java: a port of swi32.dll's decoder for the one parameter set
 * all of Corel's photos use (version 4, 24-bit, 5 levels).  Checked pixel for pixel against the DLL, run in
 * {@link X86Vm}, on every photo on the discs (gradle wiCheckAll); anything else goes to the DLL.
 *
 * <p>The low band comes first as plain numbers, in luma and two colour differences, turned to red, green and blue.
 * Then for each finer level: each plane is expanded by bilinear prediction, and the level's detail coefficients
 * follow per channel and band, their positions as a quadtree and their sizes adaptive-Huffman coded; each one adds
 * its wavelet's stencil, in the channel's colour mix, to all three planes.  Last, the planes become bytes.
 *
 * <p>Planes are int[rows + 1][cols + 1] with index 0 standing for row/column -1 (the DLL's planes have a border there).
 * Addresses in the comments are the DLL's functions.
 */
final class WiNative {
    private WiNative() {}

    /**
     * 100194c0: expands the previous level's coarse image (top-left Hh x Wh of the plane) to the level's full
     * Hn x Wn grid in place, by bilinear prediction with the DLL's rounding: coarse samples to even positions as
     * (v + 1) >> 1, between two as (a + b + 2) >> 2, between four as (sum + 4ish) >> 3.  Worked from the bottom right
     * so that nothing still to be read is overwritten.
     */
    static void expand(int[][] p, int h, int w, int level) {
        int s = 1 << (level + 1);
        int hn = (h + s - 2) >> level, wn = (w + s - 2) >> level;
        int oddR = (hn - 1) & 1, hh = (hn + 2) >> 1;
        int oddC = (wn - 1) & 1, wh = (wn + 2) >> 1;
        if (oddR != 0) expandRow(p[hn - 1 + 1], p[hh - 1 + 1], wn, wh, oddC);
        expandRow(p[hn - oddR - 1 + 1], p[hh - oddR - 1 + 1], wn, wh, oddC);
        for (int r = hh - oddR - 2; r >= 0; r--) {
            int[] fa = p[2 * r + 1], fb = p[2 * r + 1 + 1], c0 = p[r + 1], c1 = p[r + 1 + 1];
            int j = wn - 1 + 1, i = wh - 1 + 1;   // array indices (column + 1)
            if (oddC != 0) {
                int t1 = c1[i] + 1, t0 = c0[i] + 1;
                i--;
                fb[j] = (t1 + t0) >> 2;
                fa[j] = t0 >> 1;
                j--;
            }
            int s0 = c0[i] + 1;
            fa[j] = s0 >> 1;
            int prev = c1[i] + s0 + 1;
            fb[j] = prev >> 2;
            i--;
            j--;
            for (int n = wh - oddC - 2; n > 0; n--) {
                int s0n = c0[i] + 1;
                fa[j] = (s0 + s0n) >> 2;
                fa[j - 1] = s0n >> 1;
                int sum = s0n + c1[i] + 1;
                fb[j] = (prev + sum) >> 3;
                fb[j - 1] = sum >> 2;
                prev = sum;
                s0 = s0n;
                i--;
                j -= 2;
            }
            int t0 = c0[i] + 1;
            fa[j] = (s0 + t0) >> 2;
            int sum = t0 + c1[i] + 1;
            fb[j] = (prev + sum) >> 3;
            fb[j - 1] = sum >> 2;
            fa[j - 1] = t0 >> 1;
        }
    }

    /** One row of {@link #expand}: dst's first wn samples from src's first wh. */
    private static void expandRow(int[] dst, int[] src, int wn, int wh, int oddC) {
        int j = wn - 1 + 1, i = wh - 1 + 1;
        if (oddC != 0) {
            dst[j--] = (src[i--] + 1) >> 1;
        }
        int s = src[i--] + 1;
        dst[j--] = s >> 1;
        for (int n = wh - oddC - 1; n > 0; n--) {
            int a = src[i--] + 1;
            dst[j] = (s + a) >> 2;
            dst[j - 1] = a >> 1;
            j -= 2;
            s = a;
        }
    }

    /** The DLL's bit reader (1000ab10 / 1000abc0): MSB first; past the end it sets {@link #err} and reads 0. */
    static final class Bits {
        final byte[] data;
        int pos, end, mask = 0x80, cur;
        boolean err;

        Bits(byte[] data, int pos, int end) { this.data = data; this.pos = pos; this.end = end; }

        int bit() {
            if (mask == 0x80) {
                if (pos >= end) { err = true; return 0; }
                cur = data[pos++] & 0xFF;
            }
            int b = cur & mask;
            mask >>= 1;
            if (mask == 0) mask = 0x80;
            return b != 0 ? 1 : 0;
        }

        /** n bits (1..31), the first one highest; 0 if the data ran out. */
        int bits(int n) {
            int v = 0;
            for (int m = 1 << (n - 1); m != 0; m >>= 1) {
                if (mask == 0x80) {
                    if (pos >= end) { err = true; return 0; }
                    cur = data[pos++] & 0xFF;
                }
                if ((cur & mask) != 0) v |= m;
                mask >>= 1;
                if (mask == 0) mask = 0x80;
            }
            return v;
        }

        /** 1000a970: on to the next whole byte. */
        void align() { mask = 0x80; }
    }

    /**
     * The DLL's adaptive Huffman code (100280b0 and friends; FGK): nsym byte symbols plus nsym (a normal symbol) and
     * nsym + 1, the escape for a symbol not seen yet, which follows in 8 plain bits.  Node i's children are child[i]
     * and child[i] + 1; nodes are kept in order of falling weight.
     */
    static final class Huffman {
        final int nsym;
        final int[] parent, child, weight, node;   // node: symbol to node, -1 unseen
        final boolean[] leaf;
        int next;

        Huffman(int nsym) {
            this.nsym = nsym;
            int n = 2 * nsym + 3;
            parent = new int[n]; child = new int[n]; weight = new int[n]; leaf = new boolean[n];
            node = new int[nsym + 2];
            java.util.Arrays.fill(node, -1);
            parent[0] = -1; child[0] = 1; weight[0] = 2;
            parent[1] = 0; leaf[1] = true; child[1] = nsym; weight[1] = 1; node[nsym] = 1;
            parent[2] = 0; leaf[2] = true; child[2] = nsym + 1; weight[2] = 1; node[nsym + 1] = 2;
            next = 3;
            for (int s = 0; s < 3; s++) { add(s); update(s); }
        }

        /** 10028700: a new symbol, by splitting the last node into itself and the symbol (weight 0). */
        void add(int s) {
            if (node[s] != -1) return;
            int n = next, d = n - 1;
            next = n + 2;
            parent[n] = d; leaf[n] = leaf[d]; child[n] = child[d]; weight[n] = weight[d];
            node[child[n]] = n;
            child[d] = n; leaf[d] = false;
            child[n + 1] = s; leaf[n + 1] = true; weight[n + 1] = 0; parent[n + 1] = d;
            node[s] = n + 1;
        }

        /** 100283a0: one more of symbol s, keeping the nodes in order of weight. */
        void update(int s) {
            if (weight[0] == 0x80000000) throw new IllegalStateException("Huffman weights overflow");
            for (int x = node[s]; x != -1; x = parent[x]) {
                int w = ++weight[x];
                int i = x - 1;
                while (i >= 0 && Integer.compareUnsigned(weight[i], w) < 0) i--;
                if (++i != x) { swap(x, i); x = i; }
            }
        }

        /** 100285f0: nodes a and b change places (each slot keeps its parent). */
        private void swap(int a, int b) {
            if (leaf[a]) node[child[a]] = b; else { parent[child[a]] = b; parent[child[a] + 1] = b; }
            if (leaf[b]) node[child[b]] = a; else { parent[child[b]] = a; parent[child[b] + 1] = a; }
            boolean l = leaf[a]; leaf[a] = leaf[b]; leaf[b] = l;
            int c = child[a]; child[a] = child[b]; child[b] = c;
            int w = weight[a]; weight[a] = weight[b]; weight[b] = w;
        }

        /** 100282c0 with 8-bit escapes: one symbol, or 0 if the data ran out. */
        int decode(Bits in) {
            int x = 0;
            while (!leaf[x]) {
                x = child[x] + in.bit();
                if (in.err) return 0;
            }
            int s = child[x];
            if (s == nsym + 1) {
                s = in.bits(8);
                if (in.err) return 0;
                if (s >= nsym) { update(nsym + 1); return s; }
                add(s);
            }
            update(s);
            return s;
        }

        /** 10028360: a symbol, or for 255 and up (256 for 255 + more) the next value * 256 + the symbol after. */
        int value(Bits in) {
            int v = decode(in);
            if (v < 255) return v;
            int hi = value(in);
            return (hi << 8) + decode(in);
        }
    }

    /** Thrown for a file outside the one parameter set every Corel photo uses (the caller falls back to the DLL). */
    static final class Unsupported extends Exception {
        Unsupported(String m) { super(m); }
    }

    /** Decodes a .wi photo to packed RGB, or throws {@link Unsupported}. */
    static java.awt.image.BufferedImage decode(byte[] wi) throws Unsupported {
        return new Decoder(wi).run();
    }

    private static final class Decoder {
        final Bits in;
        int h, w, q, ch;
        int[][][] p;
        Huffman huff;
        int hn, wn, hh, wh, band;

        Decoder(byte[] wi) { in = new Bits(wi, 0, wi.length); }

        java.awt.image.BufferedImage run() throws Unsupported {
            header();
            int levels = Math.max(0, 31 - Integer.numberOfLeadingZeros(Math.min(h, w) - 2) - 2);
            p = new int[3][h + 1][w + 1];
            for (int c = 0; c < 3; c++) lowBand(c, levels);
            colour(levels);
            for (int level = levels - 1; level >= 0; level--) {
                int s = 1 << (level + 1);
                hn = (h + s - 2) >> level; wn = (w + s - 2) >> level;
                hh = (hn + 2) >> 1; wh = (wn + 2) >> 1;
                for (int c = 0; c < 3; c++) expand(p[c], h, w, level);
                if (in.err) continue;
                boolean lumaOnly = false;
                if (in.bit() == 0) {
                    if (in.bit() == 0) continue;
                    lumaOnly = true;
                }
                for (ch = 0; ch < 3 && !(lumaOnly && ch > 0); ch++) {
                    huff = new Huffman(256);
                    for (band = 0; band < 3 && !in.err; band++) {
                        int r0 = band == 0 ? 0 : hh, r1 = band == 0 ? hh : hn;
                        int c0 = band == 1 ? 0 : wh, c1 = band == 1 ? wh : wn;
                        if (in.bit() != 0) quad(r0, r1, c0, c1);
                    }
                }
            }
            return image();
        }

        /** 1000d930: the header, which must be the parameter set all of Corel's photos share. */
        void header() throws Unsupported {
            if (in.bits(8) != 'W' || in.bits(8) != 'I') throw new Unsupported("not WI");
            int version = in.bits(8);
            h = in.bits(8) << 8 | in.bits(8);
            w = in.bits(8) << 8 | in.bits(8);
            int depth = in.bits(5);
            int channels = in.bit() != 0 ? 3 : 1;
            q = in.bits(in.bit() != 0 ? 8 : 16);
            int f134 = in.bits(2), f108 = in.bits(2), f104 = in.bits(2);
            int u1 = 0, u2 = 0, u3 = 0;
            while (in.bit() != 0) u1++;
            while (in.bit() != 0) u2++;
            while (in.bit() != 0) u3++;
            int fd4 = in.bit();
            if (version != 4 || depth != 8 || channels != 3 || f134 != 2 || f108 != 2 || f104 != 1
                    || u1 != 0 || u2 != 0 || u3 != 0 || fd4 != 0 || h < 8 || w < 8 || h > 16384 || w > 16384)
                throw new Unsupported("parameters");
            if (in.bit() == 0) in.bits(24);   // a colour
            in.bits(8);
            for (int i = 0; i < 2; i++) if (in.bit() != 0) { int n = in.bits(16); for (int k = 0; k < n; k++) in.bits(8); }
            in.align();
            if (in.err) throw new Unsupported("truncated header");
        }

        /** 1000dfa0: the coarsest level, plain numbers of a fixed width. */
        void lowBand(int c, int levels) {
            int s = 1 << (levels + 1), rows = (h + s - 2) >> levels, cols = (w + s - 2) >> levels;
            int unit = q << 5, n = in.bits(5), off = n > 0 ? in.bits(n) : 0;
            for (int r = 0; r < rows; r++) {
                int[] row = p[c][r + 1];
                for (int k = 0; k < cols; k++) {
                    int v = (n > 0 ? in.bits(n) : 0) - off;
                    row[k + 1] = v > 0 ? (2 * v + 1) * unit : v < 0 ? (2 * v - 1) * unit : c == 0 ? unit : 0;
                }
            }
        }

        /** 100143e0: the coarsest level from luma and two colour differences to red, green and blue. */
        void colour(int levels) {
            int s = 1 << (levels + 1), rows = (h + s - 2) >> levels, cols = (w + s - 2) >> levels;
            for (int r = 1; r <= rows; r++) {
                int[] a = p[0][r], b = p[1][r], c = p[2][r];
                for (int k = 1; k <= cols; k++) {
                    int y = a[k], u = b[k], v = c[k];
                    a[k] = (v * 5) / 8 + u + y;
                    b[k] = ((v * -5) / 8 - u / 4) + y;
                    c[k] = ((v * 7) / 4 - u) + y;
                }
            }
        }

        /** 10026d40: which coefficients of a rectangle are present, as a quadtree. */
        void quad(int r0, int r1, int c0, int c1) {
            while (c1 - c0 > 2 && r1 - r0 > 2) {
                int rm = r0 + ((r1 - r0) >> 1), cm = c0 + ((c1 - c0) >> 1);
                int[] order;
                if (in.bit() != 0) order = ONE[in.bit() << 1 | in.bit()];
                else if (in.bit() != 0) order = in.bit() != 0 ? TWO[in.bit() << 1 | in.bit()] : in.bit() != 0 ? TR_BL : TL_BR;
                else order = in.bit() != 0 ? THREE[in.bit() << 1 | in.bit()] : ALL;
                for (int i = 0; ; i++) {
                    int qd = order[i];
                    int a = (qd & 2) == 0 ? r0 : rm, b = (qd & 2) == 0 ? rm : r1;
                    int c = (qd & 1) == 0 ? c0 : cm, d = (qd & 1) == 0 ? cm : c1;
                    if (i == order.length - 1) { r0 = a; r1 = b; c0 = c; c1 = d; break; }
                    quad(a, b, c, d);
                }
            }
            int n = (r1 - r0) * (c1 - c0) - 1;
            if (n == 3) {
                int mask = mask4(), bit = 8;
                for (int r = r0; r < r1; r++)
                    for (int c = c0; c < c1; c++, bit >>= 1)
                        if ((mask & bit) != 0) coefficient(r, c);
                return;
            }
            int zeros = 0;
            for (int r = r0; r < r1; r++)
                for (int c = c0; c < c1; c++) {
                    if (zeros == n || in.bit() != 0) coefficient(r, c);
                    else zeros++;
                }
        }

        private static final int[][] ONE = {{0}, {1}, {2}, {3}};
        private static final int[][] TWO = {{0, 1}, {2, 3}, {0, 2}, {1, 3}};
        private static final int[] TR_BL = {1, 2}, TL_BR = {0, 3}, ALL = {0, 1, 2, 3};
        private static final int[][] THREE = {{0, 1, 3}, {1, 3, 2}, {3, 2, 0}, {2, 0, 1}};

        /** Which of a 2 x 2 block's four are present (never none), first one the highest bit. */
        int mask4() {
            if (in.bit() != 0) return in.bit() != 0 ? (in.bit() != 0 ? 1 : 2) : (in.bit() != 0 ? 4 : 8);
            if (in.bit() != 0) {
                if (in.bit() != 0) return in.bit() != 0 ? (in.bit() != 0 ? 9 : 3) : (in.bit() != 0 ? 6 : 12);
                return in.bit() != 0 ? 5 : 10;
            }
            if (in.bit() != 0) return in.bit() != 0 ? (in.bit() != 0 ? 13 : 11) : (in.bit() != 0 ? 7 : 14);
            return 15;
        }

        /** 10027600: one coefficient's value, added to all three planes in their colour mix (10030730). */
        void coefficient(int r, int c) {
            int sign = in.bit();
            int a = (huff.value(in) + 1) * q + (q >> 1);
            if (sign != 0) a = -a;
            if (in.err) return;
            int v0, v1, v2;
            if (ch == 0) { v0 = a; v1 = a; v2 = a; }
            else if (ch == 1) { v0 = 2 * a; v1 = -(a >> 1); v2 = -(2 * a); }
            else { v0 = (a >> 2) + a; v1 = -((a >> 2) + a); v2 = 4 * a - (a >> 1); }
            int scale = band == 2 ? 1 : 2;
            if (band == 0) { low(r, hn, hh, rp, rw); high(c, wn, wh, cp, cw); }
            else if (band == 1) { high(r, hn, hh, rp, rw); low(c, wn, wh, cp, cw); }
            else { high(r, hn, hh, rp, rw); high(c, wn, wh, cp, cw); }
            add(p[0], v0 * scale); add(p[1], v1 * scale); add(p[2], v2 * scale);
        }

        // the stencil's taps along rows and columns (position, weight), ended by a weight of 0
        private final int[] rp = new int[6], rw = new int[6], cp = new int[6], cw = new int[6];

        private void add(int[][] plane, int v) {
            for (int i = 0; rw[i] != 0; i++) {
                int[] row = plane[rp[i] + 1];
                int vr = v * rw[i];
                for (int j = 0; cw[j] != 0; j++) row[cp[j] + 1] += vr * cw[j];
            }
        }

        /** Low-pass synthesis taps 1 2 1 for index i of a low band of nlow in a level of n, with the DLL's edges. */
        private static void low(int i, int n, int nlow, int[] pos, int[] wt) {
            int k = 0, x = 2 * i;
            if (i == 0) { pos[k] = 0; wt[k++] = 2; pos[k] = 1; wt[k++] = 1; }
            else if (i == (n - 1) >> 1) { pos[k] = x - 1; wt[k++] = 1; pos[k] = x; wt[k++] = 2; }
            else if (i == nlow - 1) { pos[k] = n - 1; wt[k++] = 2; }
            else { pos[k] = x - 1; wt[k++] = 1; pos[k] = x; wt[k++] = 2; pos[k] = x + 1; wt[k++] = 1; }
            wt[k] = 0;
        }

        private static final int[] HIGH = {-1, -2, 6, -2, -1};

        /** High-pass synthesis taps -1 -2 6 -2 -1 for index i (nlow..n-1), dropping those over the edges. */
        private static void high(int i, int n, int nlow, int[] pos, int[] wt) {
            int x = 2 * (i - nlow) + 1, from = i == nlow ? 1 : 0, to = i == n - 1 ? 4 : 5, k = 0;
            for (int t = from; t < to; t++) { pos[k] = x - 2 + t; wt[k++] = HIGH[t]; }
            wt[k] = 0;
        }

        /** 10014a40: planes to 8-bit RGB, (v + 16) >> 5 clamped. */
        java.awt.image.BufferedImage image() {
            var img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
            int[] px = ((java.awt.image.DataBufferInt) img.getRaster().getDataBuffer()).getData();
            for (int r = 0; r < h; r++) {
                int[] a = p[0][r + 1], b = p[1][r + 1], c = p[2][r + 1];
                for (int k = 0; k < w; k++)
                    px[r * w + k] = byteOf(a[k + 1]) << 16 | byteOf(b[k + 1]) << 8 | byteOf(c[k + 1]);
            }
            return img;
        }

        private static int byteOf(int v) {
            v += 16;
            return v >= 0x2000 ? 255 : v < 0 ? 0 : v >> 5;
        }
    }
}
