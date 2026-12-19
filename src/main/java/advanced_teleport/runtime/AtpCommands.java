package advanced_teleport.runtime;

import advanced_teleport.api.AdvancedTeleportApi;
import advanced_teleport.api.AtpCode;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.modid.Advanced_teleport;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.command.argument.DimensionArgumentType;
import net.minecraft.command.argument.Vec3ArgumentType;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import java.io.IOException;
import java.util.*;
import static advanced_teleport.runtime.AtpServer.error;
import static net.minecraft.server.command.CommandManager.*;

public final class AtpCommands {
    private record Draft(String id,String dimension,List<Point> vertices) {}
    private static final Map<UUID,Draft> DRAFTS=new HashMap<>();
    @FunctionalInterface interface Action {int run() throws Exception;}
    static int checked(Action action)throws CommandSyntaxException{
        try {
            return action.run();
        } catch (CommandSyntaxException e) {
            throw e;
        } catch (IOException failure) {
            // Only mode/reload perform file I/O. Keep paths and parser diagnostics in the server log.
            Advanced_teleport.LOGGER.warn(AtpCode.CONFIG_ERROR.format(), failure);
            throw error(AtpCode.CONFIG_ERROR, "无法读写 ATP 配置，请管理员检查配置文件和服务端日志。");
        } catch (Exception failure) {
            AtpCode code = AtpCode.from(failure);
            if (code == AtpCode.INTERNAL_ERROR) Advanced_teleport.LOGGER.error(code.format(), failure);
            throw error(code);
        }
    }
    static AtpServer service(ServerCommandSource source){var service=AtpServer.get(source.getServer());if(service==null)throw AtpCode.NOT_READY.state("ATP 尚未加载");return service;}
    static int feedback(ServerCommandSource source,String text){source.sendFeedback(()->Text.literal("[ATP] "+text),false);return 1;}
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        var root=literal("atp")
            .then(literal("status").executes(c->checked(()->{
                var service=service(c.getSource());var graph=service.snapshot();
                return feedback(c.getSource(),"模式="+service.config().mode+" 版本="+graph.revision()+" 城市="+graph.cities().size()+" 道路段="+graph.roads().size()+" 站点="+graph.stations().size()+" 传送门="+graph.portals().size());
            })))
            .then(literal("sync").executes(c->checked(()->{
                var player=c.getSource().getPlayerOrThrow();
                if (!AtpServer.supportsSync(player)) throw error(AtpCode.UNSUPPORTED, "请安装兼容版本的 Advanced Teleport 客户端后再同步。");
                service(c.getSource()).sync(player);
                return feedback(c.getSource(),"已请求同步。");
            })))
            .then(literal("reload").requires(s->s.hasPermissionLevel(2)).executes(c->checked(()->{service(c.getSource()).reload();return feedback(c.getSource(),"配置已重新加载。");})))
            .then(literal("mode").requires(s->s.hasPermissionLevel(2)).then(argument("mode",StringArgumentType.word())
                .suggests((c,b)->{b.suggest("default");b.suggest("strict");b.suggest("off");return b.buildFuture();})
                .executes(c->checked(()->{
                    String mode = StringArgumentType.getString(c,"mode").toLowerCase(Locale.ROOT);
                    if (!Set.of("default","defaut","strict","off").contains(mode))
                        throw error(AtpCode.INVALID_ARGUMENT, "请选择 default、strict 或 off 模式。");
                    service(c.getSource()).setMode(mode);
                    return feedback(c.getSource(),"模式已更新。");
                }))))
            .then(literal("scan").requires(s->s.hasPermissionLevel(2)).executes(c->checked(()->{
                var player=c.getSource().getPlayerOrThrow();service(c.getSource()).enqueue(AtpServer.point(player).dimension(),player.getBlockPos());return feedback(c.getSource(),"已加入附近道路检测队列。");
            })))
            .then(literal("tp").requires(s->s.hasPermissionLevel(2)||(AtpServer.get(s.getServer())!=null&&AtpServer.get(s.getServer()).enabled()))
                .then(argument("dimension",DimensionArgumentType.dimension()).then(argument("location",Vec3ArgumentType.vec3()).executes(c->checked(()->{
                    var source=c.getSource();var player=source.getPlayerOrThrow();var world=DimensionArgumentType.getDimensionArgument(c,"dimension");var target=Vec3ArgumentType.getVec3(c,"location");
                    if(source.hasPermissionLevel(2)){player.teleport(world,target.x,target.y,target.z,player.getYaw(),player.getPitch());return 1;}
                    service(source).request(source,List.of(player),new Point(world.getRegistryKey().getValue().toString(),target.x,target.y,target.z));return 1;
                })))));
        var city=literal("city").requires(s->s.hasPermissionLevel(2));
        city.then(literal("begin").then(argument("id",StringArgumentType.greedyString()).executes(c->checked(()->{
            var player=c.getSource().getPlayerOrThrow();String id=StringArgumentType.getString(c,"id").strip();
            if(id.isBlank()||id.length()>256)throw error(AtpCode.INVALID_ID, "城市 ID 必须为 1–256 个字符。");
            if(id.startsWith("auto:"))throw error(AtpCode.RESERVED_ID, "auto: 为保留前缀，请更换城市 ID。");
            DRAFTS.put(player.getUuid(),new Draft(id,AtpServer.point(player).dimension(),new ArrayList<>()));return feedback(c.getSource(),"已开始城市 "+id+"；在各顶点使用 /atp city vertex，然后 save。");
        }))));
        city.then(literal("vertex").executes(c->checked(()->{
            var player=c.getSource().getPlayerOrThrow();var draft=DRAFTS.get(player.getUuid());
            if(draft==null)throw error(AtpCode.DRAFT_MISSING, "请先使用 /atp city begin <ID> 开始编辑城市。");
            Point point=AtpServer.point(player);if(!point.dimension().equals(draft.dimension()))throw error(AtpCode.INVALID_DIMENSION, "城市顶点必须在同一维度。");
            draft.vertices().add(point);return feedback(c.getSource(),"已添加顶点 "+draft.vertices().size());
        })));
        city.then(literal("save").executes(c->checked(()->{
            var player=c.getSource().getPlayerOrThrow();var draft=DRAFTS.get(player.getUuid());
            if(draft==null)throw error(AtpCode.DRAFT_MISSING, "请先使用 /atp city begin <ID> 开始编辑城市。");
            City submitted;
            try {
                submitted = new City(draft.id(),draft.dimension(),draft.vertices(),true);
            } catch (IllegalArgumentException invalid) {
                throw error(AtpCode.INVALID_CITY, "请选取至少三个顶点，确保城市边界不自交且围成有效面积。");
            }
            AdvancedTeleportApi.registerCity(c.getSource().getServer(),submitted);
            DRAFTS.remove(player.getUuid());
            return feedback(c.getSource(),"城市已保存并自动闭合。");
        })));
        city.then(literal("cancel").executes(c->checked(()->{DRAFTS.remove(c.getSource().getPlayerOrThrow().getUuid());return feedback(c.getSource(),"已取消。");})));
        city.then(literal("remove").then(argument("id",StringArgumentType.greedyString()).executes(c->checked(()->{
            boolean removed=AdvancedTeleportApi.unregister(c.getSource().getServer(),"city",StringArgumentType.getString(c,"id").strip());
            if (!removed) throw error(AtpCode.NOT_FOUND, "找不到该城市，请使用 /atp city list 核对 ID。");
            return feedback(c.getSource(),"城市已删除。");
        }))));
        city.then(literal("list").executes(c->checked(()->feedback(c.getSource(),String.join(", ",service(c.getSource()).snapshot().cities().stream().map(City::id).toList())))));
        NetworkCommands.register(root);
        root.then(city);dispatcher.register(root);
    }
    public static void disconnected(UUID player){DRAFTS.remove(player);}
    private AtpCommands(){}
}
