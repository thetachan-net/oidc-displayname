package net.thetachan.oidcdisplayname;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.Style;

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
 * Thread-safe display name cache (with optional bureau prefix & color)
 * and Adventure Component rewriter.
 * Safe to invoke from both the server main thread and Netty IO threads.
 */
final class NameRewriter {

    static final String RAW_MARKER = "\u200B\u2063\u200B";

    record DisplayEntry(String mcName, String oidcName, String rawText, Component formatted) {}

    private final Map<UUID, DisplayEntry> entriesByUuid = new ConcurrentHashMap<>();
    private final Map<UUID, String> rawTextByUuid = new ConcurrentHashMap<>();
    private volatile TokenSnapshot snapshot = TokenSnapshot.EMPTY;

    private record TokenSnapshot(Pattern pattern, Map<String, DisplayEntry> replacements) {
        static final TokenSnapshot EMPTY = new TokenSnapshot(null, Map.of());
    }

    Map<UUID, String> rawTextView() {
        return rawTextByUuid;
    }

    DisplayEntry getEntry(UUID uuid) {
        return entriesByUuid.get(uuid);
    }

    String getRawText(UUID uuid) {
        return rawTextByUuid.get(uuid);
    }

    Component getFormatted(UUID uuid) {
        DisplayEntry entry = entriesByUuid.get(uuid);
        return entry != null ? entry.formatted() : null;
    }

    synchronized void put(UUID uuid, String mcName, String oidcName, String rawText, Component formatted) {
        DisplayEntry entry = new DisplayEntry(mcName, oidcName, rawText, formatted);
        entriesByUuid.put(uuid, entry);
        rawTextByUuid.put(uuid, rawText);
        rebuildSnapshot();
    }

    synchronized DisplayEntry remove(UUID uuid) {
        rawTextByUuid.remove(uuid);
        DisplayEntry removed = entriesByUuid.remove(uuid);
        if (removed != null) {
            rebuildSnapshot();
        }
        return removed;
    }

    synchronized void clear() {
        entriesByUuid.clear();
        rawTextByUuid.clear();
        snapshot = TokenSnapshot.EMPTY;
    }

    private void rebuildSnapshot() {
        Map<String, DisplayEntry> map = new HashMap<>();
        List<String> keys = new ArrayList<>();
        for (DisplayEntry entry : entriesByUuid.values()) {
            String mcName = entry.mcName();
            if (mcName == null || mcName.length() < 3) {
                continue;
            }
            if (entry.rawText().equals(mcName) && entry.formatted().color() == null) {
                continue;
            }
            if (!map.containsKey(mcName)) {
                map.put(mcName, entry);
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

    Component stripRawMarker(Component component) {
        if (component instanceof TextComponent tc && tc.content().startsWith(RAW_MARKER)) {
            return tc.content(tc.content().substring(RAW_MARKER.length()));
        }
        return null;
    }

    private Component mergeFormatted(DisplayEntry entry, Style outerStyle) {
        return entry.formatted().style(entry.formatted().style().merge(
                outerStyle,
                Style.Merge.Strategy.IF_ABSENT_ON_TARGET
        ));
    }

    private List<Component> splitTextTokens(String text, Style outerStyle) {
        TokenSnapshot snap = this.snapshot;
        if (text == null || text.isEmpty() || snap.pattern == null) {
            return null;
        }
        Matcher matcher = snap.pattern.matcher(text);
        if (!matcher.find()) {
            return null;
        }
        List<Component> parts = new ArrayList<>();
        int lastEnd = 0;
        do {
            if (matcher.start() > lastEnd) {
                parts.add(Component.text(text.substring(lastEnd, matcher.start()), outerStyle));
            }
            DisplayEntry entry = snap.replacements.get(matcher.group(1));
            if (entry != null) {
                parts.add(mergeFormatted(entry, outerStyle));
            } else {
                parts.add(Component.text(matcher.group(1), outerStyle));
            }
            lastEnd = matcher.end();
        } while (matcher.find());
        if (lastEnd < text.length()) {
            parts.add(Component.text(text.substring(lastEnd), outerStyle));
        }
        return parts;
    }

    Component rewrite(Component component, UUID entityIdContext, boolean replaceTokens) {
        if (component == null || entriesByUuid.isEmpty()) {
            return component;
        }

        UUID nextContext = entityIdContext;
        HoverEvent<?> hover = component.hoverEvent();
        if (hover != null && hover.action() == HoverEvent.Action.SHOW_ENTITY) {
            HoverEvent.ShowEntity show = (HoverEvent.ShowEntity) hover.value();
            DisplayEntry entry = entriesByUuid.get(show.id());
            if (entry != null) {
                nextContext = show.id();
                if (!entry.formatted().equals(show.name())) {
                    component = component.hoverEvent(HoverEvent.showEntity(show.name(entry.formatted())));
                }
            }
        }

        List<Component> origChildren = component.children();
        List<Component> rewrittenChildren = origChildren;
        boolean childrenChanged = false;
        if (!origChildren.isEmpty()) {
            List<Component> newChildren = new ArrayList<>(origChildren.size());
            for (Component child : origChildren) {
                Component rewritten = rewrite(child, nextContext, replaceTokens);
                if (rewritten != child) {
                    childrenChanged = true;
                }
                newChildren.add(rewritten);
            }
            if (childrenChanged) {
                rewrittenChildren = newChildren;
            }
        }

        if (component instanceof TextComponent tc) {
            String content = tc.content();
            Style style = tc.style();
            if (nextContext != null) {
                DisplayEntry entry = entriesByUuid.get(nextContext);
                if (entry != null && entry.mcName() != null && content.equals(entry.mcName())) {
                    if (entry.rawText().equals(content) && entry.formatted().color() == null) {
                        return childrenChanged ? tc.children(rewrittenChildren) : component;
                    }
                    Component replacement = mergeFormatted(entry, style);
                    if (!rewrittenChildren.isEmpty()) {
                        replacement = replacement.children(rewrittenChildren);
                    }
                    return replacement;
                }
            }
            if (replaceTokens) {
                List<Component> parts = splitTextTokens(content, style);
                if (parts != null) {
                    if (!rewrittenChildren.isEmpty()) {
                        parts.addAll(rewrittenChildren);
                    }
                    return Component.empty().style(style).children(parts);
                }
            }
            return childrenChanged ? tc.children(rewrittenChildren) : component;
        }

        if (component instanceof TranslatableComponent tc) {
            List<TranslationArgument> args = tc.arguments();
            boolean argsChanged = false;
            List<TranslationArgument> newArgs = args;
            if (!args.isEmpty()) {
                newArgs = new ArrayList<>(args.size());
                for (TranslationArgument arg : args) {
                    Object value = arg.value();
                    if (value instanceof Component c) {
                        Component rewritten = rewrite(c, nextContext, replaceTokens);
                        if (rewritten != c) {
                            argsChanged = true;
                        }
                        newArgs.add(TranslationArgument.component(rewritten));
                    } else if (replaceTokens && value instanceof String s) {
                        List<Component> parts = splitTextTokens(s, Style.empty());
                        if (parts != null) {
                            argsChanged = true;
                            Component argComp = parts.size() == 1 ? parts.get(0) : Component.empty().children(parts);
                            newArgs.add(TranslationArgument.component(argComp));
                        } else {
                            newArgs.add(arg);
                        }
                    } else {
                        newArgs.add(arg);
                    }
                }
            }
            if (argsChanged) {
                component = tc.arguments(newArgs);
            }
        }

        return childrenChanged ? component.children(rewrittenChildren) : component;
    }
}
