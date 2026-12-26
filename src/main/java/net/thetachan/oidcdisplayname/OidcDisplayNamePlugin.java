package net.thetachan.oidcdisplayname;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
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

    private record BureauStyle(String group, String prefix, TextColor color) {}
    private record ColorOverride(String group, TextColor color) {}
    private record LookupResult(String oidcName, List<String> groups, boolean groupsLoaded) {}

    private final Map<UUID, LookupResult> preLoginProfiles = new ConcurrentHashMap<>();
    private final NameRewriter rewriter = new NameRewriter();
    private final Map<UUID, UUID> nametagEntities = new ConcurrentHashMap<>();

    private String dbUrl;
    private String dbUser;
    private String dbPassword;
    private String usersTable;
    private String groupsTable;

    private boolean nametagEnabled;
    private float nametagYOffset;
    private float nametagViewRange;
    private int nametagBackgroundArgb;
    private boolean nametagShadowed;
    private byte nametagSneakOpacity;
    private String nametagTeamName;

    private volatile List<BureauStyle> bureaus = List.of();
    private volatile List<ColorOverride> colorOverrides = List.of();
    private volatile List<LuckPermsHook.GroupSyncRule> groupSyncRules = List.of();

    private BukkitTask healthcheckTask;
    private BlueMapHook blueMapHook;
    private PacketEventsHook packetEventsHook;
    private LuckPermsHook luckPermsHook;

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
            blueMapHook = new BlueMapHook(rewriter.rawTextView(), getLogger());
            blueMapHook.register();
        }

        if (getServer().getPluginManager().getPlugin("packetevents") != null) {
            packetEventsHook = new PacketEventsHook(rewriter, getLogger());
            packetEventsHook.register();
        }

        if (getServer().getPluginManager().getPlugin("LuckPerms") != null) {
            luckPermsHook = new LuckPermsHook(getLogger());
            luckPermsHook.ensureGroups(groupSyncRules);
        }
    }

    @Override
    public void onDisable() {
        luckPermsHook = null;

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

        for (UUID playerId : rewriter.rawTextView().keySet()) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) {
                removeFromHideTeam(player);
            }
            removeNametagEntity(playerId);
        }
        for (UUID playerId : nametagEntities.keySet()) {
            removeNametagEntity(playerId);
        }

        preLoginProfiles.clear();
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
        this.usersTable = prefix + "_oidcUsers";
        this.groupsTable = prefix + "_oidcGroups";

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

        List<BureauStyle> loadedBureaus = new ArrayList<>();
        for (Map<?, ?> item : cfg.getMapList("bureaus")) {
            Object g = item.get("group");
            if (g == null || g.toString().isBlank()) {
                continue;
            }
            String group = g.toString().trim();
            Object p = item.get("prefix");
            String tag = p != null ? p.toString() : ("[" + group + "] ");
            Object c = item.get("color");
            TextColor color = c != null ? parseTextColor(c.toString()) : null;
            loadedBureaus.add(new BureauStyle(group, tag, color));
        }
        this.bureaus = List.copyOf(loadedBureaus);

        List<ColorOverride> loadedColorOverrides = new ArrayList<>();
        for (Map<?, ?> item : cfg.getMapList("color-overrides")) {
            Object g = item.get("group");
            Object c = item.get("color");
            if (g == null || g.toString().isBlank() || c == null) {
                continue;
            }
            TextColor color = parseTextColor(c.toString());
            if (color == null) {
                getLogger().warning("Invalid color-overrides color '" + c + "' for group '" + g + "', skipping.");
                continue;
            }
            loadedColorOverrides.add(new ColorOverride(g.toString().trim(), color));
        }
        this.colorOverrides = List.copyOf(loadedColorOverrides);

        List<LuckPermsHook.GroupSyncRule> loadedSyncRules = new ArrayList<>();
        for (Map<?, ?> item : cfg.getMapList("luckperms-group-sync")) {
            Object og = item.get("oidc-group");
            Object lg = item.get("luckperms-group");
            if (og == null || og.toString().isBlank() || lg == null || lg.toString().isBlank()) {
                continue;
            }
            Object dn = item.get("display-name");
            String displayName = dn != null ? dn.toString().trim() : "";
            loadedSyncRules.add(new LuckPermsHook.GroupSyncRule(
                    og.toString().trim(),
                    lg.toString().trim(),
                    displayName
            ));
        }
        this.groupSyncRules = List.copyOf(loadedSyncRules);

        if (this.dbPassword.isBlank()) {
            getLogger().warning("database.password is empty; OIDC display name lookups are disabled until configured.");
        }
    }

    private TextColor parseTextColor(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("#")) {
            return TextColor.fromHexString(trimmed);
        }
        return NamedTextColor.NAMES.value(trimmed.toLowerCase(Locale.ROOT));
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

    private LookupResult fetchOidcProfile(String mcUsername) {
        if (dbPassword.isBlank()) {
            return null;
        }

        Properties props = new Properties();
        props.setProperty("user", dbUser);
        props.setProperty("password", dbPassword);
        props.setProperty("connectTimeout", "5000");
        props.setProperty("socketTimeout", "5000");

        String sqlWithGroups = "SELECT u.oidc_username, g.oidc_groups FROM " + usersTable
                + " u LEFT JOIN " + groupsTable + " g ON u.mcUsername = g.mcUsername WHERE u.mcUsername = ?";
        try (Connection conn = DriverManager.getConnection(dbUrl, props)) {
            try (PreparedStatement ps = conn.prepareStatement(sqlWithGroups)) {
                ps.setString(1, mcUsername);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String value = rs.getString("oidc_username");
                        if (value == null || value.isBlank()) {
                            return null;
                        }
                        return new LookupResult(value, parseGroups(rs.getString("oidc_groups")), true);
                    }
                    return null;
                }
            } catch (SQLException joinErr) {
                String fallbackSql = "SELECT oidc_username FROM " + usersTable + " WHERE mcUsername = ?";
                try (PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
                    ps.setString(1, mcUsername);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String value = rs.getString("oidc_username");
                            return (value == null || value.isBlank()) ? null : new LookupResult(value, List.of(), false);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            getLogger().warning("Failed to query OIDC display name for '" + mcUsername + "': " + e.getMessage());
        }
        return null;
    }

    private static List<String> parseGroups(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> groups = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                groups.add(trimmed);
            }
        }
        return groups;
    }

    static boolean matchesOidcGroup(List<String> playerGroups, String targetGroup) {
        if (playerGroups == null || playerGroups.isEmpty() || targetGroup == null || targetGroup.isBlank()) {
            return false;
        }
        String target = normalizeGroup(targetGroup);
        for (String raw : playerGroups) {
            String norm = normalizeGroup(raw);
            int slash = norm.lastIndexOf('/');
            String leaf = slash >= 0 ? norm.substring(slash + 1) : norm;
            if (norm.equalsIgnoreCase(target) || leaf.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private BureauStyle matchBureau(List<String> playerGroups) {
        if (playerGroups == null || playerGroups.isEmpty() || bureaus.isEmpty()) {
            return null;
        }
        for (BureauStyle bureau : bureaus) {
            if (matchesOidcGroup(playerGroups, bureau.group())) {
                return bureau;
            }
        }
        return null;
    }

    private TextColor matchColorOverride(List<String> playerGroups) {
        if (playerGroups == null || playerGroups.isEmpty() || colorOverrides.isEmpty()) {
            return null;
        }
        for (ColorOverride override : colorOverrides) {
            if (matchesOidcGroup(playerGroups, override.group())) {
                return override.color();
            }
        }
        return null;
    }

    private static String normalizeGroup(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private void cacheProfile(UUID playerId, String mcName, LookupResult profile) {
        BureauStyle bureau = matchBureau(profile.groups());
        TextColor colorOverride = matchColorOverride(profile.groups());
        String rawText = bureau != null ? (bureau.prefix() + profile.oidcName()) : profile.oidcName();
        TextColor effectiveColor = colorOverride != null
                ? colorOverride
                : (bureau != null ? bureau.color() : null);
        Component formatted = effectiveColor != null
                ? Component.text(rawText, effectiveColor)
                : Component.text(rawText);
        rewriter.put(playerId, mcName, profile.oidcName(), rawText, formatted);
    }

    private void syncLuckPermsIfLoaded(UUID playerId, String mcName, LookupResult profile) {
        if (luckPermsHook != null && profile.groupsLoaded() && !groupSyncRules.isEmpty()) {
            luckPermsHook.syncUserGroups(playerId, mcName, profile.groups(), groupSyncRules);
        }
    }

    private void refreshPlayerAsync(Player player, long syncDelayTicks) {
        UUID playerId = player.getUniqueId();
        String mcUsername = player.getName();

        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            LookupResult profile = fetchOidcProfile(mcUsername);
            getServer().getScheduler().runTaskLater(this, () -> {
                Player online = Bukkit.getPlayer(playerId);
                if (online == null || !online.isOnline()) {
                    return;
                }
                if (profile == null) {
                    rewriter.remove(playerId);
                    removeNametagEntity(playerId);
                    removeFromHideTeam(online);
                    return;
                }
                cacheProfile(playerId, online.getName(), profile);
                syncLuckPermsIfLoaded(playerId, online.getName(), profile);
                Component formatted = rewriter.getFormatted(playerId);
                if (formatted != null) {
                    applyToPlayer(online, formatted);
                }
            }, syncDelayTicks);
        });
    }

    private void applyToPlayer(Player player, Component displayComponent) {
        player.displayName(displayComponent);
        player.playerListName(displayComponent);

        if (!nametagEnabled) {
            removeNametagEntity(player.getUniqueId());
            removeFromHideTeam(player);
            return;
        }

        addToHideTeam(player);
        respawnNametag(player, displayComponent);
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

    private void respawnNametag(Player player, Component displayComponent) {
        UUID playerId = player.getUniqueId();
        removeNametagEntity(playerId);

        if (!nametagEnabled || !player.isOnline() || shouldHideNametag(player)) {
            return;
        }

        TextDisplay display = player.getWorld().spawn(player.getLocation(), TextDisplay.class, td -> {
            td.text(displayComponent);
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
        for (UUID playerId : new ArrayList<>(rewriter.rawTextView().keySet())) {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                removeNametagEntity(playerId);
                rewriter.remove(playerId);
                continue;
            }
            Component displayComponent = rewriter.getFormatted(playerId);
            if (displayComponent == null) {
                continue;
            }
            if (!displayComponent.equals(player.displayName())) {
                player.displayName(displayComponent);
            }
            if (!displayComponent.equals(player.playerListName())) {
                player.playerListName(displayComponent);
            }
            if (!nametagEnabled) {
                continue;
            }
            if (shouldHideNametag(player)) {
                removeNametagEntity(playerId);
                continue;
            }
            UUID entityId = nametagEntities.get(playerId);
            Entity entity = entityId != null ? Bukkit.getEntity(entityId) : null;
            if (entity == null || !entity.isValid() || !player.getPassengers().contains(entity)) {
                respawnNametag(player, displayComponent);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        Component displayComponent = rewriter.getFormatted(event.getPlayer().getUniqueId());
        if (displayComponent == null) {
            return;
        }
        ChatRenderer existing = event.renderer();
        event.renderer((source, sourceDisplayName, message, viewer) ->
                existing.render(source, displayComponent, message, viewer));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        UUID playerId = event.getUniqueId();
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            preLoginProfiles.remove(playerId);
            return;
        }
        LookupResult profile = fetchOidcProfile(event.getName());
        if (profile == null) {
            preLoginProfiles.remove(playerId);
            return;
        }
        preLoginProfiles.put(playerId, profile);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        LookupResult profile = preLoginProfiles.remove(playerId);
        if (profile == null) {
            return;
        }
        cacheProfile(playerId, player.getName(), profile);
        syncLuckPermsIfLoaded(playerId, player.getName(), profile);
        Component displayComponent = rewriter.getFormatted(playerId);
        if (displayComponent == null) {
            return;
        }
        if (event.joinMessage() != null) {
            event.joinMessage(Component.translatable("multiplayer.player.joined", displayComponent)
                    .color(NamedTextColor.YELLOW));
        }
        player.displayName(displayComponent);
        player.playerListName(displayComponent);
        getServer().getScheduler().runTaskLater(this, () -> {
            Component current = rewriter.getFormatted(playerId);
            if (player.isOnline() && current != null) {
                applyToPlayer(player, current);
            }
        }, 2L);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        preLoginProfiles.remove(playerId);
        NameRewriter.DisplayEntry removed = rewriter.remove(playerId);
        if (removed != null && event.quitMessage() != null) {
            event.quitMessage(Component.translatable("multiplayer.player.left", removed.formatted())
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
            String rawText = rewriter.getRawText(info.id());
            if (rawText != null && !rawText.equals(info.name())) {
                listed.set(i, new PaperServerListPingEvent.ListedPlayerInfo(rawText, info.id()));
            }
        }
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        Component displayComponent = rewriter.getFormatted(player.getUniqueId());
        if (displayComponent == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, displayComponent);
            }
        }, 1L);
    }

    @EventHandler
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        Component displayComponent = rewriter.getFormatted(player.getUniqueId());
        if (displayComponent != null) {
            respawnNametag(player, displayComponent);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        Component displayComponent = rewriter.getFormatted(player.getUniqueId());
        if (displayComponent == null) {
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
                respawnNametag(player, displayComponent);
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
        Component displayComponent = rewriter.getFormatted(player.getUniqueId());
        if (displayComponent == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, displayComponent);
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
        Component displayComponent = rewriter.getFormatted(player.getUniqueId());
        if (displayComponent == null) {
            return;
        }
        getServer().getScheduler().runTaskLater(this, () -> {
            if (player.isOnline()) {
                respawnNametag(player, displayComponent);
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
            if (luckPermsHook != null) {
                luckPermsHook.ensureGroups(groupSyncRules);
            }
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
            String raw = rewriter.getRawText(p.getUniqueId());
            return (raw != null ? raw : p.getName()).toLowerCase(Locale.ROOT);
        }));

        List<Player> matched = new ArrayList<>();
        for (Player player : players) {
            String mcName = player.getName();
            NameRewriter.DisplayEntry entry = rewriter.getEntry(player.getUniqueId());
            if (query.isEmpty()
                    || mcName.toLowerCase(Locale.ROOT).contains(query)
                    || (entry != null && entry.rawText().toLowerCase(Locale.ROOT).contains(query))
                    || (entry != null && entry.oidcName().toLowerCase(Locale.ROOT).contains(query))) {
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
            NameRewriter.DisplayEntry entry = rewriter.getEntry(player.getUniqueId());
            String tpCmd = "/tp " + mcName;

            Component line = rawSystemText(useRawMarker);
            if (entry != null) {
                line = line
                        .append(entry.formatted())
                        .append(Component.text(" -> ", NamedTextColor.GRAY));
            }
            line = line.append(Component.text(mcName, NamedTextColor.AQUA)
                    .clickEvent(ClickEvent.suggestCommand(tpCmd))
                    .hoverEvent(HoverEvent.showText(Component.text("クリックで " + tpCmd + " を入力"))));
            if (entry == null) {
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
            NameRewriter.DisplayEntry entry = rewriter.getEntry(player.getUniqueId());
            if (entry != null && entry.oidcName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                candidates.add(entry.oidcName());
            }
            if (player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                candidates.add(player.getName());
            }
        }
        return new ArrayList<>(candidates);
    }
}
