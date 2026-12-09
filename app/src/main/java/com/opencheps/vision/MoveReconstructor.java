package com.opencheps.vision;

import com.opencheps.util.Side;

import java.util.ArrayList;
import java.util.List;

/**
 * Reconstructs one or two consecutive legal moves from a trusted board and a
 * noisy screen classification. The moving piece is identified from its source
 * square, not from the frequently misclassified destination square.
 */
public final class MoveReconstructor {
    public static final class Result {
        public final char[][] grid;
        public final Side nextToMove;
        public final int plies;
        Result(char[][] grid, Side nextToMove, int plies) {
            this.grid = grid;
            this.nextToMove = nextToMove;
            this.plies = plies;
        }
    }

    private static final class Move {
        final int fr, ff, tr, tf;
        final char promotion;
        Move(int fr, int ff, int tr, int tf, char promotion) {
            this.fr = fr; this.ff = ff; this.tr = tr; this.tf = tf;
            this.promotion = promotion;
        }
    }

    private static final class Candidate {
        final char[][] grid;
        final Side next;
        final int plies;
        final double score;
        Candidate(char[][] grid, Side next, int plies, double score) {
            this.grid = grid; this.next = next; this.plies = plies; this.score = score;
        }
    }

    private MoveReconstructor() {}

    public static Result reconstruct(char[][] previousVisual, char[][] observedVisual,
                                      Side sideToMove, Side boardBottom) {
        if (previousVisual == null || observedVisual == null
                || sideToMove == null || boardBottom == null) return null;

        char[][] previous = toWhiteView(previousVisual, boardBottom);
        char[][] observed = toWhiteView(observedVisual, boardBottom);
        if (!FenBuilder.validate(previous).ok) return null;

        Candidate best = null;
        boolean ambiguous = false;

        for (Move first : legalMoves(previous, sideToMove, observed)) {
            char[][] afterFirst = apply(previous, first);
            Candidate one = score(afterFirst, observed, opposite(sideToMove), 1, first, null);
            if (one != null) {
                if (best == null || one.score < best.score - 0.001) {
                    best = one; ambiguous = false;
                } else if (Math.abs(one.score - best.score) <= 0.001
                        && (one.next != best.next || !samePosition(one.grid, best.grid))) {
                    ambiguous = true;
                }
            }

            Side secondSide = opposite(sideToMove);
            for (Move second : legalMoves(afterFirst, secondSide, observed)) {
                char[][] afterSecond = apply(afterFirst, second);
                Candidate two = score(afterSecond, observed, sideToMove, 2, first, second);
                if (two != null) {
                    if (best == null || two.score < best.score - 0.001) {
                        best = two; ambiguous = false;
                    } else if (Math.abs(two.score - best.score) <= 0.001
                            && (two.next != best.next || !samePosition(two.grid, best.grid))) {
                        ambiguous = true;
                    }
                }
            }
        }

        if (best == null || ambiguous) return null;
        char[][] visual = boardBottom == Side.BLACK ? FenBuilder.flip(best.grid) : copy(best.grid);
        return new Result(visual, best.next, best.plies);
    }

    private static Candidate score(char[][] expected, char[][] observed, Side next,
                                   int plies, Move first, Move second) {
        if (!FenBuilder.validate(expected).ok) return null;
        boolean[][] touched = new boolean[8][8];
        mark(touched, first);
        if (second != null) mark(touched, second);

        double labelPenalty = 0;
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                char e = empty(expected[r][f]), o = empty(observed[r][f]);
                if ((e == '.') != (o == '.')) return null;
                if (e == '.' || e == o) continue;
                // Keep a small preference for the destination label, but do
                // not reject a legal source-to-destination match just because
                // the visual classifier confused two piece types.
                boolean movingSquare = touched[r][f];
                labelPenalty += Character.isUpperCase(e) == Character.isUpperCase(o)
                        ? (movingSquare ? 0.05 : 0.10)
                        : (movingSquare ? 0.35 : 1.25);
            }
        }
        // Prefer a single move when both explanations fit equally well.
        return new Candidate(copy(expected), next, plies, labelPenalty + (plies - 1) * 0.20);
    }

    private static void mark(boolean[][] touched, Move m) {
        touched[m.fr][m.ff] = true;
        touched[m.tr][m.tf] = true;
    }

    private static List<Move> legalMoves(char[][] b, Side side, char[][] observed) {
        List<Move> out = new ArrayList<>();
        boolean white = side == Side.WHITE;
        for (int r = 0; r < 8; r++) for (int f = 0; f < 8; f++) {
            char p = b[r][f];
            if (p == '.' || Character.isUpperCase(p) != white) continue;
            char type = Character.toLowerCase(p);
            if (type == 'p') {
                int dir = white ? -1 : 1, start = white ? 6 : 1, nr = r + dir;
                if (inside(nr, f) && b[nr][f] == '.') {
                    addLegal(out, b, side, r, f, nr, f, observed);
                    int nr2 = r + 2 * dir;
                    if (r == start && inside(nr2, f) && b[nr2][f] == '.')
                        addLegal(out, b, side, r, f, nr2, f, observed);
                }
                for (int df : new int[]{-1, 1}) {
                    int nf = f + df;
                    if (inside(nr, nf) && b[nr][nf] != '.'
                            && Character.isUpperCase(b[nr][nf]) != white
                            && Character.toLowerCase(b[nr][nf]) != 'k')
                        addLegal(out, b, side, r, f, nr, nf, observed);
                }
            } else if (type == 'n') {
                int[][] ds = {{-2,-1},{-2,1},{-1,-2},{-1,2},{1,-2},{1,2},{2,-1},{2,1}};
                for (int[] d : ds) addLegal(out,b,side,r,f,r+d[0],f+d[1],observed);
            } else if (type == 'k') {
                for (int dr=-1;dr<=1;dr++) for(int df=-1;df<=1;df++)
                    if(dr!=0||df!=0) addLegal(out,b,side,r,f,r+dr,f+df,observed);
            } else {
                if (type == 'b' || type == 'q')
                    addSlides(out,b,side,r,f,new int[][]{{-1,-1},{-1,1},{1,-1},{1,1}},observed);
                if (type == 'r' || type == 'q')
                    addSlides(out,b,side,r,f,new int[][]{{-1,0},{1,0},{0,-1},{0,1}},observed);
            }
        }
        return out;
    }

    private static void addSlides(List<Move> out, char[][] b, Side side, int r, int f,
                                  int[][] ds, char[][] observed) {
        for (int[] d : ds) {
            int tr=r+d[0], tf=f+d[1];
            while (inside(tr,tf)) {
                char target=b[tr][tf];
                if (target == '.') addLegal(out,b,side,r,f,tr,tf,observed);
                else {
                    if (Character.isUpperCase(target) != (side == Side.WHITE)
                            && Character.toLowerCase(target) != 'k')
                        addLegal(out,b,side,r,f,tr,tf,observed);
                    break;
                }
                tr+=d[0]; tf+=d[1];
            }
        }
    }

    private static void addLegal(List<Move> out, char[][] b, Side side, int fr, int ff,
                                 int tr, int tf, char[][] observed) {
        if (!inside(tr,tf) || (fr==tr && ff==tf)) return;
        char piece=b[fr][ff], target=b[tr][tf];
        boolean white=side==Side.WHITE;
        if(piece=='.'||Character.isUpperCase(piece)!=white) return;
        if(target!='.'&&(Character.isUpperCase(target)==white
                ||Character.toLowerCase(target)=='k')) return;
        if(target!='.' && observed[tr][tf]==target) return;

        char promotion=0;
        if(Character.toLowerCase(piece)=='p'&&(tr==0||tr==7)) {
            char seen=observed[tr][tf], lower=Character.toLowerCase(seen);
            promotion=(seen!='.'&&Character.isUpperCase(seen)==white
                    &&(lower=='q'||lower=='r'||lower=='b'||lower=='n'))?lower:'q';
        }
        Move m=new Move(fr,ff,tr,tf,promotion);
        if(!isInCheck(apply(b,m),side)) out.add(m);
    }

    private static char[][] apply(char[][] b, Move m) {
        char[][] out=copy(b);
        char p=out[m.fr][m.ff];
        out[m.fr][m.ff]='.';
        out[m.tr][m.tf]=m.promotion==0?p:(Character.isUpperCase(p)
                ?Character.toUpperCase(m.promotion):Character.toLowerCase(m.promotion));
        return out;
    }

    private static boolean isInCheck(char[][] b, Side side) {
        char king=side==Side.WHITE?'K':'k';
        int kr=-1,kf=-1;
        for(int r=0;r<8;r++)for(int f=0;f<8;f++)if(b[r][f]==king){kr=r;kf=f;}
        return kr<0||isAttacked(b,kr,kf,opposite(side));
    }

    private static boolean isAttacked(char[][] b,int tr,int tf,Side by) {
        boolean white=by==Side.WHITE;
        for(int r=0;r<8;r++)for(int f=0;f<8;f++){
            char p=b[r][f];
            if(p=='.'||Character.isUpperCase(p)!=white)continue;
            int dr=tr-r,df=tf-f;
            switch(Character.toLowerCase(p)){
                case 'p': if(dr==(white?-1:1)&&Math.abs(df)==1)return true; break;
                case 'n': if((Math.abs(dr)==2&&Math.abs(df)==1)||(Math.abs(dr)==1&&Math.abs(df)==2))return true; break;
                case 'k': if(Math.max(Math.abs(dr),Math.abs(df))==1)return true; break;
                case 'b': if(Math.abs(dr)==Math.abs(df)&&clearPath(b,r,f,tr,tf))return true; break;
                case 'r': if((dr==0||df==0)&&clearPath(b,r,f,tr,tf))return true; break;
                case 'q': if((dr==0||df==0||Math.abs(dr)==Math.abs(df))&&clearPath(b,r,f,tr,tf))return true; break;
            }
        }
        return false;
    }

    private static boolean clearPath(char[][] b,int fr,int ff,int tr,int tf) {
        int dr=Integer.compare(tr,fr),df=Integer.compare(tf,ff),r=fr+dr,f=ff+df;
        while(r!=tr||f!=tf){if(b[r][f]!='.')return false;r+=dr;f+=df;}
        return true;
    }

    private static boolean inside(int r,int f){return r>=0&&r<8&&f>=0&&f<8;}
    private static char empty(char p){return p==0?'.':p;}
    private static Side opposite(Side s){return s==Side.WHITE?Side.BLACK:Side.WHITE;}
    private static char[][] toWhiteView(char[][] g,Side bottom){
        return bottom==Side.BLACK?FenBuilder.flip(g):copy(g);
    }
    private static char[][] copy(char[][] g){
        char[][] o=new char[8][8];
        for(int r=0;r<8;r++)for(int f=0;f<8;f++)o[r][f]=empty(g[r][f]);
        return o;
    }
    private static boolean samePosition(char[][] a,char[][] b){
        for(int r=0;r<8;r++)for(int f=0;f<8;f++)if(a[r][f]!=b[r][f])return false;
        return true;
    }
}
