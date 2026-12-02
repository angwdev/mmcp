package net.angw.mmcp.tools;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import net.angw.mmcp.Services;
import net.angw.mmcp.api.Args;
import net.angw.mmcp.api.CallContext;
import net.angw.mmcp.api.Effect;
import net.angw.mmcp.api.Schema;
import net.angw.mmcp.core.Serializers;
import net.angw.mmcp.api.ToolDef;
import net.angw.mmcp.api.ToolError;
import net.angw.mmcp.api.ToolResult;
import net.angw.mmcp.core.TwoStep;
import net.angw.mmcp.api.Untrusted;
import net.kyori.adventure.text.Component;
import io.papermc.paper.ban.BanListType;
import org.bukkit.BanEntry;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/** player_list / player_get / player_action / player_moderate. Never Bukkit.getOfflinePlayer(String). */
public final class PlayerTools {
    private PlayerTools() {}

    private static final List<String> ACTIONS = List.of("teleport", "gamemode", "heal", "feed", "effect", "clear_effects",
            "set_xp_level", "fly");
    private static final List<String> MODERATE = List.of("kick", "ban", "unban", "whitelist_add", "whitelist_remove");

    /** Online by exact name or UUID, else cached offline by name/UUID, else NOT_FOUND. Main thread. */
    public static OfflinePlayer resolve(String nameOrUuid) {
        String s = nameOrUuid.trim();
        try {
            UUID u = UUID.fromString(s);
            OfflinePlayer op = Bukkit.getOfflinePlayer(u); // no network for UUIDs
            if (op.isOnline() || op.hasPlayedBefore() || op.isBanned() || op.isWhitelisted()) return op;
            throw ToolError.notFound("No player with UUID " + s + " has played here");
        } catch (IllegalArgumentException ignored) {
            // a name
        }
        Player p = Bukkit.getPlayerExact(s);
        if (p != null) return p;
        OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(s);
        if (op == null) {
            throw ToolError.notFound("Unknown player '" + s + "' (never joined, or not in the server's name cache)",
                    "Pass the UUID; Bedrock players' names may carry a prefix such as '.'");
        }
        return op;
    }

    public static Player online(String nameOrUuid) {
        OfflinePlayer op = resolve(nameOrUuid);
        Player p = op.getPlayer();
        if (p == null) throw ToolError.notFound("'" + nameOrUuid + "' is not online");
        return p;
    }

    public static List<ToolDef> create(Services s) {
        List<ToolDef> out = new ArrayList<>();
        out.add(ToolDef.builder("player_list")
                .title("List players")
                .description("Online players (name, world, position, game mode, health, ping), or the banned / whitelisted / op lists.")
                .schema(Schema.object()
                        .prop("which", Schema.enumOf("List (default online)", "online", "banned", "whitelisted", "ops")))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    String which = a.optString("which", "online");
                    List<Map<String, Object>> list = new ArrayList<>();
                    switch (which) {
                        case "online" -> {
                            List<Player> ps = new ArrayList<>(Bukkit.getOnlinePlayers());
                            ps.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));
                            for (Player p : ps) {
                                Map<String, Object> m = new LinkedHashMap<>();
                                m.put("name", p.getName());
                                m.put("uuid", p.getUniqueId().toString());
                                m.put("world", p.getWorld().getName());
                                Location l = p.getLocation();
                                m.put("at", Map.of("x", l.getBlockX(), "y", l.getBlockY(), "z", l.getBlockZ()));
                                m.put("gamemode", p.getGameMode().name().toLowerCase(Locale.ROOT));
                                m.put("health", Serializers.round(p.getHealth()));
                                m.put("ping_ms", p.getPing());
                                list.add(m);
                            }
                        }
                        case "banned" -> {
                            for (BanEntry<?> e : Bukkit.getBanList(BanListType.PROFILE).getEntries()) {
                                Map<String, Object> m = new LinkedHashMap<>();
                                m.put("target", e.getBanTarget().toString());
                                if (e.getReason() != null) m.put("reason", Untrusted.wrap("ban_reason", e.getReason()));
                                if (e.getExpiration() != null) m.put("expires", e.getExpiration().toInstant().toString());
                                m.put("source", e.getSource());
                                list.add(m);
                            }
                        }
                        case "whitelisted" -> Bukkit.getWhitelistedPlayers().forEach(op -> list.add(nameUuid(op)));
                        case "ops" -> Bukkit.getOperators().forEach(op -> list.add(nameUuid(op)));
                        default -> throw ToolError.invalid("Unknown list " + which);
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put(which, list);
                    if (which.equals("whitelisted")) m.put("whitelist_enabled", Bukkit.hasWhitelist());
                    if (which.equals("online")) m.put("max", Bukkit.getMaxPlayers());
                    return m;
                }))));

        out.add(ToolDef.builder("player_get")
                .title("Player details")
                .description("""
                        Details for a player by name or UUID, online or offline (if they joined before): first/last seen, \
                        op, banned, whitelisted; when online also location, game mode, health, food, XP, flight, ping, \
                        client brand, locale, effects and respawn point. IP addresses are never returned.""")
                .schema(Schema.object().req("player", Schema.string("Name or UUID")))
                .effect(Effect.READ)
                .handler((a, ctx) -> ToolResult.of(s.mainThread().call(() -> {
                    OfflinePlayer op = resolve(a.string("player"));
                    Map<String, Object> m = nameUuid(op);
                    m.put("online", op.isOnline());
                    if (op.getFirstPlayed() > 0) m.put("first_played", Instant.ofEpochMilli(op.getFirstPlayed()).toString());
                    if (op.getLastSeen() > 0) m.put("last_seen", Instant.ofEpochMilli(op.getLastSeen()).toString());
                    m.put("op", op.isOp());
                    m.put("banned", op.isBanned());
                    m.put("whitelisted", op.isWhitelisted());
                    Player p = op.getPlayer();
                    if (p != null) {
                        m.put("position", Serializers.posWithRotation(p.getLocation()));
                        m.put("gamemode", p.getGameMode().name().toLowerCase(Locale.ROOT));
                        m.put("health", Serializers.round(p.getHealth()));
                        var max = p.getAttribute(Attribute.MAX_HEALTH);
                        if (max != null) m.put("max_health", Serializers.round(max.getValue()));
                        m.put("food", p.getFoodLevel());
                        m.put("xp_level", p.getLevel());
                        m.put("flying", p.isFlying());
                        m.put("allow_flight", p.getAllowFlight());
                        m.put("ping_ms", p.getPing());
                        // The brand is whatever text the player's client sends.
                        String brand = p.getClientBrandName();
                        if (brand != null) m.put("client", Untrusted.wrap("client_brand", brand.length() > 64 ? brand.substring(0, 64) : brand));
                        m.put("locale", p.locale().toString());
                        if (!p.getActivePotionEffects().isEmpty()) {
                            m.put("effects", p.getActivePotionEffects().stream().map(pe -> Map.of("effect", pe.getType().getKey().getKey(),
                                    "amplifier", pe.getAmplifier(), "seconds", pe.getDuration() / 20)).toList());
                        }
                        Location rs = p.getRespawnLocation();
                        if (rs != null) m.put("respawn", Serializers.pos(rs));
                    }
                    return m;
                }))));

        out.add(ToolDef.builder("player_action")
                .title("Act on an online player")
                .description("""
                        One action on an online player:
                        - teleport {x,y,z,world?} or {to_player}
                        - gamemode {gamemode: survival|creative|adventure|spectator}
                        - heal / feed
                        - effect {effect, seconds?=30, amplifier?=0}; clear_effects
                        - set_xp_level {level}
                        - fly {enabled}: allow and start/stop flight
                        Use player_moderate to kick/ban, inventory_edit for items, chat_send to message.""")
                .schema(Schema.object()
                        .req("player", Schema.string("Online player name or UUID"))
                        .req("action", Schema.enumOf("Action", ACTIONS))
                        .prop("x", Schema.number(null)).prop("y", Schema.number(null)).prop("z", Schema.number(null))
                        .prop("world", Worlds.worldArg())
                        .prop("to_player", Schema.string("teleport: destination player"))
                        .prop("gamemode", Schema.enumOf("Game mode", "survival", "creative", "adventure", "spectator"))
                        .prop("effect", Schema.string("Effect id, e.g. speed"))
                        .prop("seconds", Schema.integer(null).range(1, 86400))
                        .prop("amplifier", Schema.integer(null).range(0, 255))
                        .prop("level", Schema.integer(null).range(0, 100000))
                        .prop("enabled", Schema.bool(null)))
                .effect(Effect.WRITE)
                .handler((a, ctx) -> {
                    AtomicReference<CompletableFuture<Boolean>> teleport = new AtomicReference<>();
                    Map<String, Object> result = s.mainThread().call(() -> {
                        Player p = online(a.string("player"));
                        String action = a.action("action", ACTIONS);
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("player", p.getName());
                        m.put("action", action);
                        switch (action) {
                            case "teleport" -> {
                                Location to;
                                if (a.has("to_player")) to = online(a.string("to_player")).getLocation();
                                else {
                                    World w = a.has("world") ? Worlds.world(a.string("world")) : p.getWorld();
                                    to = new Location(w, a.number("x"), a.number("y"), a.number("z"), p.getLocation().getYaw(), p.getLocation().getPitch());
                                    Worlds.checkY(w, to.getBlockY());
                                }
                                teleport.set(p.teleportAsync(to));
                                m.put("to", Serializers.pos(to));
                            }
                            case "gamemode" -> {
                                p.setGameMode(a.enumValue("gamemode", GameMode.class, null));
                                m.put("gamemode", p.getGameMode().name().toLowerCase(Locale.ROOT));
                            }
                            case "heal" -> {
                                var max = p.getAttribute(Attribute.MAX_HEALTH);
                                p.setHealth(max == null ? 20 : max.getValue());
                                p.setFireTicks(0);
                            }
                            case "feed" -> {
                                p.setFoodLevel(20);
                                p.setSaturation(20f);
                            }
                            case "effect" -> {
                                String id = a.nonBlank("effect").toLowerCase(Locale.ROOT);
                                NamespacedKey key = id.contains(":") ? NamespacedKey.fromString(id) : NamespacedKey.minecraft(id);
                                PotionEffectType t = key == null ? null : Registry.EFFECT.get(key);
                                if (t == null) throw ToolError.invalid("Unknown effect '" + id + "' (registry_search registry=effect)");
                                p.addPotionEffect(new PotionEffect(t, a.intIn("seconds", 30, 1, 86400) * 20, a.intIn("amplifier", 0, 0, 255)));
                            }
                            case "clear_effects" -> p.clearActivePotionEffects();
                            case "set_xp_level" -> p.setLevel(a.integer("level"));
                            case "fly" -> {
                                boolean on = a.bool("enabled", true);
                                p.setAllowFlight(on);
                                p.setFlying(on);
                            }
                            default -> throw new IllegalStateException();
                        }
                        return m;
                    });
                    // The destination chunk loads off the server thread; a plugin can still cancel the teleport.
                    CompletableFuture<Boolean> tp = teleport.get();
                    if (tp != null) {
                        try {
                            result.put("teleported", tp.get(10, TimeUnit.SECONDS));
                        } catch (ExecutionException | TimeoutException e) {
                            result.put("teleported", false);
                        }
                    }
                    return ToolResult.of(result);
                }));

        out.add(ToolDef.builder("player_moderate")
                .title("Moderate a player")
                .description("""
                        Kicks, bans, unbans or whitelists a player (no op/deop: use command_run). kick {reason?}, ban {reason?, duration_seconds? (omit = permanent)}, unban, whitelist_add, \
                        whitelist_remove. DESTRUCTIVE and two-step: the first call previews, the second (with \
                        confirm_token) executes. Moderation plugins (EssentialsX, ChatControl, Jails) have their own tools/commands.""")
                .schema(TwoStep.schema(Schema.object()
                        .req("player", Schema.string("Name or UUID"))
                        .req("action", Schema.enumOf("Action", MODERATE))
                        .prop("reason", Schema.string(null).maxLength(256))
                        .prop("duration_seconds", Schema.integer(null).range(60, 315_360_000))))
                .effect(Effect.DESTRUCTIVE)
                .handler(TwoStep.handler(s, "player_moderate", (a, ctx) -> s.mainThread().call(() -> {
                    OfflinePlayer op = resolve(a.string("player"));
                    String action = a.action("action", MODERATE);
                    Map<String, Object> m = nameUuid(op);
                    m.put("action", action);
                    m.put("online", op.isOnline());
                    m.put("banned", op.isBanned());
                    m.put("whitelisted", op.isWhitelisted());
                    if (action.equals("kick") && !op.isOnline()) throw ToolError.invalid("Player is not online");
                    if (a.has("duration_seconds")) m.put("duration", Duration.ofSeconds(a.integer("duration_seconds")).toString());
                    return m;
                }), (a, ctx) -> moderate(s, a, ctx))));
        return out;
    }

    private static ToolResult moderate(Services s, Args a, CallContext ctx) {
        return ToolResult.of(s.mainThread().call(() -> {
            OfflinePlayer op = resolve(a.string("player"));
            String action = a.action("action", MODERATE);
            String reason = a.optString("reason", null);
            Map<String, Object> m = nameUuid(op);
            m.put("action", action);
            switch (action) {
                case "kick" -> {
                    Player p = op.getPlayer();
                    if (p == null) throw ToolError.invalid("Player is not online");
                    p.kick(reason == null ? null : ChatTools.miniMessage(reason));
                }
                case "ban" -> {
                    Duration d = a.has("duration_seconds") ? Duration.ofSeconds(a.integer("duration_seconds")) : null;
                    // Parsed first: a reason that is refused must not leave the ban saved and the player online.
                    Component kickText = ChatTools.miniMessage(reason == null ? "Banned" : reason);
                    op.ban(reason, d, "MMCP");
                    Player p = op.getPlayer();
                    if (p != null) p.kick(kickText);
                    m.put("expires", d == null ? "never" : Instant.now().plus(d).toString());
                }
                case "unban" -> Bukkit.getBanList(BanListType.PROFILE).pardon(op.getPlayerProfile());
                case "whitelist_add" -> op.setWhitelisted(true);
                case "whitelist_remove" -> op.setWhitelisted(false);
                default -> throw new IllegalStateException();
            }
            m.put("done", true);
            return m;
        }));
    }

    private static Map<String, Object> nameUuid(OfflinePlayer op) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (op.getName() != null) m.put("name", op.getName());
        m.put("uuid", op.getUniqueId().toString());
        return m;
    }
}
