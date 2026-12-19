package advanced_teleport.visual;

import advanced_teleport.modid.Advanced_teleport;
import advanced_teleport.network.Protocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The key itself is owned by Minecraft's controls and persisted in options.txt. */
record OverlayOptions(int radius, boolean legend) {
    static final OverlayOptions DEFAULT = new OverlayOptions(64, true);
    private static final Path FILE = Advanced_teleport.DATA_ROOT.resolve("client-overlay.json");

    OverlayOptions {
        if (radius != 32 && radius != 64 && radius != 96 && radius != 128) radius = 64;
    }

    static OverlayOptions load() {
        if (Files.exists(FILE)) {
            try {
                var saved = Protocol.JSON.fromJson(Files.readString(FILE), OverlayOptions.class);
                if (saved != null) return saved;
            } catch (IOException | RuntimeException error) {
                Advanced_teleport.LOGGER.warn("Cannot load ATP overlay preferences", error);
            }
        }
        return DEFAULT;
    }

    void save() {
        try {
            Files.writeString(FILE, Protocol.JSON.toJson(this));
        } catch (IOException error) {
            Advanced_teleport.LOGGER.warn("Cannot save ATP overlay preferences", error);
        }
    }
}
