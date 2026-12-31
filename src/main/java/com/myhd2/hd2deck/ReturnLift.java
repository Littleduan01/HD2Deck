package com.myhd2.hd2deck;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** One shared R3.1 return ride (1..4 riders). No world, player or display handles survive a tick. */
final class ReturnLift {
    private static final NamespacedKey HOME = NamespacedKey.fromString("hd2game:launch_homecoming");
    private static final NamespacedKey LIFT = NamespacedKey.fromString("hd2game:launch_lift");
    private static final NamespacedKey LANDED = NamespacedKey.fromString("hd2game:launch_landed");
    private static final NamespacedKey GRAVITY = NamespacedKey.fromString("hd2deck:lift_gravity");
    // Slot 0 stays at exact solo center (42.5); slots 1..3 stand side-by-side inside barrier x=[39..45].
    private static final double[] SLOT_X = {42.5, 41.1, 43.9, 45.1};

    private final UUID[] panels = new UUID[6];
    private final String missionId;
    private final String cards;
    private final List<UUID> riders = new ArrayList<>(4);
    private boolean placed;
    private int waiting, settling, running, age, targetTick;
    private long start = -1;

    /** Kept independent of Bukkit so the deck contract can run without a server. */
    static final class Route {
        static final int DURATION = 96;
        static final int STRIDE = 3; // R3.1 return_lift displays have teleport_duration=3

        static boolean accepts(String claim, UUID owner) {
            if (claim == null || claim.length() < 74 || claim.length() > 74 + 2048
                    || claim.charAt(36) != '|' || claim.charAt(73) != '|'
                    || !claim.regionMatches(37, owner.toString(), 0, 36)) return false;
            String mission = claim.substring(0, 36);
            try {
                return mission.equals(UUID.fromString(mission).toString())
                        && claim.substring(74).matches("[A-Za-z0-9_-]*");
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        }

        static double ease(int age) {
            double t = Math.clamp((double) age / DURATION, 0, 1);
            return t * t * (3 - 2 * t);
        }

        // The rider stands on the finished deck. Only the display panels travel through air.
        static final double STAND_Y = 73.0;
        static final double STAND_Z = 91.4;

        static double y(int age) { return 66 + 7 * ease(age); }
        static double z(int age) { return 102.5 - 12 * ease(age); }

        static boolean barrier(int x, int y, int z) {
            if (x < 38 || x > 46 || z < 87 || z > 93) return false;
            return y == 72 || (y == 73 && (z == 93 || z >= 90 && (x == 38 || x == 46)));
        }
    }

    private ReturnLift(String claim, UUID firstRider) {
        this.missionId = claim.substring(0, 36);
        this.cards = claim.substring(74);
        this.riders.add(firstRider);
    }

    static void clearPreviousVisit(World world) {
        if (world == null) return;
        var data = world.getPersistentDataContainer();
        data.remove(HOME);
        data.remove(LIFT);
        data.remove(LANDED);
    }

    static String consumeClaim(Player player, World world) {
        if (player == null || world == null) return null;
        UUID owner = player.getUniqueId();
        var pData = player.getPersistentDataContainer();
        String pRaw = pData.get(HOME, PersistentDataType.STRING);
        if (pRaw != null) {
            pData.remove(HOME);
            var wData = world.getPersistentDataContainer();
            if (pRaw.equals(wData.get(HOME, PersistentDataType.STRING))) wData.remove(HOME);
            return Route.accepts(pRaw, owner) ? pRaw : null;
        }
        var wData = world.getPersistentDataContainer();
        String wRaw = wData.get(HOME, PersistentDataType.STRING);
        if (wRaw != null && Route.accepts(wRaw, owner)) {
            wData.remove(HOME);
            return wRaw;
        }
        return null;
    }

    static ReturnLift create(String validClaim, UUID firstRider) {
        return new ReturnLift(validClaim, firstRider);
    }

    String missionId() { return missionId; }
    boolean placed() { return placed; }
    boolean hasRider(UUID id) { return riders.contains(id); }
    boolean isEmpty() { return riders.isEmpty(); }
    List<UUID> riders() { return List.copyOf(riders); }

    boolean canJoin(String claimMission) {
        return missionId.equals(claimMission) && riders.size() < 4 && age < Route.DURATION - 5;
    }

    boolean addRider(World world, Player player) {
        UUID id = player.getUniqueId();
        if (riders.contains(id)) return true;
        if (riders.size() >= 4) return false;
        int slot = riders.size();
        riders.add(id);
        if (placed) {
            placePlayer(world, player, slot);
        }
        if (start >= 0) {
            publishLift(world);
        }
        return true;
    }

    boolean removeRider(UUID id) {
        riders.remove(id);
        return riders.isEmpty();
    }

    Location position(World world) {
        return positionForSlot(world, 0);
    }

    Location positionFor(World world, UUID id) {
        int slot = riders.indexOf(id);
        return positionForSlot(world, Math.clamp(slot < 0 ? 0 : slot, 0, SLOT_X.length - 1));
    }

    private static Location positionForSlot(World world, int slot) {
        return new Location(world, SLOT_X[slot], Route.STAND_Y, Route.STAND_Z, -180F, 0);
    }

    private void publishLift(World world) {
        String riderCsv = riders.stream().map(UUID::toString).collect(Collectors.joining(","));
        world.getPersistentDataContainer().set(LIFT, PersistentDataType.STRING,
                missionId + "|" + riderCsv + "|" + cards + "|" + start);
    }

    private boolean collect(World world) {
        if (!world.isChunkLoaded(2, 5) || !world.isChunkLoaded(2, 6)) return false;
        var chunk = world.getChunkAt(2, 5);
        if (!chunk.isEntitiesLoaded()) return false;
        java.util.Arrays.fill(panels, null);
        int count = 0;
        for (var entity : chunk.getEntities()) {
            if (!(entity instanceof ItemDisplay display)) continue;
            var tags = display.getScoreboardTags();
            if (!tags.contains("return_lift") || !tags.contains("eclipse_r3")) continue;
            var at = display.getLocation();
            if (Math.abs(at.getX() - 42.5) > .01 || Math.abs(at.getY() - 73) > .01
                    || Math.abs(at.getZ() - 90.5) > .01) continue;
            var item = display.getItemStack();
            if (item == null || item.getType() != Material.PAPER) continue;
            var meta = item.getItemMeta();
            if (meta == null || !meta.hasCustomModelData()) continue;
            int index = meta.getCustomModelData() - 32178;
            if (index < 0 || index >= panels.length || panels[index] != null) continue;
            panels[index] = display.getUniqueId();
            count++;
        }
        return count == panels.length;
    }

    private static ItemDisplay panel(World world, UUID id) {
        if (world.getEntity(id) instanceof ItemDisplay display && display.isValid()) return display;
        throw new IllegalStateException("Lost an R3.1 lift display");
    }

    private static void move(ItemDisplay display, int target, int duration) {
        display.setTeleportDuration(duration);
        if (!display.teleport(new Location(display.getWorld(), 42.5, Route.y(target), Route.z(target)))) {
            throw new IllegalStateException("R3.1 lift motion interrupted");
        }
    }

    private static boolean canStand(World world) {
        if (world.getBlockAt(42, 72, 91).getType() != Material.BARRIER) return false;
        for (int y = 73; y <= 75; y++)
            if (!world.getBlockAt(42, y, 91).isPassable()) return false;
        return true;
    }

    private void placePlayer(World world, Player player, int slot) {
        player.setVelocity(new Vector());
        player.setFallDistance(0);
        if (!player.teleport(positionForSlot(world, Math.clamp(slot, 0, SLOT_X.length - 1)))) {
            throw new IllegalStateException("R3.1 rider teleport refused");
        }
    }

    static void restoreGravity(Player player) {
        if (player == null) return;
        var data = player.getPersistentDataContainer();
        if (data.has(GRAVITY, PersistentDataType.BYTE)) {
            player.setGravity(true);
            data.remove(GRAVITY);
        }
    }

    boolean advance(HD2Deck plugin, World world) {
        List<Player> onlineRiders = new ArrayList<>(riders.size());
        riders.removeIf(id -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null || !p.isOnline() || p.isDead() || p.getWorld() != world) return true;
            onlineRiders.add(p);
            return false;
        });
        if (onlineRiders.isEmpty()) return true;

        if (!placed) {
            if (++waiting > 80) throw new IllegalStateException("R3.1 return lift unavailable");
            if ((waiting - 1) % 4 != 0 || !collect(world)) return false;
            if (!canStand(world)) throw new IllegalStateException("R3.1 return floor unavailable");
            placed = true;
            for (UUID part : panels) move(panel(world, part), 0, 0);
            for (int i = 0; i < onlineRiders.size(); i++) {
                placePlayer(world, onlineRiders.get(i), i);
            }
            return false;
        }

        if (start < 0) {
            if (++settling > 60) throw new IllegalStateException("R3.1 lift tracking timed out");
            boolean ready = settling >= 5;
            for (UUID part : panels) {
                var display = panel(world, part);
                for (Player rider : onlineRiders) {
                    if (display.getTrackedBy().contains(rider)) continue;
                    ready = false;
                    if (settling % 10 == 3 && rider.canSee(display)) {
                        rider.hideEntity(plugin, display);
                        rider.showEntity(plugin, display);
                    }
                }
            }
            if (!ready) return false;
            start = world.getGameTime();
            publishLift(world);
        }

        if (++running > Route.DURATION + 20) throw new IllegalStateException("R3.1 lift clock stalled");
        age = (int) Math.clamp(world.getGameTime() - start, 0L, Route.DURATION);
        if (age >= targetTick && targetTick < Route.DURATION) {
            targetTick = Math.min(Route.DURATION, age + Route.STRIDE);
            for (UUID part : panels) move(panel(world, part), targetTick, Route.STRIDE);
        }
        if (age < Route.DURATION) return false;
        world.getPersistentDataContainer().set(LANDED, PersistentDataType.STRING, missionId);
        return true;
    }

    void abort(HD2Deck plugin, World world) {
        try {
            if (world == null) return;
            world.getPersistentDataContainer().remove(LIFT);
            if (placed) {
                for (UUID part : panels) {
                    try {
                        var display = panel(world, part);
                        move(display, Route.DURATION, 0);
                        display.setTeleportDuration(Route.STRIDE);
                    } catch (RuntimeException missing) {
                        plugin.getLogger().warning("Lift reset in " + world.getName() + ": " + missing.getMessage());
                    }
                }
            }
            for (UUID id : riders) {
                Player p = Bukkit.getPlayer(id);
                if (p != null && p.isOnline() && !p.isDead() && p.getWorld() == world) {
                    p.teleport(Arrival.position(world, Cryo.EXIT_X));
                    p.setFallDistance(0);
                }
                restoreGravity(p);
            }
        } finally {
            riders.clear();
        }
    }
}
