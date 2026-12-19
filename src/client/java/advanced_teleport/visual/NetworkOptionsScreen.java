package advanced_teleport.visual;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.Arrays;

final class NetworkOptionsScreen extends Screen {
    private final Screen parent;
    private final KeyBinding key = NetworkOverlay.key;
    private boolean capturing;
    private ButtonWidget keyButton;

    NetworkOptionsScreen(Screen parent) {
        super(Text.translatable("atp.network.options"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int y = height / 2 - 45;
        int x = width / 2 - 118;
        if (key != null) {
            keyButton = addDrawableChild(ButtonWidget.builder(keyLabel(), b -> {
                capturing = true;
                b.setMessage(keyLabel());
            }).dimensions(x, y, 158, 20).build());
            addDrawableChild(ButtonWidget.builder(Text.translatable("controls.reset"), b -> bind(key.getDefaultKey()))
                    .dimensions(x + 162, y, 74, 20).build());
        }
        addDrawableChild(ButtonWidget.builder(radiusLabel(), b -> {
            var options = NetworkOverlay.options;
            NetworkOverlay.options = new OverlayOptions(options.radius() % 128 + 32, options.legend());
            b.setMessage(radiusLabel());
        }).dimensions(x, y + 43, 116, 20).build());
        addDrawableChild(ButtonWidget.builder(legendLabel(), b -> {
            var options = NetworkOverlay.options;
            NetworkOverlay.options = new OverlayOptions(options.radius(), !options.legend());
            b.setMessage(legendLabel());
        }).dimensions(x + 120, y + 43, 116, 20).build());
        addDrawableChild(ButtonWidget.builder(ScreenTexts.DONE, b -> close()).dimensions(x, y + 83, 236, 20).build());
    }

    private Text keyLabel() {
        return capturing ? Text.translatable("atp.network.capture")
                : Text.translatable("atp.network.binding", key.getBoundKeyLocalizedText());
    }

    private Text radiusLabel() {
        return Text.translatable("atp.network.radius", NetworkOverlay.options.radius());
    }

    private Text legendLabel() {
        return Text.translatable("atp.network.legend", NetworkOverlay.options.legend() ? ScreenTexts.ON : ScreenTexts.OFF);
    }

    private void bind(InputUtil.Key binding) {
        capturing = false;
        client.options.setKeyCode(key, binding);
        KeyBinding.updateKeysByCode();
        keyButton.setMessage(keyLabel());
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (!capturing) return super.keyPressed(keyCode, scanCode, modifiers);
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            capturing = false;
            keyButton.setMessage(keyLabel());
        } else {
            bind(InputUtil.fromKeyCode(keyCode, scanCode));
        }
        return true;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!capturing) return super.mouseClicked(mouseX, mouseY, button);
        bind(InputUtil.Type.MOUSE.createFromCode(button));
        return true;
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        int y = height / 2 - 45;
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, y - 30, 0xFF7AF5CA);
        if (key == null) {
            context.drawCenteredTextWithShadow(textRenderer, Text.translatable("atp.network.linked"), width / 2, y + 5, 0xFFFFFFFF);
        }
        boolean conflict = key != null && !key.isUnbound() &&
                Arrays.stream(client.options.allKeys).anyMatch(other -> other != key &&
                        other != client.options.loadToolbarActivatorKey && other.equals(key));
        String hint = key == null ? "panel" : capturing ? "cancel" : conflict ? "conflict" : "controls";
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable("atp.network." + hint),
                width / 2, y + 25, conflict && !capturing ? 0xFFFF8B80 : 0xFFB5C9D5);
    }

    @Override
    public void close() {
        NetworkOverlay.options.save();
        client.setScreen(parent);
    }
}
