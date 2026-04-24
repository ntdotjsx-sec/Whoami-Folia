package dev.whoami.manager;

import dev.whoami.WhoamiPlugin;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * GlowManager — Folia 1.21.x compatible.
 *
 * Root cause of UnsupportedOperationException:
 *   Folia 1.21.11 patches CraftScoreboard.registerNewTeam() to throw on the
 *   MAIN scoreboard from ANY thread — including globalRegionScheduler.
 *   Fix: use ScoreboardManager.getNewScoreboard() (a fresh per-plugin scoreboard)
 *   which does NOT have this restriction.
 *
 * Scoreboard ops (register/add/remove) are done inline on whatever thread calls
 * applyGlow/removeGlow, since getNewScoreboard() is thread-safe in Folia.
 */
public class GlowManager {

    private final WhoamiPlugin plugin;

    private final Map<UUID, Set<UUID>> activeGlows    = new HashMap<>();
    private final Map<UUID, String>    viewerTeamNames = new HashMap<>();

    // Single per-plugin scoreboard — avoids main scoreboard Folia restrictions
    private Scoreboard pluginScoreboard;

    private ChatColor glowColor;

    public GlowManager(WhoamiPlugin plugin) {
        this.plugin = plugin;
        loadConfig();
        // Initialize scoreboard after server starts (tick 1) to ensure ScoreboardManager is ready
        plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin, t -> {
            try {
                pluginScoreboard = plugin.getServer().getScoreboardManager().getNewScoreboard();
                plugin.getLogger().info("[HideNameTag] GlowManager scoreboard ready.");
            } catch (Exception e) {
                plugin.getLogger().warning("[HideNameTag] GlowManager scoreboard init failed: " + e.getMessage());
            }
        }, 1L);
    }

    private void loadConfig() {
        String colorName = plugin.getConfig().getString("glow-color", "AQUA");
        try {
            glowColor = ChatColor.valueOf(colorName.toUpperCase());
        } catch (IllegalArgumentException e) {
            glowColor = ChatColor.AQUA;
            plugin.getLogger().warning("Invalid glow-color '" + colorName + "', defaulting to AQUA.");
        }
    }

    public void reloadConfig() { loadConfig(); }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Apply glow to target as seen by viewer.
     * Called on target's region thread.
     */
    public void applyGlow(Player viewer, Player target) {
        UUID viewerId = viewer.getUniqueId();
        UUID targetId = target.getUniqueId();

        activeGlows.computeIfAbsent(viewerId, k -> new HashSet<>()).add(targetId);
        target.setGlowing(true);
        applyTeamColor(viewer, target);

        // Auto-remove timeout in case release event is missed
        long timeoutTicks = plugin.getConfig().getLong("glow-timeout-ms", 5000) / 50L;
        plugin.getServer().getRegionScheduler().runDelayed(
                plugin, target.getLocation(),
                t -> {
                    if (activeGlows.getOrDefault(viewerId, Set.of()).contains(targetId)) {
                        removeGlow(viewer, target);
                    }
                },
                timeoutTicks
        );
    }

    /**
     * Remove glow from target for viewer.
     * Called on target's region thread.
     */
    public void removeGlow(Player viewer, Player target) {
        UUID viewerId = viewer.getUniqueId();
        UUID targetId = target.getUniqueId();

        Set<UUID> glowing = activeGlows.get(viewerId);
        if (glowing != null) glowing.remove(targetId);

        boolean stillGlowed = activeGlows.values().stream().anyMatch(s -> s.contains(targetId));
        if (!stillGlowed) target.setGlowing(false);

        removeTeamMember(viewer, target);
    }

    public void removeAllGlowsForViewer(Player viewer) {
        UUID viewerId = viewer.getUniqueId();
        Set<UUID> targets = activeGlows.remove(viewerId);
        if (targets == null) return;

        for (UUID targetId : targets) {
            Player target = plugin.getServer().getPlayer(targetId);
            if (target == null || !target.isOnline()) continue;

            boolean stillGlowed = activeGlows.values().stream().anyMatch(s -> s.contains(targetId));
            if (!stillGlowed) {
                plugin.getServer().getRegionScheduler().run(
                        plugin, target.getLocation(),
                        t -> target.setGlowing(false)
                );
            }
        }
        cleanupViewerTeam(viewer);
    }

    public void cleanupAll() {
        for (Map.Entry<UUID, Set<UUID>> entry : activeGlows.entrySet()) {
            for (UUID targetId : entry.getValue()) {
                Player target = plugin.getServer().getPlayer(targetId);
                if (target != null && target.isOnline()) {
                    try { target.setGlowing(false); } catch (Exception ignored) {}
                }
            }
        }
        if (pluginScoreboard != null) {
            for (String teamName : viewerTeamNames.values()) {
                Team t = pluginScoreboard.getTeam(teamName);
                if (t != null) { try { t.unregister(); } catch (Exception ignored) {} }
            }
        }
        activeGlows.clear();
        viewerTeamNames.clear();
    }

    public boolean isGlowing(Player viewer, Player target) {
        Set<UUID> set = activeGlows.get(viewer.getUniqueId());
        return set != null && set.contains(target.getUniqueId());
    }

    // ── Scoreboard helpers (use pluginScoreboard — no Folia restriction) ──────

    /**
     * Apply team color using the per-plugin scoreboard.
     * getNewScoreboard() does not throw UnsupportedOperationException in Folia.
     * Can be called from any region thread.
     */
    private void applyTeamColor(Player viewer, Player target) {
        if (pluginScoreboard == null) return;
        String teamName = getOrCreateTeamName(viewer.getUniqueId());

        Team team = pluginScoreboard.getTeam(teamName);
        if (team == null) {
            team = pluginScoreboard.registerNewTeam(teamName);
            team.setColor(glowColor);
            team.setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER);
        }
        if (!team.hasEntry(target.getName())) {
            team.addEntry(target.getName());
        }
    }

    private void removeTeamMember(Player viewer, Player target) {
        if (pluginScoreboard == null) return;
        String teamName = viewerTeamNames.get(viewer.getUniqueId());
        if (teamName == null) return;
        Team team = pluginScoreboard.getTeam(teamName);
        if (team != null) team.removeEntry(target.getName());
    }

    private void cleanupViewerTeam(Player viewer) {
        if (pluginScoreboard == null) return;
        String teamName = viewerTeamNames.remove(viewer.getUniqueId());
        if (teamName == null) return;
        Team team = pluginScoreboard.getTeam(teamName);
        if (team != null) { try { team.unregister(); } catch (Exception ignored) {} }
    }

    private String getOrCreateTeamName(UUID viewerId) {
        return viewerTeamNames.computeIfAbsent(viewerId,
                k -> "hnt_" + k.toString().replace("-", "").substring(0, 12));
    }
}
