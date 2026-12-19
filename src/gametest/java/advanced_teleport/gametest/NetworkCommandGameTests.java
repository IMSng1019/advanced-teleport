package advanced_teleport.gametest;

import advanced_teleport.api.AdvancedTeleportApi;
import advanced_teleport.api.RegistrationBatch;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.runtime.AtpServer;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.network.packet.s2c.play.GameMessageS2CPacket;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Text;

import java.util.List;
import java.util.UUID;

import static advanced_teleport.gametest.RuntimeRegressionGameTests.*;

public final class NetworkCommandGameTests implements FabricGameTest {
    private static final String DIM = "minecraft:overworld";
    private static final Point FROM = new Point(DIM, 31002.5, 100, 31002.5);

    private static int execute(ServerCommandSource source, String command) throws CommandSyntaxException {
        return source.getServer().getCommandManager().getDispatcher().execute("atp " + command, source);
    }

    private static void denied(ServerCommandSource source, String command, String expected) {
        try {
            execute(source, command);
            throw new AssertionError("Unexpected permission for " + command);
        } catch (CommandSyntaxException e) {
            if (!e.getMessage().contains(expected)) throw new AssertionError(e);
        }
    }

    private static Text response(TestClient client, String contains) {
        client.channel.runPendingTasks();
        Object packet;
        while ((packet = client.channel.readOutbound()) != null) {
            if (packet instanceof GameMessageS2CPacket message && message.content().getString().contains(contains))
                return message.content();
        }
        throw new AssertionError("Missing ATP feedback containing " + contains);
    }

    @GameTest(templateName=EMPTY_STRUCTURE, batchId="atp_preview")
    public void previewOffersSingleUseConfirmationWithServerRevalidation(TestContext context) throws Exception {
        var world = context.getWorld();
        var server = world.getServer();
        var service = AtpServer.get(server);
        String id = "test:" + UUID.randomUUID();
        var original = service.config();
        try {
            var config = service.config();
            config.mode = "default";
            config.safeLanding = false;
            config.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
            AdvancedTeleportApi.registerCity(server, rectangle(id, DIM, 31000, 31000, 31010, 31010));
            try (var client = new TestClient(server, world, FROM)) {
                var source = client.source().withOutput(client.player);
                execute(source, "preview 31040.5 100 31004.5");
                Text message = response(client, "预计落点");
                context.assertTrue(message.getString().contains("31010.00"), "Preview must show the projected X");
                context.assertTrue(AtpServer.point(client.player).equals(FROM), "Preview moved the player");
                var click = message.getSiblings().stream().map(t -> t.getStyle().getClickEvent())
                        .filter(e -> e != null && e.getAction() == ClickEvent.Action.RUN_COMMAND
                                && e.getValue().startsWith("/atp confirm ")).findFirst().orElseThrow();
                String command = click.getValue().substring(5);
                denied(source, "confirm 9223372036854775807", "ATP-2003");
                execute(source, command);
                var query = client.takeQuery();
                context.assertTrue(query.target().x() == 31040.5, "Client should receive original target");
                client.answer(query, copyForClient(service));
                context.assertTrue(AtpServer.point(client.player).x() == 31010, "Confirmed route differs from preview");
                denied(source, command, "ATP-2003");
            }
            try (var client = new TestClient(server, world, FROM)) {
                execute(client.source(), "route in minecraft:overworld 31040.5 100 31004.5");
                AdvancedTeleportApi.registerCity(server, rectangle(id, DIM, 31000, 31000, 31012, 31010));
                denied(client.source(), "confirm", "ATP-2003");
                context.assertTrue(AtpServer.point(client.player).equals(FROM), "Changed landing must invalidate confirmation");
            }
            try (var client = new TestClient(server, world, FROM)) {
                execute(client.source(), "route city " + id);
                execute(client.source(), "cancel");
                denied(client.source(), "confirm", "ATP-2003");
            }
            try (var client = new TestClient(server, world, FROM)) {
                var admin = client.source().withLevel(2);
                execute(admin, "preview 31040.5 100 31004.5");
                denied(client.source(), "confirm", "ATP-2001");
            }
            try (var client = new TestClient(server, world, FROM)) {
                var admin = client.source().withLevel(2);
                execute(admin, "preview 31040.5 100 31004.5");
                execute(admin, "confirm");
                context.assertTrue(AtpServer.point(client.player).x() == 31040.5, "Level two must go directly");
            }
        } finally {
            AdvancedTeleportApi.unregister(server, "city", id);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE, batchId="atp_route_strict")
    public void strictRouteNamesArrivalStationAndRejectsUnknownTarget(TestContext context) throws Exception {
        var world = context.getWorld();
        var server = world.getServer();
        var service = AtpServer.get(server);
        var original = service.config();
        String id = "test:" + UUID.randomUUID();
        Point end = new Point(DIM, FROM.x() + 22, FROM.y(), FROM.z());
        try {
            var config = service.config();
            config.mode = "strict";
            config.safeLanding = false;
            config.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
            AdvancedTeleportApi.registerBatch(server, new RegistrationBatch(List.of(),
                    List.of(new Road(id, DIM, List.of(FROM, end), RoadKind.API, true)),
                    List.of(new Station(id + "west", id, FROM, true), new Station(id + "east", id, end, true)), List.of()));
            try (var client = new TestClient(server, world, FROM)) {
                var source = client.source().withOutput(client.player);
                execute(source, "route station " + id + "east");
                var report = response(client, "到达站").getString();
                context.assertTrue(report.contains(id + "east") && report.contains("注册道路"), "Missing strict itinerary");
                execute(source, "confirm");
                client.answer(client.takeQuery(), copyForClient(service));
                context.assertTrue(AtpServer.point(client.player).equals(end), "Wrong arrival station");
            }
            try (var client = new TestClient(server, world, FROM)) {
                var source = client.source().withOutput(client.player);
                context.assertTrue(execute(source, "route 39000 100 39000") == 0, "Unknown target should fail");
                response(client, "ATP-3003");
                denied(source, "confirm", "ATP-2003");
            }
        } finally {
            for (var suffix : List.of("west", "east")) AdvancedTeleportApi.unregister(server, "station", id + suffix);
            AdvancedTeleportApi.unregister(server, "road", id);
            original.save(Advanced_teleport.DATA_ROOT.resolve("config.json"));
            service.reload();
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE, batchId="atp_diagnostics")
    public void diagnosticsRequireOperatorAndRebuildKeepsProtectedEntries(TestContext context) throws Exception {
        var world = context.getWorld();
        var server = world.getServer();
        String id = "test:" + UUID.randomUUID();
        var road = new Road(id, DIM, List.of(FROM, new Point(DIM, 31010, 100, 31002.5)), RoadKind.API, true);
        try (var client = new TestClient(server, world, FROM)) {
            AdvancedTeleportApi.registerRoad(server, road);
            var user = client.source().withOutput(client.player);
            var admin = user.withLevel(2);
            for (String command : List.of("debug road", "debug connection", "debug sync", "debug performance",
                    "database backup", "database check", "rebuild")) denied(user, command, "");
            execute(user, "inspect ~ ~ ~");
            response(client, id);
            execute(user, "nearby 16");
            response(client, "注册道路");
            execute(admin, "debug road ~ ~ ~");
            response(client, "检查");
            execute(admin, "debug connection 31007.5 100 31002.5");
            response(client, "联结诊断");
            execute(admin, "debug sync");
            response(client, "传输中");
            execute(admin, "debug performance");
            context.assertFalse(response(client, "图索引更新").getString().contains("\r"), "Carriage returns render as glyphs in chat");
            execute(admin, "rebuild");
            context.assertTrue(AdvancedTeleportApi.snapshot(server).roads().contains(road), "Rebuild lost an API road");
            execute(admin, "database check");
            response(client, "正在检查");
        } finally {
            AdvancedTeleportApi.unregister(server, "road", id);
        }
        context.complete();
    }

    @GameTest(templateName=EMPTY_STRUCTURE, batchId="atp_backup", tickLimit=200)
    public void operatorBackupIncludesRecentlyRegisteredCity(TestContext context) throws Exception {
        var server = context.getWorld().getServer();
        var service = AtpServer.get(server);
        var directory = service.databasePath().resolveSibling("backups");
        String id = "test:" + UUID.randomUUID();
        var city = rectangle(id, DIM, 33000, 33000, 33010, 33010);
        AdvancedTeleportApi.registerCity(server, city);
        long revision = service.snapshot().revision();
        try {
            execute(server.getCommandSource(), "database backup");
            context.addInstantFinalTask(() -> {
                context.assertTrue(java.nio.file.Files.isDirectory(directory), "Waiting for backups directory");
                try (var files = java.nio.file.Files.list(directory)) {
                    var backup = files.filter(p -> p.getFileName().toString().endsWith(".sqlite"))
                            .filter(p -> p.getFileName().toString().startsWith("graph-r" + revision + "-")).findFirst();
                    context.assertTrue(backup.isPresent(), "Waiting for backup of v" + revision);
                    try (var store = new advanced_teleport.storage.GraphStore(backup.orElseThrow())) {
                        context.assertTrue(store.load().cities().contains(city), "Recent city was not backed up");
                    }
                } catch (java.io.IOException | java.sql.SQLException e) {
                    throw new AssertionError(e);
                }
                AdvancedTeleportApi.unregister(server, "city", id);
                context.complete();
            });
        } catch (Exception | Error e) {
            AdvancedTeleportApi.unregister(server, "city", id);
            throw e;
        }
    }
}
