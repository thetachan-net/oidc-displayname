package net.thetachan.oidcdisplayname;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class OidcDisplayNamePlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z0-9_]+");
    private static final long HEALTHCHECK_INTERVAL_TICKS = 100L;

    private final Map<UUID, String> preLoginNames = new ConcurrentHashMap<>();
    private final NameRewriter rewriter = new NameRewriter();
    private final Map<UUID, UUID> nametagEntities = new ConcurrentHashMap<>();

    private String dbUrl;
    private String dbUser;
    private String dbPassword;
    private String tableName;

    private boolean nametagEnabled;
    private float nametagYOffset;
    private float nametagViewRange;
    private int nametagBackgroundArgb;
    private boolean nametagShadowed;
    private byte nametagSneakOpacity;
    private String nametagTeamName;

    private BukkitTask healthcheckTask;
    private BlueMapHook blueMapHook;
    private PacketEventsHook packetEventsHook;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadPluginConfig();

        try {
            Class.forName("org.mariadb.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            getLogger().severe("MariaDB JDBC driver not found: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand reloadCmd = getCommand("oidcdisplayname");
        if (reloadCmd != null) {
            reloadCmd.setExecutor(this);
        }
        PluginCommand mcidCmd = getCommand("mcid");
        if (mcidCmd != null) {
            mcidCmd.setExecutor(this);
            mcidCmd.setTabCompleter(this);
        }

        healthcheckTask = getServer().getScheduler().runTaskTimer(
                this,
                this::verifyNametags,
                HEALTHCHECK_INTERVAL_TICKS,
                HEALTHCHECK_INTERVAL_TICKS
        );

        for (Player player : Bukkit.getOnlinePlayers()) {
            refreshPlayerAsync(player, 1L);
        }

        if (getServer().getPluginManager().getPlugin("BlueMap") != null) {
            blueMapHook = new BlueMapHook(rewriter.oidcNamesView(), getLogger());
            blueMapHook.register();
        }

        if (getServer().getPluginManager().getPlugin("packetevents") != null) {
            packetEventsHook = new PacketEventsHook(rewriter, getLogger());
            packetEventsHook.register();
        }
    }

    @Override
    public void onDisable() {
        if (packetEventsHook != null) {
            packetEventsHook.unregister();
            packetEventsHook = null;
        }

        if (blueMapHook != null) {
            blueMapHook.unregister();
            blueMapHook = null;
        }

        if (healthcheckTask != null) {
            healthcheckTask.cancel();
            healthcheckTask = null;
        }

        for (UUID playerId : rewriter.oidcNamesView().keySet()) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) {
                removeFromHideTeam(player);
            }
            removeNametagEntity(playerId);
        }
        for (UUID playerId : nametagEntities.keySet()) {
            removeNametagEntity(playerId);
        }

        preLoginNames.clear();
        rewriter.clear();
        nametagEntities.clear();
    }

    private void loadPluginConfig() {
        reloadConfig();
        FileConfiguration cfg = getConfig();

        String host = cfg.getString("database.host", "127.0.0.1");
        int port = cfg.getInt("database.port", 3306);
        String db = cfg.getString("database.db", "minecraft");
        this.dbUser = cfg.getString("database.user", "oidcauth-agent");
        this.dbPassword = cfg.getString("database.password", "");
        String prefix = cfg.getString("database.prefix", "oidcauth");

        if (!SAFE_IDENTIFIER.matcher(prefix).matches()) {
            getLogger().warning("Invalid database.prefix '" + prefix + "', falling back to 'oidcauth'.");
            prefix = "oidcauth";
        }
        this.dbUrl = "jdbc:mariadb://" + host + ":" + port + "/" + db;
        this.tableName = prefix + "_oidcUsers";

        this.nametagEnabled = cfg.getBoolean("nametag.enabled", true);
        this.nametagYOffset = (float) cfg.getDouble("nametag.y-offset", 0.25);
        this.nametagViewRange = (float) cfg.getDouble("nametag.view-range", 1.0);
        this.nametagBackgroundArgb = parseArgb(cfg.getString("nametag.background-argb", "0x40000000"));
        this.nametagShadowed = cfg.getBoolean("nametag.shadowed", false);
        int sneakOpacityInt = Math.max(26, Math.min(255, cfg.getInt("nametag.sneak-opacity", 90)));
        this.nametagSneakOpacity = (byte) sneakOpacityInt;
        this.nametagTeamName = cfg.getString("nametag.team-name", "oidc_hide_tag");
        if (this.nametagTeamName.isBlank()) {
            this.nametagTeamName = "oidc_hide_tag";
        }

        if (this.dbPassword.isBlank()) {
            getLogger().warning("database.password is empty; OIDC display name lookups are disabled until configured.");
        }
    }

    private int parseArgb(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0x40000000;
        }
        try {
            long parsed = Long.decode(raw.trim());
            return (int) parsed;
        } catch (NumberFormatException e) {
            getLogger().warning("Invalid nametag.background-argb '" + raw + "', using 0x40000000.");
            return 0x40000000;
        }
    }

    private String fetchOidcUsername(String mcUsername) {
        if (dbPassword.isBlank()) {
            return null;
        }

        Properties props = new Properties();
        props.setProperty("user", dbUser);
        props.setProperty("password", dbPassword);
        props.setProperty("connectTimeout", "5000");
        props.setProperty("socketTimeout", "5000");

        String sql = "SELECT oidc_username FROM " + tableName + " WHERE mcUsername = ?";
        try (Connection conn = DriverManager.getConnection(dbUrl, props);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, mcUsername);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String value = rs.getString("oidc_username");
                    return (value == null || value.isBlank()) ? null : value;
                }
            }
        } catch (SQLException e) {
            getLogger().warning("Failed to query OIDC display name for '" + mcUsername + "': " + e.getMessage());
        }
        return null;
    }

    private void refreshPlayerAsync(Player player, long syncDelayTicks) {
        UUID playerId = player.getUniqueId();
        String mcUsername = player.getName();

        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            String oidcName = fetchOidcUsername(mcUsername);
            getServer().getScheduler().runTaskLater(this, () -> {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) {
                    return;
                }
                if (oidcName == null) {
                    rewriter.remove(playerId);
                    removeNametagEntity(playerId);
                    removeFromHideTeam(online);
                    return;
                }
                rewriter.put(playerId, online.getName(), oidcName);
                applyToPlayer(online, oidcName);
            }, syncDelayTicks);
        });
    }

    private void applyToPlayer(Player player, String oidcName) {
        Component nameComponent = Component.text(oidcName);
        player.displayName(nameComponent);
        player.playerListName(nameComponent);

        if (!nametagEnabled) {
            removeNametagEntity(player.getUniqueId());
            removeFromHideTeam(player);
            return;
        }

        addToHideTeam(player);
        respawnNametag(player, oidcName);
    }

    private void addToHideTeam(Player player) {
        Scoreboard scoreboard = Bukkit.getScoreboardManager().getMainScoreboard();
        Team team = scoreboard.getTeam(nametagTeamName);
        if (team == null) {
            team = scoreboard.registerNewTeam(nametagTeamName);
        }
        team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
        if (!team.hasEntry(player.getName())) {
            team.addEntry(player.getName());
        }
    }

    private void removeFromHideTeam(Player player) {
        Team team = Bukkit.getScoreboardManager().getMainScoreboard().getTeam(nametagTeamName);
        if (team != null && team.hasEntry(player.getName())) {
            team.removeEntry(player.getName());
        }
    }

    private boolean shouldHideNametag(Player player) {
        return player.isDead()
                || player.getGameMode() == GameMode.SPECTATOR
                || player.hasPotionEffect(PotionEffectType.INVISIBILITY);
    }

    private void respawnNametag(Player player, String oidcName) {
        UUID playerId = player.getUniqueId();
        removeNametagEntity(playerId);

        if (!nametagEnabled || !player.isOnline() || shouldHideNametag(player)) {
            return;
        }

        TextDisplay display = player.getWorld().spawn(player.getLocation(), TextDisplay.class, td -> {
            td.text(Component.text(oidcName));
            td.setBillboard(Display.Billboard.CENTER);
            td.setAlignment(TextDisplay.TextAlignment.CENTER);
            td.setSeeThrough(false);
            td.setShadowed(nametagShadowed);
            td.setBackgroundColor(Color.fromARGB(nametagBackgroundArgb));
            td.setViewRange(nametagViewRange);
            td.setLineWidth(400);
            td.setPersistent(false);
            td.setInvulnerable(true);
            td.setGravity(false);
            td.setTextOpacity(player.isSneaking() ? nametagSneakOpacity : (byte) -1);
            td.setTransformation(new Transformation(
                    new Vector3f(0f, nametagYOffset, 0f),
                    new Quaternionf(),
                    new Vector3f(1f, 1f, 1f),
                    new Quaternionf()
            ));
        });

        player.hideEntity(this, display);
        player.addPassenger(display);
        nametagEntities.put(playerId, display.getUniqueId());
    }

    private void removeNametagEntity(UUID playerId) {
        UUID entityId = nametagEntities.remove(playerId);
        if (entityId == null) {
            return;
        }
        Entity entity = Bukkit.getEntity(entityId);
        if (entity != null && entity.isValid()) {
            entity.remove();
        }
    }

    private void verifyNametags() {
        for (Map.Entry<UUID, String> entry : rewriter.oidcNamesView().entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) {
                removeNametagEntity(entry.getKey());
                rewriter.remove(entry.getKey());
                continue;
            }
            Component nameComponent = Component.text(entry.getValue());
            if (!nameComponent.equals(player.displayName())) {
                player.displayName(nameComponent);
            }
            if (!nameComponent.equals(player.playerListName())) {
                player.playerListName(nameComponent);
            }
            if (!nametagEnabled) {
                continue;
            }
            if (shouldHideNametag(player)) {
                removeNametagEntity(entry.getKey());
                continue;
            }
            UUID entityId = nametagEntities.get(entry.getKey());
            Entity entity = entityId != null ? Bukkit.getEntity(entityId) : null;
            if (entity == null || !entity.isValid() || !player.getPassengers().contains(entity)) {
                respawnNametag(player, entry.getValue());
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        String oidcName = rewriter.getOidcName(event.getPlayer().getUniqueId());
        if (oidcName == null) {
            return;
        }
        Component nameComponent = Component.text(oidcName);
        ChatRenderer existing = event.renderer();
        event.renderer((source, sourceDisplayName, message, viewer) ->
                existing.render(source, nameComponent, message, viewer));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        UUID playerId = event.getUniqueId();
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            preLoginNames.remove(playerId);
            return;
        }
        String oidcName = fetchOidcUsername(event.getName());
        if (oidcName == null) {
            preLoginNames.remove(playerId);
            return;
        }
        preLoginNames.put(playerId, oidcName);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        String oidcName = preLoginNames.remove(playerId);
        if (oidcName == null) {
            return;
        }
        rewriter.put(playerId, player.getName(), oidcName);
        Component nameComponent = Component.text(oidcName);
        if (event.joinMessage() != null) {
            event.joinMessage(Component.translatable("multiplayer.player.joined", nameComponent)
                    .color(NamedTextColor.YELLOW));
        }
        player.displayName(nameComponent);
        player.playerListName(nameComponent);
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && oidcName.equals(rewriter.getOidcName(playerId))) {
                applyToPlayer(player, oidcName);
            }
        }, 2L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        preLoginNames.remove(playerId);
        String oidcName = rewriter.remove(playerId);
        if (oidcName != null && event.quitMessage() != null) {
            event.quitMessage(Component.translatable("multiplayer.player.left", Component.text(oidcName))
                    .color(NamedTextColor.YELLOW));
        }
        removeNametagEntity(playerId);
        removeFromHideTeam(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        removeNametagEntity(event.getEntity().getUniqueId());
        Component deathMessage = event.deathMessage();
        if (deathMessage != null) {
            event.deathMessage(rewriter.rewrite(deathMessage, event.getEntity().getUniqueId(), true));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAdvancementDone(PlayerAdvancementDoneEvent event) {
        Component message = event.message();
        if (message != null) {
            event.message(rewriter.rewrite(message, event.getPlayer().getUniqueId(), true));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onServerListPing(PaperServerListPingEvent event) {
        List<PaperServerListPingEvent.ListedPlayerInfo> listed = event.getListedPlayers();
        for (int i = 0; i < listed.size(); i++) {
            PaperServerListPingEvent.ListedPlayerInfo info = listed.get(i);
            String oidcName = rewriter.getOidcName(info.id());
            if (oidcName != null && !oidcName.equals(info.name())) {
                listed.set(i, new PaperServerListPingEvent.ListedPlayerInfo(oidcName, info.id()));
            }
        }
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        String oidcName = rewriter.getOidcName(player.getUniqueId());
        if (oidcName == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, oidcName);
            }
        }, 1L);
    }

    @EventHandler
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String oidcName = rewriter.getOidcName(player.getUniqueId());
        if (oidcName != null) {
            respawnNametag(player, oidcName);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        String oidcName = rewriter.getOidcName(player.getUniqueId());
        if (oidcName == null) {
            return;
        }
        if (event.getTo() != null && event.getFrom().getWorld() != event.getTo().getWorld()) {
            removeNametagEntity(player.getUniqueId());
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline()) {
                return;
            }
            UUID entityId = nametagEntities.get(player.getUniqueId());
            Entity entity = entityId != null ? Bukkit.getEntity(entityId) : null;
            if (entity == null || !entity.isValid() || !player.getPassengers().contains(entity)) {
                respawnNametag(player, oidcName);
            }
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onToggleSneak(PlayerToggleSneakEvent event) {
        UUID entityId = nametagEntities.get(event.getPlayer().getUniqueId());
        if (entityId == null) {
            return;
        }
        Entity entity = Bukkit.getEntity(entityId);
        if (entity instanceof TextDisplay td && td.isValid()) {
            td.setTextOpacity(event.isSneaking() ? nametagSneakOpacity : (byte) -1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        String oidcName = rewriter.getOidcName(player.getUniqueId());
        if (oidcName == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, oidcName);
            }
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPotionEffect(EntityPotionEffectEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        if (event.getModifiedType() != PotionEffectType.INVISIBILITY) {
            return;
        }
        String oidcName = rewriter.getOidcName(player.getUniqueId());
        if (oidcName == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, oidcName);
            }
        }, 1L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("mcid")) {
            return handleMcidCommand(sender, args);
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            loadPluginConfig();
            for (UUID playerId : nametagEntities.keySet()) {
                removeNametagEntity(playerId);
            }
            for (Player player : Bukkit.getOnlinePlayers()) {
                refreshPlayerAsync(player, 1L);
            }
            sender.sendMessage(Component.text("OidcDisplayName reloaded."));
            return true;
        }
        sender.sendMessage(Component.text("Usage: /" + label + " reload"));
        return true;
    }

    private boolean handleMcidCommand(CommandSender sender, String[] args) {
        String query = args.length > 0 ? String.join(" ", args).trim().toLowerCase(Locale.ROOT) : "";
        boolean useRawMarker = sender instanceof Player && packetEventsHook != null;

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        players.sort(Comparator.comparing(p -> {
            String oidc = rewriter.getOidcName(p.getUniqueId());
            return (oidc != null ? oidc : p.getName()).toLowerCase(Locale.ROOT);
        }));

        List<Player> matched = new ArrayList<>();
        for (Player player : players) {
            String mcName = player.getName();
            String oidcName = rewriter.getOidcName(player.getUniqueId());
            if (query.isEmpty()
                    || mcName.toLowerCase(Locale.ROOT).contains(query)
                    || (oidcName != null && oidcName.toLowerCase(Locale.ROOT).contains(query))) {
                matched.add(player);
            }
        }

        if (matched.isEmpty()) {
            String msg = query.isEmpty()
                    ? "オンラインのプレイヤーはいません。"
                    : "一致するオンラインプレイヤーが見つかりませんでした: " + String.join(" ", args);
            sender.sendMessage(Component.text(msg, NamedTextColor.YELLOW));
            return true;
        }

        sender.sendMessage(rawSystemText(useRawMarker)
                .append(Component.text("=== オンラインプレイヤー (" + matched.size() + ") ===", NamedTextColor.GOLD)));
        for (Player player : matched) {
            String mcName = player.getName();
            String oidcName = rewriter.getOidcName(player.getUniqueId());
            String tpCmd = "/tp " + mcName;

            Component line = rawSystemText(useRawMarker);
            if (oidcName != null) {
                line = line
                        .append(Component.text(oidcName, NamedTextColor.WHITE))
                        .append(Component.text(" -> ", NamedTextColor.GRAY));
            }
            line = line.append(Component.text(mcName, NamedTextColor.AQUA)
                    .clickEvent(ClickEvent.suggestCommand(tpCmd))
                    .hoverEvent(HoverEvent.showText(Component.text("クリックで " + tpCmd + " を入力"))));
            if (oidcName == null) {
                line = line.append(Component.text(" (未紐付け)", NamedTextColor.DARK_GRAY));
            }
            sender.sendMessage(line);
        }
        return true;
    }

    private Component rawSystemText(boolean useRawMarker) {
        return Component.text(useRawMarker ? NameRewriter.RAW_MARKER : "");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!command.getName().equalsIgnoreCase("mcid") || !sender.hasPermission("oidcdisplayname.admin")) {
            return List.of();
        }
        String prefix = String.join(" ", args).toLowerCase(Locale.ROOT);
        Set<String> candidates = new LinkedHashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            String oidcName = rewriter.getOidcName(player.getUniqueId());
            if (oidcName != null && oidcName.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                candidates.add(oidcName);
            }
            if (player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                candidates.add(player.getName());
            }
        }
        return new ArrayList<>(candidates);
    }
}
