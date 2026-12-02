package net.angw.mmcp.tools;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.ErrorCode;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.ParsingException;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** chat_send, plus MiniMessage parsing shared by tools that accept rich text. */
public final class ChatTools {
    private ChatTools() {}

    /**
     * Parses MiniMessage and refuses click events that run commands: below ADMIN nothing may
     * produce executable content.
     */
    public static Component miniMessage(String text) {
        Component c;
        try {
            c = MiniMessage.miniMessage().deserialize(text);
        } catch (ParsingException e) {
            throw ToolError.invalid("Invalid MiniMessage: " + e.getMessage());
        }
        if (runsCommand(c)) {
            throw new ToolError(ErrorCode.TIER_DENIED, "Text with a run_command click event executes commands and needs ADMIN.",
                    "Use suggest_command or open_url, or command_run with /tellraw if ADMIN is enabled.");
        }
        return c;
    }

    /** Whether any part of {@code c} a player can click runs a command: children, translation arguments, hover text. */
    static boolean runsCommand(Component c) {
        ClickEvent<?> ce = c.clickEvent();
        if (ce != null && ce.action() == ClickEvent.Action.RUN_COMMAND) return true;
        // <lang:key:'<click:run_command:...>'> puts the clickable text in an argument, not in a child.
        if (c instanceof TranslatableComponent t) {
            for (TranslationArgument a : t.arguments()) if (runsCommand(a.asComponent())) return true;
        }
        HoverEvent<?> he = c.hoverEvent();
        if (he != null && he.value() instanceof Component shown && runsCommand(shown)) return true;
        for (Component child : c.children()) if (runsCommand(child)) return true;
        return false;
    }

    private static net.kyori.adventure.sound.Sound sound(String id) {
        String k = id.strip().toLowerCase(java.util.Locale.ROOT);
        try {
            return net.kyori.adventure.sound.Sound.sound(net.kyori.adventure.key.Key.key(k.contains(":") ? k : "minecraft:" + k),
                    net.kyori.adventure.sound.Sound.Source.MASTER, 1f, 1f);
        } catch (RuntimeException e) {
            throw new ToolError(ErrorCode.INVALID_ARGUMENT, "Invalid sound id '" + id + "'", "registry_search registry=sound");
        }
    }

    public static List<ToolDef> create(Services s) {
        return List.of(ToolDef.builder("chat_send")
                .title("Send a message")
                .description("""
                        Sends a server message (MiniMessage formatting, e.g. "<gold>Event starts</gold> <b>now</b>") to \
                        everyone, to listed players, or to players with a permission; as chat (default), action bar, \
                        title, boss_bar (a bar at the top for `seconds`, with bar_color and progress) or book (opens a \
                        book: pages, MiniMessage each; text is the title). sound plays a sound with it (e.g. \
                        "entity.experience_orb.pickup", "block.note_block.bell", "ui.toast.challenge_complete"). \
                        This is a system message, not a player's chat line — to talk as your body use agent_chat. \
                        run_command click events are refused.""")
                .schema(Schema.object()
                        .req("text", Schema.string("MiniMessage text").maxLength(2000))
                        .prop("players", Schema.array(Schema.string(null), "Recipients (default: everyone online)"))
                        .prop("permission", Schema.string("Only players with this permission"))
                        .prop("as", Schema.enumOf("Display", "chat", "action_bar", "title", "boss_bar", "book"))
                        .prop("sound", Schema.string("Sound id to play with it"))
                        .prop("bar_color", Schema.enumOf("boss_bar color", "pink", "blue", "red", "green", "yellow", "purple", "white"))
                        .prop("progress", Schema.number("boss_bar fill 0-1 (default 1)").range(0, 1))
                        .prop("pages", Schema.array(Schema.string(null), "book pages (MiniMessage), max 50").maxItems(50))
                        .prop("subtitle", Schema.string("title only: subtitle (MiniMessage)"))
                        .prop("seconds", Schema.integer("title / boss_bar: display time (default 4; boss_bar 10)").range(1, 600)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    Component msg = miniMessage(a.string("text"));
                    Component sub = a.has("subtitle") ? miniMessage(a.string("subtitle")) : Component.empty();
                    String as = a.optString("as", "chat");
                    int secs = a.intIn("seconds", as.equals("boss_bar") ? 10 : 4, 1, 600);
                    net.kyori.adventure.sound.Sound sound = a.has("sound") ? sound(a.string("sound")) : null;
                    net.kyori.adventure.bossbar.BossBar bar = !as.equals("boss_bar") ? null : net.kyori.adventure.bossbar.BossBar.bossBar(
                            msg, (float) Math.clamp(a.optDouble("progress", 1.0), 0, 1),
                            net.kyori.adventure.bossbar.BossBar.Color.valueOf(a.optString("bar_color", "white").toUpperCase(java.util.Locale.ROOT)),
                            net.kyori.adventure.bossbar.BossBar.Overlay.PROGRESS);
                    net.kyori.adventure.inventory.Book book = null;
                    if (as.equals("book")) {
                        List<Component> pages = new ArrayList<>();
                        for (String pg : a.stringList("pages")) pages.add(miniMessage(pg));
                        if (pages.isEmpty()) throw ToolError.invalid("book needs pages");
                        book = net.kyori.adventure.inventory.Book.book(msg, Component.text("Server"), pages);
                    }
                    net.kyori.adventure.inventory.Book theBook = book;
                    List<String> names = a.stringList("players");
                    String perm = a.optString("permission", null);
                    Map<String, Object> out = s.mainThread().call(() -> {
                        List<Player> to = new ArrayList<>();
                        List<String> missing = new ArrayList<>();
                        if (names.isEmpty()) {
                            to.addAll(Bukkit.getOnlinePlayers());
                        } else {
                            for (String n : names) {
                                Player p = Bukkit.getPlayerExact(n);
                                if (p == null) missing.add(n);
                                else to.add(p);
                            }
                        }
                        if (perm != null) to.removeIf(p -> !p.hasPermission(perm));
                        for (Player p : to) {
                            switch (as) {
                                case "action_bar" -> p.sendActionBar(msg);
                                case "boss_bar" -> p.showBossBar(bar);
                                case "book" -> p.openBook(theBook);
                                case "title" -> p.showTitle(Title.title(msg, sub,
                                        Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(secs), Duration.ofMillis(500))));
                                default -> p.sendMessage(msg);
                            }
                        }
                        if (sound != null) for (Player p : to) p.playSound(sound, net.kyori.adventure.sound.Sound.Emitter.self());
                        if (bar != null && !to.isEmpty()) {
                            List<Player> shown = List.copyOf(to);
                            Bukkit.getScheduler().runTaskLater(s.plugin(), () -> shown.forEach(p -> p.hideBossBar(bar)), secs * 20L);
                        }
                        if (names.isEmpty() && perm == null && as.equals("chat")) Bukkit.getConsoleSender().sendMessage(msg);
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("delivered_to", to.size());
                        if (!missing.isEmpty()) m.put("not_online", missing);
                        return m;
                    });
                    return ToolResult.of(out);
                }));
    }
}
