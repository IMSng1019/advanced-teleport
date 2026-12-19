package advanced_teleport.detection;

import advanced_teleport.graph.GraphData.Road;
import advanced_teleport.graph.GraphData.RoadKind;

import static advanced_teleport.detection.RoadDetector.*;

/** Local explanations use the same block adapter, configured widths and accepted edges as detection. */
public final class RoadDiagnostics {
    private RoadDiagnostics() {}

    private static Kind at(BlockSource blocks, Cell cell) {
        return blocks.blockAt(cell.x(), cell.y(), cell.z()).kind();
    }

    private static String position(Cell cell) {
        return cell.x() + " " + cell.y() + " " + cell.z();
    }

    public static String inspect(BlockSource blocks, String dimension, Cell cell, DetectorSettings settings) {
        Kind kind = at(blocks, cell);
        if (kind == Kind.UNLOADED) return "区块未加载，无法核实";
        if (kind == Kind.RAIL || kind == Kind.POWERED_RAIL || kind == Kind.OTHER_RAIL) {
            var state = blocks.blockAt(cell.x(), cell.y(), cell.z());
            String reason = switch (checkRail(blocks, cell, settings)) {
                case VALID -> "通过 · 已接入连续双轨或成对弯道";
                case NOT_POWERED -> "未通过 · 动力铁轨未通电";
                case NO_PARTNER -> "未通过 · 缺少同高度、同朝向且通电的平行轨"
                        + partnerLocations(blocks, cell, state, settings, false);
                case NO_CONTINUITY -> "未通过 · 本格配对成功，但相邻格未形成连续的同侧双轨"
                        + partnerLocations(blocks, cell, state, settings, true);
                case INVALID_BEND -> "未通过 · 普通轨需接入成对弯轨并接回通电双线";
                case NOT_RAIL -> "未通过 · 该类型不能作为动力轨或普通弯轨";
                case UNKNOWN -> "邻近区块未加载，暂时无法核实";
            };
            return "铁路  " + position(cell) + "  ·  " + state.shape()
                    + (kind == Kind.POWERED_RAIL ? (state.powered() ? "  已通电" : "  未通电") : "")
                    + "\n要求直线间隔 " + settings.railStraightGap() + "，弯道 " + settings.railCornerMinGap()
                    + "–" + settings.railCornerMaxGap() + "\n" + reason;
        }
        if (kind != Kind.BLUE_ICE)
            return "此处没有可检测的铁轨或蓝冰，请对准路面或指定方块坐标。";
        String heading = "蓝冰  " + position(cell) + "  ·  要求宽度 " + settings.iceMinWidth() + "–" + settings.iceMaxWidth();
        for (Road road : discover(blocks, dimension, cell, settings)) {
            if (road.kind() != RoadKind.ICE) continue;
            Cell anchor = candidateAnchor(dimension, road.id()).orElseThrow();
            if (anchor.y() != cell.y()) continue;
            int dx = cell.x() - anchor.x(), dz = cell.z() - anchor.z();
            if (road.points().size() == 3) {
                double width = 2 * (road.points().get(1).x() - anchor.x());
                if (dx >= 0 && dz >= 0 && dx < width && dz < width)
                    return heading + "\n通过 · 有效转弯或路口（宽 " + (int) width + "）";
            } else {
                boolean alongX = road.id().endsWith(":x");
                int along = alongX ? dx : dz, offset = alongX ? dz : dx;
                if (along < 0 || along > 1) continue;
                var point = road.points().get(along);
                int width = (int) (2 * (alongX ? point.z() - anchor.z() : point.x() - anchor.x()));
                if (offset >= 0 && offset < width) return heading + "\n通过 · 连续直路（宽 " + width + "）";
            }
        }
        return heading + "\n东西走向  " + crossSection(blocks, cell, settings, 0, 1)
                + "\n南北走向  " + crossSection(blocks, cell, settings, 1, 0);
    }

    private static String partnerLocations(BlockSource blocks, Cell cell, BlockSample state,
                                           DetectorSettings settings, boolean adjacent) {
        boolean alongX = switch (state.shape()) {
            case EAST_WEST, ASCENDING_EAST, ASCENDING_WEST -> true;
            default -> false;
        };
        int separation = settings.railStraightGap() + 1;
        var positions = new java.util.StringJoiner(" 或 ");
        for (int side : new int[]{-separation, separation}) {
            Cell partner = cell.add(alongX ? 0 : side, 0, alongX ? side : 0);
            if (!adjacent) positions.add(position(partner));
            else if (state.equals(blocks.blockAt(partner.x(), partner.y(), partner.z()))) {
                for (int direction : new int[]{-1, 1}) {
                    boolean up = direction > 0 ? state.shape() == Shape.ASCENDING_EAST || state.shape() == Shape.ASCENDING_SOUTH
                            : state.shape() == Shape.ASCENDING_WEST || state.shape() == Shape.ASCENDING_NORTH;
                    positions.add(position(partner.add(alongX ? direction : 0, up ? 1 : 0, alongX ? 0 : direction)));
                }
            }
        }
        return "\n请检查副轨  " + positions;
    }

    private static String crossSection(BlockSource blocks, Cell cell, DetectorSettings settings, int x, int z) {
        int left = 0, right = 0;
        while (left < settings.iceMaxWidth() && at(blocks, cell.add(-x*(left+1), 0, -z*(left+1))) == Kind.BLUE_ICE) left++;
        while (right < settings.iceMaxWidth() && at(blocks, cell.add(x*(right+1), 0, z*(right+1))) == Kind.BLUE_ICE) right++;
        int width = left + right + 1;
        if (width > settings.iceMaxWidth()) return "超过最大宽度，未识别到有效路口";
        for (int side : new int[]{-left-1, right+1}) {
            var wall = cell.add(x*side, 1, z*side);
            if (at(blocks, wall) == Kind.UNLOADED || at(blocks, wall.add(0,-1,0)) == Kind.UNLOADED) return "邻区块未加载";
            if (width < settings.iceMinWidth()) return "宽 " + width + "，路面过窄或冰面有缺口";
            if (at(blocks, wall) != Kind.SOLID && at(blocks, wall) != Kind.BLUE_ICE)
                return "宽 " + width + "，缺少完整护栏  " + position(wall);
        }
        for (int i = -left; i <= right; i++) for (int y = 1; y <= 2; y++) {
            Cell above = cell.add(x*i, y, z*i);
            switch (at(blocks, above)) {
                case UNLOADED -> { return "邻区块未加载"; }
                case PARTIAL, SOLID, BLUE_ICE -> { return "路面上方被阻挡  " + position(above); }
                default -> {}
            }
        }
        return "本排有效，相邻排未接通或尚未加载";
    }
}
