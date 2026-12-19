# Advanced Teleport 1.2.0 注册 API

1.2.0 新增统一结果类型 `AtpResult`。建议新接入的模组使用 `tryRegisterCity`、`tryRegisterRoad`、`tryRegisterStation`、`tryRegisterPortal`、`tryRegisterBatch`、`tryRebindStation` 和 `tryUnregister`。可直接读取 `result.code()`、`result.id()`、`result.reason()` 与 `result.revision()`。完整说明和可复制的城市注册示例见 [统一结果码](error-codes.md)。

ATP 提供服务端 Java API，供站点模组、城市模组和特殊道路模组注册交通数据。服务端入口是 `advanced_teleport.api.AdvancedTeleportApi`；客户端站点提交入口是 `advanced_teleport.api.AdvancedTeleportClientApi`。客户端提交需要通过接入模组安装在服务端的校验器，不能自行授予保护标记。

## 依赖与调用时机

在接入模组的 `fabric.mod.json` 中声明 ATP 依赖：

```json
{
  "depends": {
    "minecraft": "~1.20.4",
    "fabric-api": "*",
    "advanced_teleport": ">=1.2.0"
  }
}
```

本地开发可将构建后的 ATP JAR 放入接入工程的 `libs`，由 Fabric Loom 处理命名空间映射：

```groovy
dependencies {
    modImplementation files('libs/advanced_teleport-1.2.0.jar')
}
```

图数据的读取、注册和删除需要在 ATP 完成世界初始化后调用，例如服务端命令回调或正常运行中的 tick 回调。这些调用要求 **Minecraft 服务端线程**；异步任务先用 `server.execute(() -> { ... })` 切换线程。`registerStationProvider` 在接入模组的 common 初始化阶段注册一次校验器；校验器执行时位于服务器线程。客户端提交方法要求客户端线程。单机也使用集成服务端的权威图。

## 入口

| 调用 | 行为 |
| --- | --- |
| `registerCity(server, City)` | 注册或更新城市 |
| `registerRoad(server, Road)` | 注册或更新道路 |
| `registerStation(server, Station)` | 注册或更新站点，并验证道路存在及站点在线上 |
| `registerBatch(server, RegistrationBatch)` | 按批次新增或更新城市、道路、站点和传送门。成功且有变化时返回 `true` |
| `findRoadCandidates(server, marker, radius[, kind])` | 查询同维度道路，按三维距离和稳定 ID 排序，返回每条折线上的最近点 |
| `registerStation(server, id, selected)` | 根据选中的 `RoadCandidate` 复算投影后登记 |
| `stationStatus(server, id)` | 查询站点是否存在，以及道路和位置是否仍然有效 |
| `rebindStation(server, id, selected)` 或 `rebindStation(server, id, roadId, point)` | 仅更新已登记的站点，重新核验所选道路与坐标 |
| `onGraphChanged(listener)`、`onStationChanged(listener)` | 注册服务端监听器，返回可用 `close()` 取消的订阅 |
| `registerPortal(server, PortalLink)` | 注册或更新显式配对的传送门 |
| `unregister(server, type, id)` | 显式删除。可传 `EntryType.CITY/ROAD/STATION/PORTAL`，也兼容小写字符串 |
| `snapshot(server)` | 返回不可变的当前 `GraphData.Snapshot` |
| `registerStationProvider(provider, validator)` | common 初始化时注册站点提交处理器；相同处理器 ID 不可重复注册 |
| `registerStationBindingProvider(provider, validator)` | 除玩家、站点外还接收站牌坐标，适用于路旁设施 |
| `AdvancedTeleportClientApi.snapshot()` | 返回 `Optional<Snapshot>`，本次连接同步完成前为空 |
| `AdvancedTeleportClientApi.findRoadCandidates(marker, radius[, kind])`、`stationStatus(id)` | 客户端预览。未同步时分别返回空列表与 `UNKNOWN` |
| `AdvancedTeleportClientApi.requestStationRegistration(provider, id, selected, callback)` | 发送带站牌坐标、投影点和图版本的请求，返回请求编号 |
| `AdvancedTeleportClientApi.requestStationRegistration(provider, station, revision, callback)` | 已知 ID 和线上坐标时，提交站点及选择时的图版本 |
| `AdvancedTeleportClientApi.requestStationRegistration(provider, station)` | 客户端发送站点提案；返回 `true` 仅表示已发送，不表示已获准注册 |

注册按类型和 ID 新增或更新。内容没有变化时不增加版本。一次有效变更只增加一次路网版本，随后由 ATP 保存并同步。原有抛异常的注册方法保留，可用 `AtpCode.from(e)` 读取错误码。

推荐 ID 采用 `你的模组ID:本地名称`。**`auto:` 为保留前缀**，公共注册 API 拒绝使用它。不同世界各自保存这些 ID。同一世界所有维度共享每种记录的 ID 空间。使用方块坐标生成 ID 时，应把维度也编码进去。

服务端 Java 调用者受信任，可显式覆盖同名记录或注销已有数据。ATP 不从模组调用栈推断所有权。接入方应只修改自己拥有或管理员明确授权管理的设施。客户端只能新增和重复提交完全相同的绑定。即使通过处理器校验，也不能把已有站点迁到另一条道路或坐标。迁站须由接入模组在服务端确认所有权后显式调用 `rebindStation`。

## 数据类型

基础数据在 `advanced_teleport.graph.GraphData` 内。批次、候选、状态、事件、结果与类型枚举在 `advanced_teleport.api` 包中。

```java
Point(String dimension, double x, double y, double z)
City(String id, String dimension, List<Point> vertices, boolean protectedEntry)
Road(String id, String dimension, List<Point> points, RoadKind kind, boolean protectedEntry)
Station(String id, String roadId, Point position, boolean protectedEntry)
PortalLink(String id, Point first, Point second, boolean protectedEntry)
PortalLink(String id, Point first, Point second, boolean protectedEntry,
           Point firstExtent, Point secondExtent)
Snapshot(long revision, List<City> cities, List<Road> roads,
         List<Station> stations, List<PortalLink> portals)
```

`RoadKind` 的取值为 `RAIL`、`ICE`、`API`。特殊模组道路通常使用 `API`；类型不改变几何连通规则。

- `dimension` 使用完整维度 ID，如 `minecraft:overworld`、`minecraft:the_nether`。坐标必须为有限数值。
- 城市至少 3 个同维度顶点，按边界顺序给出；闭合边自动连接最后和第一个顶点，不需要重复首点。城市范围使用 X/Z，多边形顶点的 Y 不构成高度边界。
- 新注册道路至少 2 个同维度点，依次形成三维开放折线。相邻点、首尾点不可重合。旧存档中的退化或闭合道路仍可读取，建议接入方将环线拆成多段再提交。整条注册道路作为一个路网对象参与连通，不要求自动检测对应方块。
- 站点以 `roadId` 指定道路，必须与该道路同维度，并在折线上或离折线不超过 0.1 格。普通站点最好放在有安全落脚空间的位置。
- 传送门两端可以处于不同维度。每端由起点和 `Extent` 对角点表示轴对齐的平面矩形，同一端的两个点必须处于同维度，至少一个坐标轴保持相同。道路按到整个门面的最短距离与 `portalConnectionDistance` 比较。
- 旧的四参数 `PortalLink` 构造器继续可用，两个 `Extent` 默认为相应端点，表示点状设施。已有 SQLite v1 数据迁移后也先保留这种点几何；自动发现的原版门随后会更新实际门面。
- 模型会复制传入列表；快照与列表不可变。不要通过反射或修改数据库绕过 API。

## 保护标记

公共 API 会把注册记录的 `protectedEntry` **强制设为 `true`**，即使调用者传入 `false`。自动道路扫描、玩家拆除方块和自动传送门失效不会删除这些受保护记录。

保护标记不限制显式 API 删除。接入模组拥有自己的设施生命周期时，应在设施失效后调用 `unregister`。如果删除道路，受保护站点仍保存；道路不存在或站点不再在线上时，该站点不会参与严格模式。需要彻底撤销设施时，先删除自己的站点，再删除道路。

自动道路通常由短线段组成，站点必须位于所引用的那一段上。同 ID 的道路恢复且站点重新在线上后，站点自动生效。道路 ID 改变时，ATP 保留原站点并通知接入方，避免把它静默移动到邻近的平行线路上。

## 站牌在路旁时如何选路

例如自动铁路的铁轨方块位于 Y=64，中心线为 Y=64.125。四格宽的蓝冰道路中心在中间两列的交界处。直接传入方块坐标可能超过 0.1 格容差。接入方应保留站牌方块位置与所有者，ATP 只持久化站点在线上的位置及道路 ID。

`RoadCandidate` 包含 `roadId()`、`kind()`、`marker()`、`position()`、`distance()`、`revision()`。查询半径为有限非负数，单位为格，包含边界。省略 `RoadKind` 时返回所有类型。以下示例仅在唯一匹配时直接注册。若有多个候选，应展示路线 ID、类型、坐标及距离，等玩家选择其中一个。

```java
import advanced_teleport.api.*;
import advanced_teleport.graph.GraphData.*;
import net.minecraft.server.MinecraftServer;
import java.util.List;

public final class RoadsideStop {
    public static List<RoadCandidate> find(MinecraftServer server, Point marker) {
        return AdvancedTeleportApi.findRoadCandidates(server, marker, 4, RoadKind.RAIL);
    }

    public static boolean registerIfUnique(MinecraftServer server, String id, Point marker) {
        var matches = find(server, marker);
        if (matches.size() != 1) return false;
        AdvancedTeleportApi.registerStation(server, id, matches.get(0));
        return true;
    }

    public static AutoCloseable observe() {
        return AdvancedTeleportApi.onStationChanged((server, change) -> {
            if (!change.stationId().startsWith("example:")) return;
            if (change.after() == StationStatus.MISSING_ROAD || change.after() == StationStatus.OFF_ROAD) {
                // Queue a review in the companion mod. Do not mutate the graph in a callback.
            }
        });
    }
}
```

服务端按当前图版本和原站牌坐标重新投影。选择期间图发生变化时，重新查询并确认选路。新绑定可以用 `AdvancedTeleportApi.rebindStation(server, id, selected)`。`stationStatus` 的四种结果如下。

| 状态 | 含义 |
| --- | --- |
| `ACTIVE` | 线上有效，可参与严格模式 |
| `MISSING_ROAD` | 记录保留，原道路不存在 |
| `OFF_ROAD` | 原道路还在，站点偏离折线或维度不符 |
| `UNKNOWN` | 当前快照无对应站点 |

`onGraphChanged((server, before, after) -> ...)` 在每次实际提交后触发一次，参数是两个不可变快照。`onStationChanged((server, change) -> ...)` 在新增、注销、重绑和有效性变化时触发，可用 `change.stationId()`、`before()` 和 `after()` 读取变更。有效站点从一条道路迁到另一条道路时，前后状态都可能是 `ACTIVE`。订阅适用于本进程的世界，若只跟踪一个世界，请在回调中过滤服务端实例并在停服时取消订阅。初始化时先读快照，回调不重放既有记录。回调只能读取或排队，写操作请留到之后的 tick。

## 示例：注册城市、道路与站点

以下示例可放在接入模组的服务端命令处理方法中，在服务器线程调用。坐标仅用于展示，实际站点应与世界中的安全地面对应。

```java
import advanced_teleport.api.*;
import advanced_teleport.graph.GraphData.*;
import net.minecraft.server.MinecraftServer;
import java.util.List;

public final class DemoNetwork {
    private static final String OVERWORLD = "minecraft:overworld";

    private static Point point(double x, double y, double z) {
        return new Point(OVERWORLD, x, y, z);
    }

    public static void register(MinecraftServer server) {
        City city = new City(
            "example:west_city", OVERWORLD,
            List.of(point(0, 64, 0), point(40, 64, 0),
                    point(40, 64, 40), point(0, 64, 40)),
            true
        );

        Road road = new Road(
            "example:main_line", OVERWORLD,
            List.of(point(20, 64, 20), point(120, 64, 20)),
            RoadKind.API, true
        );

        Station west = new Station("example:west_station", road.id(), point(20, 64, 20), true);
        Station east = new Station("example:east_station", road.id(), point(120, 64, 20), true);
        AdvancedTeleportApi.registerBatch(server, new RegistrationBatch(
            List.of(city), List.of(road), List.of(west, east), List.of()
        ));
    }

    public static void remove(MinecraftServer server) {
        AdvancedTeleportApi.unregister(server, EntryType.STATION, "example:west_station");
        AdvancedTeleportApi.unregister(server, EntryType.STATION, "example:east_station");
        AdvancedTeleportApi.unregister(server, EntryType.ROAD, "example:main_line");
        AdvancedTeleportApi.unregister(server, EntryType.CITY, "example:west_city");
    }
}
```

这个示例中，折线的一部分位于城市内，因此道路与城市连通。城市边界外的站点仍属于同一连通网络；无需把道路每个点都放进城市。

批次内同一类型禁止重复 ID。ATP 用批次更新后的道路检查本次提交的站点。若任一条校验失败或图容量不足，整批不会写入，也不触发事件。有效变更只增加一次图版本，全体内容均未变时返回 `false`。调用成功表示服务端内存已更新，后台 SQLite 保存和网络同步另行完成。

## 示例：注册跨维度连接

```java
AdvancedTeleportApi.registerPortal(server, new PortalLink(
    "example:custom_gate",
    new Point("minecraft:overworld", 120, 64, 20),
    new Point("minecraft:the_nether", 15, 70, 2.5),
    true
));
```

两端附近都需要有道路，才能将两个维度的路网连接起来。这个 API 用于接入模组已经知道端点的自定义传送设施。自动发现的下界门会按原版规则查找现有出口，并在实际穿门后确认；只注册连接不会自动建造方块或生成落脚平台。

宽门应提供门面的对角点，例如：

```java
AdvancedTeleportApi.registerPortal(server, new PortalLink(
    "example:wide_gate",
    new Point("minecraft:overworld", 120.5, 64, 20.5),
    new Point("minecraft:the_nether", 15.5, 70, 2.5),
    true,
    new Point("minecraft:overworld", 139.5, 68, 20.5),
    new Point("minecraft:the_nether", 17.5, 74, 2.5)
));
```

## 示例：客户端提交，服务端验证站点

下面是可放入接入模组的两端入口示例。它固定注册一条主世界 API 路线，并将位于路线上方的磁石作为站牌：磁石位于 `Y=63、Z=0、X=0..100`，站点中心位于其上方 `Y=64`。管理员潜行右键磁石时，客户端提交提案，服务端核验实际方块、距离、管理权限及绑定提交者 UUID 的站点 ID。

该示例没有把校验器写成无条件通过。实际允许普通玩家建设时，应把 OP 检查替换为服务器保存的地权或站点方块实体拥有者检查；客户端提供的名字、坐标和保护标记都不能代替这些事实。

common 入口 `example.stations.StationDemo`：

```java
package example.stations;

import advanced_teleport.api.AdvancedTeleportApi;
import advanced_teleport.graph.GraphData.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.block.Blocks;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import java.util.List;

public final class StationDemo implements ModInitializer {
    public static final Identifier PROVIDER = new Identifier("station_demo", "lodestone");
    public static final String ROAD = "station_demo:main_line";

    @Override public void onInitialize() {
        AdvancedTeleportApi.registerStationProvider(PROVIDER, (player, proposed) -> {
            var world = player.getServerWorld();
            Point p = proposed.position();
            if (!player.hasPermissionLevel(2)
                    || !p.dimension().equals(world.getRegistryKey().getValue().toString())) return false;
            BlockPos marker = BlockPos.ofFloored(p.x(), p.y() - 1, p.z());
            if (!world.getChunkManager().isChunkLoaded(marker.getX() >> 4, marker.getZ() >> 4)
                    || !world.getBlockState(marker).isOf(Blocks.LODESTONE)) return false;
            if (Math.abs(p.x() - (marker.getX() + 0.5)) > 1e-6
                    || Math.abs(p.y() - (marker.getY() + 1.0)) > 1e-6
                    || Math.abs(p.z() - (marker.getZ() + 0.5)) > 1e-6) return false;
            if (player.squaredDistanceTo(p.x(), p.y(), p.z()) > 36) return false;
            String ownedId = "station_demo:" + player.getUuid() + "/" + marker.asLong();
            return proposed.id().equals(ownedId) && proposed.roadId().equals(ROAD);
            // ATP then verifies that ROAD exists and the station is actually on its polyline.
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server ->
            AdvancedTeleportApi.registerRoad(server, new Road(
                ROAD, "minecraft:overworld",
                List.of(new Point("minecraft:overworld", 0.5, 64, 0.5),
                        new Point("minecraft:overworld", 100.5, 64, 0.5)),
                RoadKind.API, true
            ))
        );
    }
}
```

client 入口 `example.stations.client.StationDemoClient`：

```java
package example.stations.client;

import advanced_teleport.api.AdvancedTeleportClientApi;
import advanced_teleport.graph.GraphData.Point;
import advanced_teleport.graph.GraphData.Station;
import example.stations.StationDemo;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.Blocks;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;

public final class StationDemoClient implements ClientModInitializer {
    @Override public void onInitializeClient() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient || hand != Hand.MAIN_HAND || !player.isSneaking()
                    || !world.getBlockState(hit.getBlockPos()).isOf(Blocks.LODESTONE))
                return ActionResult.PASS;
            var marker = hit.getBlockPos();
            Point point = new Point(world.getRegistryKey().getValue().toString(),
                marker.getX() + 0.5, marker.getY() + 1.0, marker.getZ() + 0.5);
            Station station = new Station(
                "station_demo:" + player.getUuid() + "/" + marker.asLong(),
                StationDemo.ROAD, point, false
            );
            var graph = AdvancedTeleportClientApi.snapshot();
            if (graph.isEmpty()) {
                player.sendMessage(Text.literal("请等待路网同步。"), true);
                return ActionResult.FAIL;
            }
            AdvancedTeleportClientApi.requestStationRegistration(
                StationDemo.PROVIDER, station, graph.get().revision(),
                result -> player.sendMessage(Text.literal(
                    "#" + result.requestId() + " " + result.reason()), true)
            );
            return ActionResult.SUCCESS;
        });
    }
}
```

接入模组的 `fabric.mod.json` 至少包含以下对应项，并在客户端和服务端都安装接入模组：

```json
{
  "schemaVersion": 1,
  "id": "station_demo",
  "version": "1.0.0",
  "environment": "*",
  "entrypoints": {
    "main": ["example.stations.StationDemo"],
    "client": ["example.stations.client.StationDemoClient"]
  },
  "depends": {
    "fabricloader": ">=0.16.10",
    "minecraft": "~1.20.4",
    "java": ">=17",
    "fabric-api": "*",
    "advanced_teleport": ">=1.2.0"
  }
}
```

路旁站牌可以改用 `registerStationBindingProvider(provider, (player, marker, station) -> ...)`。服务端处理器应按 `marker` 验证玩家距离、实际设施方块和所有权，按 `station.position()` 验证允许的绑路距离，并核验该 ID 与提交者、维度及设施相符。客户端用 `AdvancedTeleportClientApi.findRoadCandidates(marker, 4, RoadKind.RAIL)` 获取候选并让玩家选择，随后调用 `AdvancedTeleportClientApi.requestStationRegistration(provider, stationId, selected, callback)`。服务端根据站牌坐标和指定道路复算投影，投影不一致时拒绝。已知 ID 的直接提案和兼容旧包没有单独的站牌坐标，此时 `marker` 即所提交的站点位置。校验器只做检查，不在校验中改图或扣除材料。

处理器 ID 全局唯一，两类处理器共用同一张表。ATP 验证命名空间、玩家当前维度、路网版本、处理器授权、同名冲突、站点几何和容量，并强制保护成功注册的记录。每名玩家每 tick 两类协议合计最多 8 次请求。客户端同时等待最多 32 个新协议请求，200 个客户端 tick 未收到回执时按超时处理。

新重载返回请求编号。`callback` 在客户端线程接收 `StationResult`，可读 `requestId()`、`code()`、`reason()`、`revision()` 和 `accepted()`。本地检查失败可能在方法返回前就触发回调。请依据回执中的编号关联请求。服务端回执可能先于对应的路网同步抵达。客户端本地失败或服务端图不可用时版本为 -1。

回调中可直接使用 `result.commonCode()` 或 `result.asResult()` 对接统一结果码。

| 结果码 | 接入方处理 |
| --- | --- |
| `ACCEPTED`、`UNCHANGED` | 已接受。后者表示此前已登记，版本不变 |
| `STALE_GRAPH`、`NOT_SYNCED` | 等待同步，重新确认选路 |
| `UNKNOWN_PROVIDER`、`UNSUPPORTED` | 检查两端模组与服务端处理器 |
| `DENIED`、`ID_CONFLICT`、`INVALID_STATION` | 核对权限、设施、ID 与位置 |
| `ROAD_NOT_FOUND`、`INVALID_DIMENSION`、`INVALID_POINT` | 检查路段是否消失、站点维度与投影点 |
| `INVALID_ID`、`RESERVED_ID`、`REENTRANT_WRITE` | 检查命名空间及写入时机，避免在变更事件中再次写入 |
| `LIMIT_REACHED`、`RATE_LIMITED`、`INTERNAL_ERROR` | 检查容量、提交频率或服务端日志 |
| `DISCONNECTED`、`TIMEOUT` | 结果未定，恢复同步后先查询站点状态 |

1.0.1 的两参数方法保留原有布尔返回值及聊天反馈。旧包不包含选择时的版本，只能按服务端接收时的当前道路检查。需要防止选路过期的交互，请使用 1.1.0 的回调重载。

## 连通与传送规则

同维度城市有正面积重叠时双向连通，仍保留各自 ID 和边界。只共边或共点不自动连接。道路穿过多边形边界也能建立城市连接，不要求折线顶点正好落在城市内。道路间按三维线段最短距离判断，距离等于阈值仍连通。连通关系可沿道路、城市和双向配对门传递。

### 本地路网查询

使用当前快照与服务端配置构造 `new GraphEngine(snapshot, config.graphSettings())`。后续调用 `engine.updated(nextSnapshot, settings)` 返回新实例，旧实例仍可读。道路改变时复用保留下来的连通关系，拆除桥接道路后会检查拆分区域的其他连接。只改站点可复用连通分量，城市、传送门或联结配置变化时重新计算连通关系。一次自动道路处理批次可合并多个方块变化，监听器按已发布的快照接收更新。

| 调用 | 结果 |
| --- | --- |
| `RoadSpatialIndex.of(snapshot).byId(id)` | 按 ID 查找道路，找不到返回 `null` |
| `RoadSpatialIndex.of(snapshot).inBox(dimension, minX, minZ, maxX, maxZ)` | 同维度包围盒与查询范围相交的道路，已去重。精确距离仍用 `Geometry` 或 `findRoadCandidates` 计算 |
| `engine.sameNetwork(source, strict, target)` | 起点按指定模式、目标按城市与道路范围判定，检查双方是否有公共连通分量 |
| `engine.reachableRoadFilter(source, strict)` | 一次确定起点网络，返回可用于筛选多条道路的谓词 |
| `engine.activeStations()`、`engine.reachableStations(source, strict)` | 全部有效站点、从起点可达的有效站点 |
| `engine.route(source, strict, landing)` | 传入 `resolve` 返回的图上落点，得到实际联结示例。每个 `RouteStep` 的 `cityId`、`roadKind`、`portalId` 中有一项非空，连续同类路段合并为一项，`count` 表示段数 |

路线根据连通图中的生成树构造，可能随更新改变，不能用作最短路线或实际里程。客户端预览和图层不会授权传送。可选的 `sync_applied_v1` 回执只用于管理员诊断，只有在客户端已应用同步图后才发送。服务端仅接受与最后一次完整发送的传输编号和路网版本一致的回执。

### 模式与落点

`default` 选择起点连通范围内、目标维度中最接近目标的几何位置。`strict` 要求起点靠近一个有效站点，选择起点网络中距目标网络最近的站点；它不会直接跳到一个原本不属于起点网络的目标站点。距离相同时，比较到请求目标的最短传送门路线：同维度使用直线距离，跨门代价为 0。这不是沿铁路行驶的里程。

两种模式都由服务端独立复算。默认 `safeLanding=false`，保留精确图坐标。管理员启用安全落点搜索后，站点可在同一 X/Z 上调整高度，调整不超过 1.5 格及服务端配置的垂直范围。朝向和 `facing` 由原版命令语法传入后保留。

同步使用压缩全量图和版本化增量。服务端保存改动记录的事务由后台线程执行，正常停止时等待最新保存完成；客户端缓存会被读取，但本次连接获得服务端同步之前不参与活动的 TP 计算。
