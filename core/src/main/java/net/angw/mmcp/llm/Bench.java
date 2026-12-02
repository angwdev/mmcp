package net.angw.mmcp.llm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.angw.mmcp.core.AgentOrders;
import net.angw.mmcp.core.Json;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.IllegalPluginAccessException;

/**
 * /mmcp bench: a fixed suite of body tasks with pass/fail checks, run with one or more prompt
 * {@link LlmAgent.Profile profiles}, reporting turns, tool calls and the four token meters per task.
 * Results go to the sender and to plugins/MMCP/bench/bench-&lt;time&gt;.json. It spends real tokens.
 */
final class Bench {
    record State(Location at, String form) {}

    /** Returns null on pass, else why it failed. */
    interface Check {
        String verify(State start, State before, State after, LlmAgent.TaskResult r);
    }

    record Case(String id, String order, Check check) {}

    /** Five everyday tasks; the last walks back, so the suite can run again from the same place. */
    static final List<Case> CASES = List.of(
            new Case("look", "Look around and tell me in one short sentence what is near you.",
                    (s, b, a, r) -> r.reply().isBlank() || r.stop().equals("error") ? "no answer" : null),
            new Case("walk", "Walk about 6 blocks north, then stop.",
                    (s, b, a, r) -> a.at() != null && b.at() != null && a.at().getZ() <= b.at().getZ() - 3 ? null
                            : "moved " + (a.at() == null || b.at() == null ? "?" : String.format(Locale.ROOT, "%.1f", b.at().getZ() - a.at().getZ())) + " north"),
            new Case("shape", "Turn into a fox, then turn back into a player.",
                    (s, b, a, r) -> r.calls().stream().filter("agent_shape"::equals).count() >= 2 && "player".equals(a.form())
                            ? null : "form " + a.form() + ", agent_shape x" + r.calls().stream().filter("agent_shape"::equals).count()),
            new Case("container", "Is there a chest or barrel near you? Tell me how many slots of the nearest one are used.",
                    (s, b, a, r) -> r.reply().matches("(?s).*(\\d|\\bno\\b|\\bnone\\b|empty).*") ? null : "no count in reply"),
            new Case("return", "Walk to %d %d %d.",
                    (s, b, a, r) -> a.at() != null && s.at() != null && a.at().distance(s.at()) <= 3 ? null
                            : "ended " + (a.at() == null || s.at() == null ? "?" : String.format(Locale.ROOT, "%.1f", a.at().distance(s.at()))) + " blocks away"));

    private final LlmAgent agent;
    private final Backend backend;
    private final LlmConfig cfg;
    private final AgentOrders orders;
    private final String body;
    private final List<LlmAgent.Profile> profiles;
    private final CommandSender sender;
    private final AtomicBoolean cancelled;

    Bench(LlmAgent agent, Backend backend, LlmConfig cfg, AgentOrders orders, String body, List<LlmAgent.Profile> profiles,
          CommandSender sender, AtomicBoolean cancelled) {
        this.cancelled = cancelled;
        this.agent = agent;
        this.backend = backend;
        this.cfg = cfg;
        this.orders = orders;
        this.body = body;
        this.profiles = profiles;
        this.sender = sender;
    }

    private State state() {
        return agent.mainThread().call(() -> new State(orders.location(body), orders.form(body)));
    }

    private void say(String text, NamedTextColor color) {
        try {
            Bukkit.getScheduler().runTask(agent.plugin(), () -> sender.sendMessage(Component.text(text, color)));
        } catch (IllegalStateException | IllegalPluginAccessException ignored) {
            // plugin disabling
        }
    }

    void run() {
        try {
            runSuite();
        } catch (RuntimeException e) {
            say("[bench] stopped: " + e, NamedTextColor.RED);
        } finally {
            agent.benchDone(body);
        }
    }

    private void runSuite() {
        List<String> bodies = agent.mainThread().call(orders::bodies);
        State start = state();
        if (start.at() == null) throw new IllegalStateException(body + " is not spawned");
        String where = start.at().getWorld().getName() + " " + start.at().getBlockX() + " " + start.at().getBlockY() + " " + start.at().getBlockZ();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("time", LocalDateTime.now().toString());
        report.put("provider", cfg.provider().name().toLowerCase(Locale.ROOT));
        report.put("model", cfg.model());
        report.put("effort", cfg.effort());
        report.put("cache_ttl", cfg.cacheTtl());
        report.put("snapshot_radius", cfg.snapshotRadius());
        report.put("body", body);
        List<Map<String, Object>> runs = new ArrayList<>();
        report.put("profiles", runs);

        for (LlmAgent.Profile p : profiles) {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("profile", p.name());
            try {
                long prefix = agent.benchPrefixTokens(backend, cfg, p, body, bodies, where);
                if (prefix >= 0) run.put("first_request_input_tokens", prefix);
                say("[bench] " + p.name() + ": first request = " + (prefix < 0 ? "?" : prefix) + " input tokens", NamedTextColor.AQUA);
            } catch (Exception e) {
                say("[bench] " + p.name() + ": token count failed (" + e.getClass().getSimpleName() + ")", NamedTextColor.YELLOW);
            }
            List<Map<String, Object>> tasks = new ArrayList<>();
            long in = 0, read = 0, write = 0, out = 0, ms = 0;
            int passed = 0, turns = 0, calls = 0;
            for (Case c : CASES) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new IllegalStateException("cancelled");
                String order = c.id().equals("return")
                        ? c.order().formatted(start.at().getBlockX(), start.at().getBlockY(), start.at().getBlockZ())
                        : c.order();
                State before = state();
                LlmAgent.TaskResult r = agent.benchTask(backend, cfg, p, body, bodies, where, order, cancelled);
                State after = state();
                String fail = c.check().verify(start, before, after, r);
                if (fail == null) passed++;
                in += r.inputTokens();
                read += r.cacheReadTokens();
                write += r.cacheWriteTokens();
                out += r.outputTokens();
                ms += r.ms();
                turns += r.turns();
                calls += r.calls().size();
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("case", c.id());
                t.put("pass", fail == null);
                if (fail != null) t.put("why", fail);
                t.put("stop", r.stop());
                t.put("turns", r.turns());
                t.put("tool_calls", r.calls());
                t.put("input_tokens", r.inputTokens());
                t.put("cache_read_tokens", r.cacheReadTokens());
                t.put("cache_write_tokens", r.cacheWriteTokens());
                t.put("output_tokens", r.outputTokens());
                t.put("ms", r.ms());
                t.put("reply", r.reply());
                tasks.add(t);
                say(String.format(Locale.ROOT, "[bench] %s/%s %s · %d turns · %d calls · in %d + read %d + write %d · out %d · %.1fs%s",
                        p.name(), c.id(), fail == null ? "PASS" : "FAIL", r.turns(), r.calls().size(), r.inputTokens(),
                        r.cacheReadTokens(), r.cacheWriteTokens(), r.outputTokens(), r.ms() / 1000.0, fail == null ? "" : " (" + fail + ")"),
                        fail == null ? NamedTextColor.GREEN : NamedTextColor.RED);
            }
            Map<String, Object> total = new LinkedHashMap<>();
            total.put("passed", passed + "/" + CASES.size());
            total.put("turns", turns);
            total.put("tool_calls", calls);
            total.put("input_tokens", in);
            total.put("cache_read_tokens", read);
            total.put("cache_write_tokens", write);
            total.put("output_tokens", out);
            total.put("ms", ms);
            run.put("tasks", tasks);
            run.put("total", total);
            runs.add(run);
            say(String.format(Locale.ROOT, "[bench] %s TOTAL %d/%d passed · %d turns · in %d + read %d + write %d · out %d · %.0fs",
                    p.name(), passed, CASES.size(), turns, in, read, write, out, ms / 1000.0), NamedTextColor.AQUA);
        }
        try {
            Path dir = agent.plugin().getDataPath().resolve("bench");
            Files.createDirectories(dir);
            Path f = dir.resolve("bench-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".json");
            Files.writeString(f, Json.write(report));
            say("[bench] saved " + agent.plugin().getDataFolder().getName() + "/bench/" + f.getFileName(), NamedTextColor.GRAY);
        } catch (IOException e) {
            say("[bench] could not save the report: " + e.getMessage(), NamedTextColor.YELLOW);
        }
    }
}
