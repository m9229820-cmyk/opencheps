package com.opencheps.capture;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.opencheps.R;
import com.opencheps.engine.StockfishEngine;
import com.opencheps.overlay.ArrowOverlayView;
import com.opencheps.overlay.FloatingPanel;
import com.opencheps.overlay.OverlayService;
import com.opencheps.util.Prefs;
import com.opencheps.util.Side;
import com.opencheps.vision.BoardDetector;
import com.opencheps.vision.FenBuilder;
import com.opencheps.vision.MoveReconstructor;
import com.opencheps.vision.PieceClassifier;

import java.nio.ByteBuffer;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ScreenCaptureService extends Service {

    private static final String TAG = "OC/Capture";
    private static final String CHANNEL_ID = "opencheps_capture";

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_USER_SIDE   = "user_side";
    public static final String ACTION_STOP       = "com.opencheps.STOP";

    private static final int[]   ARROW_COLORS = { 0xFF24C982, 0xFFFFC45C, 0xFF58BDEB };
    private static final float[] ARROW_WIDTHS = { 15f, 10f, 8f };
    private static final long    SAMPLE_PERIOD_MS = 650;
    private static final long    BOARD_RESCAN_INTERVAL_MS = 7000L;
    private static final int     LOST_BOARD_THRESHOLD = 16;
    private static final int     GAME_STATE_MAGIC = 0x4F434731;

    private MediaProjection projection;
    private VirtualDisplay   virtualDisplay;
    private ImageReader      reader;
    private HandlerThread    workerThread;
    private Handler          worker;
    private PowerManager.WakeLock captureWakeLock;
    private long nextBoardScanAt;
    private int boardScanFailures;

    private StockfishEngine  engine;
    private boolean engineReady;
    private PieceClassifier  classifier;

    private int captureW, captureH, density;
    private int screenW, screenH;
    private float capToScreenX = 1f, capToScreenY = 1f;
    private volatile boolean busy = false;
    private volatile boolean paused = false;

    private Side userSide = Side.WHITE;

    private char[][] confirmedGrid;
    private char[][] candidateGrid;
    private int candidateRepeats;
    private Side observedStm = Side.WHITE;
    private String lastEngineFen = "";
    private String lastDisplayedArrowFen = "";
    private int lostBoardCount = 0;
    private BoardDetector.Board lastKnownBoard;
    private List<ArrowOverlayView.Arrow> currentArrows = new ArrayList<>();

    @Nullable @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // MediaProjection consent data is one-shot. A sticky restart with a null
        // Intent cannot recreate the capture session and used to crash here.
        if (intent == null) {
            Log.w(TAG, "Service restarted without MediaProjection consent; stopping safely");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (workerThread != null || projection != null) {
            Log.i(TAG, "Capture service already initialized; ignoring duplicate start");
            return START_NOT_STICKY;
        }

        startInForeground();

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        String sideStr = intent.getStringExtra(EXTRA_USER_SIDE);
        if (sideStr == null) sideStr = Prefs.userSide(this);
        userSide = "b".equals(sideStr) ? Side.BLACK : Side.WHITE;
        if (data == null) {
            Log.e(TAG, "Missing MediaProjection consent data");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        if (projection == null) {
            Log.e(TAG, "MediaProjection acquisition failed");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            captureWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    getPackageName() + ":OpenChepsCapture");
            captureWakeLock.setReferenceCounted(false);
            captureWakeLock.acquire();
        }

        workerThread = new HandlerThread("oc-worker", Thread.NORM_PRIORITY);
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                Log.w(TAG, "MediaProjection stopped by system");
                stopSelf();
            }
        }, worker);

        engine = new StockfishEngine();
        classifier = new PieceClassifier();
        boolean restored = restoreGameState();

        worker.post(() -> {
            try {
                engine.start(getApplicationContext());
                engineReady = true;
                panelStatus(restored
                        ? "Engine ready · restoring saved game"
                        : "Engine ready · playing as " + userSide);
            } catch (Exception e) {
                Log.e(TAG, "engine start failed", e);
                panelStatus("Engine error · retrying");
            }
        });

        setupVirtualDisplay();
        wirePanel();
        worker.postDelayed(sampleLoop, 700);
        panelStatus(restored
                ? "Saved game found · detecting current position"
                : "Starting as " + userSide);
        // Android must not replay an expired MediaProjection token after process death.
        return START_NOT_STICKY;
    }

    private void wirePanel() {
        new Handler(getMainLooper()).postDelayed(() -> {
            FloatingPanel p = OverlayService.panel();
            if (p != null) {
                p.placeBottomLeft(screenW, screenH);
                p.setUserSide(userSide);
                p.setListener(new FloatingPanel.Listener() {
                    @Override public void onPauseToggle(boolean isPaused) {
                        paused = isPaused;
                        if (isPaused) {
                            OverlayService.clearAll();
                            panelStatus("Paused");
                        } else {
                            lastEngineFen = "";
                            lastDisplayedArrowFen = "";
                            candidateGrid = null;
                            candidateRepeats = 0;
                            if (worker != null) worker.post(() -> drainReader());
                            panelStatus("Resumed");
                        }
                    }
                    @Override public void onStop() { stopSelf(); }
                    @Override public void onRecalibrate() {
                        classifier.reset();
                        resetGameState();
                        OverlayService.clearAll();
                        panelStatus("Recalibrating · show starting position");
                    }
                    @Override public void onSideChange(Side newSide) {
                        userSide = newSide;
                        Prefs.setUserSide(getApplicationContext(),
                                newSide == Side.BLACK ? "b" : "w");
                        if (classifier.isTrained() && classifier.bootstrapSide() != newSide) {
                            classifier.reset();
                            resetGameState();
                            OverlayService.clearAll();
                            panelStatus("Switched to " + newSide + " · recalibrate");
                        } else {
                            lastEngineFen = "";
                            lastDisplayedArrowFen = "";
                            observedStm = newSide;
                            panelStatus("Now playing " + newSide);
                        }
                    }
                });
            }
        }, 400);
    }

    private void resetGameState() {
        deleteSavedGameState();
        confirmedGrid = null;
        candidateGrid = null;
        candidateRepeats = 0;
        lastEngineFen = "";
        lastDisplayedArrowFen = "";
        observedStm = Side.WHITE;
        currentArrows.clear();
    }

    private final Runnable sampleLoop = new Runnable() {
        @Override public void run() {
            try { if (!paused) sampleOnce(); else drainReader(); }
            catch (Throwable t) { Log.e(TAG, "sample error", t); }
            if (worker != null) worker.postDelayed(this, SAMPLE_PERIOD_MS);
        }
    };

    private void drainReader() {
        if (reader == null) return;
        while (true) {
            Image im;
            try { im = reader.acquireNextImage(); }
            catch (Exception e) { break; }
            if (im == null) break;
            im.close();
        }
    }

    private void sampleOnce() {
        if (busy || reader == null) return;
        Image img;
        try { img = reader.acquireLatestImage(); }
        catch (Exception e) { return; }
        if (img == null) return;
        busy = true;
        Bitmap bmp = null;
        try {
            bmp = imageToBitmap(img);
            img.close();
            img = null;

            long now = SystemClock.uptimeMillis();
            if (now >= nextBoardScanAt) {
                BoardDetector.Board freshBoard = BoardDetector.locate(bmp);
                nextBoardScanAt = now + BOARD_RESCAN_INTERVAL_MS;
                if (freshBoard != null) {
                    lastKnownBoard = freshBoard;
                    boardScanFailures = 0;
                } else if (lastKnownBoard != null) {
                    boardScanFailures++;
                    if (boardScanFailures >= 3) {
                        lastKnownBoard = null;
                        boardScanFailures = 0;
                    }
                }
            }
            BoardDetector.Board board = lastKnownBoard;

            if (board == null) {
                lostBoardCount++;
                if (lostBoardCount < LOST_BOARD_THRESHOLD) {
                    if (lostBoardCount == 1) panelStatus("Looking for board…");
                    return;
                }
                panelStatus("Board lost (" + lostBoardCount + ")");
                OverlayService.clearAll();
                return;
            }
            lostBoardCount = 0;
            lastKnownBoard = board;
            Rect screenBounds = boardBoundsOnScreen(board);
            OverlayService.setBoardBounds(screenBounds);

            if (!engineReady) {
                panelStatus("Board found · waiting for engine");
                return;
            }

            if (!classifier.isTrained()) {
                boolean ok = classifier.tryBootstrap(bmp, board);
                if (!ok) {
                    panelStatus("Show STARTING position to calibrate");
                    OverlayService.setBoardFrameColor(0x66FFB300);
                    return;
                }
                Side detected = classifier.bootstrapSide();
                if (detected != userSide) {
                    classifier.reset();
                    panelStatus("Board shows " + detected + " — flip or change colour");
                    OverlayService.setBoardFrameColor(0x66D32F2F);
                    return;
                }
                OverlayService.setBoardFrameColor(0x6600C853);
                confirmedGrid = startingGridFor(userSide);
                observedStm = Side.WHITE;
                saveGameState();
                candidateGrid = null;
                candidateRepeats = 0;
                panelStatus("Calibrated · you play " + userSide);
                if (observedStm == userSide) {
                    queryEngineAndRender(board, bmp);
                } else {
                    panelStatus(observedStm + "'s turn — waiting");
                }
                return;
            }

            char[][] grid = classifier.classifyBoard(bmp, board);
            if (grid == null) return;

            grid = repairWithMoveLogic(confirmedGrid, grid);

            if (gridsEqual(grid, confirmedGrid)) {
                candidateGrid = null;
                candidateRepeats = 0;
                classifier.commitConfirmed(confirmedGrid, bmp, board);

                if (observedStm == userSide && !lastEngineFen.equals(fenOf(confirmedGrid))) {
                    queryEngineAndRender(board, bmp);
                } else if (observedStm == userSide) {
                    repushCurrentArrows(board);
                    panelStatus("Your move (ready)");
                } else {
                    OverlayService.clearArrowsOnly();
                    panelStatus(observedStm + "'s turn — waiting");
                }
                return;
            }

            if (!gridsEqual(grid, candidateGrid)) {
                candidateGrid = grid;
                candidateRepeats = 1;
                panelStatus("Saw change…");
                return;
            }
            candidateRepeats++;

            if (candidateRepeats < 2) {
                panelStatus("Saw change… confirming");
                return;
            }

            // The same changed board was seen twice. Hide advice from the old
            // position while the new position is being validated.
            OverlayService.clearArrowsOnly();
            currentArrows.clear();
            lastDisplayedArrowFen = "";
            panelEval("");
            panelStatus("Validating new position…");

            MoveReconstructor.Result reconstructed = MoveReconstructor.reconstruct(
                    confirmedGrid, grid, observedStm, classifier.bootstrapSide());

            if (reconstructed == null) {
                // Never keep showing a move calculated for an old position after
                // the board visibly changed but could not be reconstructed safely.
                if (candidateRepeats >= 5) {
                    OverlayService.clearArrowsOnly();
                    currentArrows.clear();
                    lastDisplayedArrowFen = "";
                    panelEval("");
                    panelStatus("Position unclear · arrows hidden · recalibrate if needed");
                    candidateGrid = null;
                    candidateRepeats = 0;
                } else {
                    panelStatus("Checking move · " + candidateRepeats + "/5");
                }
                return;
            }

            char[][] nextGrid = reconstructed.grid;
            FenBuilder.Validation validation = FenBuilder.validate(
                    classifier.bootstrapSide() == Side.BLACK
                            ? FenBuilder.flip(nextGrid) : nextGrid);
            if (!validation.ok) {
                OverlayService.clearArrowsOnly();
                currentArrows.clear();
                lastDisplayedArrowFen = "";
                panelEval("");
                panelStatus("Position rejected (" + validation.reason + ")");
                candidateGrid = null;
                candidateRepeats = 0;
                return;
            }

            confirmedGrid = nextGrid;
            classifier.commitConfirmed(confirmedGrid, bmp, board);
            observedStm = reconstructed.nextToMove;
            saveGameState();
            candidateGrid = null;
            candidateRepeats = 0;

            panelStatus("Move confirmed · " + reconstructed.plies
                    + (reconstructed.plies == 1 ? " ply" : " plies"));

            if (observedStm == userSide) {
                queryEngineAndRender(board, bmp);
            } else {
                OverlayService.clearArrowsOnly();
                currentArrows.clear();
                lastDisplayedArrowFen = "";
                panelEval("");
                panelStatus(observedStm + "'s turn — waiting");
            }
        } catch (Exception e) {
            Log.w(TAG, "loop iter failed: " + e.getMessage(), e);
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
            if (img != null) try { img.close(); } catch (Exception ignored) {}
            busy = false;
        }
    }

    private char[][] forceValidGrid(char[][] grid) {
        FenBuilder.Validation v = FenBuilder.validate(
                classifier.bootstrapSide() == Side.BLACK ? FenBuilder.flip(grid) : grid);
        return v.ok ? grid : null;
    }

    private void queryEngineAndRender(BoardDetector.Board board, Bitmap currentBitmap) {
        if (confirmedGrid == null) return;
        FenBuilder.Validation v = FenBuilder.validate(
                classifier.bootstrapSide() == Side.BLACK
                        ? FenBuilder.flip(confirmedGrid) : confirmedGrid);
        if (!v.ok) {
            panelStatus("Invalid: " + v.reason);
            return;
        }
        String fen = FenBuilder.build(confirmedGrid, classifier.bootstrapSide(), userSide);
        if (fen == null) { panelStatus("FEN build failed"); return; }
        if (fen.equals(lastEngineFen)) {
            repushCurrentArrows(board);
            return;
        }
        int think = Prefs.thinkMs(getApplicationContext());
        int multiPv = Math.max(1, Math.min(3, Prefs.multiPv(getApplicationContext())));
        panelStatus("Thinking " + think + " ms…");
        try {
            long t0 = System.currentTimeMillis();
            List<StockfishEngine.Pv> pvs = engine.topMoves(fen, think, multiPv);
            long dt = System.currentTimeMillis() - t0;
            if (pvs.isEmpty()) {
                lastEngineFen = fen;
                panelStatus("No legal move");
                return;
            }
            currentArrows = buildArrows(pvs, board);
            lastDisplayedArrowFen = fen;
            lastEngineFen = fen;
            OverlayService.pushArrows(currentArrows, boardBoundsOnScreen(board));
            StockfishEngine.Pv best = pvs.get(0);
            String evalStr = best.mate
                    ? "M" + Math.abs(plyToMate(best.cp))
                    : String.format("%+.2f", best.cp / 100.0);
            panelEval("YOU (" + userSide + ") " + formatUci(best.uci) + "  " + evalStr);
            panelStatus("Your move (" + dt + " ms)");
        } catch (Exception e) {
            Log.w(TAG, "engine query failed", e);
            panelStatus("Engine query failed");
        }
    }

    private void repushCurrentArrows(BoardDetector.Board board) {
        if (currentArrows == null || currentArrows.isEmpty()) return;
        List<ArrowOverlayView.Arrow> rebuilt = rebuildArrowsForNewBounds(board);
        OverlayService.pushArrows(rebuilt, boardBoundsOnScreen(board));
    }

    private List<ArrowOverlayView.Arrow> rebuildArrowsForNewBounds(BoardDetector.Board board) {
        return currentArrows;
    }

    private List<ArrowOverlayView.Arrow> buildArrows(
            List<StockfishEngine.Pv> pvs, BoardDetector.Board board) {
        List<ArrowOverlayView.Arrow> out = new ArrayList<>();
        Side persp = classifier.bootstrapSide();
        float cellX = board.square * capToScreenX;
        float cellY = board.square * capToScreenY;
        float cellAvg = (cellX + cellY) * 0.5f;
        float ox = board.left * capToScreenX;
        float oy = board.top  * capToScreenY;
        for (int i = 0; i < pvs.size(); i++) {
            String uci = pvs.get(i).uci;
            if (uci == null || uci.length() < 4) continue;
            int fx = uci.charAt(0) - 'a', fy = 8 - (uci.charAt(1) - '0');
            int tx = uci.charAt(2) - 'a', ty = 8 - (uci.charAt(3) - '0');
            if (persp == Side.BLACK) {
                fx = 7 - fx; fy = 7 - fy; tx = 7 - tx; ty = 7 - ty;
            }
            float sx = ox + (fx + 0.5f) * cellX, sy = oy + (fy + 0.5f) * cellY;
            float ex = ox + (tx + 0.5f) * cellX, ey = oy + (ty + 0.5f) * cellY;
            String moveText = uci.substring(0, 2) + "→" + uci.substring(2, 4)
                    + (uci.length() > 4 ? "=" + Character.toUpperCase(uci.charAt(4)) : "");
            String lbl = (i == 0 ? "★ BEST " : "#" + (i + 1) + " ") + moveText;
            float width = Math.max(8f, ARROW_WIDTHS[i] * Math.min(1.5f, cellAvg / 60f));
            out.add(new ArrowOverlayView.Arrow(sx, sy, ex, ey, ARROW_COLORS[i], width, lbl));
        }
        return out;
    }

    private char[][] repairWithMoveLogic(char[][] prev, char[][] curr) {
        if (prev == null || curr == null) return curr;
        char emptiedPiece = 0;
        int emptiedCount = 0, filledCount = 0;
        int[] filledPos = null;
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                char p = prev[r][f] == 0 ? '.' : prev[r][f];
                char c = curr[r][f] == 0 ? '.' : curr[r][f];
                if (p == c) continue;
                if (p != '.' && c == '.') {
                    if (emptiedCount == 0) emptiedPiece = p;
                    emptiedCount++;
                } else if (p == '.' && c != '.') {
                    filledCount++;
                    filledPos = new int[]{r, f};
                }
            }
        }
        if (emptiedCount == 1 && filledCount == 1 && filledPos != null) {
            char arrived = curr[filledPos[0]][filledPos[1]];
            if (Character.isUpperCase(arrived) == Character.isUpperCase(emptiedPiece)
                    && arrived != emptiedPiece) {
                boolean isPromotion = Character.toLowerCase(emptiedPiece) == 'p'
                        && (filledPos[0] == 0 || filledPos[0] == 7);
                if (!isPromotion) {
                    curr[filledPos[0]][filledPos[1]] = emptiedPiece;
                }
            }
        }
        return curr;
    }

    private String fenOf(char[][] grid) {
        if (grid == null) return "";
        String f = FenBuilder.build(grid, classifier.bootstrapSide(), userSide);
        return f == null ? "" : f;
    }

    private boolean gridsEqual(char[][] a, char[][] b) {
        if (a == null || b == null) return false;
        for (int r = 0; r < 8; r++) if (!Arrays.equals(a[r], b[r])) return false;
        return true;
    }

    private char[][] startingGridFor(Side userSide) {
        char[][] base = {
            {'r','n','b','q','k','b','n','r'},
            {'p','p','p','p','p','p','p','p'},
            {'.','.','.','.','.','.','.','.'},
            {'.','.','.','.','.','.','.','.'},
            {'.','.','.','.','.','.','.','.'},
            {'.','.','.','.','.','.','.','.'},
            {'P','P','P','P','P','P','P','P'},
            {'R','N','B','Q','K','B','N','R'},
        };
        if (userSide == Side.BLACK) {
            char[][] o = new char[8][8];
            for (int r = 0; r < 8; r++) for (int f = 0; f < 8; f++) o[r][f] = base[7-r][7-f];
            return o;
        }
        return base;
    }

    private int plyToMate(int cp) { return cp > 0 ? 100000 - cp : -(100000 + cp); }

    private String formatUci(String uci) {
        if (uci == null || uci.length() < 4) return uci == null ? "?" : uci;
        return uci.substring(0, 2) + "→" + uci.substring(2, 4)
                + (uci.length() > 4 ? "=" + Character.toUpperCase(uci.charAt(4)) : "");
    }

    private Rect boardBoundsOnScreen(BoardDetector.Board board) {
        return new Rect(
                Math.round(board.left * capToScreenX),
                Math.round(board.top  * capToScreenY),
                Math.round((board.left + board.side) * capToScreenX),
                Math.round((board.top  + board.side) * capToScreenY));
    }

    private void panelStatus(String s) {
        FloatingPanel p = OverlayService.panel();
        if (p != null) p.setStatus(s);
    }

    private void panelEval(String s) {
        FloatingPanel p = OverlayService.panel();
        if (p != null) p.setEval(s);
    }


    private File classifierStateFile() {
        return new File(getFilesDir(), "classifier_state.bin");
    }

    private File gameStateFile() {
        return new File(getFilesDir(), "game_state.bin");
    }

    private void saveGameState() {
        if (classifier == null || confirmedGrid == null || !classifier.isTrained()) return;
        if (!classifier.saveState(classifierStateFile())) {
            Log.w(TAG, "Could not persist visual classifier");
            return;
        }
        File target = gameStateFile();
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(tmp)))) {
            out.writeInt(GAME_STATE_MAGIC);
            out.writeInt(userSide.ordinal());
            out.writeInt(observedStm.ordinal());
            for (int r = 0; r < 8; r++)
                for (int f = 0; f < 8; f++)
                    out.writeChar(confirmedGrid[r][f] == 0 ? '.' : confirmedGrid[r][f]);
            out.flush();
        } catch (Exception e) {
            tmp.delete();
            Log.w(TAG, "Could not persist current game", e);
            return;
        }
        if (target.exists() && !target.delete()) { tmp.delete(); return; }
        if (!tmp.renameTo(target)) tmp.delete();
    }

    private boolean restoreGameState() {
        if (!classifier.restoreState(classifierStateFile())) return false;
        File file = gameStateFile();
        if (!file.isFile()) { classifier.reset(); return false; }
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(file)))) {
            if (in.readInt() != GAME_STATE_MAGIC) throw new java.io.IOException("bad game-state version");
            int savedUser = in.readInt();
            int savedStm = in.readInt();
            if (savedUser != userSide.ordinal()
                    || savedStm < 0 || savedStm >= Side.values().length
                    || classifier.bootstrapSide() != userSide) {
                classifier.reset();
                return false;
            }
            char[][] restoredGrid = new char[8][8];
            for (int r = 0; r < 8; r++)
                for (int f = 0; f < 8; f++)
                    restoredGrid[r][f] = in.readChar();
            char[][] validationGrid = classifier.bootstrapSide() == Side.BLACK
                    ? FenBuilder.flip(restoredGrid) : restoredGrid;
            if (!FenBuilder.validate(validationGrid).ok) {
                classifier.reset();
                return false;
            }
            confirmedGrid = restoredGrid;
            observedStm = Side.values()[savedStm];
            candidateGrid = null;
            candidateRepeats = 0;
            lastEngineFen = "";
            lastDisplayedArrowFen = "";
            Log.i(TAG, "Restored saved mid-game position; side to move=" + observedStm);
            return true;
        } catch (Exception e) {
            classifier.reset();
            Log.w(TAG, "Saved game could not be restored", e);
            return false;
        }
    }

    private void deleteSavedGameState() {
        classifierStateFile().delete();
        gameStateFile().delete();
        new File(getFilesDir(), "classifier_state.bin.tmp").delete();
        new File(getFilesDir(), "game_state.bin.tmp").delete();
    }

    private void setupVirtualDisplay() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE))
                .getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;

        float maxEdge = Math.max(screenW, screenH);
        float scale = Math.min(1f, 800f / maxEdge);
        captureW = Math.round(screenW * scale);
        captureH = Math.round(screenH * scale);
        density  = dm.densityDpi;
        capToScreenX = (float) screenW / captureW;
        capToScreenY = (float) screenH / captureH;

        Log.i(TAG, "screen=" + screenW + "x" + screenH
                + " capture=" + captureW + "x" + captureH);

        reader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 4);
        virtualDisplay = projection.createVirtualDisplay(
                "OpenChepsVD", captureW, captureH, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, worker);
    }

    private Bitmap imageToBitmap(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int w = image.getWidth();
        int h = image.getHeight();
        int rowPadding = rowStride - pixelStride * w;
        int bitmapW = w + rowPadding / pixelStride;

        Bitmap raw = Bitmap.createBitmap(bitmapW, h, Bitmap.Config.ARGB_8888);
        buf.rewind();
        raw.copyPixelsFromBuffer(buf);
        if (bitmapW != w) {
            Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, w, h);
            raw.recycle();
            return cropped;
        }
        return raw;
    }

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, getString(R.string.notif_channel),
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent stopIntent = new Intent(this, ScreenCaptureService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(getString(R.string.notif_text))
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .addAction(0, "Stop", stopPi)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(7, n);
        }
        startService(new Intent(this, com.opencheps.overlay.OverlayService.class));
    }

    @Override public void onDestroy() {
        saveGameState();
        if (worker != null) worker.removeCallbacksAndMessages(null);
        try { if (engine != null) engine.stop(); } catch (Exception ignored) {}
        if (virtualDisplay != null) virtualDisplay.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (workerThread != null) workerThread.quitSafely();
        if (captureWakeLock != null && captureWakeLock.isHeld()) {
            try { captureWakeLock.release(); } catch (Exception ignored) {}
        }
        captureWakeLock = null;
        stopService(new Intent(this, com.opencheps.overlay.OverlayService.class));
        super.onDestroy();
    }
}
