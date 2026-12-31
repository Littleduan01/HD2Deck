package com.myhd2.hd2deck;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;

/** One player's cryopod walk-out inside a (possibly shared) Destroyer world. */
final class Arrival {
    private final HD2Deck plugin;
    private final UUID playerId;
    private final String worldName;
    private final BooleanSupplier tryClaimLift;
    private final Runnable onReleased;
    private final Runnable onFinished;
    private UUID left, right;
    private BukkitTask task;
    private int waiting, tick;
    private boolean finished;

    Arrival(HD2Deck plugin, UUID playerId, String worldName,
            BooleanSupplier tryClaimLift, Runnable onReleased, Runnable onFinished) {
        this.plugin = plugin;
        this.playerId = playerId;
        this.worldName = worldName;
        this.tryClaimLift = tryClaimLift;
        this.onReleased = onReleased;
        this.onFinished = onFinished;
    }

    UUID playerId() { return playerId; }
    String worldName() { return worldName; }
    boolean owns(World world) { return worldName.equals(world.getName()); }
    boolean locked() { return task != null && tick < Cryo.RELEASE; }
    Location currentPosition(World world) { return position(world, Cryo.playerX(tick)); }

    static Location position(World world, double x) {
        return new Location(world, x, Cryo.FLOOR, Cryo.Z, 90, 0);
    }

    void start(Player player) {
        ReturnLift.restoreGravity(player);
        player.setVelocity(new Vector());
        player.setFallDistance(0);
        plugin.getLogger().info("Boarding " + worldName + " player=" + player.getName());
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::advance, 1L, 1L);
    }

    void stop() {
        if (task != null) task.cancel();
        task = null;
        if (Cryo.doorOffset(tick) > 0 && left != null && right != null) {
            World world = Bukkit.getWorld(worldName);
            if (world != null) {
                try {
                    slide(world, left, Cryo.Z);
                    slide(world, right, Cryo.Z);
                } catch (RuntimeException ignored) {}
            }
        }
        finishOnce();
    }

    private void finishOnce() {
        if (finished) return;
        finished = true;
        onFinished.run();
    }

    private void advance() {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !owns(player.getWorld()) || player.isDead()) {
            stop();
            return;
        }
        World world = player.getWorld();
        try {
            if (waiting >= 20 && tick < Cryo.RELEASE && tryClaimLift.getAsBoolean()) {
                stop();
                return;
            }
            if (tick == 0 && !ready(world, player)) {
                if (++waiting >= 200) throw new IllegalStateException("Door tracking timed out");
                return;
            }
            tick++;
            if (tick == 1) sound(player, "block.fire.extinguish", .35f, .75f);
            if (tick == Cryo.OPEN) sound(player, "block.iron_door.open", .8f, .7f);
            if (tick == Cryo.CLOSE) sound(player, "block.iron_door.close", .55f, .75f);
            int elapsed = tick - (tick < Cryo.CLOSE ? Cryo.OPEN : Cryo.CLOSE);
            if (elapsed > 0 && elapsed <= 18 && elapsed % 3 == 0) {
                double offset = Cryo.doorOffset(tick);
                slide(world, left, Cryo.Z - offset);
                slide(world, right, Cryo.Z + offset);
            }
            if (tick >= Cryo.WALK && tick <= Cryo.RELEASE) {
                if (!player.teleport(position(world, Cryo.playerX(tick))))
                    throw new IllegalStateException("Exit motion interrupted");
                if ((tick - Cryo.WALK) % 9 == 3) sound(player, "block.metal.step", .5f, 1);
                if (tick == Cryo.RELEASE) {
                    onReleased.run();
                    plugin.getLogger().info("Disembarked " + worldName
                            + " player=" + player.getName() + " trackedAfter=" + waiting + "t");
                }
            }
            if (tick >= Cryo.END) stop();
        } catch (RuntimeException ex) {
            boolean moveToSafety = locked() || tick == Cryo.RELEASE;
            stop();
            plugin.getLogger().log(Level.SEVERE, "R3.1 arrival interrupted in " + worldName, ex);
            if (moveToSafety && player.isOnline() && owns(player.getWorld())
                    && player.teleport(position(world, Cryo.EXIT_X))) onReleased.run();
        }
    }

    private boolean ready(World world, Player player) {
        if (waiting < 20) return false;
        if (left == null || right == null) {
            if (waiting % 4 != 0) return false;
            for (Entity entity : world.getChunkAt(4, 6).getEntities()) {
                if (!(entity instanceof ItemDisplay)) continue;
                if (entity.getScoreboardTags().contains("cryo3_leaf_l")) left = entity.getUniqueId();
                if (entity.getScoreboardTags().contains("cryo3_leaf_r")) right = entity.getUniqueId();
            }
            if (left == null || right == null) return false;
        }
        if (waiting == 20 || waiting == 40 || waiting == 80) {
            int refreshed = 0;
            for (Entity entity : world.getNearbyEntities(player.getLocation(), 48, 24, 48)) {
                if (!(entity instanceof Display) || entity.getTrackedBy().contains(player)
                        || !player.canSee(entity)) continue;
                var tags = entity.getScoreboardTags();
                if (!tags.contains("eclipse_r3") && !tags.contains("eclipse_terminal")) continue;
                player.hideEntity(plugin, entity);
                player.showEntity(plugin, entity);
                refreshed++;
            }
            if (refreshed > 0) plugin.getLogger().info("Refreshed " + refreshed + " displays in " + worldName);
        }
        Entity l = world.getEntity(left), r = world.getEntity(right);
        return l != null && r != null && l.getTrackedBy().contains(player) && r.getTrackedBy().contains(player);
    }

    private static void slide(World world, UUID id, double z) {
        if (!(world.getEntity(id) instanceof ItemDisplay door)
                || !door.teleport(new Location(world, 66.5, Cryo.FLOOR, z))) {
            throw new IllegalStateException("Missing cryo3 leaf");
        }
    }

    private static void sound(Player player, String key, float volume, float pitch) {
        player.playSound(player.getLocation(), key, volume, pitch);
    }
}
