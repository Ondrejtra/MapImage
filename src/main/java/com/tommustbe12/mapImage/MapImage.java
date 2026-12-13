package com.tommustbe12.mapImage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapView;
import org.bukkit.map.MapRenderer;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.StringUtil;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class MapImage extends JavaPlugin implements CommandExecutor {

    private FileConfiguration config;
    private File dataFile;
    private final Map<String, ImageEntry> images = new LinkedHashMap<>();
    private final List<Integer> deletedMaps = new ArrayList<>();
    private boolean dataLoaded;
    private final Queue<Runnable> mapQueue = new ConcurrentLinkedQueue<>();
    private final Set<String> pendingAliases = ConcurrentHashMap.newKeySet();
    private int[] maxSize;
    private int[] maxSourceDimensions;
    private int maxSourceMegabytes;
    private long dataVersion;
    private long writtenDataVersion;
    private int maxConcurrentLoads;
    private int loadQueueSize;
    private int activeLoads;
    private int queuedPlayerLoads;
    private final Queue<LoadJob> waitingLoads = new ArrayDeque<>();

    private static final int TILE_SIZE = 128;
    private static final int MAPS_PER_TICK = 2;
    private static final int LIST_PAGE_SIZE = 10;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int SIZE_SUGGESTION_LIMIT = 4;
    private static final int LOCAL_SUGGESTION_DEPTH = 4;
    private static final int DELETED_MAPS_WARNING = 500;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static final Pattern ALIAS_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern SIZE_PATTERN = Pattern.compile("(\\d+)x(\\d+)");

    private static final List<String> IMAGE_EXTENSIONS = Arrays.asList(
            ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp"
    );

    @Override
    public void onEnable() {
        this.getCommand("mapimage").setExecutor(this);
        saveDefaultConfig();
        if (!configReadable()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        config = getConfig();
        config.options().copyDefaults(true);
        saveConfigSafely();
        maxSize = readLimit("max-size");
        maxSourceDimensions = readLimit("max-source-dimensions");
        maxSourceMegabytes = readCount("max-source-size", 0);
        maxConcurrentLoads = readCount("max-concurrent-creations", 1);
        loadQueueSize = readCount("creation-queue-size", 0);
        if (maxSize[0] == 0) getLogger().warning("max-size is disabled, players can create images of any size.");
        if (maxSourceDimensions[0] == 0) getLogger().warning("max-source-dimensions is disabled, source images of any dimensions are accepted.");
        if (maxSourceMegabytes == 0) getLogger().warning("max-source-size is disabled, source images of any file size are accepted.");

        dataFile = new File(getDataFolder(), "images.json");
        if (!loadData()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        dataLoaded = true;
        migrateLegacyMaps();

        Bukkit.getScheduler().runTaskTimer(this, () -> {
            try {
                for (int i = 0; i < MAPS_PER_TICK; i++) {
                    Runnable job = mapQueue.poll();
                    if (job == null) break;
                    try {
                        job.run();
                    } catch (Throwable t) {
                        getLogger().log(Level.SEVERE, "Exception while running queued map job", t);
                    }
                }
            } catch (Throwable t) {
                getLogger().log(Level.SEVERE, "Map queue processor failed", t);
            }
        }, 1L, 1L);

        restoreImages();
    }

    @Override
    public void onDisable() {
        if (dataLoaded) saveDataNow();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use this command.");
            return true;
        }

        if (args.length < 1) {
            sendUsage(player);
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "create" -> {
                if (hasPermission(player, "mapimage.create", true)) handleCreate(player, args, "url");
            }
            case "local" -> {
                if (hasPermission(player, "mapimage.local", false)) handleCreate(player, args, "local");
            }
            case "get" -> {
                if (hasPermission(player, "mapimage.get", true)) handleGet(player, args);
            }
            case "list" -> {
                if (hasPermission(player, "mapimage.get", true)) handleList(player, args);
            }
            case "delete" -> {
                if (canManageOwn(player) || player.hasPermission("mapimage.delete.others")) {
                    handleDelete(player, args);
                } else {
                    player.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
                }
            }
            case "refresh" -> {
                if (canManageOwn(player) || player.hasPermission("mapimage.refresh.others")) {
                    handleRefresh(player, args);
                } else {
                    player.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
                }
            }
            case "refresh-all" -> {
                if (player.hasPermission("mapimage.refresh.others")) {
                    handleRefreshAll(player, args);
                } else {
                    player.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
                }
            }
            default -> sendUsage(player);
        }
        return true;
    }

    private boolean hasPermission(Player player, String permission, boolean allowedForEveryone) {
        if (canUse(player, permission, allowedForEveryone)) return true;
        player.sendMessage(ChatColor.RED + "You don't have permission to use this command.");
        return false;
    }

    private boolean canUse(Player player, String permission, boolean allowedForEveryone) {
        return (allowedForEveryone && config.getBoolean("allow-everyone")) || player.hasPermission(permission);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || args.length == 0) return Collections.emptyList();
        String token = args[args.length - 1];
        if (args.length == 1) {
            List<String> subcommands = new ArrayList<>();
            if (canUse(player, "mapimage.create", true)) subcommands.add("create");
            if (canUse(player, "mapimage.local", false)) subcommands.add("local");
            if (canUse(player, "mapimage.get", true)) {
                subcommands.add("get");
                subcommands.add("list");
            }
            if (canManageOwn(player) || player.hasPermission("mapimage.delete.others")) subcommands.add("delete");
            if (canManageOwn(player) || player.hasPermission("mapimage.refresh.others")) subcommands.add("refresh");
            if (player.hasPermission("mapimage.refresh.others")) subcommands.add("refresh-all");
            return StringUtil.copyPartialMatches(token, subcommands, new ArrayList<>());
        }

        List<String> options = new ArrayList<>();
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create" -> {
                if (!canUse(player, "mapimage.create", true)) break;
                if (args.length == 2) options.addAll(List.of("https://", "http://"));
                if (args.length == 3) options.addAll(sizeSuggestions());
                if (args.length == 4) addAliasSuggestion(options, args[1]);
            }
            case "local" -> {
                if (!canUse(player, "mapimage.local", false)) break;
                if (args.length == 2) options.addAll(localImageNames());
                if (args.length == 3) options.addAll(sizeSuggestions());
                if (args.length == 4) addAliasSuggestion(options, args[1]);
            }
            case "get" -> {
                if (args.length == 2 && canUse(player, "mapimage.get", true)) options.addAll(imageAliases(null));
            }
            case "list" -> {
                if (args.length == 2 && canUse(player, "mapimage.get", true)) {
                    int pages = (imageAliases(null).size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE;
                    for (int page = 1; page <= pages; page++) options.add(String.valueOf(page));
                }
            }
            case "delete" -> {
                if (args.length != 2) break;
                if (player.hasPermission("mapimage.delete.others")) options.addAll(imageAliases(null));
                else if (canManageOwn(player)) options.addAll(imageAliases(player.getUniqueId()));
            }
            case "refresh" -> {
                if (args.length != 2) break;
                if (player.hasPermission("mapimage.refresh.others")) options.addAll(imageAliases(null));
                else if (canManageOwn(player)) options.addAll(imageAliases(player.getUniqueId()));
            }
            default -> {
            }
        }
        return StringUtil.copyPartialMatches(token, options, new ArrayList<>());
    }

    private List<String> sizeSuggestions() {
        int maxRows = maxSize[0] > 0 ? maxSize[0] : SIZE_SUGGESTION_LIMIT;
        int maxCols = maxSize[1] > 0 ? maxSize[1] : SIZE_SUGGESTION_LIMIT;
        List<String> sizes = new ArrayList<>();
        for (int rows = 1; rows <= maxRows; rows++) {
            for (int cols = 1; cols <= maxCols; cols++) sizes.add(rows + "x" + cols);
        }
        return sizes;
    }

    private void addAliasSuggestion(List<String> options, String input) {
        String name = imageName(input);
        if (!name.isEmpty()) options.add(uniqueAlias(name));
    }

    private List<String> imageAliases(UUID author) {
        List<String> aliases = new ArrayList<>();
        for (ImageEntry entry : images.values()) {
            if (author == null || author.equals(entry.author())) aliases.add(entry.alias());
        }
        aliases.sort(null);
        return aliases;
    }

    private List<String> localImageNames() {
        Path folder = getDataFolder().toPath();
        if (!Files.isDirectory(folder)) return Collections.emptyList();
        try (Stream<Path> files = Files.walk(folder, LOCAL_SUGGESTION_DEPTH)) {
            return files.filter(Files::isRegularFile)
                    .filter(file -> IMAGE_EXTENSIONS.stream().anyMatch(file.getFileName().toString().toLowerCase(Locale.ROOT)::endsWith))
                    .map(file -> folder.relativize(file).toString().replace(File.separatorChar, '/'))
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException | UncheckedIOException e) {
            return Collections.emptyList();
        }
    }

    private boolean canManageOwn(Player player) {
        return config.getBoolean("allow-everyone") || player.hasPermission("mapimage.create") || player.hasPermission("mapimage.local");
    }

    private void sendUsage(Player player) {
        player.sendMessage(ChatColor.RED + "Usage:");
        player.sendMessage(ChatColor.RED + "/mapimage create <url> [rowsxcols] [alias]");
        player.sendMessage(ChatColor.RED + "/mapimage local <filename> [rowsxcols] [alias]");
        player.sendMessage(ChatColor.RED + "/mapimage get <alias>");
        player.sendMessage(ChatColor.RED + "/mapimage list [page]");
        player.sendMessage(ChatColor.RED + "/mapimage delete <alias>");
        player.sendMessage(ChatColor.RED + "/mapimage refresh <alias>");
        player.sendMessage(ChatColor.RED + "/mapimage refresh-all");
    }

    private void handleDelete(Player player, String[] args) {
        if (args.length != 2) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage delete <alias>");
            return;
        }
        ImageEntry entry = readImage(args[1].toLowerCase(Locale.ROOT));
        if (entry == null) {
            player.sendMessage(ChatColor.RED + "No image with alias '" + args[1] + "'.");
            return;
        }
        boolean own = player.getUniqueId().equals(entry.author());
        if (!player.hasPermission("mapimage.delete.others") && !(own && canManageOwn(player))) {
            player.sendMessage(ChatColor.RED + (own ? "You don't have permission to use this command." : "You can only delete images you created."));
            return;
        }

        for (int mapId : entry.mapIds()) {
            if (mapId < 0) continue;
            blankMap(mapId);
            deletedMaps.add(mapId);
        }
        images.remove(entry.alias());
        cacheFile(entry.alias()).delete();
        saveData();
        player.sendMessage(ChatColor.GREEN + "Deleted image '" + entry.alias() + "'.");
    }

    private void blankMap(int mapId) {
        MapView mapView = Bukkit.getMap(mapId);
        if (mapView == null) return;
        mapView.getRenderers().forEach(mapView::removeRenderer);
        mapView.addRenderer(new BlankRenderer());
        mapView.setLocked(true);
    }

    private void handleList(Player player, String[] args) {
        if (args.length > 2) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage list [page]");
            return;
        }
        int page = 1;
        if (args.length == 2) {
            try {
                page = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                page = 0;
            }
            if (page < 1) {
                player.sendMessage(ChatColor.RED + "Invalid page '" + args[1] + "'.");
                return;
            }
        }

        List<String> aliases = new ArrayList<>(images.keySet());
        if (aliases.isEmpty()) {
            player.sendMessage(ChatColor.YELLOW + "There are no images.");
            return;
        }
        aliases.sort(String.CASE_INSENSITIVE_ORDER);

        int pages = (aliases.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE;
        if (page > pages) {
            player.sendMessage(ChatColor.RED + "Page " + page + " does not exist. There " + (pages == 1 ? "is 1 page." : "are " + pages + " pages."));
            return;
        }

        player.sendMessage(ChatColor.GOLD + "Images (page " + page + "/" + pages + "):");
        int end = Math.min(page * LIST_PAGE_SIZE, aliases.size());
        for (int i = (page - 1) * LIST_PAGE_SIZE; i < end; i++) {
            ImageEntry entry = readImage(aliases.get(i));
            if (entry == null) continue;
            String authorName = entry.author() == null ? null : Bukkit.getOfflinePlayer(entry.author()).getName();
            player.sendMessage(ChatColor.YELLOW + entry.alias() + ChatColor.GRAY + " - " + entry.rows() + "x" + entry.cols()
                    + " - " + (authorName == null ? "unknown" : authorName));
        }
    }

    private void handleCreate(Player player, String[] args, String source) {
        boolean local = "local".equals(source);
        if (args.length < 2 || args.length > 4) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage " + args[0].toLowerCase() + " "
                    + (local ? "<filename>" : "<url>") + " [rowsxcols] [alias]");
            return;
        }

        String input = args[1];
        if (!local && !(input.startsWith("http://") || input.startsWith("https://"))) {
            player.sendMessage(ChatColor.RED + "The URL must start with http:// or https://");
            return;
        }

        int rows = 1, cols = 1;
        if (args.length >= 3) {
            int[] size = parseSize(args[2]);
            if (size == null) {
                player.sendMessage(ChatColor.RED + "Invalid size '" + args[2] + "'. Use rowsxcols, e.g. 2x3.");
                return;
            }
            rows = size[0];
            cols = size[1];
        }
        if (maxSize[0] > 0 && (rows > maxSize[0] || cols > maxSize[1])) {
            player.sendMessage(ChatColor.RED + "The maximum size is " + maxSize[0] + "x" + maxSize[1] + ".");
            return;
        }

        String alias;
        if (args.length >= 4) {
            alias = args[3].toLowerCase(Locale.ROOT);
            if (!ALIAS_PATTERN.matcher(alias).matches()) {
                player.sendMessage(ChatColor.RED + "Invalid alias. Use only letters, digits, _ and -.");
                return;
            }
            if (aliasTaken(alias)) {
                player.sendMessage(ChatColor.RED + "An image with alias '" + alias + "' already exists.");
                return;
            }
        } else {
            alias = uniqueAlias(defaultAliasBase(input));
        }
        pendingAliases.add(alias);

        final int finalRows = rows;
        final int finalCols = cols;
        final String finalAlias = alias;
        final UUID author = player.getUniqueId();
        final World world = player.getWorld();

        LoadResult result = submitLoad(() -> {
            try {
                BufferedImage original;
                String location;
                if (local) {
                    File imageFile = resolveLocalFile(input);
                    if (imageFile == null) {
                        player.sendMessage(ChatColor.RED + "Could not find image file '" + input + "' in the plugin data folder.");
                        player.sendMessage(ChatColor.YELLOW + "Supported formats: .png .jpg .jpeg .gif .bmp .webp");
                        pendingAliases.remove(finalAlias);
                        return;
                    }
                    location = getDataFolder().toPath().relativize(imageFile.toPath()).toString().replace(File.separatorChar, '/');
                    original = loadImageFile(imageFile);
                } else {
                    location = input;
                    original = loadImageUrl(input);
                }
                if (original == null) {
                    player.sendMessage(ChatColor.RED + "The file is not a readable image.");
                    getLogger().warning("Could not load " + location + " for new image '" + finalAlias + "': not a readable image.");
                    pendingAliases.remove(finalAlias);
                    return;
                }

                byte[][] tiles = sliceTiles(original, finalRows, finalCols);
                writeCache(finalAlias, tiles);
                queueMapCreation(player, world, new ImageEntry(finalAlias, source, location,
                        finalRows, finalCols, null, author), tiles);
                player.sendMessage(ChatColor.GREEN + "Queued map image creation: " + finalRows + "x" + finalCols);
            } catch (Exception e) {
                pendingAliases.remove(finalAlias);
                player.sendMessage(ChatColor.RED + (e instanceof ImageLoadException ? e.getMessage() : "The file is not a readable image."));
                getLogger().log(Level.WARNING, "Error processing image: " + input, e);
            }
        }, true);
        if (result == LoadResult.QUEUED) {
            player.sendMessage(ChatColor.YELLOW + "The server is busy, your image is queued.");
        } else if (result == LoadResult.DENIED) {
            pendingAliases.remove(alias);
            player.sendMessage(ChatColor.RED + "The server is busy, try again later.");
        }
    }

    private synchronized LoadResult submitLoad(Runnable job, boolean fromPlayer) {
        if (activeLoads < maxConcurrentLoads) {
            activeLoads++;
            runLoad(job);
            return LoadResult.STARTED;
        }
        if (fromPlayer) {
            if (queuedPlayerLoads >= loadQueueSize) return LoadResult.DENIED;
            queuedPlayerLoads++;
        }
        waitingLoads.add(new LoadJob(job, fromPlayer));
        return LoadResult.QUEUED;
    }

    private void runLoad(Runnable job) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                job.run();
            } finally {
                finishLoad();
            }
        });
    }

    private synchronized void finishLoad() {
        LoadJob next = waitingLoads.poll();
        if (next == null) {
            activeLoads--;
            return;
        }
        if (next.fromPlayer()) queuedPlayerLoads--;
        runLoad(next.job());
    }

    private void queueMapCreation(Player player, World world, ImageEntry template, byte[][] tiles) {
        List<Integer> mapIds = new ArrayList<>();
        for (int i = 0; i < tiles.length; i++) mapIds.add(-1);
        int[] remaining = {tiles.length};

        for (int i = 0; i < tiles.length; i++) {
            final int index = i;
            mapQueue.add(() -> {
                try {
                    MapView mapView = Bukkit.createMap(world);
                    mapView.getRenderers().forEach(mapView::removeRenderer);
                    mapView.addRenderer(new PersistentRenderer(tiles[index]));
                    try {
                        mapView.setUnlimitedTracking(true);
                        mapView.setTrackingPosition(false);
                    } catch (Throwable ignored) {}
                    mapIds.set(index, mapView.getId());
                    if (player.isOnline()) giveItem(player, createMapItem(mapView));
                } catch (Throwable t) {
                    getLogger().log(Level.SEVERE, "Failed to create map on main thread", t);
                } finally {
                    if (--remaining[0] == 0) {
                        saveImage(new ImageEntry(template.alias(), template.source(), template.location(),
                                template.rows(), template.cols(), mapIds, template.author()));
                        saveData();
                        pendingAliases.remove(template.alias());
                        player.sendMessage(ChatColor.GREEN + "Created image '" + template.alias() + "'.");
                    }
                }
            });
        }
    }

    private void handleGet(Player player, String[] args) {
        if (args.length != 2) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage get <alias>");
            return;
        }
        ImageEntry entry = readImage(args[1].toLowerCase(Locale.ROOT));
        if (entry == null) {
            player.sendMessage(ChatColor.RED + "No image with alias '" + args[1] + "'.");
            return;
        }
        for (int mapId : entry.mapIds()) {
            if (mapId < 0) continue;
            MapView view = Bukkit.getMap(mapId);
            if (view == null) continue;
            giveItem(player, createMapItem(view));
        }
        player.sendMessage(ChatColor.GREEN + "Gave you image '" + entry.alias() + "' ("
                + entry.rows() + "x" + entry.cols() + ").");
    }

    private void restoreImages() {
        if (deletedMaps.size() > DELETED_MAPS_WARNING) {
            getLogger().warning(deletedMaps.size() + " deleted maps are kept blank, which delays rendering images on startup. "
                    + "To prune them, stop the server and remove entries from 'deleted-maps' in images.json; "
                    + "removed maps that still exist in the world may show their old map contents instead of staying blank.");
        }
        for (int mapId : deletedMaps) {
            mapQueue.add(() -> blankMap(mapId));
        }

        List<ImageEntry> entries = new ArrayList<>(images.values());

        boolean refetch = config.getBoolean("refetch-on-startup");
        for (ImageEntry entry : entries) {
            submitLoad(() -> restoreImage(entry, refetch), false);
        }
    }

    private void handleRefresh(Player player, String[] args) {
        if (args.length != 2) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage refresh <alias>");
            return;
        }
        ImageEntry entry = readImage(args[1].toLowerCase(Locale.ROOT));
        if (entry == null) {
            player.sendMessage(ChatColor.RED + "No image with alias '" + args[1] + "'.");
            return;
        }
        boolean own = player.getUniqueId().equals(entry.author());
        if (!player.hasPermission("mapimage.refresh.others") && !(own && canManageOwn(player))) {
            player.sendMessage(ChatColor.RED + (own ? "You don't have permission to use this command." : "You can only refresh images you created."));
            return;
        }
        refreshImages(player, List.of(entry));
    }

    private void handleRefreshAll(Player player, String[] args) {
        if (args.length != 1) {
            player.sendMessage(ChatColor.RED + "Usage: /mapimage refresh-all");
            return;
        }
        if (images.isEmpty()) {
            player.sendMessage(ChatColor.YELLOW + "There are no images.");
            return;
        }
        player.sendMessage(ChatColor.YELLOW + "Refreshing " + images.size() + " images.");
        refreshImages(player, new ArrayList<>(images.values()));
    }

    private void refreshImages(Player player, List<ImageEntry> entries) {
        AtomicInteger remaining = new AtomicInteger(entries.size());
        AtomicInteger refreshed = new AtomicInteger();
        Runnable finish = () -> {
            if (remaining.decrementAndGet() > 0 || entries.size() == 1) return;
            player.sendMessage(ChatColor.GREEN + "Refreshed " + refreshed.get() + " of " + entries.size() + " images.");
        };
        for (ImageEntry entry : entries) {
            LoadResult result = submitLoad(() -> {
                try {
                    BufferedImage original = loadImage(entry);
                    if (original == null) throw new ImageLoadException("File not found or not a readable image.");
                    byte[][] tiles = sliceTiles(original, entry.rows(), entry.cols());
                    mapQueue.add(() -> {
                        if (applyRestoredImage(entry, tiles, true)) {
                            refreshed.incrementAndGet();
                            if (entries.size() == 1) player.sendMessage(ChatColor.GREEN + "Refreshed image '" + entry.alias() + "'.");
                        } else if (entries.size() == 1) {
                            player.sendMessage(ChatColor.RED + "Image '" + entry.alias() + "' was deleted or replaced while refreshing.");
                        }
                        finish.run();
                    });
                } catch (Exception e) {
                    getLogger().log(Level.WARNING, "Could not refresh image '" + entry.alias() + "' from " + entry.location()
                            + ", its maps keep their current pixels.", e);
                    player.sendMessage(ChatColor.RED + "Could not refresh image '" + entry.alias() + "': "
                            + (e instanceof ImageLoadException ? e.getMessage() : "The file is not a readable image."));
                    finish.run();
                }
            }, false);
            if (result == LoadResult.QUEUED && entries.size() == 1) {
                player.sendMessage(ChatColor.YELLOW + "The server is busy, your refresh is queued.");
            }
        }
    }

    private void restoreImage(ImageEntry entry, boolean refetch) {
        try {
            byte[][] tiles = refetch ? null : readCache(entry);
            boolean loaded = false;
            if (tiles == null) {
                BufferedImage original = null;
                IOException error = null;
                try {
                    original = loadImage(entry);
                } catch (IOException e) {
                    error = e;
                }
                if (original != null) {
                    tiles = sliceTiles(original, entry.rows(), entry.cols());
                    loaded = true;
                } else {
                    if (refetch) tiles = readCache(entry);
                    getLogger().log(Level.WARNING, "Could not load " + entry.location() + " for image '" + entry.alias() + "'"
                            + (error == null ? " (file not found or not a readable image)" : "")
                            + (tiles != null ? ", using cached pixels." : ", its maps stay blank."), error);
                }
            }
            if (tiles == null) return;
            byte[][] restoredTiles = tiles;
            boolean updateCache = loaded;
            mapQueue.add(() -> applyRestoredImage(entry, restoredTiles, updateCache));
        } catch (Exception e) {
            getLogger().log(Level.WARNING, "Failed to re-render image '" + entry.alias() + "'", e);
        }
    }

    private boolean applyRestoredImage(ImageEntry entry, byte[][] tiles, boolean updateCache) {
        ImageEntry current = readImage(entry.alias());
        if (current == null || !current.mapIds().equals(entry.mapIds())) return false;
        if (updateCache) writeCache(entry.alias(), tiles);
        for (int i = 0; i < tiles.length && i < entry.mapIds().size(); i++) {
            int mapId = entry.mapIds().get(i);
            if (mapId >= 0) applyRendererToExistingMap(mapId, tiles[i]);
        }
        return true;
    }

    private File cacheFile(String alias) {
        return new File(new File(getDataFolder(), "cache"), alias + ".imap.bin");
    }

    private void writeCache(String alias, byte[][] tiles) {
        int tileBytes = TILE_SIZE * TILE_SIZE;
        byte[] all = new byte[tiles.length * tileBytes];
        for (int i = 0; i < tiles.length; i++) System.arraycopy(tiles[i], 0, all, i * tileBytes, tileBytes);
        try {
            writeAtomically(cacheFile(alias).toPath(), all);
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Failed to write cache for image '" + alias + "'", e);
        }
    }

    private byte[][] readCache(ImageEntry entry) {
        File file = cacheFile(entry.alias());
        int tileBytes = TILE_SIZE * TILE_SIZE;
        int count = entry.rows() * entry.cols();
        if (!file.isFile() || file.length() != (long) count * tileBytes) return null;
        try {
            byte[] all = Files.readAllBytes(file.toPath());
            byte[][] tiles = new byte[count][];
            for (int i = 0; i < count; i++) {
                tiles[i] = Arrays.copyOfRange(all, i * tileBytes, (i + 1) * tileBytes);
            }
            return tiles;
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "Failed to read cache for image '" + entry.alias() + "'", e);
            return null;
        }
    }

    private BufferedImage loadImage(ImageEntry entry) throws IOException {
        if ("local".equals(entry.source())) {
            File imageFile = resolveLocalFile(entry.location());
            return imageFile == null ? null : loadImageFile(imageFile);
        }
        return loadImageUrl(entry.location());
    }

    private BufferedImage loadImageFile(File file) throws IOException {
        if (maxSourceMegabytes > 0 && file.length() > maxSourceMegabytes * 1024L * 1024L) {
            throw new ImageLoadException("The image is larger than the " + maxSourceMegabytes + " MB limit.");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(file)) {
            return decodeImage(input);
        }
    }

    private BufferedImage loadImageUrl(String url) throws IOException {
        InputStream source;
        long expectedBytes;
        try {
            URLConnection connection = new URL(url).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            source = connection.getInputStream();
            expectedBytes = connection.getContentLengthLong();
        } catch (IOException e) {
            throw new ImageLoadException("Failed to download the image.", e);
        }
        DownloadStream download = new DownloadStream(source, expectedBytes, maxSourceMegabytes * 1024L * 1024L, maxSourceMegabytes);
        try (download; ImageInputStream input = new MemoryCacheImageInputStream(download)) {
            BufferedImage image = decodeImage(input);
            if (download.failure != null) throw download.failure;
            return image;
        } catch (IOException e) {
            if (download.failure != null) throw download.failure;
            throw e;
        }
    }

    private BufferedImage decodeImage(ImageInputStream input) throws IOException {
        Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
        if (!readers.hasNext()) return null;
        ImageReader reader = readers.next();
        try {
            reader.setInput(input, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (maxSourceDimensions[0] > 0 && (height > maxSourceDimensions[0] || width > maxSourceDimensions[1])) {
                throw new ImageLoadException("The image is " + height + "x" + width + " px, larger than the "
                        + maxSourceDimensions[0] + "x" + maxSourceDimensions[1] + " px limit.");
            }
            return reader.read(0);
        } finally {
            reader.dispose();
        }
    }

    private byte[][] sliceTiles(BufferedImage original, int rows, int cols) {
        int fullW = cols * TILE_SIZE;
        int fullH = rows * TILE_SIZE;
        BufferedImage scaled = new BufferedImage(fullW, fullH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(original, 0, 0, fullW, fullH, null);
        g.dispose();
        original.flush();

        int[] argb = scaled.getRGB(0, 0, fullW, fullH, null, 0, fullW);
        scaled.flush();

        byte[][] tiles = new byte[rows * cols][];
        for (int tileY = 0; tileY < rows; tileY++) {
            for (int tileX = 0; tileX < cols; tileX++) {
                byte[] pixels = new byte[TILE_SIZE * TILE_SIZE];
                for (int y = 0; y < TILE_SIZE; y++) {
                    int row = (tileY * TILE_SIZE + y) * fullW + tileX * TILE_SIZE;
                    for (int x = 0; x < TILE_SIZE; x++) {
                        int pixel = argb[row + x];
                        pixels[y * TILE_SIZE + x] = (pixel >>> 24) < 128 ? 0
                                : org.bukkit.map.MapPalette.matchColor(new java.awt.Color(pixel));
                    }
                }
                tiles[tileY * cols + tileX] = pixels;
            }
        }
        return tiles;
    }

    private void applyRendererToExistingMap(int mapId, byte[] pixels) {
        try {
            MapView mapView = Bukkit.getMap(mapId);
            if (mapView == null) return;
            mapView.getRenderers().forEach(mapView::removeRenderer);
            mapView.addRenderer(new PersistentRenderer(pixels));
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Failed to re-render map " + mapId, t);
        }
    }

    private void migrateLegacyMaps() {
        ConfigurationSection legacy = config.getConfigurationSection("maps");
        if (legacy == null) return;

        Map<String, List<ImageEntry>> groups = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(legacy.getKeys(false));
        keys.sort((a, b) -> {
            try {
                return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
            } catch (NumberFormatException e) {
                return a.compareTo(b);
            }
        });

        int migratedMaps = 0;
        for (String key : keys) {
            ConfigurationSection entry = legacy.getConfigurationSection(key);
            if (entry == null) continue;
            int mapId;
            try {
                mapId = Integer.parseInt(key);
            } catch (NumberFormatException e) {
                continue;
            }
            String source = entry.getString("source", "url");
            String location = "local".equals(source) ? entry.getString("file") : entry.getString("url");
            int row = entry.getInt("row");
            int col = entry.getInt("col");
            int rows = entry.getInt("totalRows", 1);
            int cols = entry.getInt("totalCols", 1);
            if (location == null || rows < 1 || cols < 1 || row < 0 || col < 0 || row >= rows || col >= cols) {
                getLogger().warning("Skipping invalid legacy map entry " + key);
                continue;
            }

            int index = row * cols + col;
            List<ImageEntry> copies = groups.computeIfAbsent(source + "|" + location + "|" + rows + "x" + cols,
                    k -> new ArrayList<>());
            ImageEntry target = null;
            for (ImageEntry copy : copies) {
                if (copy.mapIds().get(index) < 0) {
                    target = copy;
                    break;
                }
            }
            if (target == null) {
                List<Integer> ids = new ArrayList<>();
                for (int i = 0; i < rows * cols; i++) ids.add(-1);
                target = new ImageEntry(null, source, location, rows, cols, ids, null);
                copies.add(target);
            }
            target.mapIds().set(index, mapId);
            migratedMaps++;
        }

        int migratedImages = 0;
        for (List<ImageEntry> copies : groups.values()) {
            for (ImageEntry copy : copies) {
                String alias = uniqueAlias(defaultAliasBase(copy.location()));
                saveImage(new ImageEntry(alias, copy.source(), copy.location(), copy.rows(), copy.cols(),
                        copy.mapIds(), null));
                migratedImages++;
            }
        }

        if (!saveDataNow()) {
            getLogger().severe("Could not save " + dataFile.getName() + "; legacy maps stay in config.yml.");
            return;
        }
        config.set("maps", null);
        saveConfigSafely();
        getLogger().info("Migrated " + migratedMaps + " legacy maps into " + migratedImages + " images.");
    }

    private ImageEntry readImage(String alias) {
        return images.get(alias);
    }

    private void saveImage(ImageEntry entry) {
        images.put(entry.alias(), entry);
    }

    private boolean loadData() {
        if (!dataFile.exists()) return true;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(dataFile.toPath())).getAsJsonObject();
            if (root.has("images")) {
                for (Map.Entry<String, JsonElement> image : root.getAsJsonObject("images").entrySet()) {
                    images.put(image.getKey(), parseImage(image.getKey(), image.getValue().getAsJsonObject()));
                }
            }
            if (root.has("deleted-maps")) {
                for (JsonElement mapId : root.getAsJsonArray("deleted-maps")) deletedMaps.add(mapId.getAsInt());
            }
            return true;
        } catch (IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "Could not read " + dataFile.getName() + ", disabling MapImage. "
                    + "The file is left unchanged; fix or restore it, then restart the server.", e);
            return false;
        }
    }

    private static ImageEntry parseImage(String alias, JsonObject json) {
        if (!ALIAS_PATTERN.matcher(alias).matches() || !alias.equals(alias.toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("invalid alias '" + alias + "'");
        }
        String source = json.has("source") ? json.get("source").getAsString() : "url";
        if (!"url".equals(source) && !"local".equals(source)) {
            throw new IllegalStateException("image '" + alias + "' has an invalid source '" + source + "'");
        }
        String location = required(json, alias, "local".equals(source) ? "file" : "url").getAsString();
        int rows = required(json, alias, "rows").getAsInt();
        int cols = required(json, alias, "cols").getAsInt();
        if (rows < 1 || cols < 1) throw new IllegalStateException("image '" + alias + "' has an invalid size");
        List<Integer> mapIds = new ArrayList<>();
        for (JsonElement mapId : required(json, alias, "maps").getAsJsonArray()) mapIds.add(mapId.getAsInt());
        UUID author = json.has("author") ? UUID.fromString(json.get("author").getAsString()) : null;
        return new ImageEntry(alias, source, location, rows, cols, mapIds, author);
    }

    private static JsonElement required(JsonObject json, String alias, String key) {
        JsonElement value = json.get(key);
        if (value == null || value.isJsonNull()) throw new IllegalStateException("image '" + alias + "' has no " + key);
        return value;
    }

    private String dataToJson() {
        JsonObject imageObjects = new JsonObject();
        for (ImageEntry entry : images.values()) {
            JsonObject json = new JsonObject();
            json.addProperty("source", entry.source());
            json.addProperty("local".equals(entry.source()) ? "file" : "url", entry.location());
            json.addProperty("rows", entry.rows());
            json.addProperty("cols", entry.cols());
            if (entry.author() != null) json.addProperty("author", entry.author().toString());
            JsonArray maps = new JsonArray();
            for (int mapId : entry.mapIds()) maps.add(mapId);
            json.add("maps", maps);
            imageObjects.add(entry.alias(), json);
        }
        JsonArray deleted = new JsonArray();
        for (int mapId : deletedMaps) deleted.add(mapId);
        JsonObject root = new JsonObject();
        root.add("images", imageObjects);
        root.add("deleted-maps", deleted);
        return GSON.toJson(root);
    }

    private void saveData() {
        String json = dataToJson();
        long version = ++dataVersion;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> writeData(json, version));
    }

    private boolean saveDataNow() {
        return writeData(dataToJson(), ++dataVersion);
    }

    private synchronized boolean writeData(String json, long version) {
        if (version <= writtenDataVersion) return true;
        try {
            writeAtomically(dataFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
            writtenDataVersion = version;
            return true;
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Failed to save " + dataFile.getName(), e);
            return false;
        }
    }

    private boolean configReadable() {
        try {
            new YamlConfiguration().load(new File(getDataFolder(), "config.yml"));
            return true;
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().log(Level.SEVERE, "Could not read config.yml, disabling MapImage. "
                    + "Fix the config and restart the server to re-enable.", e);
            return false;
        }
    }

    private void saveConfigSafely() {
        try {
            writeAtomically(new File(getDataFolder(), "config.yml").toPath(), config.saveToString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Failed to save config.yml", e);
        }
    }

    private static void writeAtomically(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(content);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private boolean aliasTaken(String alias) {
        return pendingAliases.contains(alias) || images.containsKey(alias);
    }

    private String uniqueAlias(String base) {
        if (!aliasTaken(base)) return base;
        for (int n = 2; ; n++) {
            String candidate = base + "-" + n;
            if (!aliasTaken(candidate)) return candidate;
        }
    }

    private String defaultAliasBase(String input) {
        String name = imageName(input);
        return name.isEmpty() ? UUID.randomUUID().toString() : name;
    }

    private String imageName(String input) {
        String name = input;
        if (input.startsWith("http://") || input.startsWith("https://")) {
            try {
                String path = new URI(input).getRawPath();
                name = path == null ? "" : URLDecoder.decode(path, StandardCharsets.UTF_8);
            } catch (Exception e) {
                name = "";
            }
        }
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        return name.replaceAll("[^A-Za-z0-9_-]", "").toLowerCase(Locale.ROOT);
    }

    private int[] readLimit(String key) {
        String value = config.getString(key, "");
        Matcher m = SIZE_PATTERN.matcher(value);
        if (m.matches()) {
            try {
                int first = Integer.parseInt(m.group(1));
                int second = Integer.parseInt(m.group(2));
                if ((first == 0) == (second == 0)) return new int[]{first, second};
            } catch (NumberFormatException ignored) {}
        }
        String fallback = config.getDefaults().getString(key);
        getLogger().warning("Invalid " + key + " '" + value + "' in config.yml, using " + fallback + ".");
        String[] parts = fallback.split("x");
        return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
    }

    private int readCount(String key, int min) {
        if (config.isInt(key) && config.getInt(key) >= min) return config.getInt(key);
        int fallback = config.getDefaults().getInt(key);
        getLogger().warning("Invalid " + key + " '" + config.get(key) + "' in config.yml, using " + fallback + ".");
        return fallback;
    }

    private static int[] parseSize(String value) {
        Matcher m = SIZE_PATTERN.matcher(value);
        if (!m.matches()) return null;
        try {
            int rows = Integer.parseInt(m.group(1));
            int cols = Integer.parseInt(m.group(2));
            if (rows < 1 || cols < 1) return null;
            return new int[]{rows, cols};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private File resolveLocalFile(String name) {
        File dataFolder = getDataFolder();
        if (!dataFolder.exists()) dataFolder.mkdirs();
        if (Arrays.asList(name.split("[/\\\\]")).contains("..")) return null;

        File direct = new File(dataFolder, name);
        if (isFileInFolder(direct, dataFolder)) return direct;

        String baseName = name;
        for (String ext : IMAGE_EXTENSIONS) {
            if (name.toLowerCase().endsWith(ext)) {
                baseName = name.substring(0, name.length() - ext.length());
                break;
            }
        }

        for (String ext : IMAGE_EXTENSIONS) {
            File candidate = new File(dataFolder, baseName + ext);
            if (isFileInFolder(candidate, dataFolder)) return candidate;
        }

        return null;
    }

    private static boolean isFileInFolder(File file, File folder) {
        try {
            return file.isFile() && file.getCanonicalFile().toPath().startsWith(folder.getCanonicalFile().toPath());
        } catch (IOException e) {
            return false;
        }
    }

    private void giveItem(Player player, ItemStack item) {
        for (ItemStack leftover : player.getInventory().addItem(item).values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), leftover);
        }
    }

    private ItemStack createMapItem(MapView view) {
        ItemStack mapItem = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) mapItem.getItemMeta();
        meta.setMapView(view);
        mapItem.setItemMeta(meta);
        return mapItem;
    }

    private static class DownloadStream extends FilterInputStream {
        private final long expectedBytes;
        private final long maxBytes;
        private final int maxMegabytes;
        private long total;
        private ImageLoadException failure;

        DownloadStream(InputStream in, long expectedBytes, long maxBytes, int maxMegabytes) {
            super(in);
            this.expectedBytes = expectedBytes;
            this.maxBytes = maxBytes;
            this.maxMegabytes = maxMegabytes;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int read = read(single, 0, 1);
            return read == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (failure != null) throw failure;
            int read;
            try {
                read = super.read(buffer, offset, length);
            } catch (IOException e) {
                failure = new ImageLoadException("Failed to download the image.", e);
                throw failure;
            }
            if (read == -1 && expectedBytes >= 0 && total < expectedBytes) {
                failure = new ImageLoadException("Failed to download the image.");
                throw failure;
            }
            if (read > 0) {
                total += read;
                if (maxBytes > 0 && total > maxBytes) {
                    failure = new ImageLoadException("The image is larger than the " + maxMegabytes + " MB limit.");
                    throw failure;
                }
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            byte[] buffer = new byte[(int) Math.min(count, 8192)];
            long skipped = 0;
            while (skipped < count) {
                int read = read(buffer, 0, (int) Math.min(buffer.length, count - skipped));
                if (read == -1) break;
                skipped += read;
            }
            return skipped;
        }
    }

    private static class ImageLoadException extends IOException {
        ImageLoadException(String message) {
            super(message);
        }

        ImageLoadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private enum LoadResult { STARTED, QUEUED, DENIED }

    private record LoadJob(Runnable job, boolean fromPlayer) {}

    private record ImageEntry(String alias, String source, String location, int rows, int cols,
                              List<Integer> mapIds, UUID author) {}

    private static class BlankRenderer extends MapRenderer {
        private boolean rendered;

        @Override
        public void render(MapView view, MapCanvas canvas, org.bukkit.entity.Player player) {
            if (rendered) return;
            rendered = true;
            for (int y = 0; y < TILE_SIZE; y++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    canvas.setPixel(x, y, (byte) 0);
                }
            }
        }
    }

    private static class PersistentRenderer extends MapRenderer {
        private byte[] pixels;
        private boolean rendered;

        public PersistentRenderer(byte[] pixels) {
            super(false);
            this.pixels = pixels;
        }

        @Override
        public void render(MapView view, MapCanvas canvas, org.bukkit.entity.Player player) {
            if (rendered) return;
            rendered = true;
            for (int y = 0; y < TILE_SIZE; y++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    canvas.setPixel(x, y, pixels[y * TILE_SIZE + x]);
                }
            }
            pixels = null;
        }
    }
}
