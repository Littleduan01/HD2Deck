package com.myhd2.hd2deck;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.util.BitSet;
import java.util.Collection;
import java.util.UUID;
import java.util.stream.Collectors;

/** Short-lived, single-writer lease. The mod reads this world's PDC, never plugin objects. */
final class DeckVisit {
    private static final NamespacedKey KEY = NamespacedKey.fromString("hd2deck:starmap_visit");
    private static final NamespacedKey MEMBERS_KEY = NamespacedKey.fromString("hd2deck:members");
    private final HD2Deck plugin;
    private final String worldName;
    private UUID owner;
    private final UUID id = UUID.randomUUID();
    private BukkitTask probe;
    private boolean unlocked;
    private int attempts;

    DeckVisit(HD2Deck plugin, UUID owner, String worldName) {
        this.plugin = plugin;
        this.owner = owner;
        this.worldName = worldName;
    }

    UUID owner() { return owner; }
    UUID id() { return id; }
    boolean unlocked() { return unlocked; }

    void setOwner(UUID newOwner, World world) {
        if (newOwner == null || newOwner.equals(this.owner)) return;
        this.owner = newOwner;
        if (world != null) publish(world);
    }

    void publish(World world) {
        world.getPersistentDataContainer().set(KEY, PersistentDataType.STRING,
                "r31|" + owner + "|" + id + "|" + (unlocked ? "1" : "0") + "|" + worldName);
    }

    void publishMembers(World world, Collection<UUID> members) {
        if (world == null) return;
        String csv = members.stream().map(UUID::toString).collect(Collectors.joining(","));
        world.getPersistentDataContainer().set(MEMBERS_KEY, PersistentDataType.STRING, csv);
    }

    void released() {
        if (!unlocked && probe == null) {
            probe = Bukkit.getScheduler().runTaskTimer(plugin, this::checkTable, 1, 10);
        }
    }

    private void checkTable() {
        World world = Bukkit.getWorld(worldName);
        if (world == null || world.getPlayers().isEmpty()) {
            cancel();
            return;
        }
        // The bridge may still be outside the viewer's simulation distance at the cryopod.
        // Never force-load the table. Retry only after its own chunk is present.
        if (!world.isChunkLoaded(2, 1)) return;
        var chunk = world.getChunkAt(2, 1);
        if (!chunk.isEntitiesLoaded()) return;
        BitSet parts = new BitSet(37);
        for (var e : chunk.getEntities()) {
            if (!(e instanceof ItemDisplay display)) continue;
            var tags = display.getScoreboardTags();
            var pos = e.getLocation();
            if (!tags.contains("map") || !tags.contains("map_rigid") || !tags.contains("eclipse_r3")
                    || Math.abs(pos.getX()-42.5) > .01 || Math.abs(pos.getY()-72.2) > .01
                    || Math.abs(pos.getZ()-26.5) > .01) continue;
            var stack = display.getItemStack();
            if (stack == null || stack.getType() != Material.PAPER) continue;
            var meta = stack.getItemMeta();
            if (meta == null || !meta.hasCustomModelData()) continue;
            int index = meta.getCustomModelData() - 32138;
            if (index >= 0 && index < 37) parts.set(index);
        }
        if (parts.cardinality() == 37 && world.getBlockAt(42, 73, 26).getType() == Material.BARRIER) {
            unlocked = true;
            publish(world);
            plugin.getLogger().info("Star chart ready " + worldName + " visit=" + id + " map=37");
            cancel();
        } else if (++attempts >= 10) {
            plugin.getLogger().warning("Star chart disabled " + worldName + ": expected R3.1 table at 42.5/72.2/26.5, found "
                    + parts.cardinality() + "/37 parts");
            cancel();
        }
    }

    private void cancel() {
        if (probe != null) probe.cancel();
        probe = null;
    }

    void close() {
        cancel();
        World world = Bukkit.getWorld(worldName);
        if (world != null) {
            world.getPersistentDataContainer().remove(KEY);
            world.getPersistentDataContainer().remove(MEMBERS_KEY);
        }
    }
}
