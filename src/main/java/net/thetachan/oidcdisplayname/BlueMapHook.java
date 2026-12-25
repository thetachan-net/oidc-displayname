package net.thetachan.oidcdisplayname;

import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.plugin.PlayerDisplayNameProvider;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

final class BlueMapHook {

    private final Map<UUID, String> cachedNames;
    private final Logger logger;

    private Consumer<BlueMapAPI> enableListener;
    private PlayerDisplayNameProvider previousProvider;
    private PlayerDisplayNameProvider activeProvider;

    BlueMapHook(Map<UUID, String> cachedNames, Logger logger) {
        this.cachedNames = cachedNames;
        this.logger = logger;
    }

    void register() {
        enableListener = api -> {
            PlayerDisplayNameProvider current = api.getPlugin().getPlayerDisplayNameProvider();
            if (current == activeProvider) {
                return;
            }
            previousProvider = current;
            activeProvider = uuid -> {
                String oidcName = cachedNames.get(uuid);
                return oidcName != null ? oidcName : current.get(uuid);
            };
            api.getPlugin().setPlayerDisplayNameProvider(activeProvider);
            logger.info("Hooked BlueMap PlayerDisplayNameProvider.");
        };
        BlueMapAPI.onEnable(enableListener);
    }

    void unregister() {
        if (enableListener != null) {
            BlueMapAPI.unregisterListener(enableListener);
            enableListener = null;
        }
        BlueMapAPI.getInstance().ifPresent(api -> {
            if (activeProvider != null && api.getPlugin().getPlayerDisplayNameProvider() == activeProvider) {
                if (previousProvider != null) {
                    api.getPlugin().setPlayerDisplayNameProvider(previousProvider);
                }
            }
        });
        activeProvider = null;
        previousProvider = null;
    }
}
