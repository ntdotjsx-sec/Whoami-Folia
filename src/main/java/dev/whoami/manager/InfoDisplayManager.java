package dev.whoami.manager;

import dev.whoami.WhoamiPlugin;
import dev.whoami.util.TextUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * InfoDisplayManager — Folia 1.21.x compatible, TextDisplay-based.
 *
 * Changes vs previous version:
 *  - activePanels is now ConcurrentHashMap (hidePanel safe from any thread).
 *  - hidePanel() starts a 1-second hold + fade-out instead of instant destroy.
 *  - removePanelImmediately() for quit / cleanupAll (bypass fade).
 *  - showPanel() cancels any in-progress fade and reuses the panel.
 *  - tickUpdate() skips movement while panel is fading.
 */
public class InfoDisplayManager {

    private final WhoamiPlugin plugin;
    private final Map<UUID, InfoPanel> activePanels = new ConcurrentHashMap<>();

    private String  nameFormat;
    private boolean useDisplayName;
    private boolean hasPapi;

    private static final float OFFSET_SIDE = -1.1f;
    private static final float OFFSET_Y    =  1.3f;
    private static final float TEXT_SCALE  =  0.6f;

    // Fade: hold 20 ticks (1 s), then 10 steps × 1 tick each
    private static final long FADE_HOLD_TICKS = 20L;
    private static final long FADE_STEP_TICKS =  1L;
    private static final int  FADE_STEPS      = 10;
    private static final int  FADE_DELTA      = 26;   // 255 / 10 ≈ 26

    // NMS destroy packet
    private boolean        nmsReady = false;
    private Constructor<?> packetDestroyConstructor;
    private Method         getHandleMethod;
    private Field          playerConnectionField;
    private Method         sendPacketMethod;

    public InfoDisplayManager(WhoamiPlugin plugin) {
        this.plugin = plugin;
        loadConfig();
        this.hasPapi = plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI") != null;
        initNms();
    }

    private void loadConfig() {
        nameFormat     = plugin.getConfig().getString("display-name-format", "&b%player_name%");
        useDisplayName = plugin.getConfig().getBoolean("use-display-name", true);
    }

    public void reloadConfig() {
        loadConfig();
        hasPapi = plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI") != null;
    }

    // ── NMS ──────────────────────────────────────────────────────────────────

    private void initNms() {
        try {
            Class<?> packetClass = Class.forName(
                    "net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket");
            packetDestroyConstructor = packetClass.getConstructor(int[].class);

            Class<?> craftPlayerClass = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer");
            getHandleMethod = craftPlayerClass.getMethod("getHandle");
            Class<?> serverPlayerClass = getHandleMethod.getReturnType();

            Field conn = null;
            for (String name : new String[]{"connection", "playerConnection"}) {
                try { conn = serverPlayerClass.getField(name); break; }
                catch (NoSuchFieldException ignored) {}
            }
            if (conn == null) {
                for (Field f : serverPlayerClass.getDeclaredFields()) {
                    String t = f.getType().getSimpleName();
                    if (t.contains("ServerGamePacketListenerImpl") || t.contains("PlayerConnection")) {
                        conn = f; conn.setAccessible(true); break;
                    }
                }
            }
            playerConnectionField = conn;
            if (playerConnectionField == null) throw new NoSuchFieldException("connection not found");

            Class<?> packetBase = Class.forName("net.minecraft.network.protocol.Packet");
            Class<?> connClass  = playerConnectionField.getType();
            for (String name : new String[]{"send", "sendPacket", "a"}) {
                try { sendPacketMethod = connClass.getMethod(name, packetBase); break; }
                catch (NoSuchMethodException ignored) {}
            }
            if (sendPacketMethod == null) throw new NoSuchMethodException("send not found");

            nmsReady = true;
            plugin.getLogger().info("[HideNameTag] NMS packets ready.");
        } catch (Exception e) {
            plugin.getLogger().warning("[HideNameTag] NMS init failed: " + e.getMessage());
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Called on target's region thread. */
    public void showPanel(Player viewer, Player target) {
        UUID viewerId = viewer.getUniqueId();
        InfoPanel existing = activePanels.get(viewerId);

        if (existing != null) {
            existing.cancelFade();   // abort any in-progress fade
            if (existing.targetId.equals(target.getUniqueId())) {
                existing.resetOpacity();
                existing.updateText(buildLine1(viewer, target), buildLine2(target));
                existing.moveToTarget(target.getLocation());
                return;
            }
            destroyPanel(existing, viewer);
            activePanels.remove(viewerId);
        }

        TextDisplay display = spawnDisplay(
                panelLocation(target.getLocation()),
                buildLine1(viewer, target),
                buildLine2(target)
        );

        InfoPanel panel = new InfoPanel(target.getUniqueId(), display);
        hideFromOthers(panel, viewer);
        activePanels.put(viewerId, panel);
    }

    /** Called on target's region thread each tick. Skip if fading. */
    public void tickUpdate(Player viewer, Player target) {
        InfoPanel panel = activePanels.get(viewer.getUniqueId());
        if (panel == null || panel.isFading()) return;
        panel.moveToTarget(target.getLocation());
    }

    /**
     * Start 1 s hold + fade-out. Safe from ANY thread.
     * If showPanel fires before fade completes, it cancels the fade automatically.
     */
    public void hidePanel(Player viewer) {
        InfoPanel panel = activePanels.get(viewer.getUniqueId());
        if (panel == null || panel.isFading()) return;
        panel.startFade(viewer);
    }

    /** Instant removal — player quit / cleanupAll. Safe from any thread. */
    public void removePanelImmediately(Player viewer) {
        InfoPanel panel = activePanels.remove(viewer.getUniqueId());
        if (panel == null) return;
        panel.cancelFade();
        destroyPanel(panel, viewer);
    }

    public void cleanupAll() {
        for (Map.Entry<UUID, InfoPanel> e : activePanels.entrySet()) {
            Player viewer = plugin.getServer().getPlayer(e.getKey());
            InfoPanel panel = e.getValue();
            panel.cancelFade();
            if (viewer != null) sendDestroy(viewer, new int[]{panel.entityId});
            scheduleRemove(panel);
        }
        activePanels.clear();
    }

    public boolean hasPanel(Player viewer) {
        return activePanels.containsKey(viewer.getUniqueId());
    }

    public UUID getPanelTarget(Player viewer) {
        InfoPanel p = activePanels.get(viewer.getUniqueId());
        return p == null ? null : p.targetId;
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    private Location panelLocation(Location targetLoc) {
        double yawRad = Math.toRadians(targetLoc.getYaw());
        double wx = Math.cos(yawRad) * OFFSET_SIDE;
        double wz = Math.sin(yawRad) * OFFSET_SIDE;
        return targetLoc.clone().add(wx, OFFSET_Y, wz);
    }

    private void destroyPanel(InfoPanel panel, Player viewer) {
        sendDestroy(viewer, new int[]{panel.entityId});
        scheduleRemove(panel);
    }

    private void scheduleRemove(InfoPanel panel) {
        if (panel.display == null) return;
        panel.display.getScheduler().run(plugin, t -> {
            if (panel.display.isValid()) panel.display.remove();
        }, null);
    }

    private void hideFromOthers(InfoPanel panel, Player viewer) {
        if (!nmsReady) return;
        int[] ids = {panel.entityId};
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (!p.getUniqueId().equals(viewer.getUniqueId())) sendDestroy(p, ids);
        }
    }

    private void sendDestroy(Player to, int[] ids) {
        if (!nmsReady) return;
        try {
            Object pkt       = packetDestroyConstructor.newInstance((Object) ids);
            Object nmsPlayer = getHandleMethod.invoke(to);
            Object conn      = playerConnectionField.get(nmsPlayer);
            sendPacketMethod.invoke(conn, pkt);
        } catch (Exception e) {
            if (plugin.getConfig().getBoolean("debug", false))
                plugin.getLogger().warning("[HideNameTag] sendDestroy: " + e.getMessage());
        }
    }

    private String buildLine1(Player viewer, Player target) {
        String raw  = useDisplayName ? target.getDisplayName() : target.getName();
        String line = TextUtil.colorize(nameFormat.replace("%player_name%", raw));
        if (hasPapi) {
            try { line = me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(target, line); }
            catch (Exception ignored) {}
        }
        return line;
    }

    private String buildLine2(Player target) {
        double hp    = target.getHealth();
        int    maxHp = (int) target.getAttribute(Attribute.MAX_HEALTH).getValue();
        return TextUtil.colorize("&c\u2764 " + (int) hp + "/" + maxHp
                + "  &7" + target.getGameMode().name());
    }

    private TextDisplay spawnDisplay(Location loc, String line1, String line2) {
        TextDisplay d = (TextDisplay) loc.getWorld().spawnEntity(loc, EntityType.TEXT_DISPLAY);
        d.text(buildComponent(line1, line2));
        d.setAlignment(TextDisplay.TextAlignment.LEFT);
        d.setBillboard(Display.Billboard.VERTICAL);
        d.setSeeThrough(false);
        d.setBackgroundColor(org.bukkit.Color.fromARGB(160, 0, 0, 0));
        d.setTextOpacity((byte) 255);
        d.setPersistent(false);
        d.setGravity(false);
        d.setTransformation(new Transformation(
                new Vector3f(0, 0, 0),
                new AxisAngle4f(0, 0, 0, 1),
                new Vector3f(TEXT_SCALE, TEXT_SCALE, TEXT_SCALE),
                new AxisAngle4f(0, 0, 0, 1)
        ));
        return d;
    }

    private static Component buildComponent(String line1, String line2) {
        return LegacyComponentSerializer.legacySection().deserialize(line1)
                .append(Component.newline())
                .append(LegacyComponentSerializer.legacySection().deserialize(line2));
    }

    // ── InfoPanel ─────────────────────────────────────────────────────────────

    private class InfoPanel {
        final UUID        targetId;
        final int         entityId;
        final TextDisplay display;

        private volatile boolean fading   = false;
        private volatile io.papermc.paper.threadedregions.scheduler.ScheduledTask fadeTask = null;

        InfoPanel(UUID targetId, TextDisplay display) {
            this.targetId = targetId;
            this.entityId = display.getEntityId();
            this.display  = display;
        }

        boolean isFading() { return fading; }

        /** Restore full opacity when showPanel reuses this panel. */
        void resetOpacity() {
            if (!display.isValid()) return;
            display.getScheduler().run(plugin, t -> {
                if (display.isValid()) {
                    display.setTextOpacity((byte) 255);
                    display.setBackgroundColor(org.bukkit.Color.fromARGB(160, 0, 0, 0));
                }
            }, null);
        }

        /** Cancel any running fade. Safe from any thread. */
        void cancelFade() {
            fading = false;
            io.papermc.paper.threadedregions.scheduler.ScheduledTask t = fadeTask;
            fadeTask = null;
            if (t != null) { try { t.cancel(); } catch (Exception ignored) {} }
        }

        /**
         * Hold FADE_HOLD_TICKS (1 s), then reduce opacity FADE_STEPS times,
         * then destroy. All steps run on the display's entity-scheduler thread.
         */
        void startFade(Player viewer) {
            if (!display.isValid()) {
                activePanels.remove(viewer.getUniqueId());
                return;
            }
            fading = true;
            int[] step = {0};
            fadeTask = display.getScheduler().runDelayed(plugin,
                    t -> runFadeStep(viewer, step), null, FADE_HOLD_TICKS);
        }

        private void runFadeStep(Player viewer, int[] step) {
            if (!fading) return;  // cancelled by showPanel

            if (!display.isValid()) {
                fading = false;
                activePanels.remove(viewer.getUniqueId());
                return;
            }

            if (step[0] >= FADE_STEPS) {
                fading = false;
                activePanels.remove(viewer.getUniqueId());
                sendDestroy(viewer, new int[]{entityId});
                display.remove();
                return;
            }

            // Reduce text opacity
            int newOpacity = Math.max(0,
                    Byte.toUnsignedInt(display.getTextOpacity()) - FADE_DELTA);
            display.setTextOpacity((byte) newOpacity);

            // Reduce background alpha proportionally
            int bgAlpha = Math.max(0, 160 - (step[0] + 1) * (160 / FADE_STEPS));
            display.setBackgroundColor(org.bukkit.Color.fromARGB(bgAlpha, 0, 0, 0));

            step[0]++;
            fadeTask = display.getScheduler().runDelayed(plugin,
                    nt -> runFadeStep(viewer, step), null, FADE_STEP_TICKS);
        }

        void moveToTarget(Location targetLoc) {
            if (!display.isValid()) return;
            Location dest = panelLocation(targetLoc);
            display.getScheduler().run(plugin, t -> {
                if (display.isValid()) display.teleportAsync(dest);
            }, null);
        }

        void updateText(String l1, String l2) {
            if (!display.isValid()) return;
            Component c = buildComponent(l1, l2);
            display.getScheduler().run(plugin, t -> {
                if (display.isValid()) display.text(c);
            }, null);
        }
    }
}