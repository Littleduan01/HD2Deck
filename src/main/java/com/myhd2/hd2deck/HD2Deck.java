package com.myhd2.hd2deck;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.util.TriState;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.IntStream;

/** Destroyer only. Disposable shared Super Destroyer instances (1-4 players per Host ship). */
public final class HD2Deck extends JavaPlugin implements Listener {
    private static final String PREFIX = "hd2deck_r31_";
    private static final int MAX_CREW = 4;
    private static final Component UNAVAILABLE = Component.text("驱逐舰尚未就绪，请稍后重新连接。");
    static final String VOID = "{\"biome\":\"minecraft:the_void\",\"features\":false,"
            + "\"lakes\":false,\"layers\":[{\"block\":\"minecraft:air\",\"height\":1}]}";

    // Mutated only on the server thread. Recycling slots are absent from all collections.
    private static final int WARM_POOL_TARGET = 2;
    private static final long STAGGER_UNLOAD_TICKS = 40L;
    private final ArrayDeque<String> available = new ArrayDeque<>();
    private final ArrayDeque<String> warmDecks = new ArrayDeque<>();
    private final Map<UUID, DeckInstance> byHost = new HashMap<>();
    private final Map<String, DeckInstance> byWorld = new HashMap<>();
    private final Map<UUID, DeckInstance> byPlayer = new HashMap<>();
    private final Set<UUID> transferring = new HashSet<>();

    private Path root;
    private DeckTemplate template;
    private Plugin gamePlugin;
    private Method deckHostMethod;
    private BukkitTask reconcileTask;
    private BukkitTask liftTickTask;
    private BukkitTask warmPoolTask;

    /** One live Destroyer world shared by its Host and up to 3 invited squadmates. */
    final class DeckInstance {
        final String worldName;
        final DeckVisit deck;
        final LinkedHashSet<UUID> members = new LinkedHashSet<>();
        final Set<UUID> joined = new HashSet<>();
        final ArrayDeque<UUID> cryoQueue = new ArrayDeque<>();
        final Map<UUID, Integer> queuedAge = new HashMap<>();
        Arrival activeCryo;
        ReturnLift activeLift;

        DeckInstance(UUID host, String worldName) {
            this.worldName = worldName;
            this.deck = new DeckVisit(HD2Deck.this, host, worldName);
            ReturnLift.clearPreviousVisit(Bukkit.getWorld(worldName));
        }

        UUID host() { return deck.owner(); }
        boolean owns(World world) { return world != null && worldName.equals(world.getName()); }

        void publishAll(World world) {
            if (world == null) return;
            deck.publish(world);
            deck.publishMembers(world, members);
        }

        boolean isLocked(UUID id) {
            if (cryoQueue.contains(id)) return true;
            if (activeCryo != null && activeCryo.playerId().equals(id) && activeCryo.locked()) return true;
            return activeLift != null && activeLift.hasRider(id);
        }

        Location lockedPosition(World world, UUID id) {
            if (activeLift != null && activeLift.hasRider(id) && activeLift.placed()) {
                return activeLift.positionFor(world, id);
            }
            if (activeCryo != null && activeCryo.playerId().equals(id)) {
                return activeCryo.currentPosition(world);
            }
            if (cryoQueue.contains(id)) {
                return Arrival.position(world, Cryo.CELL_X);
            }
            return Arrival.position(world, Cryo.EXIT_X);
        }

        void enqueueCryo(Player player) {
            UUID id = player.getUniqueId();
            if (activeLift != null && activeLift.hasRider(id)) return;
            if (activeCryo != null && activeCryo.playerId().equals(id)) return;
            if (!cryoQueue.contains(id)) {
                cryoQueue.addLast(id);
                queuedAge.put(id, 0);
            }
            pumpCryo();
        }

        void pumpCryo() {
            if (activeCryo != null) return;
            World world = Bukkit.getWorld(worldName);
            if (world == null) {
                cryoQueue.clear();
                queuedAge.clear();
                return;
            }
            while (!cryoQueue.isEmpty()) {
                UUID next = cryoQueue.removeFirst();
                queuedAge.remove(next);
                Player player = Bukkit.getPlayer(next);
                if (player == null || !player.isOnline() || player.isDead() || !owns(player.getWorld())) continue;
                if (activeLift != null && activeLift.hasRider(next)) continue;
                Arrival arrival = new Arrival(
                        HD2Deck.this,
                        next,
                        worldName,
                        () -> tryClaimLift(next),
                        deck::released,
                        () -> {
                            if (activeCryo != null && activeCryo.playerId().equals(next)) {
                                activeCryo = null;
                                pumpCryo();
                            }
                        }
                );
                activeCryo = arrival;
                arrival.start(player);
                return;
            }
        }

        boolean tryClaimLift(UUID playerId) {
            Player player = Bukkit.getPlayer(playerId);
            World world = Bukkit.getWorld(worldName);
            if (player == null || world == null || !owns(player.getWorld())) return false;
            String claim = ReturnLift.consumeClaim(player, world);
            if (claim == null) return false;
            String missionId = claim.substring(0, 36);
            if (activeLift != null) {
                if (activeLift.canJoin(missionId)) {
                    cryoQueue.remove(playerId);
                    queuedAge.remove(playerId);
                    return activeLift.addRider(world, player);
                }
                // Existing lift belongs to another mission or is finishing; let this player exit cryo normally.
                return false;
            }
            cryoQueue.remove(playerId);
            queuedAge.remove(playerId);
            activeLift = ReturnLift.create(claim, playerId);
            return true;
        }

        void tick() {
            World world = Bukkit.getWorld(worldName);
            if (world == null) return;
            // Allow queued homecoming riders to jump straight onto the shared return lift without waiting for cryo3.
            if (!cryoQueue.isEmpty()) {
                List<UUID> snapshot = new ArrayList<>(cryoQueue);
                for (UUID id : snapshot) {
                    int age = queuedAge.merge(id, 1, Integer::sum);
                    if (age >= 20) tryClaimLift(id);
                }
            }
            if (activeLift != null) {
                try {
                    if (activeLift.advance(HD2Deck.this, world)) {
                        activeLift = null;
                        deck.released();
                        getLogger().info("Return lift complete " + worldName);
                    }
                } catch (RuntimeException ex) {
                    var broken = activeLift;
                    activeLift = null;
                    getLogger().log(Level.SEVERE, "R3.1 return lift interrupted in " + worldName, ex);
                    broken.abort(HD2Deck.this, world);
                    deck.released();
                }
            }
        }

        void removeMember(UUID id) {
            members.remove(id);
            joined.remove(id);
            cryoQueue.remove(id);
            queuedAge.remove(id);
            if (activeCryo != null && activeCryo.playerId().equals(id)) {
                Arrival stopping = activeCryo;
                activeCryo = null;
                stopping.stop();
                pumpCryo();
            }
            if (activeLift != null && activeLift.hasRider(id)) {
                if (activeLift.removeRider(id)) {
                    var abandoned = activeLift;
                    activeLift = null;
                    abandoned.abort(HD2Deck.this, Bukkit.getWorld(worldName));
                }
            }
            World world = Bukkit.getWorld(worldName);
            if (world != null) deck.publishMembers(world, members);
        }

        void closeAll() {
            cryoQueue.clear();
            queuedAge.clear();
            if (activeCryo != null) {
                Arrival stopping = activeCryo;
                activeCryo = null;
                stopping.stop();
            }
            if (activeLift != null) {
                var stopping = activeLift;
                activeLift = null;
                stopping.abort(HD2Deck.this, Bukkit.getWorld(worldName));
            }
            deck.close();
        }
    }

    @Override public void onEnable() {
        Plugin game = Bukkit.getPluginManager().getPlugin("HD2Game");
        if (game == null || !game.isEnabled()
                || !"DESTROYER".equalsIgnoreCase(game.getConfig().getString("server.role", "").trim())) {
            getLogger().info("Skipping R3.1 outside the destroyer role");
            return;
        }
        this.gamePlugin = game;
        try {
            this.deckHostMethod = game.getClass().getMethod("deckHostFor", UUID.class);
        } catch (NoSuchMethodException ex) {
            getLogger().warning("HD2Game.deckHostFor not found; falling back to solo Destroyer routing");
        }
        root = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Bukkit.getPluginManager().registerEvents(this, this);
        int count = Math.clamp(Bukkit.getMaxPlayers(), 1, 128) + 1;
        List<String> names = IntStream.rangeClosed(1, count).mapToObj(i -> PREFIX + i)
                .filter(name -> Bukkit.getWorld(name) == null).toList();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                DeckTemplate source = new DeckTemplate();
                for (String name : names) {
                    if (!isEnabled()) break;
                    prepare(source, name);
                }
            } catch (IOException ex) {
                getLogger().log(Level.SEVERE, "Cannot read the R3.1 template", ex);
            }
        });
        liftTickTask = Bukkit.getScheduler().runTaskTimer(this, this::tickDecks, 1L, 1L);
        reconcileTask = Bukkit.getScheduler().runTaskTimer(this, this::reconcileDecks, 4L, 4L);
        warmPoolTask = Bukkit.getScheduler().runTaskTimer(this, this::maintainWarmPool, 20L, 20L);
    }

    /** Pre-opens up to WARM_POOL_TARGET idle deck worlds off-peak so login never stalls on createWorld(). */
    private void maintainWarmPool() {
        while (warmDecks.size() < WARM_POOL_TARGET && !available.isEmpty()) {
            String name = available.removeFirst();
            try {
                open(name);
                warmDecks.addLast(name);
                if (warmDecks.size() == 1 && byWorld.isEmpty()) {
                    getLogger().info("R3.1 warm deck pool primed (" + name + ")");
                }
                // Only open 1 world per tick window to avoid main-thread burst.
                return;
            } catch (RuntimeException ex) {
                getLogger().log(Level.SEVERE, "Could not pre-open warm deck " + name, ex);
                recycle(name);
                return;
            }
        }
    }

    private UUID desiredHost(UUID playerId) {
        // Prefer cross-classloader JVM service bridge (zero reflection); fall back to legacy Method.invoke only if unregistered.
        if (com.myhd2.hd2core.bridge.HD2ServiceBridge.isRegistered("hd2game.deck")) {
            Object r = com.myhd2.hd2core.bridge.HD2ServiceBridge.call("hd2game.deck", "deckHostFor",
                    com.myhd2.hd2core.bridge.HD2ServiceBridge.args("uuid", playerId));
            if (r instanceof UUID host) return host;
        }
        if (gamePlugin != null && deckHostMethod != null && gamePlugin.isEnabled()) {
            try {
                Object result = deckHostMethod.invoke(gamePlugin, playerId);
                if (result instanceof UUID host) return host;
            } catch (ReflectiveOperationException ignored) {}
        }
        return playerId;
    }

    private void prepare(DeckTemplate source, String name) {
        try {
            source.prepare(root, name);
            if (isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                if (Bukkit.getWorld(name) != null) return;
                template = source;
                available.addLast(name);
                if (available.size() == 1 && byWorld.isEmpty()) getLogger().info("R3.1 ready for boarding");
            });
        } catch (IOException | RuntimeException ex) {
            getLogger().log(Level.SEVERE, "Withholding unprepared slot " + name, ex);
        }
    }

    private DeckInstance getOrOpenDeck(UUID hostId) {
        DeckInstance existing = byHost.get(hostId);
        if (existing != null && Bukkit.getWorld(existing.worldName) != null && existing.members.size() < MAX_CREW) {
            return existing;
        }
        // Fast path: claim an already-open warm deck world (0ms createWorld stall during PlayerSpawnLocationEvent).
        while (!warmDecks.isEmpty()) {
            String name = warmDecks.removeFirst();
            World world = Bukkit.getWorld(name);
            if (world != null && world.getPlayers().isEmpty() && !byWorld.containsKey(name)) {
                DeckInstance created = new DeckInstance(hostId, name);
                created.publishAll(world);
                byHost.put(hostId, created);
                byWorld.put(name, created);
                return created;
            }
            recycle(name);
        }
        if (available.isEmpty()) return null;
        String name = available.removeFirst();
        try {
            World world = open(name);
            DeckInstance created = new DeckInstance(hostId, name);
            created.publishAll(world);
            byHost.put(hostId, created);
            byWorld.put(name, created);
            return created;
        } catch (RuntimeException ex) {
            getLogger().log(Level.SEVERE, "Could not open " + name, ex);
            recycle(name);
            return null;
        }
    }

    private void releaseIfEmpty(DeckInstance deck) {
        if (deck == null || !deck.members.isEmpty()) return;
        byHost.remove(deck.host(), deck);
        byWorld.remove(deck.worldName, deck);
        deck.closeAll();
        // Stagger world unload off-peak so PlayerQuitEvent / Velocity transfer isn't stalled by sync unloadWorld().
        Bukkit.getScheduler().runTaskLater(this, () -> recycle(deck.worldName), STAGGER_UNLOAD_TICKS);
    }

    private void tickDecks() {
        if (byWorld.isEmpty()) return;
        for (DeckInstance deck : new ArrayList<>(byWorld.values())) {
            deck.tick();
        }
    }

    private void reconcileDecks() {
        if (byPlayer.isEmpty()) return;
        // 1. In-place host promotion if the original host disconnected while squadmates remain on board.
        for (DeckInstance deck : new ArrayList<>(byWorld.values())) {
            UUID currentHost = deck.host();
            if (deck.members.contains(currentHost)) continue;
            UUID promoted = null;
            for (UUID member : deck.members) {
                UUID want = desiredHost(member);
                if (deck.members.contains(want)) {
                    promoted = want;
                    break;
                }
            }
            if (promoted != null && !promoted.equals(currentHost)) {
                byHost.remove(currentHost, deck);
                World world = Bukkit.getWorld(deck.worldName);
                deck.deck.setOwner(promoted, world);
                byHost.put(promoted, deck);
                deck.publishAll(world);
                getLogger().info("Promoted host on " + deck.worldName + " -> " + promoted);
            }
        }

        // 2. Move any player whose desired squad host changed (accepted invite / left squad / kicked).
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            UUID id = player.getUniqueId();
            DeckInstance current = byPlayer.get(id);
            if (current == null || !current.joined.contains(id) || player.isDead()) continue;
            if (current.activeLift != null && current.activeLift.hasRider(id)) continue;
            UUID desired = desiredHost(id);
            if (desired.equals(current.host())) continue;
            // If desired is someone else on a DIFFERENT deck, or desired is self (leaving a shared deck), transfer!
            DeckInstance target = byHost.get(desired);
            if (target == current) continue;
            if (target == null && !desired.equals(id)) {
                // Invited host may still be loading or transitioning; wait if target doesn't exist yet unless empty.
                continue;
            }
            transferToDeck(player, current, desired);
        }
    }

    private void transferToDeck(Player player, DeckInstance oldDeck, UUID targetHost) {
        UUID id = player.getUniqueId();
        DeckInstance target = getOrOpenDeck(targetHost);
        if (target == null || target == oldDeck) return;
        World targetWorld = Bukkit.getWorld(target.worldName);
        if (targetWorld == null) return;

        transferring.add(id);
        try {
            oldDeck.removeMember(id);
            target.members.add(id);
            target.joined.add(id);
            byPlayer.put(id, target);
            target.publishAll(targetWorld);
            Location entry = Arrival.position(targetWorld, Cryo.CELL_X);
            if (!player.teleport(entry)) {
                // Roll back cleanly if teleport was rejected.
                target.removeMember(id);
                oldDeck.members.add(id);
                oldDeck.joined.add(id);
                byPlayer.put(id, oldDeck);
                oldDeck.publishAll(Bukkit.getWorld(oldDeck.worldName));
                releaseIfEmpty(target);
                return;
            }
            DeckScale.apply(player);
            target.enqueueCryo(player);
            releaseIfEmpty(oldDeck);
            getLogger().info("Transferred " + player.getName() + " from " + oldDeck.worldName
                    + " to " + target.worldName + " (host=" + targetHost + ")");
        } finally {
            transferring.remove(id);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(PlayerLoginEvent event) {
        if (event.getResult() != PlayerLoginEvent.Result.ALLOWED) return;
        UUID id = event.getPlayer().getUniqueId();
        if (byPlayer.containsKey(id)) {
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, UNAVAILABLE);
            return;
        }
        UUID targetHost = desiredHost(id);
        DeckInstance existing = byHost.get(targetHost);
        boolean canJoinExisting = existing != null
                && Bukkit.getWorld(existing.worldName) != null
                && existing.members.size() < MAX_CREW;
        if (!canJoinExisting && warmDecks.isEmpty() && available.isEmpty()) {
            event.disallow(PlayerLoginEvent.Result.KICK_OTHER, UNAVAILABLE);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void spawn(PlayerSpawnLocationEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (byPlayer.containsKey(id)) return;
        UUID targetHost = desiredHost(id);
        DeckInstance deck = getOrOpenDeck(targetHost);
        if (deck == null) return;
        World world = Bukkit.getWorld(deck.worldName);
        if (world == null) return;
        deck.members.add(id);
        byPlayer.put(id, deck);
        deck.publishAll(world);
        event.setSpawnLocation(Arrival.position(world, Cryo.CELL_X));
        // Release reservation if connection dies before PlayerJoinEvent.
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!deck.joined.contains(id) && byPlayer.get(id) == deck) {
                byPlayer.remove(id, deck);
                deck.removeMember(id);
                releaseIfEmpty(deck);
            }
        }, 100L);
    }

    private World open(String name) {
        if (Bukkit.getWorld(name) != null) throw new IllegalStateException("World already in use");
        World world = new WorldCreator(name).type(WorldType.FLAT).generatorSettings(VOID)
                .generateStructures(false).keepSpawnLoaded(TriState.FALSE).createWorld();
        if (world == null || !world.getName().equals(name) || !world.getPlayers().isEmpty())
            throw new IllegalStateException("Cannot reserve private world");
        world.setAutoSave(false);
        world.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        world.setGameRule(GameRule.DO_TRADER_SPAWNING, false);
        world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        world.setGameRule(GameRule.DO_WEATHER_CYCLE, false);
        world.setGameRule(GameRule.DO_FIRE_TICK, false);
        world.setGameRule(GameRule.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRule.SPAWN_RADIUS, 0);
        world.setGameRule(GameRule.KEEP_INVENTORY, true);
        world.setStorm(false);
        world.setThundering(false);
        world.setTime(18000);
        world.getWorldBorder().setCenter(42.5, 89.5);
        world.getWorldBorder().setSize(208);
        world.setSpawnLocation(Arrival.position(world, Cryo.EXIT_X));
        for (int x = 62; x <= 66; x++) {
            if (!world.getBlockAt(x, 70, 100).getType().isSolid()
                    || !world.getBlockAt(x, 71, 100).isPassable()
                    || !world.getBlockAt(x, 72, 100).isPassable()) {
                throw new IllegalStateException("Missing or obstructed R3.1 exit at x=" + x);
            }
        }
        return world;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        DeckInstance deck = byPlayer.get(id);
        if (deck == null || deck.joined.contains(id) || !deck.owns(player.getWorld())) {
            player.kick(UNAVAILABLE);
            return;
        }
        deck.joined.add(id);
        deck.enqueueCryo(player);
        DeckScale.apply(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        transferring.remove(id);
        DeckInstance deck = byPlayer.remove(id);
        if (deck == null) return;
        deck.removeMember(id);
        if (deck.host().equals(id)) {
            byHost.remove(id, deck);
        }
        DeckScale.remove(player);
        if (deck.owns(player.getWorld())) {
            player.teleport(Bukkit.getWorlds().getFirst().getSpawnLocation());
        }
        releaseIfEmpty(deck);
    }

    private void recycle(String name) {
        World world = Bukkit.getWorld(name);
        if (world != null && (!world.getPlayers().isEmpty() || !Bukkit.unloadWorld(world, false))) {
            getLogger().warning("Withholding busy deck " + name);
            return;
        }
        getLogger().info("Released " + name);
        DeckTemplate source = template;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> prepare(source, name));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (transferring.contains(id)) return;
        World to = event.getTo().getWorld();
        DeckInstance deck = byPlayer.get(id);
        if ((isDeck(to) && (deck == null || !deck.owns(to)))
                || (deck != null && deck.owns(event.getFrom().getWorld()) && !deck.owns(to))) {
            event.setCancelled(true);
        }
    }

    // Some hybrid-server dimension transfers bypass the Bukkit teleport event.
    @EventHandler
    public void changedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (transferring.contains(id)) {
            DeckScale.apply(player);
            return;
        }
        DeckInstance deck = byPlayer.get(id);
        if (deck == null) return;
        if (deck.owns(player.getWorld())) {
            DeckScale.apply(player);
            return;
        }
        DeckScale.remove(player);
        World home = Bukkit.getWorld(deck.worldName);
        if (home == null || !player.teleport(deck.lockedPosition(home, id))) player.kick(UNAVAILABLE);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        DeckInstance deck = byPlayer.get(id);
        if (deck == null || event instanceof PlayerTeleportEvent || !deck.owns(event.getPlayer().getWorld())) return;
        if (deck.isLocked(id)) {
            Location pose = deck.lockedPosition(event.getPlayer().getWorld(), id);
            if (!pose.equals(event.getTo())) event.setTo(pose);
        } else if (event.getTo().getY() < 55) {
            event.setTo(Arrival.position(event.getPlayer().getWorld(), Cryo.EXIT_X));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void respawn(PlayerRespawnEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        DeckInstance deck = byPlayer.get(id);
        if (deck == null) return;
        if (deck.activeCryo != null && deck.activeCryo.playerId().equals(id)) {
            Arrival stopping = deck.activeCryo;
            deck.activeCryo = null;
            stopping.stop();
        }
        if (deck.activeLift != null && deck.activeLift.hasRider(id)) {
            if (deck.activeLift.removeRider(id)) {
                var broken = deck.activeLift;
                deck.activeLift = null;
                broken.abort(this, Bukkit.getWorld(deck.worldName));
            }
        }
        World world = Bukkit.getWorld(deck.worldName);
        if (world != null) {
            event.setRespawnLocation(Arrival.position(world, Cryo.EXIT_X));
            deck.deck.released();
            Bukkit.getScheduler().runTask(this, () -> {
                Player online = Bukkit.getPlayer(id);
                if (online != null && byPlayer.get(id) == deck && deck.owns(online.getWorld())) {
                    DeckScale.apply(online);
                }
            });
        }
    }

    private static boolean isDeck(World world) { return world != null && world.getName().startsWith(PREFIX); }

    @EventHandler(ignoreCancelled = true)
    public void protect(BlockBreakEvent event) {
        if (isDeck(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void protect(BlockPlaceEvent event) {
        if (isDeck(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void protect(EntityExplodeEvent event) {
        if (isDeck(event.getLocation().getWorld())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void protect(EntityDamageEvent event) {
        if (isDeck(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @Override public void onDisable() {
        if (reconcileTask != null) reconcileTask.cancel();
        if (liftTickTask != null) liftTickTask.cancel();
        if (warmPoolTask != null) warmPoolTask.cancel();
        for (UUID id : new ArrayList<>(byPlayer.keySet())) {
            Player online = Bukkit.getPlayer(id);
            if (online != null) DeckScale.remove(online);
        }
        for (DeckInstance deck : new ArrayList<>(byWorld.values())) {
            deck.closeAll();
        }
        while (!warmDecks.isEmpty()) {
            String name = warmDecks.removeFirst();
            World world = Bukkit.getWorld(name);
            if (world != null && world.getPlayers().isEmpty()) {
                Bukkit.unloadWorld(world, false);
            }
        }
        byPlayer.clear();
        byHost.clear();
        byWorld.clear();
        transferring.clear();
        available.clear();
        template = null;
    }
}
