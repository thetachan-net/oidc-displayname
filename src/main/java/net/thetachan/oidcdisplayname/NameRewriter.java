package net.thetachan.oidcdisplayname;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.event.HoverEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe display name cache and Adventure Component rewriter.
 * Safe to invoke from both the server main thread and Netty IO threads.
 */
final class NameRewriter {

    static final String RAW_MARKER = "\u200B\u2063\u200B";

    private final Map<UUID, String> oidcByUuid = new ConcurrentHashMap<>();
    private final Map<UUID, String> mcByUuid = new ConcurrentHashMap<>();
    private volatile TokenSnapshot snapshot = TokenSnapshot.EMPTY;

    private record TokenSnapshot(Pattern pattern, Map<String, String> replacements) {
        static final TokenSnapshot EMPTY = new TokenSnapshot(null, Map.of());
    }

    Map<UUID, String> oidcNamesView() {
        return oidcByUuid;
    }

    String getOidcName(UUID uuid) {
        return oidcByUuid.get(uuid);
    }

    synchronized void put(UUID uuid, String mcName, String oidcName) {
        oidcByUuid.put(uuid, oidcName);
        if (mcName != null && !mcName.isBlank()) {
            mcByUuid.put(uuid, mcName);
        }
        rebuildSnapshot();
    }

    synchronized String remove(UUID uuid) {
        mcByUuid.remove(uuid);
        String removed = oidcByUuid.remove(uuid);
        if (removed != null) {
            rebuildSnapshot();
        }
        return removed;
    }

    synchronized void clear() {
        oidcByUuid.clear();
        mcByUuid.clear();
        snapshot = TokenSnapshot.EMPTY;
    }

    private void rebuildSnapshot() {
        Map<String, String> map = new HashMap<>();
        List<String> keys = new ArrayList<>();
        for (Map.Entry<UUID, String> entry : oidcByUuid.entrySet()) {
            String mcName = mcByUuid.get(entry.getKey());
            String oidcName = entry.getValue();
            if (mcName == null || mcName.length() < 3 || oidcName == null || oidcName.equals(mcName)) {
                continue;
            }
            if (!map.containsKey(mcName)) {
                map.put(mcName, oidcName);
                keys.add(mcName);
            }
        }
        if (keys.isEmpty()) {
            snapshot = TokenSnapshot.EMPTY;
            return;
        }
        keys.sort(Comparator.comparingInt(String::length).reversed());
        StringBuilder regex = new StringBuilder("(?<![A-Za-z0-9_])(");
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                regex.append('|');
            }
            regex.append(Pattern.quote(keys.get(i)));
        }
        regex.append(")(?![A-Za-z0-9_])");
        snapshot = new TokenSnapshot(Pattern.compile(regex.toString()), Map.copyOf(map));
    }

    String replaceTokens(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        TokenSnapshot snap = this.snapshot;
        if (snap.pattern == null) {
            return text;
        }
        Matcher matcher = snap.pattern.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        do {
            String replacement = snap.replacements.get(matcher.group(1));
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement != null ? replacement : matcher.group(1)));
        } while (matcher.find());
        matcher.appendTail(sb);
        return sb.toString();
    }

    Component stripRawMarker(Component component) {
        if (component instanceof TextComponent tc && tc.content().startsWith(RAW_MARKER)) {
            return tc.content(tc.content().substring(RAW_MARKER.length()));
        }
        return null;
    }

    Component rewrite(Component component, UUID entityIdContext, boolean replaceTokens) {
        if (component == null || oidcByUuid.isEmpty()) {
            return component;
        }

        UUID nextContext = entityIdContext;
        HoverEvent<?> hover = component.hoverEvent();
        if (hover != null && hover.action() == HoverEvent.Action.SHOW_ENTITY) {
            HoverEvent.ShowEntity show = (HoverEvent.ShowEntity) hover.value();
            String oidcName = oidcByUuid.get(show.id());
            if (oidcName != null) {
                nextContext = show.id();
                Component targetName = Component.text(oidcName);
                if (!targetName.equals(show.name())) {
                    component = component.hoverEvent(HoverEvent.showEntity(show.name(targetName)));
                }
            }
        }

        if (component instanceof TextComponent tc) {
            String content = tc.content();
            String updated = content;
            if (nextContext != null) {
                String oidcName = oidcByUuid.get(nextContext);
                String mcName = mcByUuid.get(nextContext);
                if (oidcName != null && mcName != null && content.equals(mcName)) {
                    updated = oidcName;
                }
            }
            if (updated == content && replaceTokens) {
                updated = replaceTokens(content);
            }
            if (!updated.equals(content)) {
                component = tc.content(updated);
            }
        } else if (component instanceof TranslatableComponent tc) {
            List<TranslationArgument> args = tc.arguments();
            if (!args.isEmpty()) {
                List<TranslationArgument> newArgs = new ArrayList<>(args.size());
                boolean changed = false;
                for (TranslationArgument arg : args) {
                    Object value = arg.value();
                    if (value instanceof Component c) {
                        Component rewritten = rewrite(c, nextContext, replaceTokens);
                        if (rewritten != c) {
                            changed = true;
                        }
                        newArgs.add(TranslationArgument.component(rewritten));
                    } else if (replaceTokens && value instanceof String s) {
                        String updated = replaceTokens(s);
                        if (!updated.equals(s)) {
                            changed = true;
                            newArgs.add(TranslationArgument.component(Component.text(updated)));
                        } else {
                            newArgs.add(arg);
                        }
                    } else {
                        newArgs.add(arg);
                    }
                }
                if (changed) {
                    component = tc.arguments(newArgs);
                }
            }
        }

        List<Component> children = component.children();
        if (!children.isEmpty()) {
            List<Component> newChildren = new ArrayList<>(children.size());
            boolean changed = false;
            for (Component child : children) {
                Component rewritten = rewrite(child, nextContext, replaceTokens);
                if (rewritten != child) {
                    changed = true;
                }
                newChildren.add(rewritten);
            }
            if (changed) {
                component = component.children(newChildren);
            }
        }

        return component;
    }
}
