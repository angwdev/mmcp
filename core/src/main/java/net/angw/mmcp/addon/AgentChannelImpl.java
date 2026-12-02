package net.angw.mmcp.addon;

import net.angw.mmcp.MmcpConfig;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.AgentChannel;
import net.angw.mmcp.core.AgentInbox;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

/** {@code agent.chat} for chat plugins' modules; reads the config on every call, so /mmcp reload applies. */
final class AgentChannelImpl implements AgentChannel {
    private final Services s;

    AgentChannelImpl(Services s) {
        this.s = s;
    }

    private MmcpConfig.Chat chat() {
        return s.config().chat();
    }

    @Override
    public boolean enabled() {
        return chat().enabled();
    }

    @Override
    public String channel() {
        return chat().channel();
    }

    @Override
    public boolean hideOthers() {
        return chat().hideOthers();
    }

    @Override
    public boolean submit(Player player, String text) {
        AgentInbox inbox = s.agentInbox();
        if (inbox == null) {
            player.sendMessage(Component.text("The agent is not available right now.", NamedTextColor.RED));
            return false;
        }
        inbox.submit(player, text, AgentInbox.Via.CHAT);
        return true;
    }
}
