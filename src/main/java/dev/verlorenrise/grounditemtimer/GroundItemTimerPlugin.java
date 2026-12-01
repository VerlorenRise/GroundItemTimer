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
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class GroundItemTimerPlugin extends JavaPlugin implements Listener {
    private static final long TICKS_PER_SECOND = 20L;
    private static final long NOT_STARTED = -1L;
    private static final double LABEL_HEIGHT = 0.55;

    private final Queue<Item> pending = new ArrayDeque<>();
    private final Map<UUID, Countdown> countdowns = new HashMap<>();
    private final Map<Material, Long> materialLifetimes = new EnumMap<>(Material.class);
    private NamespacedKey activeTicksKey;
    private NamespacedKey legacyElapsedKey;
    private PersistentDataContainer waitingTimes;
    private long labelDelayTicks;
    private long defaultLifetimeTicks;
    private BukkitTask tickTask;

    @Override
    public void onEnable() {
        activeTicksKey = new NamespacedKey(this, "active_ticks");
        legacyElapsedKey = new NamespacedKey(this, "elapsed_ticks");
        // Keep passive observations outside the item so vanilla can merge or remove it freely.
        waitingTimes = getServer().getWorlds().getFirst().getPersistentDataContainer();
        saveDefaultConfig();
        addMissingMaterials();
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
        long source = activeTicks(event.getEntity());
        long target = activeTicks(event.getTarget());
        if (source != NOT_STARTED && target != NOT_STARTED && source != target) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemDespawn(ItemDespawnEvent event) {
        if (activeTicks(event.getEntity()) != NOT_STARTED) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onItemRemoved(EntityRemoveEvent event) {
        if (event.getEntity() instanceof Item item && event.getCause() != EntityRemoveEvent.Cause.UNLOAD) {
            waitingTimes.remove(waitingKey(item));
        }
    }

    private NamespacedKey waitingKey(Item item) {
        return new NamespacedKey(this, "waiting/" + item.getUniqueId());
    }

    private void addMissingMaterials() {
        ConfigurationSection defaults = getConfig().getDefaults().getConfigurationSection("materials");
        boolean changed = false;
        for (String material : defaults.getKeys(false)) {
            String path = "materials." + material;
            if (!getConfig().contains(path, true)) {
                getConfig().set(path, defaults.get(material));
                changed = true;
            }
        }
        if (changed) {
            saveConfig();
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

    private long activeTicks(Item item) {
        return item.getPersistentDataContainer().getOrDefault(
                activeTicksKey, PersistentDataType.LONG, NOT_STARTED);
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
                countdowns.put(id, new Countdown(item));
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

            if (countdown.activeTicks == NOT_STARTED && !countdown.readyToShow()) {
                continue;
            }

            long lifetime = materialLifetimes.getOrDefault(item.getItemStack().getType(), defaultLifetimeTicks);
            long nextTicks = countdown.activeTicks + 1;
            long remainingTicks = lifetime - nextTicks;
            if (remainingTicks <= 0L) {
                iterator.remove();
                countdown.removeLabel();
                item.remove();
                continue;
            }

            int seconds = (int) ((remainingTicks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND);
            countdown.show(seconds);
            if (nextTicks == 0) {
                waitingTimes.remove(countdown.waitingKey);
            }
            if (countdown.hasLegacyTimer) {
                item.getPersistentDataContainer().remove(legacyElapsedKey);
                countdown.hasLegacyTimer = false;
            }
            countdown.activeTicks = nextTicks;
            item.getPersistentDataContainer().set(activeTicksKey, PersistentDataType.LONG, nextTicks);
        }
    }

    private final class Countdown {
        private final Item item;
        private final NamespacedKey waitingKey;
        private long waitingTicks;
        private long activeTicks;
        private boolean hasLegacyTimer;
        private TextDisplay label;
        private Location lastLabelLocation;
        private int lastSeconds;

        private Countdown(Item item) {
            this.item = item;
            waitingKey = waitingKey(item);
            waitingTicks = waitingTimes.getOrDefault(waitingKey, PersistentDataType.LONG, NOT_STARTED);
            activeTicks = activeTicks(item);
            Long legacy = item.getPersistentDataContainer().get(legacyElapsedKey, PersistentDataType.LONG);
            hasLegacyTimer = legacy != null;
            if (legacy != null && activeTicks == NOT_STARTED && waitingTicks == NOT_STARTED) {
                // 0.1.0 stored time since landing, including the hidden period.
                if (legacy >= labelDelayTicks) {
                    activeTicks = legacy - labelDelayTicks;
                } else {
                    waitingTicks = legacy;
                }
            }
        }

        private boolean readyToShow() {
            if (waitingTicks == NOT_STARTED && !item.isOnGround()) {
                return false;
            }
            if (++waitingTicks >= labelDelayTicks) {
                return true;
            }
            waitingTimes.set(waitingKey, PersistentDataType.LONG, waitingTicks);
            return false;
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
