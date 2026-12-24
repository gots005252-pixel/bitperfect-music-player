package jp.tokan.bitperfect;

import java.io.IOException;

/**
 * Apple Lossless（ALAC）の復号。ALAC のデコーダーが載っていない機種（Pixel など）があるため、アプリ側で持つ。
 * Apple が公開している ALAC の仕様（Apache License 2.0 の参照実装）に沿う。Android の API は使わない。
 */
final class AlacDecoder {
    final int sampleRate, channels, bits;
    /** 出力の 1 サンプルのバイト数（16bit → 2、20/24bit → 3、32bit → 4。リトルエンディアン）。 */
    final int outBytes;
    /** 1 パケットの復号結果の最大バイト数。 */
    final int maxOutput;

    private final int frameLength, pb0, mb0, kb;
    private final int[][] pcm;
    private final int[] shiftU, shiftV;
    private final short[] coefU = new short[32], coefV = new short[32];

    private byte[] in = new byte[0];
    private int pos, end; // ビット単位

    /** cookie は MP4 の alac ボックスの中身（ALACSpecificConfig、24 バイト）。 */
    AlacDecoder(byte[] cookie) throws IOException {
        int o = 0;
        // 古い形式：frma / alac ボックスで包まれている
        if (cookie.length >= 12 && tag(cookie, 4, "frma")) o = 12;
        if (cookie.length >= o + 12 && tag(cookie, o + 4, "alac")) o += 12;
        if (cookie.length < o + 24) throw new IOException("ALAC header is missing");
        frameLength = be32(cookie, o);
        bits = cookie[o + 5] & 255;
        pb0 = cookie[o + 6] & 255;
        mb0 = cookie[o + 7] & 255;
        kb = cookie[o + 8] & 255;
        channels = cookie[o + 9] & 255;
        sampleRate = be32(cookie, o + 20);
        if (cookie[o + 4] != 0 || frameLength < 1 || frameLength > 65536 || channels < 1 || channels > 8 || kb < 1 || kb > 31
                || sampleRate <= 0 || (bits != 16 && bits != 20 && bits != 24 && bits != 32))
            throw new IOException("Unsupported ALAC header (" + bits + "bit, " + channels + "ch, " + sampleRate + " Hz)");
        outBytes = bits == 16 ? 2 : bits == 32 ? 4 : 3;
        maxOutput = frameLength * channels * outBytes;
        pcm = new int[channels][frameLength];
        shiftU = new int[frameLength];
        shiftV = new int[frameLength];
    }

    private static boolean tag(byte[] b, int o, String s) {
        for (int i = 0; i < 4; i++) if (b[o + i] != s.charAt(i)) return false;
        return true;
    }

    private static int be32(byte[] b, int o) {
        return (b[o] & 255) << 24 | (b[o + 1] & 255) << 16 | (b[o + 2] & 255) << 8 | (b[o + 3] & 255);
    }

    /** 1 パケットを復号して out に書き、バイト数を返す。 */
    int decode(byte[] packet, int size, byte[] out) throws IOException {
        if (in.length < size + 16) in = new byte[size + 16];
        System.arraycopy(packet, 0, in, 0, size);
        java.util.Arrays.fill(in, size, size + 16, (byte) 0); // 終わりを越えて読んでも配列の外に出ないように
        pos = 0;
        end = size * 8;
        int ch = 0, n = frameLength;
        while (ch < channels) {
            int tag = read(3);
            if (tag == 0 || tag == 3) { // 1ch（SCE）・LFE
                n = element(ch, false);
                ch += 1;
            } else if (tag == 1) { // 2ch の組（CPE）
                if (ch + 2 > channels) throw broken();
                n = element(ch, true);
                ch += 2;
            } else if (tag == 4) { // 付加データ
                read(4);
                boolean align = read(1) != 0;
                int c = read(8);
                if (c == 255) c += read(8);
                if (align) pos = (pos + 7) & ~7;
                skip(c * 8);
            } else if (tag == 6) { // 詰め物
                int c = read(4);
                if (c == 15) c += read(8) - 1;
                skip(c * 8);
            } else throw broken(); // 終わりの印がチャンネルより先に来た、または未定義
        }
        return write(n, out);
    }

    private int element(int ch, boolean pair) throws IOException {
        read(4);
        if (read(12) != 0) throw broken();
        int h = read(4);
        int shift = (h >> 1 & 3) * 8;
        if (shift == 24) throw broken();
        int n = (h & 8) != 0 ? read(32) : frameLength;
        if (n < 1 || n > frameLength) throw broken();
        int[] u = pcm[ch], v = pair ? pcm[ch + 1] : null;

        if ((h & 1) != 0) { // 圧縮していないパケット
            for (int i = 0; i < n; i++) {
                u[i] = signed(bits);
                if (pair) v[i] = signed(bits);
            }
            return n;
        }

        int width = bits - shift + (pair ? 1 : 0);
        if (width > 32 || width < 1) throw broken();
        int mixBits = read(8), mixRes = (byte) read(8);
        int hu = read(16);
        for (int i = 0; i < (hu & 31); i++) coefU[i] = (short) read(16);
        int hv = 0;
        if (pair) {
            hv = read(16);
            for (int i = 0; i < (hv & 31); i++) coefV[i] = (short) read(16);
        }
        if (shift != 0) { // 下位ビットは圧縮せずにまとめて入っている
            for (int i = 0; i < n; i++) {
                shiftU[i] = read(shift);
                if (pair) shiftV[i] = read(shift);
            }
        }
        channel(u, n, hu, coefU, width);
        if (pair) {
            channel(v, n, hv, coefV, width);
            if (mixRes != 0) for (int i = 0; i < n; i++) {
                int l = u[i] + v[i] - ((mixRes * v[i]) >> mixBits);
                v[i] = l - v[i];
                u[i] = l;
            }
        }
        if (shift != 0) for (int i = 0; i < n; i++) {
            u[i] = u[i] << shift | shiftU[i];
            if (pair) v[i] = v[i] << shift | shiftV[i];
        }
        return n;
    }

    private void channel(int[] x, int n, int head, short[] coef, int width) throws IOException {
        entropy(x, n, pb0 * (head >> 5 & 7) / 4, width);
        if (head >> 12 != 0) predict(x, n, null, 31, width, 0);
        predict(x, n, coef, head & 31, width, head >> 8 & 15);
    }

    /** 適応 Golomb 符号 → 予測の残差。 */
    private void entropy(int[] x, int n, int pb, int width) throws IOException {
        int mb = mb0, zero = 0, c = 0;
        while (c < n) {
            int k = Math.min(31 - Integer.numberOfLeadingZeros((mb >>> 9) + 3), kb);
            int d = golomb((1 << k) - 1, k, width);
            int e = d + zero;
            x[c++] = (e & 1) != 0 ? -((e + 1) >>> 1) : e >>> 1;
            mb = pb * e + mb - ((pb * mb) >>> 9);
            if (Integer.compareUnsigned(d, 0xffff) > 0) mb = 0xffff;
            zero = 0;
            if (mb < 128 && c < n) { // 0 の連続
                zero = 1;
                k = Integer.numberOfLeadingZeros(mb) - 24 + ((mb + 16) >> 6);
                int run = golomb(((1 << k) - 1) & ((1 << kb) - 1), k, 16);
                if (run < 0 || run > n - c) throw broken();
                java.util.Arrays.fill(x, c, c + run, 0);
                c += run;
                if (run >= 65535) zero = 0;
                mb = 0;
            }
        }
        if (pos > end) throw broken();
    }

    private int golomb(int m, int k, int width) {
        int pre = Integer.numberOfLeadingZeros(~peek());
        if (pre >= 9) {
            pos += 9;
            return read0(width);
        }
        pos += pre + 1;
        int v = peek() >>> (32 - k);
        if (v < 2) {
            pos += k - 1;
            return pre * m;
        }
        pos += k;
        return pre * m + v - 1;
    }

    /** 残差 → 波形（係数は 1 サンプルごとに更新される）。x を上書きする。 */
    private static void predict(int[] x, int n, short[] coef, int order, int width, int den) {
        if (order == 0) return;
        int s = 32 - width;
        int warm = order == 31 ? n : Math.min(order + 1, n);
        for (int j = 1; j < warm; j++) x[j] = (x[j] + x[j - 1]) << s >> s;
        int half = den > 0 ? 1 << (den - 1) : 0;
        for (int j = warm; j < n; j++) {
            int top = x[j - order - 1], sum = 0;
            for (int k = 0; k < order; k++) sum += coef[k] * (x[j - 1 - k] - top);
            int left = x[j];
            x[j] = (left + top + ((sum + half) >> den)) << s >> s;
            int sg = Integer.signum(left);
            for (int k = order - 1; k >= 0 && left * sg > 0; k--) {
                int dd = top - x[j - 1 - k];
                int sn = Integer.signum(dd) * sg;
                coef[k] -= sn;
                left -= (order - k) * ((sn * dd) >> den);
            }
        }
    }

    // ALAC の 5.1ch は C L R Ls Rs LFE の順 → Android は L R C LFE Ls Rs
    private static final int[] ORDER_51 = {1, 2, 0, 5, 3, 4};

    private int write(int n, byte[] out) {
        int step = channels * outBytes, up = bits == 20 ? 4 : 0;
        for (int c = 0; c < channels; c++) {
            int[] x = pcm[channels == 6 ? ORDER_51[c] : c];
            for (int i = 0, p = c * outBytes; i < n; i++, p += step) {
                int v = x[i] << up;
                out[p] = (byte) v;
                out[p + 1] = (byte) (v >> 8);
                if (outBytes > 2) out[p + 2] = (byte) (v >> 16);
                if (outBytes > 3) out[p + 3] = (byte) (v >> 24);
            }
        }
        return n * step;
    }

    // ---- ビット読み出し

    /** 今の位置から 32 ビット（位置は進めない）。終わりを越えたら 0。 */
    private int peek() {
        if (pos >= end) return 0;
        int i = pos >> 3, r = pos & 7;
        int w = be32(in, i);
        return r == 0 ? w : w << r | (in[i + 4] & 255) >>> (8 - r);
    }

    private int read0(int n) {
        int v = peek() >>> (32 - n);
        pos += n;
        return v;
    }

    private int read(int n) throws IOException {
        int v = read0(n);
        if (pos > end) throw broken();
        return v;
    }

    private int signed(int n) throws IOException {
        return read(n) << (32 - n) >> (32 - n);
    }

    private void skip(int n) throws IOException {
        pos += n;
        if (pos > end) throw broken();
    }

    private static IOException broken() {
        return new IOException("ALAC data is damaged");
    }
}
