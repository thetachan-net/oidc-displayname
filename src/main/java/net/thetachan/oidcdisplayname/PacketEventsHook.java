package net.thetachan.oidcdisplayname;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.chat.ChatType;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerActionBar;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBossBar;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDisguisedChat;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleSubtitle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleText;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSystemChatMessage;
import net.kyori.adventure.text.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Rewrites player names in outgoing system/disguised chat, action bar, title,
 * subtitle, and boss bar packets using PacketEvents.
 */
final class PacketEventsHook {

    private final NameRewriter rewriter;
    private final Logger logger;
    private final AtomicBoolean warnedOnce = new AtomicBoolean(false);
    private PacketListenerCommon listenerHandle;

    PacketEventsHook(NameRewriter rewriter, Logger logger) {
        this.rewriter = rewriter;
        this.logger = logger;
    }

    void register() {
        if (listenerHandle != null) {
            return;
        }
        PacketListenerAbstract listener = new PacketListenerAbstract(PacketListenerPriority.HIGH) {
            @Override
            public void onPacketSend(PacketSendEvent event) {
                try {
                    handleSend(event);
                } catch (Throwable t) {
                    if (warnedOnce.compareAndSet(false, true)) {
                        logger.warning("PacketEvents rewrite error (further errors suppressed): " + t.getMessage());
                    }
                }
            }
        };
        listenerHandle = PacketEvents.getAPI().getEventManager().registerListener(listener);
        logger.info("Hooked PacketEvents outgoing text packets.");
    }

    void unregister() {
        if (listenerHandle != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(listenerHandle);
            listenerHandle = null;
        }
    }

    private void handleSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.SYSTEM_CHAT_MESSAGE) {
            WrapperPlayServerSystemChatMessage wrapper = new WrapperPlayServerSystemChatMessage(event);
            Component original = wrapper.getMessage();
            Component stripped = rewriter.stripRawMarker(original);
            if (stripped != null) {
                wrapper.setMessage(stripped);
                event.markForReEncode(true);
                return;
            }
            Component rewritten = rewriter.rewrite(original, null, true);
            if (rewritten != original) {
                wrapper.setMessage(rewritten);
                event.markForReEncode(true);
            }
        } else if (event.getPacketType() == PacketType.Play.Server.DISGUISED_CHAT) {
            WrapperPlayServerDisguisedChat wrapper = new WrapperPlayServerDisguisedChat(event);
            boolean changed = false;

            Component originalMsg = wrapper.getMessage();
            Component rewrittenMsg = rewriter.rewrite(originalMsg, null, false);
            if (rewrittenMsg != originalMsg) {
                wrapper.setMessage(rewrittenMsg);
                changed = true;
            }

            ChatType.Bound formatting = wrapper.getChatFormatting();
            if (formatting != null) {
                Component originalName = formatting.getName();
                Component rewrittenName = rewriter.rewrite(originalName, null, true);
                if (rewrittenName != originalName) {
                    formatting.setName(rewrittenName);
                    changed = true;
                }
                Component originalTarget = formatting.getTargetName();
                if (originalTarget != null) {
                    Component rewrittenTarget = rewriter.rewrite(originalTarget, null, true);
                    if (rewrittenTarget != originalTarget) {
                        formatting.setTargetName(rewrittenTarget);
                        changed = true;
                    }
                }
            }

            if (changed) {
                event.markForReEncode(true);
            }
        } else if (event.getPacketType() == PacketType.Play.Server.ACTION_BAR) {
            WrapperPlayServerActionBar wrapper = new WrapperPlayServerActionBar(event);
            Component original = wrapper.getActionBarText();
            Component rewritten = rewriter.rewrite(original, null, true);
            if (rewritten != original) {
                wrapper.setActionBarText(rewritten);
                event.markForReEncode(true);
            }
        } else if (event.getPacketType() == PacketType.Play.Server.SET_TITLE_TEXT) {
            WrapperPlayServerSetTitleText wrapper = new WrapperPlayServerSetTitleText(event);
            Component original = wrapper.getTitle();
            Component rewritten = rewriter.rewrite(original, null, true);
            if (rewritten != original) {
                wrapper.setTitle(rewritten);
                event.markForReEncode(true);
            }
        } else if (event.getPacketType() == PacketType.Play.Server.SET_TITLE_SUBTITLE) {
            WrapperPlayServerSetTitleSubtitle wrapper = new WrapperPlayServerSetTitleSubtitle(event);
            Component original = wrapper.getSubtitle();
            Component rewritten = rewriter.rewrite(original, null, true);
            if (rewritten != original) {
                wrapper.setSubtitle(rewritten);
                event.markForReEncode(true);
            }
        } else if (event.getPacketType() == PacketType.Play.Server.BOSS_BAR) {
            WrapperPlayServerBossBar wrapper = new WrapperPlayServerBossBar(event);
            WrapperPlayServerBossBar.Action action = wrapper.getAction();
            if (action == WrapperPlayServerBossBar.Action.ADD
                    || action == WrapperPlayServerBossBar.Action.UPDATE_TITLE) {
                Component original = wrapper.getTitle();
                Component rewritten = rewriter.rewrite(original, null, true);
                if (rewritten != original) {
                    wrapper.setTitle(rewritten);
                    event.markForReEncode(true);
                }
            }
        }
    }
}
