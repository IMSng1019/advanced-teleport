package advanced_teleport.runtime;

import advanced_teleport.api.AtpCode;
import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.network.Protocol;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.*;
import java.util.stream.Collectors;

import static advanced_teleport.runtime.AtpServer.error;

/** Per-world, single-use confirmations. Chat links never contain user-supplied command text. */
final class JourneyPlanner {
    record Preview(long id, long expires, Point target, Point resolved, Point landing, boolean operator) {}
    private final AtpServer service;
    private final Map<UUID, Preview> previews = new HashMap<>();
    private final Map<UUID, Long> lastLookup = new HashMap<>();
    private long sequence;

    JourneyPlanner(AtpServer service) { this.service = service; }

    void disconnected(UUID player) {
        previews.remove(player);
        lastLookup.remove(player);
    }

    void clear() { previews.clear(); }

    private static MutableText button(String label, Formatting color, String command) {
        return Text.literal("[" + label + "]").formatted(color, Formatting.BOLD)
                .styled(s -> s.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command)));
    }

    static String coordinates(Point point) {
        return String.format(Locale.ROOT, "%s  %.2f  %.2f  %.2f", point.dimension(), point.x(), point.y(), point.z());
    }

    static String distance(Point from, Point to) {
        double squared = Geometry.distanceSquared(from, to);
        return Double.isFinite(squared) ? String.format(Locale.ROOT, "%.1f 格", Math.sqrt(squared)) : "跨维度";
    }

    static String cities(Snapshot graph, Point at) {
        String labels = graph.cities().stream().filter(c -> Geometry.contains(c, at))
                .map(City::id).limit(3).collect(Collectors.joining("、"));
        return labels.isEmpty() ? "城外" : labels;
    }

    static String kind(RoadKind kind) {
        return switch (kind) {
            case ICE -> "蓝冰路";
            case RAIL -> "铁路";
            case API -> "注册道路";
        };
    }

    private static String itinerary(List<GraphEngine.RouteStep> steps) {
        var labels = new ArrayList<String>();
        for (var step : steps) {
            if (labels.size() == 10) {
                labels.add("… 共 " + steps.size() + " 段");
                break;
            }
            if (step.cityId() != null) labels.add(step.cityId());
            else if (step.portalId() != null) labels.add("传送门");
            else labels.add(kind(step.roadKind()) + (step.count() > 1 ? " × " + step.count() : ""));
        }
        return String.join(" → ", labels);
    }

    int show(ServerCommandSource source, Point target, boolean details, boolean diagnose) throws CommandSyntaxException {
        return show(source, target, details, diagnose, null);
    }

    int show(ServerCommandSource source, Point target, boolean details, boolean diagnose,
             String playerName) throws CommandSyntaxException {
        var player = source.getPlayerOrThrow();
        UUID id = player.getUuid();
        boolean operator = source.hasPermissionLevel(2) && !diagnose;
        if (!operator && !diagnose && !service.enabled()) throw error(AtpCode.DENIED, "当前为原版传送权限。");
        if (Math.abs(target.x()) > 29_999_984 || Math.abs(target.z()) > 29_999_984)
            throw error(AtpCode.INVALID_POINT);
        if (service.world(target.dimension()) == null) throw error(AtpCode.INVALID_DIMENSION);
        if (!diagnose) {
            if (service.clock() - lastLookup.getOrDefault(id, -10L) < 5) throw error(AtpCode.RATE_LIMITED);
            lastLookup.put(id, service.clock());
            previews.remove(id);
        }
        var start = AtpServer.point(player);
        var config = service.config();
        boolean strict = config.mode.equals("strict");
        if (!operator && !service.flushRelevantChanges(start, target, strict)) throw error(AtpCode.ROUTE_BUSY);
        var graph = service.snapshot();
        var engine = operator ? null : service.engine();
        boolean same = !operator && engine.sameNetwork(start, strict, target);
        String mode = operator ? "管理员直达" : strict ? "严格" : diagnose && !service.enabled() ? "按默认模式诊断" : "默认";
        boolean privateTarget = playerName != null && !source.hasPermissionLevel(2);
        String status = operator ? "不受路网限制" : !engine.hasAccess(start, strict) ? "无出发资格" :
                same ? "已联通" : engine.hasAccess(target, false) ? "未联通" : "目标在路网外";
        MutableText report = Text.literal("[ATP] " + (diagnose ? "联结诊断" : details ? "传送路线" : "传送预览")
                        + " · " + mode + " · v" + graph.revision()).formatted(Formatting.AQUA)
                .append(Text.literal("\n" + cities(graph, start) + " → " + (privateTarget ? playerName : cities(graph, target))
                        + "  ·  " + status + (privateTarget ? "" : "\n请求  " + coordinates(target))).formatted(Formatting.WHITE));
        if (diagnose) {
            report.append(Text.literal("\n出发网络  " + engine.reachableCities(start, strict).size() + " 座城市，"
                    + engine.reachableRoads(start, strict).size() + " 段道路，"
                    + engine.reachablePortals(start, strict).size() + " 对门").formatted(Formatting.GRAY));
        }
        Point resolved = operator ? target : engine.resolve(start, target, strict).orElse(null);
        if (resolved == null) {
            var code = service.routeFailure(start, target, strict);
            String help = switch (code) {
                case OUTSIDE_NETWORK -> "进入城市，或靠近道路至 " + config.roadAccessDistance + " 格内";
                case STATION_REQUIRED -> "靠近有效站点至 " + config.stationAccessDistance + " 格内";
                case TARGET_OUTSIDE_NETWORK -> "请选择已知城市或道路上的目标";
                default -> "请检查目标维度的道路和传送门";
            };
            report.append(Text.literal("\n" + code.format() + "。 " + help).formatted(Formatting.RED));
            report.append("\n").append(button("附近设施", Formatting.AQUA, "/atp nearby"));
            source.sendFeedback(() -> report, false);
            return 0;
        }
        var world = service.world(resolved.dimension());
        if (world == null) throw error(AtpCode.INVALID_DIMENSION);
        if (!World.isValid(BlockPos.ofFloored(resolved.x(), resolved.y(), resolved.z()))) throw error(AtpCode.INVALID_POINT);
        Point landing = operator ? resolved : service.landing(player, world, resolved, start);
        if (landing == null) throw error(AtpCode.NO_SAFE_LANDING);
        if (!operator) {
            List<Station> accessible = engine.reachableStations(start, strict);
            Optional<Station> station = strict ? accessible.stream().filter(s -> s.position().equals(resolved)).findFirst()
                    : accessible.stream().filter(s -> s.position().dimension().equals(target.dimension()))
                    .min(Comparator.comparingDouble(s -> Geometry.distanceSquared(s.position(), target)));
            station.ifPresent(s -> report.append(Text.literal("\n" + (strict ? "到达站  " : "目标附近可达站  ")
                    + s.id() + (privateTarget ? "" : "（距目标 " + distance(s.position(), target) + "）")).formatted(Formatting.GOLD)));
            if (details) {
                String path = itinerary(engine.route(start, strict, resolved));
                if (!path.isEmpty()) report.append(Text.literal("\n联结示例  " + path).formatted(Formatting.GRAY));
            }
            if (!same && !strict)
                report.append(Text.literal("\n仅能到达出发网络内最接近目标的位置").formatted(Formatting.YELLOW));
        }
        report.append(Text.literal("\n预计落点  " + coordinates(landing)
                + (privateTarget ? "" : "\n距目标  " + distance(target, landing)) + "  ·  无额外消耗").formatted(Formatting.GREEN));
        if (!diagnose) {
            long token = ++sequence;
            previews.put(id, new Preview(token, service.clock() + 600, target, resolved, landing, operator));
            report.append("\n").append(button("确认传送", Formatting.GREEN, "/atp confirm " + token))
                    .append("  ").append(button("取消", Formatting.RED, "/atp cancel " + token));
            if (ServerPlayNetworking.canSend(player, Protocol.OPEN_NETWORK))
                report.append("  ").append(button("查看路网", Formatting.AQUA, "/atp view " + token));
            report.append(Text.literal("  30 秒内有效").formatted(Formatting.GRAY));
        }
        source.sendFeedback(() -> report, false);
        return 1;
    }

    private Preview current(UUID id, long token) throws CommandSyntaxException {
        Preview preview = previews.get(id);
        if (preview == null || token != 0 && preview.id() != token || service.clock() >= preview.expires())
            throw error(AtpCode.STALE_GRAPH, "此预览已失效，请重新预览。");
        return preview;
    }

    int view(ServerCommandSource source, long token) throws CommandSyntaxException {
        var player = source.getPlayerOrThrow();
        current(player.getUuid(), token);
        if (!ServerPlayNetworking.canSend(player, Protocol.OPEN_NETWORK))
            throw error(AtpCode.UNSUPPORTED, "安装 Area Hints 后，请从它的长按面板打开路网。");
        ServerPlayNetworking.send(player, Protocol.OPEN_NETWORK, PacketByteBufs.create());
        return 1;
    }

    int finish(ServerCommandSource source, long token, boolean confirm) throws CommandSyntaxException {
        var player = source.getPlayerOrThrow();
        UUID id = player.getUuid();
        Preview preview = current(id, token);
        previews.remove(id);
        if (!confirm) {
            AtpServer.message(player, "已取消本次预览。");
            return 1;
        }
        if (source.hasPermissionLevel(2) != preview.operator()) throw error(AtpCode.DENIED);
        Point target = preview.target();
        if (preview.operator()) {
            var world = service.world(target.dimension());
            if (world == null) throw error(AtpCode.INVALID_DIMENSION);
            player.teleport(world, target.x(), target.y(), target.z(), player.getYaw(), player.getPitch());
        } else {
            if (!service.restricts(source)) throw error(AtpCode.DENIED);
            service.request(source, List.of(player), target, player.getYaw(), player.getPitch(), null, preview);
        }
        return 1;
    }
}
