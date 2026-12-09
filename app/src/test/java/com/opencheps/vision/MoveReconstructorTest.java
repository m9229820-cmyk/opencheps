package com.opencheps.vision;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.opencheps.util.Side;

import org.junit.Test;

public class MoveReconstructorTest {

    private static char[][] board(String... rows) {
        char[][] grid = new char[8][8];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                char c = rows[r].charAt(f);
                grid[r][f] = c == '.' ? '.' : c;
            }
        }
        return grid;
    }

    private static final char[][] START = board(
            "rnbqkbnr",
            "pppppppp",
            "........",
            "........",
            "........",
            "........",
            "PPPPPPPP",
            "RNBQKBNR"
    );

    @Test
    public void reconstructsSingleQuietMove() {
        char[][] afterE4 = board(
                "rnbqkbnr",
                "pppppppp",
                "........",
                "........",
                "....P...",
                "........",
                "PPPP.PPP",
                "RNBQKBNR"
        );

        MoveReconstructor.Result result = MoveReconstructor.reconstruct(
                START, afterE4, Side.WHITE, Side.WHITE);

        assertNotNull(result);
        assertEquals(1, result.plies);
        assertEquals(Side.BLACK, result.nextToMove);
        assertEquals('P', result.grid[4][4]);
        assertEquals('.', result.grid[6][4]);
        assertTrue(FenBuilder.validate(result.grid).ok);
    }

    @Test
    public void reconstructsTwoMovesBetweenFrames() {
        char[][] afterE4E5 = board(
                "rnbqkbnr",
                "pppp.ppp",
                "........",
                "....p...",
                "....P...",
                "........",
                "PPPP.PPP",
                "RNBQKBNR"
        );

        MoveReconstructor.Result result = MoveReconstructor.reconstruct(
                START, afterE4E5, Side.WHITE, Side.WHITE);

        assertNotNull(result);
        assertEquals(2, result.plies);
        assertEquals(Side.WHITE, result.nextToMove);
        assertEquals('P', result.grid[4][4]);
        assertEquals('p', result.grid[3][4]);
        assertTrue(FenBuilder.validate(result.grid).ok);
    }
}
