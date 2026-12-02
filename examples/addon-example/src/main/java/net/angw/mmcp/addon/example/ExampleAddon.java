package net.angw.mmcp.addon.example;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.angw.mmcp.api.Addon;
import net.angw.mmcp.api.AddonServices;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.MmcpApi;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.api.Untrusted;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * One READ tool, {@code example_hello}: greets a player by name and says where they are. Shows the pieces every
 * addon tool uses: a schema, a tier, a main-thread hop, an error code, and untrusted wrapping of player text.
 */
public final class ExampleAddon implements Addon {
    private AddonServices services;

    @Override
    public String id() {
        return "example";
    }

    @Override
    public String apiVersion() {
        return MmcpApi.VERSION;
    }

    @Override
    public void enable(AddonServices services) {
        this.services = services;
    }

    @Override
    public List<ToolDef> tools() {
        return List.of(ToolDef.builder("example_hello")
                .title("Say hello (example addon)")
                .description("""
                        Example addon tool: returns a greeting for an online player, with their world and position. \
                        Without 'player' it counts who is online. Read-only.""")
                .schema(Schema.object()
                        .prop("player", Schema.string("Online player name or UUID").maxLength(36)))
                .effect(Effect.READ)
                .handler((args, ctx) -> {
                    String name = args.optString("player", null);
                    if (name == null) {
                        int online = services.sync(() -> Bukkit.getOnlinePlayers().size());
                        return ToolResult.of(Map.of("online", online), online + " player(s) online.");
                    }
                    Map<String, Object> out = services.sync(() -> {
                        Player p = services.onlinePlayer(name);
                        Map<String, Object> m = new LinkedHashMap<>();
                        // Settings come from plugins/<plugin>/config.yml (bundled: src/main/resources/config.yml),
                        // read where they are used so /mmcp reload applies.
                        String greeting = services.config().getString("greeting", "Hello, {player}!");
                        m.put("greeting", greeting.replace("{player}", p.getName()));
                        m.put("display_name", Untrusted.wrap("player_display_name", PlainTextComponentSerializer.plainText().serialize(p.displayName())));
                        m.put("world", p.getWorld().getName());
                        m.put("x", p.getLocation().getBlockX());
                        m.put("y", p.getLocation().getBlockY());
                        m.put("z", p.getLocation().getBlockZ());
                        return m;
                    });
                    if (out.isEmpty()) throw ToolError.notFound("Nobody to greet.");
                    return ToolResult.of(out);
                }));
    }

    @Override
    public Map<String, Object> status() {
        return Map.of("note", "example addon: example_hello, skill example-greet, docs mmcp://docs/example/index");
    }
}
