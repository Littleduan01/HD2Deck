package com.myhd2.hd2deck;

/** The preview's central carriage is already at the airlock on a fresh R3.1 deck.
 * Start inside cryo3. Preserve the motion from the preview's tick 131 onward. */
final class Cryo {
    static final double CELL_X = 66.53, FLOOR = 71, Z = 100.5, EXIT_X = 62.38;
    static final int OPEN = 14, WALK = 41, RELEASE = WALK + 34, CLOSE = 89, END = CLOSE + 18;

    static double doorOffset(int tick) {
        return .70 * (ease(tick - OPEN, 18) - ease(tick - CLOSE, 18));
    }

    static double playerX(int tick) {
        return CELL_X + (EXIT_X - CELL_X) * ease(tick - WALK, RELEASE - WALK);
    }

    private static double ease(int elapsed, int duration) {
        double t = Math.clamp((double) elapsed / duration, 0, 1);
        return t * t * (3 - 2 * t);
    }

    private Cryo() {}
}
