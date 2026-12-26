package net.thetachan.oidcdisplayname;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.group.GroupManager;
import net.luckperms.api.model.user.UserManager;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.types.DisplayNameNode;
import net.luckperms.api.node.types.InheritanceNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

final class LuckPermsHook {

    record GroupSyncRule(String oidcGroup, String luckpermsGroup, String displayName) {}

    private final Logger logger;

    LuckPermsHook(Logger logger) {
        this.logger = logger;
    }

    private LuckPerms getApi() {
        try {
            return LuckPermsProvider.get();
        } catch (IllegalStateException e) {
            logger.warning("LuckPerms API is not ready yet: " + e.getMessage());
            return null;
        }
    }

    CompletableFuture<Void> ensureGroups(List<GroupSyncRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        LuckPerms lp = getApi();
        if (lp == null) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (GroupSyncRule rule : rules) {
            futures.add(ensureSingleGroup(lp.getGroupManager(), rule));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    private CompletableFuture<Void> ensureSingleGroup(GroupManager groupManager, GroupSyncRule rule) {
        String groupName = normalizeLpGroup(rule.luckpermsGroup());
        if (groupName.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Group loaded = groupManager.getGroup(groupName);
        if (loaded != null && hasDesiredDisplayName(loaded, rule.displayName())) {
            return CompletableFuture.completedFuture(null);
        }
        return groupManager.createAndLoadGroup(groupName)
                .thenCompose(group -> applyDisplayNameIfNeeded(groupManager, group, rule.displayName()))
                .exceptionally(err -> {
                    logger.warning("Failed to ensure LuckPerms group '" + groupName + "': " + err.getMessage());
                    return null;
                });
    }

    private boolean hasDesiredDisplayName(Group group, String desiredDisplayName) {
        if (desiredDisplayName == null || desiredDisplayName.isBlank()) {
            return true;
        }
        String trimmed = desiredDisplayName.trim();
        boolean matched = false;
        for (Node node : group.data().toCollection()) {
            if (node instanceof DisplayNameNode displayNode && displayNode.getContexts().isEmpty()) {
                if (trimmed.equals(displayNode.getDisplayName())) {
                    matched = true;
                } else {
                    return false;
                }
            }
        }
        return matched;
    }

    private CompletableFuture<Void> applyDisplayNameIfNeeded(
            GroupManager groupManager,
            Group group,
            String desiredDisplayName
    ) {
        if (desiredDisplayName == null || desiredDisplayName.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        String trimmed = desiredDisplayName.trim();
        boolean alreadyMatches = false;
        List<Node> toRemove = new ArrayList<>();
        for (Node node : group.data().toCollection()) {
            if (node instanceof DisplayNameNode displayNode && displayNode.getContexts().isEmpty()) {
                if (trimmed.equals(displayNode.getDisplayName())) {
                    alreadyMatches = true;
                } else {
                    toRemove.add(node);
                }
            }
        }
        if (alreadyMatches && toRemove.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        for (Node old : toRemove) {
            group.data().remove(old);
        }
        if (!alreadyMatches) {
            group.data().add(DisplayNameNode.builder(trimmed).build());
        }
        logger.info("Set LuckPerms display name for group '" + group.getName() + "' to '" + trimmed + "'.");
        return groupManager.saveGroup(group);
    }

    void syncUserGroups(UUID playerId, String mcName, List<String> oidcGroups, List<GroupSyncRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        LuckPerms lp = getApi();
        if (lp == null) {
            return;
        }
        UserManager userManager = lp.getUserManager();
        ensureGroups(rules).thenCompose(ignored -> userManager.loadUser(playerId))
                .thenCompose(user -> {
                    boolean changed = false;
                    for (GroupSyncRule rule : rules) {
                        String lpGroup = normalizeLpGroup(rule.luckpermsGroup());
                        if (lpGroup.isEmpty()) {
                            continue;
                        }
                        boolean shouldHave = OidcDisplayNamePlugin.matchesOidcGroup(oidcGroups, rule.oidcGroup());
                        List<InheritanceNode> existing = new ArrayList<>();
                        for (Node node : user.data().toCollection()) {
                            if (node instanceof InheritanceNode inh
                                    && inh.getContexts().isEmpty()
                                    && inh.getGroupName().equalsIgnoreCase(lpGroup)) {
                                existing.add(inh);
                            }
                        }
                        if (shouldHave && existing.isEmpty()) {
                            user.data().add(InheritanceNode.builder(lpGroup).build());
                            changed = true;
                            logger.info("Synced LuckPerms group '" + lpGroup + "' for '" + mcName + "': added");
                        } else if (!shouldHave && !existing.isEmpty()) {
                            for (InheritanceNode inh : existing) {
                                user.data().remove(inh);
                            }
                            changed = true;
                            logger.info("Synced LuckPerms group '" + lpGroup + "' for '" + mcName + "': removed");
                        }
                    }
                    return changed ? userManager.saveUser(user) : CompletableFuture.completedFuture(null);
                })
                .exceptionally(err -> {
                    logger.warning("Failed to sync LuckPerms groups for '" + mcName + "': " + err.getMessage());
                    return null;
                });
    }

    private static String normalizeLpGroup(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
