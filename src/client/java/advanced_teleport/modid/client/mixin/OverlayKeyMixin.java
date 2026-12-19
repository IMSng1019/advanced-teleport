package advanced_teleport.modid.client.mixin;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/** X is both the default overlay/record key and a vanilla creative toolbar modifier. */
@Mixin(KeyBinding.class)
abstract class OverlayKeyMixin {
    @Shadow @Final private static Map<InputUtil.Key, KeyBinding> KEY_TO_BINDINGS;
    @Shadow @Final private static Map<String, KeyBinding> KEYS_BY_ID;
    @Shadow private int timesPressed;
    @Unique private static final String ATP_SHARED_ACTION = FabricLoader.getInstance().isModLoaded("areas-hint")
            ? "key.areahint.unified.record" : "key.advanced_teleport.network";

    /** Only mirror inputs actually routed to a toolbar modifier. Let Area Hints handle its own holds. */
    @Unique
    private static KeyBinding atp$sharedBinding(InputUtil.Key input) {
        KeyBinding owner = KEY_TO_BINDINGS.get(input);
        if (owner == null || owner != KEYS_BY_ID.get("key.loadToolbarActivator")
                && owner != KEYS_BY_ID.get("key.saveToolbarActivator")) return null;
        KeyBinding action = KEYS_BY_ID.get(ATP_SHARED_ACTION);
        return action != null && action != owner && !action.isUnbound()
                && KeyBindingHelper.getBoundKeyOf(action).equals(input) ? action : null;
    }

    @Inject(method = "onKeyPressed", at = @At("RETURN"))
    private static void atp$queued(InputUtil.Key key, CallbackInfo ci) {
        KeyBinding action = atp$sharedBinding(key);
        if (action != null) ((OverlayKeyMixin)(Object)action).timesPressed++;
    }

    @Inject(method = "setKeyPressed", at = @At("RETURN"))
    private static void atp$held(InputUtil.Key key, boolean down, CallbackInfo ci) {
        KeyBinding action = atp$sharedBinding(key);
        if (action != null) action.setPressed(down);
    }
}
