package advanced_teleport.visual;

import advanced_teleport.config.AtpConfig;
import advanced_teleport.graph.GraphData.*;
import advanced_teleport.graph.GraphEngine;
import advanced_teleport.network.Protocol;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/** Reads only client-side synchronized data. The overlay never sends commands or loads chunks. */
public final class NetworkOverlay {
    static KeyBinding key;
    static OverlayOptions options;
    private boolean enabled, held;
    private NetworkFrame frame;
    private Snapshot previous;
    private final NetworkFrame.History history = new NetworkFrame.History();
    private final Map<BlockPos, Long> recent = new LinkedHashMap<>();

    /** A one-tick edit can leave the proposal queue between successive frame rebuilds. */
    public void changed(String dimension, BlockPos pos, long tick) {
        if (!enabled || frame == null || !dimension.equals(frame.origin.dimension())) return;
        Point p = frame.origin;
        if (pos.getSquaredDistance(p.x(), p.y(), p.z()) > options.radius() * options.radius()) return;
        recent.put(pos.toImmutable(), tick + 10);
        if (recent.size() > 128) recent.remove(recent.keySet().iterator().next());
    }

    public void register() {
        options = OverlayOptions.load();
        if (FabricLoader.getInstance().isModLoaded("areas-hint")) {
            AreaHintsBridge.register(() -> Text.translatable(enabled ? "atp.network.hide" : "atp.network.show").getString(),
                    () -> toggle(MinecraftClient.getInstance()));
        } else {
            key = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.advanced_teleport.network",
                    InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_X, "category.advanced_teleport"));
            ClientPlayNetworking.registerGlobalReceiver(Protocol.OPEN_NETWORK, (client, handler, buf, sender) ->
                    client.execute(() -> {
                        if (client.getNetworkHandler() == handler && !enabled) toggle(client);
                    }));
        }
        WorldRenderEvents.AFTER_ENTITIES.register(this::render);
        HudRenderCallback.EVENT.register((draw, delta) -> drawLegend(draw));
    }

    private void toggle(MinecraftClient client) {
        if (enabled) {
            clear();
        } else if (client.player != null && client.world != null) {
            if (!ClientPlayNetworking.canSend(Protocol.RESYNC)) {
                client.player.sendMessage(Text.translatable("atp.network.unsupported"), true);
                return;
            }
            enabled = true;
            client.player.sendMessage(exitHint(), true);
        }
    }

    private static Text exitHint() {
        return key == null ? Text.translatable("atp.network.panel_exit")
                : Text.translatable("atp.network.key_exit", key.getBoundKeyLocalizedText());
    }

    public void clear() {
        enabled = false;
        previous = null;
        frame = null;
        history.clear();
        recent.clear();
    }

    public void tick(MinecraftClient client, Snapshot graph, GraphEngine engine, AtpConfig config, long tick,
                     Function<String, Stream<BlockPos>> pending) {
        if (key != null) {
            boolean pressed = false;
            while (key.wasPressed()) pressed = true;
            if (pressed && !held && client.currentScreen == null) toggle(client);
            held = key.isPressed();
        }
        if (!enabled || client.player == null || client.world == null || graph == null) return;
        String dimension = client.world.getRegistryKey().getValue().toString();
        if (graph == previous && frame != null && frame.origin.dimension().equals(dimension) && tick % 4 != 0) return;
        var origin = new Point(dimension, client.player.getX(), client.player.getY(), client.player.getZ());
        if (frame != null && !dimension.equals(frame.origin.dimension())) recent.clear();
        frame = new NetworkFrame(origin, options.radius(), graph, engine, config.mode.equals("strict"), history, tick);
        recent.values().removeIf(until -> until <= tick);
        Stream.concat(recent.keySet().stream(), pending.apply(dimension))
                .filter(pos -> pos.getSquaredDistance(client.player.getPos()) <= options.radius() * options.radius())
                .distinct().limit(128)
                .forEach(pos -> frame.pending(pos.getX() + .5, pos.getY() + 1.1, pos.getZ() + .5));
        previous = graph;
    }

    private void render(WorldRenderContext context) {
        if (!enabled || frame == null || MinecraftClient.getInstance().options.hudHidden || context.consumers() == null
                || !context.world().getRegistryKey().getValue().toString().equals(frame.origin.dimension())) return;
        var camera = context.camera().getPos();
        var vertices = context.consumers().getBuffer(RenderLayer.getLines());
        MatrixStack.Entry matrices = context.matrixStack().peek();
        for (var line : frame.lines) {
            vertices.vertex(matrices.getPositionMatrix(), (float)(line.x() - camera.x),
                            (float)(line.y() - camera.y), (float)(line.z() - camera.z))
                    .color(line.color()).normal(matrices.getNormalMatrix(), line.dx(), line.dy(), line.dz()).next();
            vertices.vertex(matrices.getPositionMatrix(), (float)(line.x2() - camera.x),
                            (float)(line.y2() - camera.y), (float)(line.z2() - camera.z))
                    .color(line.color()).normal(matrices.getNormalMatrix(), line.dx(), line.dy(), line.dz()).next();
        }
    }

    private void drawLegend(DrawContext draw) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (!enabled || client.options.hudHidden || client.currentScreen != null || client.world == null) return;
        var font = client.textRenderer;
        if (frame == null) {
            draw.drawTextWithShadow(font, Text.translatable("atp.network.wait"), 10, 10, 0xFFFFFFFF);
            return;
        }
        if (!options.legend()) return;
        var categories = NetworkFrame.Kind.values();
        Text close = exitHint();
        int column = 68;
        for (var kind : categories) column = Math.max(column, font.getWidth(Text.translatable(kind.key)) + 18);
        int width = Math.max(column * 2 + 10, font.getWidth(close) + 18);
        draw.fill(6, 6, width + 6, 93, 0xDB0B151D);
        draw.fill(6, 6, 8, 93, NetworkFrame.Kind.OPEN.color);
        draw.drawTextWithShadow(font, Text.translatable("atp.network.title", options.radius()), 14, 12, 0xFFF6FAFE);
        draw.fill(14, 25, width, 26, 0x55455962);
        for (int i = 0; i < categories.length; i++) {
            int x = 14 + i % 2 * column, y = 30 + i / 2 * 12;
            draw.fill(x, y + 1, x + 6, y + 7, categories[i].color);
            draw.drawTextWithShadow(font, Text.translatable(categories[i].key), x + 10, y, 0xFFE7EFF2);
        }
        String location = frame.city != null ? frame.city :
                Text.translatable(frame.access ? "atp.network.connected" : "atp.network.outside").getString();
        draw.drawTextWithShadow(font, font.trimToWidth(location, width - 15), 14, 67, 0xFF87C5FF);
        draw.drawTextWithShadow(font, close, 14, 80, 0xFFBACCD8);
    }
}
