package de.ryze;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

public class RyzeSpawn extends JavaPlugin implements Listener {

    private enum Dim {
        OVERWORLD("§aOverworld", Material.GRASS_BLOCK, World.Environment.NORMAL, 11,
                "rtp-welt", "world", "rtp-radius", 10000),
        NETHER("§cNether", Material.NETHERRACK, World.Environment.NETHER, 13,
                "nether-welt", "world_nether", "nether-radius", 3000),
        END("§5End", Material.END_STONE, World.Environment.THE_END, 15,
                "end-welt", "world_the_end", "end-radius", 5000);

        final String title, worldKey, worldDefault, radiusKey;
        final Material icon;
        final World.Environment env;
        final int slot, radiusDefault;

        Dim(String title, Material icon, World.Environment env, int slot,
            String worldKey, String worldDefault, String radiusKey, int radiusDefault) {
            this.title = title;
            this.icon = icon;
            this.env = env;
            this.slot = slot;
            this.worldKey = worldKey;
            this.worldDefault = worldDefault;
            this.radiusKey = radiusKey;
            this.radiusDefault = radiusDefault;
        }
    }

    /** Erkennt unsere Menues wieder. */
    private static final class Menu implements InventoryHolder {
        final boolean queue;
        Inventory inventory;

        Menu(boolean queue) { this.queue = queue; }

        @Override
        public Inventory getInventory() { return inventory; }
    }

    private static final int POOL_SIZE = 3; // vorbereitete Orte pro Dimension

    private final Map<Dim, Deque<Location>> pool = new EnumMap<>(Dim.class);
    private final Set<Dim> filling = EnumSet.noneOf(Dim.class);
    private final Map<Dim, UUID> waiting = new EnumMap<>(Dim.class); // Warteschlange
    private final Set<UUID> searching = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        for (Dim d : Dim.values()) pool.put(d, new ArrayDeque<>());
        getServer().getPluginManager().registerEvents(this, this);
        // sichere Orte im Voraus suchen, damit /rtp sofort geht
        getServer().getScheduler().runTaskTimer(this, this::fill, 40, 20);
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) {
        waiting.values().remove(e.getPlayer().getUniqueId());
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
            case "rtp", "rtpq" -> {
                boolean queue = cmd.getName().equals("rtpq");
                Dim d = args.length > 0 ? parse(args[0]) : null;
                if (d == null) open(p, queue);
                else if (queue) queue(p, d);
                else rtp(p, d);
            }
        }
        return true;
    }

    private static Dim parse(String s) {
        return switch (s.toLowerCase(Locale.ROOT)) {
            case "overworld", "world" -> Dim.OVERWORLD;
            case "nether" -> Dim.NETHER;
            case "end" -> Dim.END;
            default -> null;
        };
    }

    // ---------- Menue ----------

    private void open(Player p, boolean queue) {
        Menu menu = new Menu(queue);
        menu.inventory = Bukkit.createInventory(menu, 27, queue ? "§8RTP Queue" : "§8Random Teleport");
        for (Dim d : Dim.values()) {
            ItemStack item = new ItemStack(d.icon);
            ItemMeta meta = item.getItemMeta();
            meta.setDisplayName(d.title);
            List<String> lore = new ArrayList<>();
            if (!queue) lore.add("§7Klick zum Teleportieren");
            else {
                UUID id = waiting.get(d);
                Player other = id == null ? null : Bukkit.getPlayer(id);
                if (other == null) lore.add("§7Niemand wartet");
                else lore.add("§e" + other.getName() + " §7wartet");
                lore.add(p.getUniqueId().equals(id) ? "§cKlick zum Verlassen" : "§7Klick zum Beitreten");
            }
            meta.setLore(lore);
            item.setItemMeta(meta);
            menu.inventory.setItem(d.slot, item);
        }
        p.openInventory(menu.inventory);
    }

    @EventHandler
    public void click(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        for (Dim d : Dim.values()) {
            if (e.getRawSlot() != d.slot) continue;
            getServer().getScheduler().runTask(this, () -> {
                p.closeInventory();
                if (menu.queue) queue(p, d);
                else rtp(p, d);
            });
        }
    }

    @EventHandler
    public void drag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ---------- Teleport ----------

    private void rtp(Player p, Dim d) {
        UUID id = p.getUniqueId();
        if (!searching.add(id)) return;
        take(d, loc -> {
            searching.remove(id);
            if (!p.isOnline()) return;
            if (loc == null) { p.sendMessage("§cKein sicherer Ort gefunden, versuche es nochmal."); return; }
            teleport(p, loc);
            p.sendMessage("§aTeleportiert: " + d.title + " §7X " + loc.getBlockX() + " Z " + loc.getBlockZ());
        });
    }

    private void queue(Player p, Dim d) {
        UUID id = p.getUniqueId();
        if (searching.contains(id)) return;
        if (id.equals(waiting.get(d))) {
            waiting.remove(d);
            p.sendMessage("§eWarteschlange verlassen.");
            return;
        }
        waiting.values().remove(id); // immer nur in einer Warteschlange

        UUID otherId = waiting.get(d);
        Player other = otherId == null ? null : Bukkit.getPlayer(otherId);
        if (other == null) {
            waiting.put(d, id);
            Bukkit.broadcastMessage("§d" + p.getName() + " §7wartet in der RTP-Queue (" + d.title
                    + "§7). §d/rtpq §7zum Mitmachen!");
            return;
        }
        waiting.remove(d);
        searching.add(id);
        searching.add(otherId);
        take(d, loc -> {
            searching.remove(id);
            searching.remove(otherId);
            if (!p.isOnline() || !other.isOnline()) {
                Player left = p.isOnline() ? p : other;
                if (left.isOnline()) left.sendMessage("§cDein Gegner ist offline gegangen.");
                return;
            }
            if (loc == null) {
                p.sendMessage("§cKein sicherer Ort gefunden, versuche es nochmal.");
                other.sendMessage("§cKein sicherer Ort gefunden, versuche es nochmal.");
                return;
            }
            teleport(other, loc);
            teleport(p, beside(loc));
            p.sendMessage("§aGegner: " + other.getName());
            other.sendMessage("§aGegner: " + p.getName());
        });
    }

    private void teleport(Player p, Location loc) {
        p.leaveVehicle();
        p.setFallDistance(0);
        p.teleportAsync(loc);
    }

    /** Sicherer Platz ein paar Bloecke daneben, sonst derselbe Ort. */
    private Location beside(Location loc) {
        int[][] offsets = {{3, 0}, {-3, 0}, {0, 3}, {0, -3}, {2, 0}, {-2, 0}, {0, 2}, {0, -2}};
        for (int[] o : offsets) {
            for (int dy = 1; dy >= -2; dy--) {
                Location near = loc.clone().add(o[0], dy, o[1]);
                if (safe(near.getBlock().getRelative(0, -1, 0))) return near;
            }
        }
        return loc;
    }

    // ---------- Orte suchen ----------

    private World world(Dim d) {
        World w = Bukkit.getWorld(getConfig().getString(d.worldKey, d.worldDefault));
        if (w != null) return w;
        for (World other : Bukkit.getWorlds())
            if (other.getEnvironment() == d.env) return other;
        return null;
    }

    private void fill() {
        for (Dim d : Dim.values()) {
            World w = world(d);
            if (w == null || pool.get(d).size() >= POOL_SIZE || !filling.add(d)) continue;
            find(d, w, 20, loc -> {
                filling.remove(d);
                if (loc != null) pool.get(d).add(loc);
            });
        }
    }

    /** Nimmt einen vorbereiteten Ort, sonst wird sofort gesucht. Liefert null, wenn nichts geht. */
    private void take(Dim d, Consumer<Location> result) {
        Location ready = pool.get(d).poll();
        if (ready == null) {
            World w = world(d);
            if (w == null) result.accept(null);
            else find(d, w, 60, result);
            return;
        }
        ready.getWorld().getChunkAtAsync(ready.getBlockX() >> 4, ready.getBlockZ() >> 4)
                .whenComplete((chunk, error) -> {
                    // inzwischen koennte dort jemand etwas veraendert haben
                    if (error == null && safe(ready.getBlock().getRelative(0, -1, 0))) result.accept(ready);
                    else take(d, result);
                });
    }

    private void find(Dim d, World w, int tries, Consumer<Location> result) {
        if (tries <= 0) { result.accept(null); return; }
        int r = Math.max(1, getConfig().getInt(d.radiusKey, d.radiusDefault));
        int x = ThreadLocalRandom.current().nextInt(-r, r + 1);
        int z = ThreadLocalRandom.current().nextInt(-r, r + 1);
        // im End die Hauptinsel mit dem Drachen auslassen
        if (d == Dim.END && r > 1500 && Math.abs(x) < 1000 && Math.abs(z) < 1000) x = x < 0 ? x - 1000 : x + 1000;
        int fx = x;
        // Chunk im Hintergrund laden, damit der Server nicht laggt
        w.getChunkAtAsync(fx >> 4, z >> 4).whenComplete((chunk, error) -> {
            Block ground = error == null ? ground(d, w, fx, z) : null;
            Location loc = ground == null ? null : ground.getLocation().add(0.5, 1, 0.5);
            if (loc != null && w.getWorldBorder().isInside(loc)) result.accept(loc);
            else find(d, w, tries - 1, result);
        });
    }

    private static Block ground(Dim d, World w, int x, int z) {
        if (d != Dim.NETHER) {
            Block b = w.getHighestBlockAt(x, z);
            return safe(b) ? b : null;
        }
        // Nether: unter dem Bedrock-Dach suchen
        for (int y = 110; y >= 32; y--) {
            Block b = w.getBlockAt(x, y, z);
            if (safe(b)) return b;
        }
        return null;
    }

    private static boolean safe(Block ground) {
        Material m = ground.getType();
        return m.isSolid() && m != Material.MAGMA_BLOCK && m != Material.CACTUS && m != Material.BEDROCK
                && !m.name().endsWith("_LEAVES")
                && free(ground.getRelative(0, 1, 0)) && free(ground.getRelative(0, 2, 0));
    }

    private static boolean free(Block b) {
        Material m = b.getType();
        return b.isPassable() && !b.isLiquid() && m != Material.FIRE && m != Material.SOUL_FIRE
                && m != Material.POWDER_SNOW && m != Material.SWEET_BERRY_BUSH;
    }
}
