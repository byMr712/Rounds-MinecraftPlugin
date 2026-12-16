package com.rounds.cards;

import com.rounds.RoundsPlugin;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.logging.Level;

public class CardRegistry {

    private final Map<Integer, Card> cards = new LinkedHashMap<>();
    private final Map<String, Card> cardsBySlug = new LinkedHashMap<>();
    private int loadedFiles = 0;
    private final Random random = new Random();
    private final File dataFolder;
    private final File originalDir;
    private final File customDir;
    private final RoundsPlugin plugin;

    public enum Rarity {
        COMMON(ChatColor.WHITE, 40),
        UNCOMMON(ChatColor.GREEN, 30),
        RARE(ChatColor.AQUA, 18),
        EPIC(ChatColor.LIGHT_PURPLE, 9),
        LEGENDARY(ChatColor.GOLD, 3);

        private final ChatColor color;
        private final int weight;

        Rarity(ChatColor color, int weight) {
            this.color = color;
            this.weight = weight;
        }

        public ChatColor getColor() { return color; }
        public int getWeight() { return weight; }
    }

    public CardRegistry(RoundsPlugin plugin) {
        this.plugin = plugin;
        this.dataFolder = plugin.getDataFolder();
        this.originalDir = new File(dataFolder, "cards/original");
        this.customDir = new File(dataFolder, "cards/custom");
    }

    public void loadCards() {
        cards.clear();
        cardsBySlug.clear();
        loadedFiles = 0;
        File cardsRoot = new File(dataFolder, "cards");
        cardsRoot.mkdirs();
        originalDir.mkdirs();
        customDir.mkdirs();

        extractBuiltinCards();
        removeDeletedBuiltinCards();
        migrateLegacyIfNeeded();
        loadFromDir(cardsRoot);

        long legendaries = cards.values().stream().filter(c -> c.isEnabled()
                && c.getRarity() == Rarity.LEGENDARY).count();
        plugin.getLogger().info("Loaded " + cards.size() + " cards from " + loadedFiles
                + " files (" + legendaries + " enabled legendaries)");
    }

    private void extractBuiltinCards() {
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(
                new File(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            java.util.Enumeration<java.util.jar.JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                java.util.jar.JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("cards/") || !name.endsWith(".yml")) continue;
                File target = new File(dataFolder, name);
                byte[] jarBytes;
                try (java.io.InputStream in = jar.getInputStream(entry)) {
                    jarBytes = in.readAllBytes();
                }
                if (!needsUpdate(target, name, jarBytes)) continue;
                target.getParentFile().mkdirs();
                try (java.io.OutputStream out = new java.io.FileOutputStream(target)) {
                    out.write(jarBytes);
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Failed to extract builtin cards: " + e.getMessage());
        }
    }

    private static boolean needsUpdate(File target, String name, byte[] jarBytes) {
        if (!target.exists()) return true;
        if (name.startsWith("cards/original/")) {
            return target.length() != jarBytes.length;
        }
        return false;
    }

    private static final Set<String> REMOVED_BUILTIN_CARDS = new HashSet<>(List.of("remote.yml", "sneaky.yml"));

    private void removeDeletedBuiltinCards() {
        for (String name : REMOVED_BUILTIN_CARDS) {
            File stale = new File(originalDir, name);
            if (stale.isFile() && stale.delete()) {
                plugin.getLogger().info("Removed removed builtin card: " + name);
            }
        }
    }

    private void migrateLegacyIfNeeded() {
        File legacyFile = new File(dataFolder, "cards.yml");
        if (!legacyFile.exists()) return;
        if (hasCardFiles(originalDir)) {
            legacyFile.renameTo(new File(dataFolder, "cards.yml.legacy-backup"));
            return;
        }

        YamlConfiguration config = YamlConfiguration.loadConfiguration(legacyFile);
        ConfigurationSection cardsSection = config.getConfigurationSection("cards");
        if (cardsSection == null) return;

        for (String key : cardsSection.getKeys(false)) {
            ConfigurationSection cardSection = cardsSection.getConfigurationSection(key);
            if (cardSection == null) continue;

            try {
                int id = Integer.parseInt(key);
                String nameRaw = cardSection.getString("name", "Card #" + id);
                String cleanName = nameRaw.replaceAll("&[0-9a-fk-or]", "").trim();
                String slug = cleanName.replaceAll("[^a-zA-Z0-9]+", "-").replaceAll("^-|-$", "").toLowerCase();

                YamlConfiguration cardFile = new YamlConfiguration();
                cardFile.set("id", id);
                cardFile.set("name.en", nameRaw);
                cardFile.set("description.en", cardSection.getString("description", ""));
                cardFile.set("material", cardSection.getString("material", "PAPER"));
                cardFile.set("rarity", cardSection.getString("rarity", "COMMON"));
                cardFile.set("enabled", cardSection.getBoolean("enabled", true));

                ConfigurationSection effectsSection = cardSection.getConfigurationSection("effects");
                if (effectsSection != null) {
                    for (String effectKey : effectsSection.getKeys(false)) {
                        cardFile.set("effects." + effectKey, effectsSection.getDouble(effectKey));
                    }
                }

                List<String> commands = cardSection.getStringList("commands");
                if (!commands.isEmpty()) cardFile.set("commands", commands);

                String script = cardSection.getString("script", null);
                if (script != null) cardFile.set("script", script);

                cardFile.save(new File(originalDir, slug + ".yml"));
            } catch (Exception e) {
                // skip
            }
        }

        legacyFile.renameTo(new File(dataFolder, "cards.yml.legacy-backup"));
    }

    private boolean hasCardFiles(File dir) {
        if (!dir.exists()) return false;
        File[] files = dir.listFiles((d, name) -> name.endsWith(".yml"));
        return files != null && files.length > 0;
    }

    private void loadFromDir(File dir) {
        if (!dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;

        Arrays.sort(files, Comparator.comparing(File::getName));

        for (File file : files) {
            if (file.isDirectory()) {
                loadFromDir(file);
                continue;
            }
            if (!file.getName().endsWith(".yml")) continue;
            loadedFiles++;
            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
            try {
                int baseId = config.getInt("id");
                if (baseId <= 0) continue;

                List<Map<?, ?>> variations = config.getMapList("variations");
                if (variations.isEmpty()) {
                    registerCard(parseSingleCard(config, baseId), file);
                } else {
                    for (int i = 0; i < variations.size(); i++) {
                        int fallbackId = (i == 0) ? baseId : baseId * 100 + i + 1;
                        Card card = parseVariationCard(config, variations.get(i), fallbackId, baseId);
                        if (card != null) registerCard(card, file);
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to load card '" + file.getName() + "': " + e.getMessage());
            }
        }
    }

    // One file = one card family. No "variations" list -> single card (legacy format).
    // Each variation entry: rarity, description {ru/en}, effects; optional: id, material.
    // Default ids: first variation inherits the file id, the rest get id*100+index (e.g. 30 -> 3002, 3003...).
    private Card parseSingleCard(YamlConfiguration config, int id) {
        Map<String, String> names = loadLocalizedMap(config, "name");
        if (names.isEmpty()) names.put("en", "Card #" + id);

        List<CardTriggerAction> triggers = loadTriggers(config, null);
        return new Card(id, id, names, loadLocalizedMap(config, "description"),
                parseMaterial(config.getString("material", "PAPER")),
                parseRarity(config.getString("rarity", "COMMON")),
                config.getBoolean("enabled", true),
                loadEffects(config),
                config.getStringList("commands"), config.getString("script", null),
                triggers, config.getString("art", null));
    }

    private Card parseVariationCard(YamlConfiguration config, Map<?, ?> variation, int fallbackId, int familyId) {
        int id = fallbackId;
        if (variation.get("id") instanceof Number explicit) id = explicit.intValue();

        String materialStr = variation.get("material") != null
                ? String.valueOf(variation.get("material"))
                : config.getString("material", "PAPER");
        String rarityStr = variation.get("rarity") != null
                ? String.valueOf(variation.get("rarity"))
                : config.getString("rarity", "COMMON");

        Map<String, String> names = loadLocalizedMap(config, "name");
        if (names.isEmpty()) names.put("en", "Card #" + id);

        Map<String, String> descriptions = resolveVariationDescriptions(config, variation);

        Map<String, Double> effects = new LinkedHashMap<>();
        if (variation.get("effects") instanceof Map<?, ?> varEffects) {
            for (Map.Entry<?, ?> e : varEffects.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                double val = 0;
                if (e.getValue() instanceof Number n) val = n.doubleValue();
                else {
                    try { val = Double.parseDouble(e.getValue().toString()); } catch (NumberFormatException ignored) {}
                }
                effects.put(String.valueOf(e.getKey()).toLowerCase(), val);
            }
        }

        List<CardTriggerAction> triggers = loadTriggers(config, variation);
        // Per-variation art (e.g. "card5-common") overrides the family-level art.
        String art = variation.get("art") != null ? String.valueOf(variation.get("art")) : config.getString("art", null);
        return new Card(id, familyId, names, descriptions, parseMaterial(materialStr), parseRarity(rarityStr),
                config.getBoolean("enabled", true), effects,
                config.getStringList("commands"), config.getString("script", null),
                triggers, art);
    }

    private List<CardTriggerAction> loadTriggers(YamlConfiguration config, Map<?, ?> variation) {
        List<CardTriggerAction> result = new ArrayList<>();
        if (variation != null && variation.get("triggers") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    CardTriggerAction action = CardTriggerAction.fromMap(map);
                    if (action != null) result.add(action);
                }
            }
            if (!result.isEmpty()) return result;
        }
        List<?> topList = config.getList("triggers");
        if (topList != null) {
            for (Object item : topList) {
                if (item instanceof Map<?, ?> map) {
                    CardTriggerAction action = CardTriggerAction.fromMap(map);
                    if (action != null) result.add(action);
                }
            }
        }
        return result;
    }

    // Description is declared once at the top as a template with {v} / {0},{1},... placeholders.
    // Each variation supplies "value: ..." or "values: [...]"; a variation may also fully
    // override the description with its own description {ru/en} block.
    private Map<String, String> resolveVariationDescriptions(YamlConfiguration config, Map<?, ?> variation) {
        Map<String, String> descriptions = loadLocalizedMap(config, "description");

        if (variation.get("description") instanceof Map<?, ?> varDesc) {
            Map<String, String> overridden = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : varDesc.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    overridden.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            return overridden;
        }

        List<String> values = new ArrayList<>();
        if (variation.get("values") instanceof List<?> list) {
            for (Object o : list) values.add(String.valueOf(o));
        } else if (variation.get("value") != null) {
            values.add(String.valueOf(variation.get("value")));
        }
        if (values.isEmpty()) return descriptions;

        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : descriptions.entrySet()) {
            String text = e.getValue();
            for (int i = 0; i < values.size(); i++) {
                text = text.replace("{" + i + "}", values.get(i));
            }
            text = text.replace("{v}", values.get(0));
            text = text.replace("{sec}", values.get(0));
            result.put(e.getKey(), text);
        }
        return result;
    }

    private Map<String, Double> loadEffects(YamlConfiguration config) {
        Map<String, Double> effects = new LinkedHashMap<>();
        ConfigurationSection section = config.getConfigurationSection("effects");
        if (section != null) {
            for (String key : section.getKeys(false)) {
                effects.put(key.toLowerCase(), section.getDouble(key));
            }
        }
        return effects;
    }

    private Material parseMaterial(String str) {
        try {
            return Material.valueOf(str.toUpperCase());
        } catch (IllegalArgumentException e) {
            return Material.PAPER;
        }
    }

    private Rarity parseRarity(String str) {
        try {
            return Rarity.valueOf(str.toUpperCase());
        } catch (IllegalArgumentException e) {
            return Rarity.COMMON;
        }
    }

    private void registerCard(Card card, File file) {
        Card previous = cards.put(card.getId(), card);
        if (previous != null) {
            cards.put(previous.getId(), previous);
            plugin.getLogger().warning("Duplicate card id " + card.getId()
                    + " in '" + file.getName() + "', keeping earlier definition");
            return;
        }
        if (file != null) {
            String fname = file.getName();
            if (fname.endsWith(".yml")) {
                String slug = fname.substring(0, fname.length() - 4).toLowerCase();
                cardsBySlug.putIfAbsent(slug, card);
                cardsBySlug.putIfAbsent(slug.replace('-', '_'), card);
                cardsBySlug.putIfAbsent(slug.replace('-', ' '), card);
            }
        }
    }

    private Map<String, String> loadLocalizedMap(YamlConfiguration config, String path) {
        Map<String, String> map = new LinkedHashMap<>();
        ConfigurationSection section = config.getConfigurationSection(path);
        if (section != null) {
            for (String lang : section.getKeys(false)) {
                String val = section.getString(lang, "");
                if (!val.isEmpty()) map.put(lang, val);
            }
        } else {
            String fallback = config.getString(path, null);
            if (fallback != null && !fallback.isEmpty()) {
                map.put("en", fallback);
            }
        }
        return map;
    }

    public void reload() {
        loadCards();
    }

    public Card getCard(int id) {
        return cards.get(id);
    }

    public Card findCardByName(String name) {
        if (name == null || name.isBlank()) return null;
        String query = name.trim();

        // 1. Try numeric ID lookup
        try {
            int id = Integer.parseInt(query);
            Card byId = cards.get(id);
            if (byId != null) return byId;
        } catch (NumberFormatException ignored) {}

        String cleanQuery = stripAllFormatting(query).toLowerCase();
        if (cleanQuery.isEmpty()) return null;

        // 2. Slug lookup (e.g. "tank", "buckshot", "shield-charge", "toxic-cloud")
        Card bySlug = cardsBySlug.get(cleanQuery);
        if (bySlug != null) return bySlug;
        bySlug = cardsBySlug.get(cleanQuery.replace('_', '-'));
        if (bySlug != null) return bySlug;
        bySlug = cardsBySlug.get(cleanQuery.replace(' ', '-'));
        if (bySlug != null) return bySlug;

        // 3. Exact match across all localized names (with normalized hyphens/spaces)
        String queryNorm = cleanQuery.replace('-', ' ').replace('_', ' ');
        for (Card c : cards.values()) {
            for (String n : c.getNames().values()) {
                String cleanName = stripAllFormatting(n).toLowerCase();
                if (cleanName.equals(cleanQuery) || cleanName.replace('-', ' ').replace('_', ' ').equals(queryNorm)) return c;
            }
        }

        // 4. Substring match across slug and localized names
        for (Map.Entry<String, Card> entry : cardsBySlug.entrySet()) {
            if (entry.getKey().contains(cleanQuery) || cleanQuery.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        for (Card c : cards.values()) {
            for (String n : c.getNames().values()) {
                String cleanName = stripAllFormatting(n).toLowerCase();
                if (cleanName.contains(cleanQuery) || cleanName.replace('-', ' ').contains(queryNorm)) return c;
            }
        }
        return null;
    }

    public static String stripAllFormatting(String text) {
        if (text == null) return "";
        return ChatColor.stripColor(text.replaceAll("&[0-9a-fk-orA-FK-OR]", ""))
                .replace("«", "")
                .replace("»", "")
                .replace("\"", "")
                .trim();
    }

    public List<Rarity> getAvailableRarities(Card card) {
        if (card == null) return Collections.emptyList();
        List<Rarity> list = new ArrayList<>();
        for (Card c : cards.values()) {
            if (c.getFamilyId() == card.getFamilyId()) {
                if (!list.contains(c.getRarity())) {
                    list.add(c.getRarity());
                }
            }
        }
        list.sort(Comparator.comparingInt(Enum::ordinal));
        return list;
    }

    public Card getFamilyCardByRarity(Card card, Rarity rarity) {
        if (card == null || rarity == null) return null;
        for (Card c : cards.values()) {
            if (c.getFamilyId() == card.getFamilyId() && c.getRarity() == rarity) {
                return c;
            }
        }
        return null;
    }

    public Card getRandomFamilyCard(Card card) {
        if (card == null) return null;
        List<Card> family = new ArrayList<>();
        for (Card c : cards.values()) {
            if (c.getFamilyId() == card.getFamilyId() && c.isEnabled()) {
                family.add(c);
            }
        }
        if (family.isEmpty()) return card;
        return family.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(family.size()));
    }

    public List<String> getCardNameSuggestions() {
        return getCardNameSuggestions(com.rounds.util.Messages.getLanguageCode());
    }

    public List<String> getCardNameSuggestions(String lang) {
        if (lang == null || lang.isBlank()) {
            lang = com.rounds.util.Messages.getLanguageCode();
        }
        Set<String> list = new LinkedHashSet<>();
        for (Card c : cards.values()) {
            String name = stripAllFormatting(c.getName(lang));
            if (!name.isEmpty()) {
                list.add(name);
            }
        }
        List<String> result = new ArrayList<>(list);
        result.sort(String.CASE_INSENSITIVE_ORDER);
        return result;
    }

    public Collection<Card> getAllCards() {
        return Collections.unmodifiableCollection(cards.values());
    }

    public void registerCustomCard(com.rounds.api.impl.CustomCardAdapter adapter) {
        if (adapter == null) return;
        cards.put(adapter.getId(), adapter);
        String slug = adapter.getCustomCard().getKey().getKey().toLowerCase();
        cardsBySlug.putIfAbsent(slug, adapter);
        cardsBySlug.putIfAbsent(slug.replace('-', '_'), adapter);
        cardsBySlug.putIfAbsent(slug.replace('_', '-'), adapter);
    }

    public void unregisterCustomCard(int id, String key) {
        cards.remove(id);
        if (key != null) {
            String slug = key.toLowerCase();
            cardsBySlug.remove(slug);
            cardsBySlug.remove(slug.replace('-', '_'));
            cardsBySlug.remove(slug.replace('_', '-'));
        }
    }

    public Card getCardByNamespacedKey(org.bukkit.NamespacedKey key) {
        if (key == null) return null;
        for (Card c : cards.values()) {
            if (c instanceof com.rounds.api.impl.CustomCardAdapter cca) {
                if (cca.getCustomCard().getKey().equals(key)) {
                    return cca;
                }
            }
        }
        return null;
    }

    public String getCardSlug(Card card) {
        if (card == null) return "unknown";
        if (card instanceof com.rounds.api.impl.CustomCardAdapter cca) {
            return cca.getCustomCard().getKey().getKey();
        }
        for (Map.Entry<String, Card> e : cardsBySlug.entrySet()) {
            if (e.getValue() != null && e.getValue().getId() == card.getId()) {
                if (!e.getKey().contains(" ") && !e.getKey().contains("_")) {
                    return e.getKey();
                }
            }
        }
        return "card_" + card.getId();
    }

    public int getLoadedFileCount() {
        return loadedFiles;
    }

    public List<Card> getEnabledCards() {
        List<Card> enabled = new ArrayList<>();
        for (Card c : cards.values()) {
            if (c.isEnabled()) enabled.add(c);
        }
        return enabled;
    }

    public List<Card> getRandomCards(int count) {
        return getRandomCards(count, null);
    }

    public List<Card> getRandomCards(int count, org.bukkit.entity.Player player) {
        return getRandomCards(count, player, null);
    }

    public List<Card> getRandomCards(int count, org.bukkit.entity.Player player,
                                     Set<Integer> excludedFamilies) {
        List<Card> pool = getEnabledCards();
        if (excludedFamilies != null && !excludedFamilies.isEmpty()) {
            pool.removeIf(c -> excludedFamilies.contains(c.getFamilyId()));
        }
        removeUnavailableForPlayer(pool, player);
        List<Card> result = new ArrayList<>();

        boolean weighted = (plugin == null || plugin.getRoundsConfig() == null) || plugin.getRoundsConfig().isWeightedRarity();
        int totalWeight = 0;
        for (Card c : pool) totalWeight += (weighted ? c.getRarity().getWeight() : 1);

        for (int i = 0; i < count && !pool.isEmpty(); i++) {
            if (totalWeight <= 0) break;
            int roll = random.nextInt(totalWeight);
            int cumulative = 0;
            Card chosen = pool.get(0);
            for (Card c : pool) {
                cumulative += (weighted ? c.getRarity().getWeight() : 1);
                if (roll < cumulative) {
                    chosen = c;
                    break;
                }
            }
            result.add(chosen);
            int family = chosen.getFamilyId();
            int chosenHoming = homingMask(chosen);
            pool.removeIf(c -> c.getFamilyId() == family
                    || (chosenHoming != 0 && homingConflict(chosenHoming, homingMask(c))));
            totalWeight = 0;
            for (Card c : pool) totalWeight += (weighted ? c.getRarity().getWeight() : 1);
        }
        return result;
    }

    private static final int HOMING_DIRECT = 1;
    private static final int HOMING_ALMOST = 2;
    private static final int HOMING_BOUNCE = 4;

    private static int homingMask(Card card) {
        if (card == null || card.getEffects() == null) return 0;
        int mask = 0;
        for (String raw : card.getEffects().keySet()) {
            String key = raw.toLowerCase(Locale.ROOT).replace('_', '-');
            if (key.equals("homing")) mask |= HOMING_DIRECT;
            else if (key.equals("homing-on-block")) mask |= HOMING_ALMOST;
            else if (key.equals("tg-bounce") || key.equals("target-bounce")) mask |= HOMING_BOUNCE;
        }
        return mask;
    }

    private static boolean homingConflict(int a, int b) {
        if (a == 0 || b == 0) return false;
        // Bounce homing conflicts with every homing variant.
        if ((a & HOMING_BOUNCE) != 0 || (b & HOMING_BOUNCE) != 0) return true;
        // Direct homing cards are mutually exclusive.
        if ((a & HOMING_DIRECT) != 0 && (b & HOMING_DIRECT) != 0) return true;
        // Almost Homing is the only exception and may pair with one direct
        // homing card, but not with another Almost Homing or bounce homing.
        return (a & HOMING_ALMOST) != 0 && (b & HOMING_ALMOST) != 0;
    }

    private void removeUnavailableForPlayer(List<Card> pool, org.bukkit.entity.Player player) {
        if (player == null || plugin == null || plugin.getPlayerDataManager() == null) return;
        com.rounds.player.PlayerData data = plugin.getPlayerDataManager().getData(player.getUniqueId());
        if (data == null) return;
        Map<Integer, Rarity> highestOwned = new HashMap<>();
        int ownedHoming = 0;
        for (int ownedId : data.getOwnedCards()) {
            Card owned = getCard(ownedId);
            if (owned != null) {
                highestOwned.merge(owned.getFamilyId(), owned.getRarity(),
                        (r1, r2) -> r1.ordinal() >= r2.ordinal() ? r1 : r2);
                ownedHoming |= homingMask(owned);
            }
        }
        final int ownedHomingMask = ownedHoming;
        pool.removeIf(c -> {
            if (homingConflict(homingMask(c), ownedHomingMask)) return true;
            Rarity ownedRarity = highestOwned.get(c.getFamilyId());
            if (ownedRarity == null) return false;
            // Stackable families may be offered again at the same rarity
            // (another Phoenix charge or numeric effect), but never at a
            // lower rarity than the one the player already owns.
            if (CardStacking.isStackable(c)) {
                return c.getRarity().ordinal() < ownedRarity.ordinal();
            }
            // Unique mechanics are hidden once the player owns the same
            // or a higher rarity.
            return c.getRarity().ordinal() <= ownedRarity.ordinal();
        });
    }

    public List<Card> getRandomCardsByRarity(Rarity rarity, int count, Integer excludeId) {
        return getRandomCardsByRarity(rarity, count, excludeId, null);
    }

    public List<Card> getRandomCardsByRarity(Rarity rarity, int count, Integer excludeId,
                                             org.bukkit.entity.Player player) {
        List<Card> pool = new ArrayList<>();
        int excludeFamily = (excludeId != null && getCard(excludeId) != null)
                ? getCard(excludeId).getFamilyId() : Integer.MIN_VALUE;
        for (Card c : getEnabledCards()) {
            if (c.getRarity() != rarity) continue;
            if (c.getFamilyId() == excludeFamily) continue;
            pool.add(c);
        }
        removeUnavailableForPlayer(pool, player);
        Collections.shuffle(pool, random);

        List<Card> result = new ArrayList<>();
        Set<Integer> usedFamilies = new HashSet<>();
        int selectedHoming = 0;
        for (Card c : pool) {
            if (result.size() >= count) break;
            if (!usedFamilies.add(c.getFamilyId())) continue;
            int mask = homingMask(c);
            if (homingConflict(mask, selectedHoming)) continue;
            result.add(c);
            selectedHoming |= mask;
        }
        return result;
    }
}
