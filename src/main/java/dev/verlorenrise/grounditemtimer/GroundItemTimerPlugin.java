package dev.verlorenrise.grounditemtimer;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Item;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class GroundItemTimerPlugin extends JavaPlugin implements Listener {
    private static final long COUNTDOWN_MILLIS = 60_000L;
    private static final double LABEL_HEIGHT = 0.55;

    private final Queue<Item> pending = new ArrayDeque<>();
    private final Map<UUID, Countdown> countdowns = new HashMap<>();
    private NamespacedKey deadlineKey;
    private BukkitTask tickTask;

    @Override
    public void onEnable() {
        deadlineKey = new NamespacedKey(this, "deadline");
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
        // A merge may share a timer only if both stacks have the same deadline.
        if (!Objects.equals(deadline(event.getEntity()), deadline(event.getTarget()))) {
            event.setCancelled(true);
        }
    }

    private Long deadline(Item item) {
        return item.getPersistentDataContainer().get(deadlineKey, PersistentDataType.LONG);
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
                Long savedDeadline = deadline(item);
                countdowns.put(id, new Countdown(item, savedDeadline == null ? 0L : savedDeadline));
            }
        }
    }

    private void tick() {
        registerPendingItems();
        long now = System.currentTimeMillis();
        Iterator<Countdown> iterator = countdowns.values().iterator();
        while (iterator.hasNext()) {
            Countdown countdown = iterator.next();
            Item item = countdown.item;

            if (!item.isValid()) {
                iterator.remove();
                countdown.removeLabel();
                continue;
            }

            if (countdown.deadlineMillis == 0L) {
                if (!item.isOnGround()) {
                    continue;
                }
                countdown.deadlineMillis = now + COUNTDOWN_MILLIS;
                item.getPersistentDataContainer().set(
                        deadlineKey, PersistentDataType.LONG, countdown.deadlineMillis);
            }

            long remainingMillis = countdown.deadlineMillis - now;
            if (remainingMillis <= 0L) {
                iterator.remove();
                countdown.removeLabel();
                item.remove();
                continue;
            }

            int seconds = (int) ((remainingMillis + 999L) / 1000L);
            countdown.show(seconds);
        }
    }

    private static final class Countdown {
        private final Item item;
        private long deadlineMillis;
        private TextDisplay label;
        private Location lastLabelLocation;
        private int lastSeconds;

        private Countdown(Item item, long deadlineMillis) {
            this.item = item;
            this.deadlineMillis = deadlineMillis;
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
                    display.text(Component.text(seconds + " с"));
                });
                lastLabelLocation = location;
                lastSeconds = seconds;
                return;
            }

            if (!location.equals(lastLabelLocation) && label.teleport(location)) {
                lastLabelLocation = location;
            }
            if (seconds != lastSeconds) {
                label.text(Component.text(seconds + " с"));
                lastSeconds = seconds;
            }
        }

        private void removeLabel() {
            if (label != null) {
                label.remove();
                label = null;
            }
        }
    }
}
