package advanced_teleport.visual;

import advanced_teleport.modid.Advanced_teleport;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.text.Text;

import java.util.function.Supplier;

/** Link only the public API, keeping Area Hints optional at build time and at runtime. */
final class AreaHintsBridge {
    private AreaHintsBridge() {}

    static void register(Supplier<String> label, Runnable action) {
        try {
            var api = Class.forName("areahint.api.v1.AreasHintApi");
            var feature = Class.forName("areahint.api.v1.ApiFeature");
            if (Boolean.TRUE.equals(api.getMethod("supports", feature).invoke(null, feature.getField("QUICK_ACTIONS").get(null)))) {
                var client = api.getMethod("client");
                var owner = FabricLoader.getInstance().getModContainer(Advanced_teleport.MOD_ID).orElseThrow();
                client.getReturnType().getMethod("registerQuickAction", Object.class, String.class, Supplier.class, Runnable.class)
                        .invoke(client.invoke(null), owner, "network", label, action);
                return;
            }
        } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException legacy) {
            // The long-press panel predates the 1.5.0 quick-action API.
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failure) {
            Advanced_teleport.LOGGER.warn("Cannot register ATP quick action, using the legacy Area Hints panel", failure);
        }
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!screen.getClass().getName().equals("areahint.commandui.CommandPanelScreen")) return;
            addLegacyButton(screen, label, action);
            // Legacy panels can rebuild on multiplayer permission changes without a screen change.
            ScreenEvents.afterTick(screen).register(s -> addLegacyButton(s, label, action));
        });
    }

    private static void addLegacyButton(Screen screen, Supplier<String> label, Runnable action) {
        var widgets = Screens.getButtons(screen);
        String title = label.get();
        if (widgets.stream().anyMatch(w -> w.getMessage().getString().equals(title))) return;
        int bottom = widgets.stream().mapToInt(w -> w.getY() + w.getHeight()).max().orElse(28);
        int y = Math.min(bottom + 4, screen.height - 24);
        if (y < bottom + 2) {
            int shift = bottom + 4 - y;
            for (ClickableWidget widget : widgets) widget.setY(widget.getY() - shift);
        }
        int width = Math.min(180, screen.width - 40);
        widgets.add(ButtonWidget.builder(Text.literal(title), button -> {
            screen.close();
            action.run();
        }).dimensions((screen.width - width) / 2, y, width, 20).build());
    }
}
