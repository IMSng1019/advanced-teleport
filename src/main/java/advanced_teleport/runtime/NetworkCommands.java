package advanced_teleport.runtime;

import advanced_teleport.api.AtpCode;
import advanced_teleport.api.RoadCandidate;
import advanced_teleport.detection.MinecraftBlockSource;
import advanced_teleport.detection.RoadDetector.Cell;
import advanced_teleport.detection.RoadDiagnostics;
import advanced_teleport.graph.Geometry;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.RoadSpatialIndex;
import advanced_teleport.modid.Advanced_teleport;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.command.argument.DimensionArgumentType;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.command.argument.Vec3ArgumentType;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;

import java.util.*;
import java.util.stream.Stream;

import static advanced_teleport.runtime.AtpCommands.*;
import static advanced_teleport.runtime.AtpServer.error;
import static advanced_teleport.runtime.JourneyPlanner.*;
import static net.minecraft.server.command.CommandManager.*;

final class NetworkCommands {
    private NetworkCommands() {}

    static void register(LiteralArgumentBuilder<ServerCommandSource> root) {
        root.then(journey("preview", false, false));
        root.then(journey("route", true, false));
        root.then(literal("view").then(argument("token", LongArgumentType.longArg(1))
                .executes(c -> checked(() -> service(c.getSource()).journeys.view(c.getSource(),
                        LongArgumentType.getLong(c, "token"))))));
        for (boolean confirm : new boolean[]{true, false}) {
            root.then(literal(confirm ? "confirm" : "cancel")
                    .executes(c -> checked(() -> service(c.getSource()).journeys.finish(c.getSource(), 0, confirm)))
                    .then(argument("token", LongArgumentType.longArg(1)).executes(c -> checked(() ->
                            service(c.getSource()).journeys.finish(c.getSource(), LongArgumentType.getLong(c, "token"), confirm)))));
        }
        root.then(inspection("inspect", false));
        root.then(literal("nearby").executes(c -> checked(() -> nearby(c.getSource(), 64)))
                .then(argument("radius", IntegerArgumentType.integer(1, 256)).executes(c ->
                        checked(() -> nearby(c.getSource(), IntegerArgumentType.getInteger(c, "radius"))))));
        var connection = journey("connection", true, true);
        connection.executes(c -> checked(() -> service(c.getSource()).journeys.show(c.getSource(),
                AtpServer.point(c.getSource().getPlayerOrThrow()), true, true)));
        root.then(literal("debug").requires(source -> source.hasPermissionLevel(2))
                .then(inspection("road", true))
                .then(connection)
                .then(literal("performance").executes(c ->
                        checked(() -> feedback(c.getSource(), service(c.getSource()).performance()))))
                .then(literal("sync").executes(c -> checked(() -> feedback(c.getSource(), service(c.getSource()).syncStatus(null))))
                        .then(argument("player", EntityArgumentType.player()).executes(c ->
                                checked(() -> feedback(c.getSource(), service(c.getSource()).syncStatus(
                                        EntityArgumentType.getPlayer(c, "player"))))))));
        root.then(literal("database").requires(source -> source.hasPermissionLevel(2))
                .then(literal("check").executes(c -> checked(() -> database(c.getSource(), false))))
                .then(literal("backup").executes(c -> checked(() -> database(c.getSource(), true)))));
        root.then(literal("rebuild").requires(source -> source.hasPermissionLevel(2))
                .executes(c -> checked(() -> feedback(c.getSource(), "已重建路网索引，加入 "
                        + service(c.getSource()).rebuild() + " 个已加载区块重新扫描。用 /atp debug performance 查看进度。"))));
    }

    private static LiteralArgumentBuilder<ServerCommandSource> journey(String command, boolean details, boolean diagnose) {
        var branch = literal(command)
                .then(argument("position", Vec3ArgumentType.vec3()).executes(c -> checked(() ->
                        coordinatesTarget(c, false, details, diagnose))))
                .then(literal("in").then(argument("dimension", DimensionArgumentType.dimension())
                        .then(argument("position", Vec3ArgumentType.vec3()).executes(c -> checked(() ->
                                coordinatesTarget(c, true, details, diagnose))))));
        for (String category : List.of("city", "station", "player", "")) {
            var name = argument("target", StringArgumentType.greedyString())
                    .suggests((context, builder) -> {
                        var graph = service(context.getSource()).snapshot();
                        Stream<String> cities = graph.cities().stream().map(City::id);
                        Stream<String> stations = graph.stations().stream().map(Station::id);
                        Stream<String> players = context.getSource().getPlayerNames().stream();
                        var suggestions = switch (category) {
                            case "player" -> players;
                            case "city" -> cities;
                            case "station" -> stations;
                            default -> Stream.concat(players, Stream.concat(cities, stations));
                        };
                        String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
                        suggestions.filter(value -> CommandSource.shouldSuggest(prefix, value.toLowerCase(Locale.ROOT)))
                                .limit(100).forEach(builder::suggest);
                        return builder.buildFuture();
                    })
                    .executes(c -> checked(() -> namedTarget(c.getSource(), category,
                            StringArgumentType.getString(c, "target").strip(), details, diagnose)));
            if (category.isEmpty()) branch.then(name);
            else branch.then(literal(category).then(name));
        }
        return branch;
    }

    private static int coordinatesTarget(CommandContext<ServerCommandSource> c, boolean crossDimension,
                                         boolean details, boolean diagnose) throws CommandSyntaxException {
        var source = c.getSource();
        var world = crossDimension ? DimensionArgumentType.getDimensionArgument(c, "dimension") : source.getWorld();
        var v = Vec3ArgumentType.getVec3(c, "position");
        return service(source).journeys.show(source, new Point(world.getRegistryKey().getValue().toString(), v.x, v.y, v.z),
                details, diagnose);
    }

    private static int namedTarget(ServerCommandSource source, String category, String name,
                                   boolean details, boolean diagnose) throws CommandSyntaxException {
        var service = service(source);
        var graph = service.snapshot();
        List<Point> targets = new ArrayList<>();
        String playerName = null;
        if (category.isEmpty() || category.equals("player")) {
            var player = source.getServer().getPlayerManager().getPlayer(name);
            if (player != null) {
                targets.add(AtpServer.point(player));
                playerName = player.getName().getString();
            }
        }
        if (category.isEmpty() || category.equals("city")) {
            for (City city : graph.cities()) if (city.id().equals(name)) {
                var vertices = city.vertices();
                Point middle = new Point(city.dimension(), vertices.stream().mapToDouble(Point::x).average().orElseThrow(),
                        vertices.stream().mapToDouble(Point::y).average().orElseThrow(),
                        vertices.stream().mapToDouble(Point::z).average().orElseThrow());
                targets.add(Geometry.closestInCity(middle, city));
            }
        }
        if (category.isEmpty() || category.equals("station")) {
            for (Station station : graph.stations()) if (station.id().equals(name)) {
                if (!service.engine().isStationOnRoad(station)) throw error(AtpCode.INVALID_STATION, "该站点已失效，请检查所绑定的道路。");
                targets.add(station.position());
            }
        }
        if (targets.isEmpty()) throw error(AtpCode.NOT_FOUND, "找不到对应的城市、站点或在线玩家。");
        if (targets.size() > 1) throw error(AtpCode.ID_CONFLICT, "存在同名目标，请指定 city、station 或 player。");
        return service.journeys.show(source, targets.get(0), details, diagnose, playerName);
    }

    private static LiteralArgumentBuilder<ServerCommandSource> inspection(String name, boolean diagnostic) {
        return literal(name).executes(c -> checked(() -> inspect(c.getSource(), null, diagnostic)))
                .then(argument("block", BlockPosArgumentType.blockPos()).executes(c ->
                        checked(() -> inspect(c.getSource(), BlockPosArgumentType.getBlockPos(c, "block"), diagnostic))));
    }

    private static int inspect(ServerCommandSource source, BlockPos block, boolean diagnostic) throws CommandSyntaxException {
        var service = service(source);
        var world = source.getWorld();
        if (block == null) {
            var player = source.getPlayerOrThrow();
            var hit = player.raycast(8, 1, false);
            block = hit instanceof BlockHitResult result && hit.getType() == HitResult.Type.BLOCK ?
                    result.getBlockPos() : player.getBlockPos();
        }
        if (world.isOutOfHeightLimit(block) || !world.isChunkLoaded(block))
            throw error(AtpCode.INVALID_POINT, "方块不在已加载范围内。");
        var dimension = world.getRegistryKey().getValue().toString();
        var point = new Point(dimension, block.getX() + .5, block.getY() + .5, block.getZ() + .5);
        var result = new StringBuilder("检查  ").append(coordinates(point)).append("  ·  ").append(cities(service.snapshot(), point));
        if (diagnostic) {
            result.append("\n").append(RoadDiagnostics.inspect(new MinecraftBlockSource(world), dimension,
                    new Cell(block.getX(), block.getY(), block.getZ()), service.detection()));
        }
        var nearby = RoadCandidate.find(service.snapshot(), point, 4);
        if (nearby.isEmpty()) result.append("\n4 格内无已登记道路");
        else {
            var closest = nearby.get(0);
            result.append("\n最近").append(kind(closest.kind())).append("  ").append(closest.roadId())
                    .append("  ·  ").append(distance(point, closest.position()));
            if (source.getPlayer() != null) {
                var start = AtpServer.point(source.getPlayer());
                Road road = RoadSpatialIndex.of(service.snapshot()).byId(closest.roadId());
                boolean connected = service.engine().reachableRoad(start, service.config().mode.equals("strict"), road);
                result.append(connected ? "  ·  已联通" : "  ·  当前不可达");
            }
        }
        service.snapshot().stations().stream().filter(s -> Geometry.distanceSquared(point, s.position()) <= 16)
                .limit(4).forEach(s -> result.append("\n站点  ").append(s.id())
                        .append(service.engine().isStationOnRoad(s) ? "  ·  有效" : "  ·  失效"));
        return feedback(source, result.toString());
    }

    private record Facility(String label, Point position) {}

    private static int nearby(ServerCommandSource source, int radius) throws CommandSyntaxException {
        var service = service(source);
        var graph = service.snapshot();
        Point start = AtpServer.point(source.getPlayerOrThrow());
        var rows = new ArrayList<Facility>();
        for (var station : graph.stations())
            if (Geometry.distanceSquared(start, station.position()) <= radius * radius)
                rows.add(new Facility((service.engine().isStationOnRoad(station) ? "站点 " : "失效站点 ") + station.id(), station.position()));
        for (var city : graph.cities()) if (city.dimension().equals(start.dimension()))
            rows.add(new Facility("城市 " + city.id(), Geometry.closestInCity(start, city)));
        for (var portal : graph.portals()) {
            if (portal.first().dimension().equals(start.dimension()))
                rows.add(new Facility("传送门 → " + portal.second().dimension(),
                        Geometry.closestOnRectangle(start, portal.first(), portal.firstExtent())));
            if (portal.second().dimension().equals(start.dimension()))
                rows.add(new Facility("传送门 → " + portal.first().dimension(),
                        Geometry.closestOnRectangle(start, portal.second(), portal.secondExtent())));
        }
        var kinds = EnumSet.noneOf(RoadKind.class);
        for (var match : RoadCandidate.find(graph, start, radius))
            if (kinds.add(match.kind())) rows.add(new Facility("最近" + kind(match.kind()), match.position()));
        rows.removeIf(r -> Geometry.distanceSquared(start, r.position()) > radius * radius);
        rows.sort(Comparator.comparingDouble(r -> Geometry.distanceSquared(start, r.position())));
        var report = new StringBuilder(radius + " 格内共 " + rows.size() + " 项（每类道路仅列最近一处）");
        rows.stream().limit(10).forEach(r -> report.append("\n").append(r.label()).append("  ·  ")
                .append(distance(start, r.position())).append("  ·  ").append(coordinates(r.position())));
        return feedback(source, report.toString());
    }

    private static int database(ServerCommandSource source, boolean backup) {
        var server = source.getServer();
        var atp = service(source);
        var job = atp.maintainDatabase(backup);
        feedback(source, backup ? "正在后台备份当前世界的路网。" : "正在检查已落盘的路网数据库。");
        job.whenCompleteAsync((report, failure) -> {
            if (failure != null) {
                Advanced_teleport.LOGGER.error("ATP database maintenance failed", failure);
                source.sendError(Text.literal(AtpCode.STORAGE_ERROR.format("数据库操作失败，请查看服务端日志。")));
            } else {
                String file = backup ? "  ·  backups/" + report.backup().getFileName() : "";
                feedback(source, (backup ? "已备份并校验" : "完整性和外键检查通过") + "  ·  v" + report.revision() + file);
            }
        }, server);
        return 1;
    }
}
