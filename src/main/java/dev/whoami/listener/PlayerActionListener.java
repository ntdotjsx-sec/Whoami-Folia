package dev.whoami.listener;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import dev.whoami.WhoamiPlugin;
import dev.whoami.manager.GlowManager;
import dev.whoami.manager.InfoDisplayManager;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.util.RayTraceResult;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects sneak (Alt) press/release to show/hide the info panel.
 * <p>
 * Folia threading:
 * - Scan task uses viewer.getScheduler() (entity scheduler) — follows the player
 * across regions automatically. getRegionScheduler(fixedLocation) breaks when
 * the player walks out of the pinned chunk.
 * - ConcurrentHashMap: stopScanning is safe from any thread.
 * - retired callback is Runnable (not Consumer) in Folia's EntityScheduler API.
 * <p>
 * "Info doesn't disappear" fix:
 * - isSneaking() checked every tick inside the task.
 * - stopScanning cancels the task before clearing state (prevents race).
 * - PlayerQuitEvent always triggers cleanup.
 */
public class PlayerActionListener implements Listener {

    private final WhoamiPlugin plugin;
    private final GlowManager glowManager;
    private final InfoDisplayManager infoDisplayManager;

    private final Map<UUID, ScheduledTask> scanTasks = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> currentTargets = new ConcurrentHashMap<>();
    private final Map<UUID, ScheduledTask> sneakTasks = new HashMap<>();

    private double scanRadius;
    private long refreshTicks;

    public PlayerActionListener(WhoamiPlugin plugin,
                                GlowManager glowManager,
                                InfoDisplayManager infoDisplayManager) {
        this.plugin = plugin;
        this.glowManager = glowManager;
        this.infoDisplayManager = infoDisplayManager;
        reloadConfig();
    }

    public void reloadConfig() {
        scanRadius = plugin.getConfig().getDouble("scan-radius", 10.0);
        refreshTicks = Math.max(1, plugin.getConfig().getLong("refresh-ticks", 2));
    }

    // ── Events ────────────────────────────────────────────────────────────────

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent event) {
        Player player = event.getPlayer();

        if (!player.hasPermission("whoami.use")) return;

        UUID uid = player.getUniqueId();

        if (event.isSneaking()) {
            ScheduledTask task = player.getScheduler().runDelayed(plugin, scheduledTask -> {
                // กัน race condition
                if (!player.isSneaking()) return;

                // เช็คว่ายังเป็น task ตัวล่าสุด
                if (sneakTasks.get(uid) != scheduledTask) return;

                startScanning(player);
            }, null, 10L);

            sneakTasks.put(uid, task);

        } else {
            stopScanning(player);

            ScheduledTask task = sneakTasks.remove(uid);
            if (task != null) {
                task.cancel();
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        stopScanning(event.getPlayer());
    }

    // ── Scan lifecycle ────────────────────────────────────────────────────────

    private void startScanning(Player viewer) {
        UUID vid = viewer.getUniqueId();
        if (scanTasks.containsKey(vid)) return;

        // Entity scheduler follows the player across chunk/region boundaries.
        // retired is Runnable — Folia EntityScheduler.runAtFixedRate signature:
        //   runAtFixedRate(Plugin, Consumer<ScheduledTask>, @Nullable Runnable retired, long init, long period)
        ScheduledTask task = viewer.getScheduler().runAtFixedRate(
                plugin,
                t -> {
                    Player v = plugin.getServer().getPlayer(vid);
                    if (v == null || !v.isOnline()) {
                        stopScanning(viewer);
                        return;
                    }
                    // Guard: catch missed release events (lag/reload/etc.)
                    if (!v.isSneaking()) {
                        stopScanning(v);
                        return;
                    }
                    doRaycast(v);
                },
                () -> stopScanning(viewer), // retired: Runnable, called when entity removed
                1L,
                refreshTicks
        );

        if (task != null) {
            scanTasks.put(vid, task);
        }
    }

    /**
     * Stop scanning and remove all effects. Safe from any thread, idempotent.
     */
    private void stopScanning(Player viewer) {
        if (viewer == null) return;
        UUID vid = viewer.getUniqueId();

        ScheduledTask task = scanTasks.remove(vid);
        if (task != null) {
            try {
                task.cancel();
            } catch (Exception ignored) {
            }
        }

        clearTarget(viewer);
        infoDisplayManager.hidePanel(viewer);
    }

    private void clearTarget(Player viewer) {
        UUID oldTargetId = currentTargets.remove(viewer.getUniqueId());
        if (oldTargetId == null) return;

        Player oldTarget = plugin.getServer().getPlayer(oldTargetId);
        if (oldTarget == null || !oldTarget.isOnline()) return;

        plugin.getServer().getRegionScheduler().run(
                plugin, oldTarget.getLocation(),
                t -> glowManager.removeGlow(viewer, oldTarget)
        );
    }

    // ── Raycast ───────────────────────────────────────────────────────────────

    private void doRaycast(Player viewer) {
        Location eye = viewer.getEyeLocation();

        RayTraceResult result = viewer.getWorld().rayTraceEntities(
                eye,
                eye.getDirection(),
                scanRadius,
                0.5,
                e -> e instanceof Player p
                        && !p.getUniqueId().equals(viewer.getUniqueId())
                        && p.isOnline()
        );

        UUID vid = viewer.getUniqueId();

        if (result == null || !(result.getHitEntity() instanceof Player target)) {
            if (currentTargets.containsKey(vid)) {
                clearTarget(viewer);
                infoDisplayManager.hidePanel(viewer);
            }
            return;
        }

        UUID newTargetId = target.getUniqueId();
        UUID oldTargetId = currentTargets.get(vid);

        if (oldTargetId != null && !oldTargetId.equals(newTargetId)) {
            clearTarget(viewer);
            infoDisplayManager.hidePanel(viewer);
        }

        currentTargets.put(vid, newTargetId);

        plugin.getServer().getRegionScheduler().run(
                plugin, target.getLocation(),
                t -> {
                    if (!target.isOnline()) return;
                    if (!glowManager.isGlowing(viewer, target)) {
                        glowManager.applyGlow(viewer, target);
                    }
                    infoDisplayManager.showPanel(viewer, target);
                    infoDisplayManager.tickUpdate(viewer, target);
                }
        );
    }
}
