# ATP 1.2.0 统一结果码

ATP 的城市、道路、站点、传送门、批量写入和删除共用 `AtpCode`。游戏内 ATP 自己产生的命令错误带编号和中文提示，例如 `[ATP-3002] 严格模式需要靠近有效站点`。Minecraft 和其他模组产生的命令语法、权限提示仍沿用其原有格式。

预览沿用同一组编号。旧按钮、过期预览、确认时预计落点发生变化会返回 `ATP-2003`，请重新预览。管理员检查与备份数据库共用一个后台任务，任务进行中重复请求会返回 `ATP-2002`。数据库校验或备份失败会返回 `ATP-4003`，详细原因见服务端日志。

## 接入方法

服务端线程调用 `AdvancedTeleportApi.tryRegisterCity`、`tryRegisterRoad`、`tryRegisterStation`、`tryRegisterPortal`、`tryRegisterBatch`、`tryRebindStation` 或 `tryUnregister`。它们返回 `AtpResult`。按 `code()` 分支，按 `id()` 写日志，`format()` 可直接用于反馈。请勿解析中文文本或枚举序号。

```java
import advanced_teleport.api.AdvancedTeleportApi;
import advanced_teleport.api.AtpResult;
import advanced_teleport.graph.GraphData.Point;
import net.minecraft.server.MinecraftServer;
import java.util.List;

public final class CityRegistration {
    public static String save(MinecraftServer server, List<Point> vertices) {
        AtpResult result = AdvancedTeleportApi.tryRegisterCity(
            server, "example:west_city", "minecraft:overworld", vertices);
        return switch (result.code()) {
            case ACCEPTED -> "城市已保存，路网版本 " + result.revision();
            case UNCHANGED -> "城市边界没有变化";
            case INVALID_CITY -> result.id() + " 请选取至少三个不共线的顶点，并检查边界是否自交";
            default -> result.format();
        };
    }
}
```

- `accepted()` 包含成功变更和内容未变。`changed()` 仅表示本次改变了图。删除不存在的记录返回 `NOT_FOUND`。`revision()` 是操作结束时的路网版本，无法读取权威图时为 −1。成功表示内存图已提交，SQLite 仍异步保存。
- 注册方法既能接收现有记录，也可直接传字段。例子中的字段重载会把构造城市时的校验错误转成结果码。在调用前自行构造 `Point`、`City`、`Road`、`Station`、`PortalLink` 或 `RegistrationBatch` 时，构造器可能先抛异常，可用 `AtpCode.from(exception)` 提取错误码。
- 原有注册方法仍可使用。`AtpCode.from` 识别 ATP 标注过的校验及状态异常，包括被包装的原因。未识别的异常返回 `INTERNAL_ERROR`。批量更新中有一项非法时整批不提交。
- 客户端回执仍提供 `StationResult.requestId()` 和旧 `code()`。使用 `commonCode()` 获取统一枚举，或调用 `asResult()` 转成 `AtpResult`。新版两端通过 `station_result_v3` 传详细原因。只声明 v2 的客户端收到旧码，例如缺路时收到 `INVALID_STATION`。旧服务端也无法提供新增的细分原因。超时或断线时先同步并确认站点状态，再决定是否重试。

## 编号表

| 编号 | 枚举 | 默认说明 |
| --- | --- | --- |
| `ATP-0000` | `ACCEPTED` | 操作成功 |
| `ATP-0001` | `UNCHANGED` | 数据未变化 |
| `ATP-1000` | `INVALID_ARGUMENT` | 参数无效 |
| `ATP-1001` | `INVALID_ID` | 标识符无效 |
| `ATP-1002` | `RESERVED_ID` | auto: 前缀由自动检测保留 |
| `ATP-1003` | `ID_CONFLICT` | 标识符冲突 |
| `ATP-1004` | `INVALID_CITY` | 城市边界无效，请检查顶点和自交 |
| `ATP-1005` | `INVALID_ROAD` | 道路折线无效，请检查端点及零长度路段 |
| `ATP-1006` | `INVALID_STATION` | 请检查站点维度、道路和投影位置 |
| `ATP-1007` | `INVALID_PORTAL` | 传送门端点或门面无效 |
| `ATP-1008` | `INVALID_POINT` | 坐标无效 |
| `ATP-1009` | `INVALID_DIMENSION` | 维度无效或不匹配 |
| `ATP-1010` | `ROAD_NOT_FOUND` | 找不到站点绑定的道路 |
| `ATP-1011` | `NOT_FOUND` | 找不到指定记录 |
| `ATP-1012` | `LIMIT_REACHED` | 路网容量已满 |
| `ATP-1013` | `DRAFT_MISSING` | 没有正在编辑的城市 |
| `ATP-2000` | `UNKNOWN_PROVIDER` | 服务端未注册站点处理器 |
| `ATP-2001` | `DENIED` | 权限或设施校验未通过 |
| `ATP-2002` | `RATE_LIMITED` | 请求过于频繁 |
| `ATP-2003` | `STALE_GRAPH` | 路网已变化，请刷新后重试 |
| `ATP-2004` | `NOT_SYNCED` | 路网尚未同步 |
| `ATP-2005` | `UNSUPPORTED` | 对端未提供兼容的 ATP 功能 |
| `ATP-2006` | `DISCONNECTED` | 连接已断开，请重连后核对结果 |
| `ATP-2007` | `TIMEOUT` | 请求超时，请同步后核对结果 |
| `ATP-2008` | `SYNC_ERROR` | 路网同步失败 |
| `ATP-3000` | `ROUTE_BUSY` | 当前路线仍在更新，请稍后重试 |
| `ATP-3001` | `OUTSIDE_NETWORK` | 起点不在城市或道路范围内 |
| `ATP-3002` | `STATION_REQUIRED` | 严格模式需要靠近有效站点 |
| `ATP-3003` | `TARGET_OUTSIDE_NETWORK` | 目标不在已知城市或道路范围内 |
| `ATP-3004` | `UNREACHABLE` | 当前路网没有可达的目标位置 |
| `ATP-3005` | `NO_SAFE_LANDING` | 没有安全落脚点 |
| `ATP-3006` | `TELEPORT_FAILED` | 传送未能完成 |
| `ATP-4000` | `NOT_READY` | ATP 服务尚未就绪 |
| `ATP-4001` | `WRONG_THREAD` | 调用线程不正确 |
| `ATP-4002` | `REENTRANT_WRITE` | 不能在路网变更通知中再次写入 |
| `ATP-4003` | `STORAGE_ERROR` | 读写 ATP 数据失败 |
| `ATP-4004` | `CONFIG_ERROR` | ATP 配置无效或无法读写 |
| `ATP-4999` | `INTERNAL_ERROR` | ATP 内部错误，请联系管理员检查日志 |

代码定义见 [AtpCode.java](../src/main/java/advanced_teleport/api/AtpCode.java)。更多接入示例见 [API 文档](API.md)。
