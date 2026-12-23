package de.ryze;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

public class RyzeSpawn extends JavaPlugin implements Listener {
    private final Map<UUID, Long> cooldown = new HashMap<>();
    private final Set<UUID> searching = new HashSet<>();
    private UUID waiting; // Spieler in der RTP-Warteschlange

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) {
        if (e.getPlayer().getUniqueId().equals(waiting)) waiting = null;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        switch (cmd.getName()) {
            case "setspawn" -> {
                Location l = p.getLocation();
                getConfig().set("spawn.welt", l.getWorld().getName());
                getConfig().set("spawn.x", l.getX());
                getConfig().set("spawn.y", l.getY());
                getConfig().set("spawn.z", l.getZ());
                getConfig().set("spawn.yaw", l.getYaw());
                getConfig().set("spawn.pitch", l.getPitch());
                saveConfig();
                p.sendMessage("§aSpawn gesetzt.");
            }
            case "spawn" -> {
                World w = Bukkit.getWorld(getConfig().getString("spawn.welt", ""));
                if (w == null) { p.sendMessage("§cDer Spawn ist nicht gesetzt (/setspawn)."); return true; }
                p.teleportAsync(new Location(w, getConfig().getDouble("spawn.x"), getConfig().getDouble("spawn.y"),
                        getConfig().getDouble("spawn.z"), (float) getConfig().getDouble("spawn.yaw"),
                        (float) getConfig().getDouble("spawn.pitch")));
                p.sendMessage("§aWillkommen am Spawn!");
            }
            case "rtp" -> {
                long wait = (cooldown.getOrDefault(p.getUniqueId(), 0L) - System.currentTimeMillis()) / 1000;
                if (wait > 0) { p.sendMessage("§cBitte warte noch " + wait + " Sekunden."); return true; }
                search(p, loc -> {
                    p.teleportAsync(loc);
                    cooldown.put(p.getUniqueId(),
                            System.currentTimeMillis() + getConfig().getLong("rtp-wartezeit-sekunden") * 1000);
                    p.sendMessage("§aTeleportiert zu X " + loc.getBlockX() + " Z " + loc.getBlockZ());
                });
            }
            case "rtpq" -> queue(p);
        }
        return true;
    }

    private void queue(Player p) {
        UUID id = p.getUniqueId();
        if (id.equals(waiting)) { waiting = null; p.sendMessage("§eWarteschlange verlassen."); return; }
        if (searching.contains(id)) return;
        Player other = waiting == null ? null : Bukkit.getPlayer(waiting);
        if (other == null) {
            waiting = id;
            Bukkit.broadcastMessage("§d" + p.getName() + " §7wartet in der RTP-Queue. §d/rtpq §7zum Mitmachen!");
            return;
        }
        waiting = null;
        searching.add(other.getUniqueId());
        search(p, loc -> {
            searching.remove(other.getUniqueId());
            if (!other.isOnline()) { p.sendMessage("§cDein Gegner ist offline gegangen."); return; }
            p.teleportAsync(loc);
            // der zweite Spieler landet ein paar Bloecke daneben
            Location near = loc.clone().add(5, 0, 0);
            Block ground = near.getWorld().getHighestBlockAt(near);
            if (safe(ground)) near.setY(ground.getY() + 1);
            else near = loc;
            other.teleportAsync(near);
            p.sendMessage("§aGegner: " + other.getName());
            other.sendMessage("§aGegner: " + p.getName());
        }, () -> searching.remove(other.getUniqueId()));
    }

    private void search(Player p, Consumer<Location> found) { search(p, found, () -> { }); }

    private void search(Player p, Consumer<Location> found, Runnable failed) {
        World w = Bukkit.getWorld(getConfig().getString("rtp-welt", "world"));
        if (w == null || !searching.add(p.getUniqueId())) {
            if (w == null) p.sendMessage("§cDie RTP-Welt wurde nicht gefunden (config.yml).");
            failed.run();
            return;
        }
        p.sendMessage("§7Suche einen sicheren Ort...");
        attempt(p, w, 30, found, failed);
    }

    private void attempt(Player p, World w, int tries, Consumer<Location> found, Runnable failed) {
        if (tries == 0 || !p.isOnline()) {
            searching.remove(p.getUniqueId());
            failed.run();
            p.sendMessage("§cKein sicherer Ort gefunden, versuche es nochmal.");
            return;
        }
        int r = Math.max(1, getConfig().getInt("rtp-radius", 10000));
        int x = ThreadLocalRandom.current().nextInt(-r, r + 1);
        int z = ThreadLocalRandom.current().nextInt(-r, r + 1);
        // Chunk im Hintergrund laden, damit der Server nicht laggt
        w.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> {
            Block ground = w.getHighestBlockAt(x, z);
            Location loc = ground.getLocation().add(0.5, 1, 0.5);
            if (safe(ground) && w.getWorldBorder().isInside(loc)) {
                searching.remove(p.getUniqueId());
                if (p.isOnline()) found.accept(loc);
                else failed.run();
            } else attempt(p, w, tries - 1, found, failed);
        });
    }

    private static boolean safe(Block ground) {
        Material m = ground.getType();
        return m.isSolid() && m != Material.MAGMA_BLOCK && m != Material.CACTUS && !m.name().endsWith("_LEAVES")
                && ground.getRelative(0, 1, 0).isPassable() && !ground.getRelative(0, 1, 0).isLiquid()
                && ground.getRelative(0, 2, 0).isPassable();
    }
}
