package dev.verlorenrise.grounditemtimer;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Display;
import org.bukkit.entity.Item;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class GroundItemTimerPlugin extends JavaPlugin implements Listener {
    private static final long TICKS_PER_SECOND = 20L;
    private static final long NOT_LANDED = -1L;
    private static final double LABEL_HEIGHT = 0.55;

    private final Queue<Item> pending = new ArrayDeque<>();
    private final Map<UUID, Countdown> countdowns = new HashMap<>();
    private final Map<Material, Long> materialLifetimes = new EnumMap<>(Material.class);
    private NamespacedKey elapsedTicksKey;
    private long labelDelayTicks;
    private long defaultLifetimeTicks;
    private BukkitTask tickTask;

    @Override
    public void onEnable() {
        elapsedTicksKey = new NamespacedKey(this, "elapsed_ticks");
        saveDefaultConfig();
        loadTimers();
        getServer().getPluginManager().registerEvents(this, this);
        for (World world : getServer().getWorlds()) {
            for (Item item : world.getEntitiesByClass(Item.class)) {
                pending.add(item);
            }
        }
        tickTask = getServer().getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
    }

    @Override
    public void onDisable() {
        if (tickTask != null) {
            tickTask.cancel();
        }
        for (Countdown countdown : countdowns.values()) {
            countdown.removeLabel();
        }
        countdowns.clear();
        pending.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityAddedToWorld(EntityAddToWorldEvent event) {
        if (event.getEntity() instanceof Item item) {
            pending.add(item);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemMerge(ItemMergeEvent event) {
        // Merging matching timers cannot shorten or extend either stack's lifetime.
        if (elapsedTicks(event.getEntity()) != elapsedTicks(event.getTarget())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemDespawn(ItemDespawnEvent event) {
        if (elapsedTicks(event.getEntity()) != NOT_LANDED) {
            event.setCancelled(true);
        }
    }

    private void loadTimers() {
        labelDelayTicks = readSeconds("display-delay-seconds", 30, 0) * TICKS_PER_SECOND;
        defaultLifetimeTicks = readSeconds("default-lifetime-seconds", 60, 1) * TICKS_PER_SECOND;
        materialLifetimes.clear();
        ConfigurationSection materials = getConfig().getConfigurationSection("materials");
        if (materials == null) {
            return;
        }
        for (var entry : materials.getValues(false).entrySet()) {
            Material material = Material.matchMaterial(entry.getKey());
            if (material == null || !material.isItem() || material.isAir()
                    || !(entry.getValue() instanceof Integer seconds) || seconds < 1) {
                getLogger().warning("Ignoring invalid item lifetime for " + entry.getKey());
                continue;
            }
            materialLifetimes.put(material, seconds * TICKS_PER_SECOND);
        }
    }

    private int readSeconds(String path, int fallback, int minimum) {
        if (getConfig().isInt(path) && getConfig().getInt(path) >= minimum) {
            return getConfig().getInt(path);
        }
        getLogger().warning("Invalid " + path + "; using " + fallback + " seconds.");
        return fallback;
    }

    private long elapsedTicks(Item item) {
        return item.getPersistentDataContainer().getOrDefault(
                elapsedTicksKey, PersistentDataType.LONG, NOT_LANDED);
    }

    private void registerPendingItems() {
        Item item;
        while ((item = pending.poll()) != null) {
            UUID id = item.getUniqueId();
            Countdown current = countdowns.get(id);
            if (current == null || current.item != item) {
                if (current != null) {
                    current.removeLabel();
                }
                countdowns.put(id, new Countdown(item, elapsedTicks(item)));
            }
        }
    }

    private void tick() {
        registerPendingItems();
        Iterator<Countdown> iterator = countdowns.values().iterator();
        while (iterator.hasNext()) {
            Countdown countdown = iterator.next();
            Item item = countdown.item;

            if (!item.isValid()) {
                iterator.remove();
                countdown.removeLabel();
                continue;
            }

            if (!item.isTicking()) {
                countdown.removeLabel();
                continue;
            }

            if (countdown.elapsedTicks == NOT_LANDED && !item.isOnGround()) {
                continue;
            }

            countdown.elapsedTicks++;
            long lifetime = materialLifetimes.getOrDefault(item.getItemStack().getType(), defaultLifetimeTicks);
            long remainingTicks = lifetime - countdown.elapsedTicks;
            if (remainingTicks <= 0L) {
                iterator.remove();
                countdown.removeLabel();
                item.remove();
                continue;
            }

            // The entity's saved data travels with it when the chunk unloads.
            item.getPersistentDataContainer().set(elapsedTicksKey, PersistentDataType.LONG, countdown.elapsedTicks);
            if (countdown.elapsedTicks >= labelDelayTicks) {
                int seconds = (int) ((remainingTicks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND);
                countdown.show(seconds);
            }
        }
    }

    private static final class Countdown {
        private final Item item;
        private long elapsedTicks;
        private TextDisplay label;
        private Location lastLabelLocation;
        private int lastSeconds;

        private Countdown(Item item, long elapsedTicks) {
            this.item = item;
            this.elapsedTicks = elapsedTicks;
        }

        private void show(int seconds) {
            Location location = item.getLocation().add(0, LABEL_HEIGHT, 0);
            location.setYaw(0);
            location.setPitch(0);
            if (label == null || !label.isValid() || label.getWorld() != location.getWorld()) {
                removeLabel();
                label = item.getWorld().spawn(location, TextDisplay.class, display -> {
                    display.setPersistent(false);
                    display.setBillboard(Display.Billboard.CENTER);
                    display.setShadowed(true);
                    display.text(timerText(seconds));
                });
                lastLabelLocation = location;
                lastSeconds = seconds;
                return;
            }

            if (!location.equals(lastLabelLocation) && label.teleport(location)) {
                lastLabelLocation = location;
            }
            if (seconds != lastSeconds) {
                label.text(timerText(seconds));
                lastSeconds = seconds;
            }
        }

        private static Component timerText(int seconds) {
            if (seconds >= 3600) {
                return Component.text(String.format(Locale.ROOT, "%d:%02d:%02d",
                        seconds / 3600, seconds / 60 % 60, seconds % 60));
            }
            if (seconds >= 60) {
                return Component.text(String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60));
            }
            return Component.text(seconds + " с");
        }

        private void removeLabel() {
            if (label != null) {
                label.remove();
                label = null;
            }
        }
    }
}
