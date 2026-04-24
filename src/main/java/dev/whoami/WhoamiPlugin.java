package dev.whoami;

import dev.whoami.listener.PlayerActionListener;
import dev.whoami.manager.GlowManager;
import dev.whoami.manager.InfoDisplayManager;

import net.kyori.adventure.text.Component;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class WhoamiPlugin extends JavaPlugin implements Listener {

    private static WhoamiPlugin instance;

    private GlowManager glowManager;
    private InfoDisplayManager infoDisplayManager;

    private final Map<UUID, UUID> inspecting = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        var pm = getServer().getPluginManager();
        pm.registerEvents(this, this);

        this.glowManager = new GlowManager(this);
        this.infoDisplayManager = new InfoDisplayManager(this);

        pm.registerEvents(new PlayerActionListener(this, glowManager, infoDisplayManager), this);

        getLogger().info("HideNameTag Advanced Enabled");
    }

    // ================= EVENTS =================

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        // NameTagHider จัดการ hide nametag ให้แล้วใน listener ของมันเอง
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        inspecting.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onInteract(PlayerInteractEntityEvent e) {
        if (!(e.getRightClicked() instanceof Player target)) return;
        Player viewer = e.getPlayer();
        inspecting.put(viewer.getUniqueId(), target.getUniqueId());

        glowManager.applyGlow(viewer, target);
        viewer.sendActionBar(Component.text("§eInspect: §f" + target.getName()));

        getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
            if (!viewer.isOnline()) return;

            UUID targetId = inspecting.remove(viewer.getUniqueId());
            if (targetId != null) {
                Player tp = Bukkit.getPlayer(targetId);
                if (tp != null) glowManager.removeGlow(viewer, tp);
            }

            try {
                infoDisplayManager.getClass()
                        .getMethod("cleanup", Player.class)
                        .invoke(infoDisplayManager, viewer);
            } catch (Exception ex) {
                try { infoDisplayManager.cleanupAll(); } catch (Exception ignored) {}
            }
        }, 60L);
    }

    // ================= CLEANUP =================

    @Override
    public void onDisable() {
        if (infoDisplayManager != null) infoDisplayManager.cleanupAll();
        if (glowManager != null) glowManager.cleanupAll();
    }

    public static WhoamiPlugin getInstance() { return instance; }
    public GlowManager getGlowManager() { return glowManager; }
    public InfoDisplayManager getInfoDisplayManager() { return infoDisplayManager; }
}