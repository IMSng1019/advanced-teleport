package advanced_teleport.detection;

/** Gaps count intervening blocks; corner gaps follow the horizontal taxicab distance. */
public record DetectorSettings(int railStraightGap, int railCornerMinGap, int railCornerMaxGap,
                               int iceMinWidth, int iceMaxWidth) {
    public static final int MAX_CORNER_GAP=2*8+3;

    public DetectorSettings {
        if (railStraightGap < 0 || railStraightGap > 8
                || railCornerMinGap < 0 || railCornerMaxGap < railCornerMinGap || railCornerMaxGap > MAX_CORNER_GAP
                || iceMinWidth < 1 || iceMaxWidth < iceMinWidth || iceMaxWidth > 9)
            throw new IllegalArgumentException("Invalid road detection dimensions");
        checkCornerRange(railStraightGap,railCornerMinGap,railCornerMaxGap);
    }

    /** Each arm can change its lane spacing by one block through an ordinary rail S bend. */
    public static void checkCornerRange(int straightGap,int minGap,int maxGap) {
        int lowest=Math.max(1,2*straightGap-1);
        int highest=2*straightGap+3;
        if(maxGap<lowest || minGap>highest)
            throw new IllegalArgumentException("railStraightGap="+straightGap
                    +" requires a railCornerMinGap..railCornerMaxGap range overlapping "+lowest+".."+highest);
    }

    public static DetectorSettings defaults() { return new DetectorSettings(1, 2, 3, 3, 5); }

    int maxCornerOffset() { return Math.min(railCornerMaxGap,railStraightGap+2); }

    public int scanRadius() {
        // Largest corner offset plus two approach cells, one lateral move and one adjacent edge.
        return Math.max(iceMaxWidth + 1, maxCornerOffset()+4);
    }

    // Offset approaches are flat. A sloped arm must meet the shorter lane one step past its corner.
    public int verticalScanRadius() { return railStraightGap+3; }
}
