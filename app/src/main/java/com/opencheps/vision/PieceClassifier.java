package com.opencheps.vision;

import android.graphics.Bitmap;
import android.util.Log;

import com.opencheps.util.Side;

public class PieceClassifier {

    private static final String TAG = "OC/Classifier";

    private static final char[] START_WHITE_POV = {
        'r','n','b','q','k','b','n','r',
        'p','p','p','p','p','p','p','p',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        'P','P','P','P','P','P','P','P',
        'R','N','B','Q','K','B','N','R'
    };

    private SquareSampler.Sample[] templates;
    private SquareSampler.Sample[] previousFrame;
    private char[] previousLabels;
    private char[] labels;
    private float emptyEdgeMax;
    private float occupiedEdgeMin;
    private float pieceColorThreshold;
    private float frameChangeThreshold;
    private final float[] emptySquareLum = new float[2];
    private float whitePieceLumDeltaAvg;
    private float blackPieceLumDeltaAvg;
    private boolean trained;
    private Side bootstrapSide;

    public boolean isTrained() { return trained; }
    public Side bootstrapSide() { return bootstrapSide; }

    public synchronized boolean tryBootstrap(Bitmap bmp, BoardDetector.Board board) {
        if (board == null) return false;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return false;

        float maxEmptyEdge = 0;
        int emptyCount = 0;
        for (int r = 2; r <= 5; r++) for (int f = 0; f < 8; f++) {
            float e = samples[r * 8 + f].edgeEnergy;
            if (e > maxEmptyEdge) maxEmptyEdge = e;
            emptyCount++;
        }

        float minOccupiedEdge = Float.MAX_VALUE;
        int occCount = 0;
        for (int r = 0; r < 8; r++) {
            if (r >= 2 && r <= 5) continue;
            for (int f = 0; f < 8; f++) {
                float e = samples[r * 8 + f].edgeEnergy;
                if (e < minOccupiedEdge) minOccupiedEdge = e;
                occCount++;
            }
        }

        if (minOccupiedEdge < maxEmptyEdge * 1.5f) {
            Log.i(TAG, "bootstrap reject: minOccupied=" + minOccupiedEdge
                    + " maxEmpty=" + maxEmptyEdge);
            return false;
        }

        emptyEdgeMax = maxEmptyEdge;
        occupiedEdgeMin = minOccupiedEdge;
        pieceColorThreshold = (maxEmptyEdge + minOccupiedEdge) * 0.5f;

        float topLumSum = 0, botLumSum = 0;
        int topN = 0, botN = 0;
        for (int f = 0; f < 8; f++) {
            for (int r : new int[]{0, 1}) {
                topLumSum += samples[r * 8 + f].meanLum;
                topN++;
            }
            for (int r : new int[]{6, 7}) {
                botLumSum += samples[r * 8 + f].meanLum;
                botN++;
            }
        }
        if (topN == 0 || botN == 0) return false;
        float topAvg = topLumSum / topN;
        float botAvg = botLumSum / botN;
        Side side = botAvg > topAvg ? Side.WHITE : Side.BLACK;

        char[] map = side == Side.WHITE ? START_WHITE_POV : flipLabels(START_WHITE_POV);
        templates = samples;
        labels = map;
        bootstrapSide = side;

        // Learn the empty-board luminance independently for both square colours.
        // This removes the old classifier's bias toward light/dark backgrounds.
        float[] emptySum = new float[2];
        int[] emptyN = new int[2];
        for (int r = 2; r <= 5; r++) {
            for (int f = 0; f < 8; f++) {
                int parity = (r + f) & 1;
                emptySum[parity] += samples[r * 8 + f].meanLum;
                emptyN[parity]++;
            }
        }
        for (int p = 0; p < 2; p++) {
            emptySquareLum[p] = emptyN[p] == 0 ? 0.5f : emptySum[p] / emptyN[p];
        }

        float whiteDeltaSum = 0; int whiteN = 0;
        float blackDeltaSum = 0; int blackN = 0;
        for (int i = 0; i < 64; i++) {
            char c = labels[i];
            if (c == '.') continue;
            int parity = ((i / 8) + (i % 8)) & 1;
            float delta = samples[i].meanLum - emptySquareLum[parity];
            if (Character.isUpperCase(c)) { whiteDeltaSum += delta; whiteN++; }
            else                          { blackDeltaSum += delta; blackN++; }
        }
        whitePieceLumDeltaAvg = whiteN > 0 ? whiteDeltaSum / whiteN : 0.12f;
        blackPieceLumDeltaAvg = blackN > 0 ? blackDeltaSum / blackN : -0.12f;

        previousFrame = samples;
        previousLabels = new char[64];
        for (int i = 0; i < 64; i++) previousLabels[i] = labels[i];

        float maxBootstrapNoise = 0;
        for (int i = 0; i < 64; i++) {
            if (labels[i] != '.') continue;
            for (int j = i + 1; j < 64; j++) {
                if (labels[j] != '.') continue;
                if ((((i/8)+(i%8))&1) != (((j/8)+(j%8))&1)) continue;
                float d = SquareSampler.lumDistance(samples[i].feature, samples[j].feature);
                if (d > maxBootstrapNoise) maxBootstrapNoise = d;
            }
        }
        frameChangeThreshold = Math.max(0.3f, maxBootstrapNoise * 2.0f + 0.1f);

        trained = true;
        Log.i(TAG, "BOOTSTRAPPED side=" + side
                + " emptyMax=" + maxEmptyEdge
                + " occMin=" + minOccupiedEdge
                + " thr=" + pieceColorThreshold
                + " frameChangeThr=" + frameChangeThreshold);
        return true;
    }

    public synchronized char[][] classifyBoard(Bitmap bmp, BoardDetector.Board board) {
        if (!trained) return null;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return null;

        char[][] grid = new char[8][8];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int idx = r * 8 + f;
                if (previousFrame != null && previousLabels != null) {
                    float fd = SquareSampler.lumDistance(
                            samples[idx].feature, previousFrame[idx].feature);
                    if (fd < frameChangeThreshold) {
                        grid[r][f] = previousLabels[idx];
                        continue;
                    }
                }
                grid[r][f] = classifyOne(samples[idx], r, f);
            }
        }
        return grid;
    }

    public synchronized void commitConfirmed(char[][] grid, Bitmap bmp, BoardDetector.Board board) {
        if (!trained || grid == null) return;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return;
        previousFrame = samples;
        if (previousLabels == null) previousLabels = new char[64];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                previousLabels[r * 8 + f] = grid[r][f] == 0 ? '.' : grid[r][f];
            }
        }
    }

    private SquareSampler.Sample[] sampleAll(Bitmap bmp, BoardDetector.Board board) {
        if (board.square < 8) return null;
        int rad = Math.max(4, (int) (board.square * 0.32f));
        SquareSampler.Sample[] samples = new SquareSampler.Sample[64];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int cx = Math.round(board.left + (f + 0.5f) * board.square);
                int cy = Math.round(board.top  + (r + 0.5f) * board.square);
                samples[r * 8 + f] = SquareSampler.sample(bmp, cx, cy, rad);
            }
        }
        return samples;
    }

    private char[] flipLabels(char[] src) {
        char[] o = new char[64];
        for (int r = 0; r < 8; r++)
            for (int f = 0; f < 8; f++)
                o[r * 8 + f] = src[(7 - r) * 8 + (7 - f)];
        return o;
    }

    private char classifyOne(SquareSampler.Sample s, int r, int f) {
        if (s.edgeEnergy < pieceColorThreshold) return '.';

        int parity = (r + f) & 1;
        float pieceContrast = s.meanLum - emptySquareLum[parity];
        float distWhite = Math.abs(pieceContrast - whitePieceLumDeltaAvg);
        float distBlack = Math.abs(pieceContrast - blackPieceLumDeltaAvg);
        boolean isWhitePiece = distWhite < distBlack;

        boolean light = ((r + f) & 1) == 0;
        float best = Float.MAX_VALUE;
        char bestC = isWhitePiece ? 'P' : 'p';
        for (int i = 0; i < templates.length; i++) {
            char tc = labels[i];
            if (tc == '.') continue;
            if (Character.isUpperCase(tc) != isWhitePiece) continue;
            boolean tplLight = (((i / 8) + (i % 8)) & 1) == 0;
            if (tplLight != light) continue;
            float d = SquareSampler.lumDistance(s.feature, templates[i].feature);
            if (d < best) { best = d; bestC = tc; }
        }
        return bestC;
    }


    private static final int STATE_MAGIC = 0x4F435031;

    /** Saves the visual templates and the last confirmed frame for safe mid-game resume. */
    public synchronized boolean saveState(java.io.File file) {
        if (!trained || templates == null || previousFrame == null
                || labels == null || previousLabels == null || bootstrapSide == null) return false;
        java.io.File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        java.io.File tmp = new java.io.File(file.getAbsolutePath() + ".tmp");
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(tmp)))) {
            out.writeInt(STATE_MAGIC);
            out.writeInt(bootstrapSide.ordinal());
            out.writeFloat(emptyEdgeMax);
            out.writeFloat(occupiedEdgeMin);
            out.writeFloat(pieceColorThreshold);
            out.writeFloat(frameChangeThreshold);
            out.writeFloat(emptySquareLum[0]);
            out.writeFloat(emptySquareLum[1]);
            out.writeFloat(whitePieceLumDeltaAvg);
            out.writeFloat(blackPieceLumDeltaAvg);
            for (char c : labels) out.writeChar(c);
            for (char c : previousLabels) out.writeChar(c);
            writeSamples(out, templates);
            writeSamples(out, previousFrame);
            out.flush();
        } catch (Exception e) {
            tmp.delete();
            Log.w(TAG, "save classifier state failed", e);
            return false;
        }
        if (file.exists() && !file.delete()) { tmp.delete(); return false; }
        if (!tmp.renameTo(file)) { tmp.delete(); return false; }
        return true;
    }

    /** Restores a previously calibrated model; returns false for missing or invalid state. */
    public synchronized boolean restoreState(java.io.File file) {
        reset();
        if (file == null || !file.isFile()) return false;
        try (java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.BufferedInputStream(new java.io.FileInputStream(file)))) {
            if (in.readInt() != STATE_MAGIC) return false;
            int side = in.readInt();
            if (side < 0 || side >= Side.values().length) return false;
            bootstrapSide = Side.values()[side];
            emptyEdgeMax = in.readFloat();
            occupiedEdgeMin = in.readFloat();
            pieceColorThreshold = in.readFloat();
            frameChangeThreshold = in.readFloat();
            emptySquareLum[0] = in.readFloat();
            emptySquareLum[1] = in.readFloat();
            whitePieceLumDeltaAvg = in.readFloat();
            blackPieceLumDeltaAvg = in.readFloat();
            labels = new char[64];
            previousLabels = new char[64];
            for (int i = 0; i < 64; i++) labels[i] = in.readChar();
            for (int i = 0; i < 64; i++) previousLabels[i] = in.readChar();
            templates = readSamples(in);
            previousFrame = readSamples(in);
            if (templates == null || previousFrame == null) {
                reset();
                return false;
            }
            trained = true;
            return true;
        } catch (Exception e) {
            reset();
            Log.w(TAG, "restore classifier state failed", e);
            return false;
        }
    }

    private static void writeSamples(java.io.DataOutputStream out,
                                     SquareSampler.Sample[] samples) throws java.io.IOException {
        out.writeBoolean(samples != null);
        if (samples == null) return;
        if (samples.length != 64) throw new java.io.IOException("invalid sample count");
        for (SquareSampler.Sample s : samples) {
            if (s == null || s.feature == null || s.feature.length != SquareSampler.N * SquareSampler.N)
                throw new java.io.IOException("invalid sample");
            for (float v : s.feature) out.writeFloat(v);
            out.writeFloat(s.meanR);
            out.writeFloat(s.meanG);
            out.writeFloat(s.meanB);
            out.writeFloat(s.meanLum);
            out.writeFloat(s.edgeEnergy);
        }
    }

    private static SquareSampler.Sample[] readSamples(java.io.DataInputStream in)
            throws java.io.IOException {
        if (!in.readBoolean()) return null;
        SquareSampler.Sample[] samples = new SquareSampler.Sample[64];
        for (int i = 0; i < samples.length; i++) {
            float[] feature = new float[SquareSampler.N * SquareSampler.N];
            for (int j = 0; j < feature.length; j++) feature[j] = in.readFloat();
            float r = in.readFloat();
            float g = in.readFloat();
            float b = in.readFloat();
            float lum = in.readFloat();
            float edge = in.readFloat();
            samples[i] = new SquareSampler.Sample(feature, r, g, b, lum, edge);
        }
        return samples;
    }

    public synchronized void reset() {
        templates = null;
        labels = null;
        previousFrame = null;
        previousLabels = null;
        trained = false;
        bootstrapSide = null;
    }
}
