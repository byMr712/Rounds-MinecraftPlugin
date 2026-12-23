package com.rounds.tool;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Pure Java, cross-platform resource pack builder for Rounds Minecraft Plugin.
 * Works uniformly on Windows, Linux, macOS, and CI pipelines without PowerShell or GDI+.
 */
public class ResourcePackBuilder {

    private static final Pattern ID_PATTERN = Pattern.compile("^id\\s*:\\s*(\\d+)\\s*$");
    private static final Pattern ART_PATTERN = Pattern.compile("^art\\s*:\\s*[\"']?([^\"'\n\r]+)[\"']?");
    private static final Pattern TOP_RARITY_PATTERN = Pattern.compile("^rarity\\s*:\\s*([A-Za-z]+)\\s*$");
    private static final Pattern VAR_RARITY_PATTERN = Pattern.compile("^\\s*-\\s+rarity\\s*:\\s*([A-Za-z]+)\\s*$");
    private static final Pattern VAR_ART_PATTERN = Pattern.compile("^\\s+art\\s*:\\s*[\"']?([^\"'\n\r]+)[\"']?");
    private static final int GLYPH_BASE = 0xE000;

    private static final class Variation {
        String rarity;
        String art;
    }

    private static final class FamilyCard {
        int id;
        String art;
        String rarity;
        final List<Variation> variations = new ArrayList<>();
    }

    public static void main(String[] args) {
        try {
            Path projectRoot = findProjectRoot();
            System.out.println("ResourcePackBuilder running at project root: " + projectRoot);

            Map<Integer, FamilyCard> familyArt = collectFamilyCards(projectRoot);
            System.out.println("Discovered " + familyArt.size() + " card definitions with explicit art mappings.");

            Path outDir = projectRoot.resolve("resourcepacks_builds");
            Files.createDirectories(outDir);

            // 1. Build RU
            Path ruZip = outDir.resolve("Rounds-ResourcePack-RU.zip");
            buildPack(projectRoot, familyArt, "RU", "[RU]", ruZip);

            // 2. Build EN
            Path enZip = outDir.resolve("Rounds-ResourcePack-EN.zip");
            buildPack(projectRoot, familyArt, "EN", "[EN]", enZip);


            // 3. Build Base / Clean Template Pack for developers (blank cards without text)
            Path devZip = outDir.resolve("Rounds-ResourcePack-For-Developers.zip");
            buildPack(projectRoot, familyArt, "BASE", "[For Developers]", devZip);

            Path allBuildsDir = Paths.get(System.getProperty("user.home"), "Documents", "RoundsPlugin_all_builds");
            if (Files.isDirectory(allBuildsDir)) {
                Files.copy(ruZip, allBuildsDir.resolve("Rounds-ResourcePack-RU.zip"), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(enZip, allBuildsDir.resolve("Rounds-ResourcePack-EN.zip"), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(devZip, allBuildsDir.resolve("Rounds-ResourcePack-For-Developers.zip"), StandardCopyOption.REPLACE_EXISTING);
                System.out.println("Resource packs copied to " + allBuildsDir);
            }


            System.out.println("ResourcePackBuilder completed successfully. Output in " + outDir);
        } catch (Exception e) {
            System.err.println("Error building resource packs: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static Path findProjectRoot() {
        Path cur = Paths.get(".").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.exists(cur.resolve("settings.gradle.kts"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Paths.get(".").toAbsolutePath().normalize();
    }

    private static Map<Integer, FamilyCard> collectFamilyCards(Path root) throws IOException {
        Map<Integer, FamilyCard> cardMap = new TreeMap<>();
        Path cardsDir = root.resolve("rounds-core").resolve("src").resolve("main").resolve("resources").resolve("cards");
        if (Files.isDirectory(cardsDir)) {
            try (var paths = Files.walk(cardsDir)) {
                paths.filter(p -> p.toString().endsWith(".yml")).forEach(p -> {
                    try {
                        FamilyCard fc = new FamilyCard();
                        Variation current = null;
                        boolean inVariations = false;
                        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                            if (line.matches("^\\s*variations\\s*:\\s*$")) { inVariations = true; continue; }
                            Matcher mId = ID_PATTERN.matcher(line);
                            if (mId.find()) { fc.id = Integer.parseInt(mId.group(1)); continue; }
                            Matcher mArt = ART_PATTERN.matcher(line);
                            if (mArt.find()) { fc.art = mArt.group(1).trim(); continue; }
                            Matcher mRar = TOP_RARITY_PATTERN.matcher(line);
                            if (mRar.find() && fc.rarity == null) { fc.rarity = mRar.group(1).toUpperCase(); continue; }
                            Matcher mVar = VAR_RARITY_PATTERN.matcher(line);
                            if (inVariations && mVar.find()) {
                                current = new Variation();
                                current.rarity = mVar.group(1).toUpperCase();
                                fc.variations.add(current);
                                continue;
                            }
                            Matcher mVarArt = VAR_ART_PATTERN.matcher(line);
                            if (inVariations && current != null && mVarArt.find() && current.art == null) {
                                current.art = mVarArt.group(1).trim();
                            }
                        }
                        if (fc.id != 0) {
                            cardMap.put(fc.id, fc);
                        }
                    } catch (Exception ignored) {}
                });
            }
        }
        return cardMap;
    }

    private static int rarityOrdinal(String rarity) {
        if (rarity == null) return 0;
        return switch (rarity.toUpperCase()) {
            case "COMMON" -> 0;
            case "UNCOMMON" -> 1;
            case "RARE" -> 2;
            case "EPIC" -> 3;
            case "LEGENDARY" -> 4;
            default -> 0;
        };
    }

    private static void buildPack(Path root, Map<Integer, FamilyCard> familyArt, String lang, String label, Path outZip) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Set<String> written = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.setLevel(java.util.zip.Deflater.BEST_COMPRESSION);
            // 1. pack.mcmeta with HUDEngine shader overlays
            String desc = label.isEmpty()
                    ? "Rounds ResourcePack by ifrit & Mr712"
                    : "Rounds ResourcePack " + label + " by ifrit & Mr712";

            String mcmeta = "{\n" +
                    "  \"pack\": {\n" +
                    "    \"pack_format\": 22,\n" +
                    "    \"supported_formats\": [22, 104],\n" +
                    "    \"min_format\": 22,\n" +
                    "    \"max_format\": 104,\n" +
                    "    \"description\": \"" + desc + "\"\n" +
                    "  },\n" +
                    "  \"overlays\": {\n" +
                    "    \"entries\": [\n" +
                    "      {\"formats\": [32, 41], \"min_format\": 32, \"max_format\": 41, \"directory\": \"overlay_32_41\"},\n" +
                    "      {\"formats\": [42, 62], \"min_format\": 42, \"max_format\": 62, \"directory\": \"overlay_42_62\"},\n" +
                    "      {\"formats\": [63, 68], \"min_format\": 63, \"max_format\": 68, \"directory\": \"overlay_63_68\"},\n" +
                    "      {\"formats\": [69, 74], \"min_format\": 69, \"max_format\": 74, \"directory\": \"overlay_69_74\"},\n" +
                    "      {\"formats\": [75, 83], \"min_format\": 75, \"max_format\": 83, \"directory\": \"overlay_75_83\"},\n" +
                    "      {\"formats\": [84, 87], \"min_format\": 84, \"max_format\": 87, \"directory\": \"overlay_84_87\"},\n" +
                    "      {\"formats\": [88, 96], \"min_format\": 88, \"max_format\": 96, \"directory\": \"overlay_88_96\"},\n" +
                    "      {\"formats\": [97, 99], \"min_format\": 97, \"max_format\": 99, \"directory\": \"overlay_97_99\"},\n" +
                    "      {\"formats\": [100, 104], \"min_format\": 100, \"max_format\": 104, \"directory\": \"overlay_100_104\"},\n" +
                    "      {\"formats\": [46, 104], \"min_format\": 46, \"max_format\": 104, \"directory\": \"overlay_shield_modern\"}\n" +
                    "    ]\n" +
                    "  }\n" +
                    "}\n";
            writeEntry(zos, written, "pack.mcmeta", mcmeta.getBytes(StandardCharsets.UTF_8));

            // 2. pack.png icon (resized from logo.jpg)
            Path logoPath = root.resolve("images").resolve("logo.jpg");
            if (Files.exists(logoPath)) {
                BufferedImage original = ImageIO.read(logoPath.toFile());
                if (original != null) {
                    BufferedImage scaled = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D g = scaled.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    g.drawImage(original, 0, 0, 128, 128, null);
                    g.dispose();
                    ByteArrayOutputStream iconBaos = new ByteArrayOutputStream();
                    ImageIO.write(scaled, "PNG", iconBaos);
                    writeEntry(zos, written, "pack.png", iconBaos.toByteArray());
                }
            }

            // 3. Card font and textures
            Path baseCardsDir = root.resolve("test-servers").resolve("original_mod").resolve("cards");
            Path targetCardsDir = baseCardsDir;
            if (Files.isDirectory(baseCardsDir)) {
                if ("RU".equalsIgnoreCase(lang) && Files.isDirectory(baseCardsDir.resolve("ru"))) {
                    targetCardsDir = baseCardsDir.resolve("ru");
                } else if ("EN".equalsIgnoreCase(lang) && Files.isDirectory(baseCardsDir.resolve("en"))) {
                    targetCardsDir = baseCardsDir.resolve("en");
                }
            } else {
                targetCardsDir = null;
                baseCardsDir = null;
            }

            List<Path> sourceImages = new ArrayList<>();
            if (targetCardsDir != null && Files.isDirectory(targetCardsDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(targetCardsDir, "*.png")) {
                    for (Path p : stream) sourceImages.add(p);
                }
            }
            if (sourceImages.isEmpty() && baseCardsDir != null && Files.isDirectory(baseCardsDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseCardsDir, "*.png")) {
                    for (Path p : stream) sourceImages.add(p);
                }
            }

            sourceImages.sort(Comparator.comparingInt(p -> {
                String digits = p.getFileName().toString().replaceAll("\\D+", "");
                return digits.isEmpty() ? 0 : Integer.parseInt(digits);
            }));

            int imgCount = sourceImages.isEmpty() ? 1 : sourceImages.size();
            List<String> providers = new ArrayList<>();
            int idx = 0;
            Set<Integer> usedCodepoints = new HashSet<>();

            for (FamilyCard fc : familyArt.values()) {
                List<Variation> slots = new ArrayList<>();
                if (fc.variations.isEmpty()) {
                    Variation v = new Variation();
                    v.rarity = fc.rarity != null ? fc.rarity : "COMMON";
                    v.art = fc.art;
                    slots.add(v);
                } else {
                    slots = fc.variations;
                }
                for (Variation v : slots) {
                    // Stable glyph per variation: familyId * 10 + rarity ordinal, mirrored by
                    // Card.getGlyphCodepoint() on the server.
                    int cp = GLYPH_BASE + fc.id * 10 + rarityOrdinal(v.rarity);
                    if (!usedCodepoints.add(cp)) continue; // duplicate rarity shares the slot
                    String artName = (v.art != null && !v.art.isBlank()) ? v.art : fc.art;
                    if (artName == null || artName.isBlank()) artName = "card_" + fc.id;
                    String texName = artName.endsWith(".png")
                            ? artName.substring(0, artName.length() - 4)
                            : artName;
                    String hex = String.format("%04X", cp);
                    providers.add("    { \"type\": \"bitmap\", \"file\": \"rounds:font/" + texName + ".png\", \"ascent\": 87, \"height\": 88, \"chars\": [\"\\u" + hex + "\"] }");

                    Path cardFile = null;
                    if ("BASE".equalsIgnoreCase(lang) || "BLANK".equalsIgnoreCase(lang)) {
                        // Base / clean template pack: strictly use clean original unbaked card art
                        if (fc.art != null) cardFile = resolveCardPng(fc.art, baseCardsDir, null);
                        if (cardFile == null) cardFile = resolveCardPng("card" + fc.id, baseCardsDir, null);
                        if (cardFile == null) cardFile = resolveCardPng("card_" + fc.id, baseCardsDir, null);
                        if (cardFile == null) cardFile = resolveCardPng("card_default", baseCardsDir, null);
                        if (cardFile == null && !sourceImages.isEmpty()) cardFile = sourceImages.get(idx % imgCount);
                    } else {
                        if (fc.variations.isEmpty()) {
                            // Legacy single card: prefer the baked texture generated for the family id.
                            cardFile = resolveCardPng("card_" + fc.id, targetCardsDir, baseCardsDir);
                            if (cardFile == null) cardFile = resolveCardPng("card" + fc.id, targetCardsDir, baseCardsDir);
                        }
                        if (cardFile == null) {
                            cardFile = resolveCardPng(artName, targetCardsDir, baseCardsDir);
                        }
                        if (cardFile == null && fc.art != null && !fc.art.equals(artName)) {
                            cardFile = resolveCardPng(fc.art, targetCardsDir, baseCardsDir);
                        }
                        if (cardFile == null) {
                            cardFile = resolveCardPng("card_default", targetCardsDir, baseCardsDir);
                        }
                        if (cardFile == null) {
                            cardFile = resolveCardPng("card_missing", targetCardsDir, baseCardsDir);
                        }
                        if (cardFile == null && !sourceImages.isEmpty()) {
                            cardFile = sourceImages.get(idx % imgCount);
                        }
                    }
                    if (cardFile != null) {
                        writeEntry(zos, written, "assets/rounds/textures/font/" + texName + ".png", Files.readAllBytes(cardFile));
                    }
                    idx++;
                }
            }

            String fontJson = "{\n  \"providers\": [\n" + String.join(",\n", providers) + "\n  ]\n}\n";
            writeEntry(zos, written, "assets/rounds/font/default.json", fontJson.getBytes(StandardCharsets.UTF_8));
            // Enlarged card preview font reusing the exact same textures (zero extra PNG size).
            // Low ascent extends the card downward from the tooltip baseline so it stays on screen.
            String largeFontJson = fontJson.replace("\"ascent\": 87, \"height\": 88", "\"ascent\": 8, \"height\": 140");
            writeEntry(zos, written, "assets/rounds/font/card_large.json", largeFontJson.getBytes(StandardCharsets.UTF_8));
            // Custom chest GUI overlay textures & font (PlayerMenu 27-slot & StatsView 54-slot)
            writeCustomGuiAssets(zos, written, lang);
            // NOTE: never write assets/minecraft/font/default.json here — it would replace
            // the vanilla default font providers and break all regular text rendering.

            // 4. Sounds
            Path soundsDir = root.resolve("test-servers").resolve("original_mod").resolve("sounds");
            if (Files.isDirectory(soundsDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(soundsDir, "*.ogg")) {
                    for (Path p : stream) {
                        writeEntry(zos, written, "assets/rounds/sounds/" + p.getFileName().toString(), Files.readAllBytes(p));
                    }
                }

                String soundsJson = "{\n" +
                        "  \"music1\": { \"category\": \"music\", \"sounds\": [ { \"name\": \"rounds:music1\", \"stream\": true } ] },\n" +
                        "  \"music2\": { \"category\": \"music\", \"sounds\": [ { \"name\": \"rounds:music2\", \"stream\": true } ] },\n" +
                        "  \"music3\": { \"category\": \"music\", \"sounds\": [ { \"name\": \"rounds:music3\", \"stream\": true } ] },\n" +
                        "  \"music4\": { \"category\": \"music\", \"sounds\": [ { \"name\": \"rounds:music4\", \"stream\": true } ] },\n" +
                        "  \"block\": { \"category\": \"player\", \"sounds\": [ \"rounds:block\" ] },\n" +
                        "  \"saw\": { \"category\": \"player\", \"sounds\": [ \"rounds:saw\" ] }\n" +
                        "}\n";
                writeEntry(zos, written, "assets/rounds/sounds.json", soundsJson.getBytes(StandardCharsets.UTF_8));

                // Vanilla sound silencer
                String[] vanillaEvents = new String[]{
                        "music.game", "music.creative", "music.menu", "music.under_water",
                        "music.end", "music.dragon", "music.credits",
                        "music.nether.nether_wastes", "music.nether.crimson_forest", "music.nether.warped_forest",
                        "music.nether.soul_sand_valley", "music.nether.basalt_deltas",
                        "music.overworld.deep_dark", "music.overworld.dripstone_caves", "music.overworld.grove",
                        "music.overworld.jagged_peaks", "music.overworld.lush_caves", "music.overworld.meadow",
                        "music.overworld.cherry_grove", "music.overworld.frozen_peaks", "music.overworld.snowy_slopes",
                        "music.overworld.stony_peaks", "music.overworld.flower_forest", "music.overworld.desert",
                        "music.overworld.badlands", "music.overworld.jungle", "music.overworld.sparse_jungle",
                        "music.overworld.bamboo_jungle", "music.overworld.forest", "music.overworld.old_growth_taiga",
                        "music.overworld.swamp", "music.overworld.mangrove_swamp"
                };
                StringBuilder sb = new StringBuilder("{\n");
                for (int v = 0; v < vanillaEvents.length; v++) {
                    sb.append("  \"").append(vanillaEvents[v]).append("\": { \"replace\": true, \"sounds\": [] }");
                    if (v < vanillaEvents.length - 1) sb.append(",");
                    sb.append("\n");
                }
                sb.append("}\n");
                writeEntry(zos, written, "assets/minecraft/sounds.json", sb.toString().getBytes(StandardCharsets.UTF_8));
            }

            // 5. Weapon 3D model and textures
            Path gunDir = root.resolve("test-servers").resolve("original_mod").resolve("gun");
            Path gunModelPath = gunDir.resolve("models").resolve("item").resolve("gun.json");
            Path gunTexPath = gunDir.resolve("textures").resolve("item").resolve("piton.png");
            if (Files.exists(gunModelPath) && Files.exists(gunTexPath)) {
                writeEntry(zos, written, "assets/rounds/textures/item/piton.png", Files.readAllBytes(gunTexPath));
                writeEntry(zos, written, "assets/rounds/models/item/gun.json", ensureParticleTexture(Files.readAllBytes(gunModelPath)));

                // Legacy model override (Minecraft 1.20.4 - 1.21.3)
                String stickModelJson = "{\n" +
                        "  \"parent\": \"minecraft:item/handheld\",\n" +
                        "  \"textures\": {\n" +
                        "    \"layer0\": \"minecraft:item/stick\"\n" +
                        "  },\n" +
                        "  \"overrides\": [\n" +
                        "    {\n" +
                        "      \"predicate\": {\n" +
                        "        \"custom_model_data\": 1\n" +
                        "      },\n" +
                        "      \"model\": \"rounds:item/gun\"\n" +
                        "    }\n" +
                        "  ]\n" +
                        "}\n";
                writeEntry(zos, written, "assets/minecraft/models/item/stick.json", stickModelJson.getBytes(StandardCharsets.UTF_8));

                // Modern item model definition (Minecraft 1.21.4+)
                String stickItemDefJson = "{\n" +
                        "  \"model\": {\n" +
                        "    \"type\": \"minecraft:range_dispatch\",\n" +
                        "    \"property\": \"minecraft:custom_model_data\",\n" +
                        "    \"fallback\": {\n" +
                        "      \"type\": \"minecraft:model\",\n" +
                        "      \"model\": \"minecraft:item/stick\"\n" +
                        "    },\n" +
                        "    \"entries\": [\n" +
                        "      {\n" +
                        "        \"threshold\": 1.0,\n" +
                        "        \"model\": {\n" +
                        "          \"type\": \"minecraft:model\",\n" +
                        "          \"model\": \"rounds:item/gun\"\n" +
                        "        }\n" +
                        "      }\n" +
                        "    ]\n" +
                        "  }\n" +
                        "}\n";
                writeEntry(zos, written, "assets/minecraft/items/stick.json", stickItemDefJson.getBytes(StandardCharsets.UTF_8));
            }

            // 6. HUDEngine HUD Overlay assets, fonts and shaders
            Path hudEngineZip = resolveHudEngineZip(root);
            if (hudEngineZip != null && Files.exists(hudEngineZip)) {
                try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(hudEngineZip))) {
                    ZipEntry ze;
                    byte[] transparentBossBarBytes = null;
                    while ((ze = zis.getNextEntry()) != null) {
                        String name = ze.getName();
                        if (!ze.isDirectory() && !"pack.mcmeta".equalsIgnoreCase(name)) {
                            if ("assets/minecraft/textures/gui/sprites/boss_bar/yellow_background.png".equals(name)
                                    || "assets/minecraft/textures/gui/sprites/boss_bar/yellow_progress.png".equals(name)) {
                                continue; // Yellow boss bar is used for the round timer and must remain visible
                            }
                            // The HUD text shaders are not shipped from HUDEngine.zip: they are stale and
                            // fail to compile on newer clients, which rejects the whole pack. Instead the
                            // builder writes self-contained, version-matched HUD shaders from
                            // tools/assets/hud_shaders (see writeHudShaders below).
                            if (name.endsWith(".vsh") || name.endsWith(".fsh") || name.endsWith(".glsl")) {
                                continue;
                            }
                            byte[] data = zis.readAllBytes();
                            if ("assets/minecraft/textures/gui/sprites/boss_bar/pink_background.png".equals(name)) {
                                transparentBossBarBytes = data;
                            }
                            if ("assets/hudengine/font/hud.json".equals(name)) {
                                data = ensureDynamicHudGlyphs(data);
                            }
                            writeEntry(zos, written, name, data);
                        }
                    }
                    if (transparentBossBarBytes != null) {
                        writeEntry(zos, written, "assets/minecraft/textures/gui/sprites/boss_bar/pink_background.png", transparentBossBarBytes);
                        writeEntry(zos, written, "assets/minecraft/textures/gui/sprites/boss_bar/pink_progress.png", transparentBossBarBytes);
                    }
                }
            }

            // 7. Self-contained HUD text shaders for every pack-format family.
            writeHudShaders(root, zos, written);

            // 8. Smaller shield models (legacy base for <=1.21.3, modern overlay for 1.21.4+).
            writeShieldModels(zos, written);
        }

        byte[] zipBytes = baos.toByteArray();
        Files.write(outZip, zipBytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        System.out.println("Generated: " + outZip.getFileName() + " (" + (zipBytes.length / 1024) + " KB)");
    }

    private static Path resolveHudEngineZip(Path root) {
        Path[] candidates = new Path[]{
                root.resolve("tools").resolve("assets").resolve("HUDEngine.zip"),
                root.resolve("rounds-core").resolve("src").resolve("main").resolve("resources").resolve("hudengine").resolve("HUDEngine.zip"),
                root.resolve("test-servers").resolve("26.2").resolve("plugins").resolve("HUDEngine").resolve("build").resolve("HUDEngine.zip")
        };
        for (Path c : candidates) {
            if (Files.exists(c)) return c;
        }
        return null;
    }

    private static Path resolveCardPng(String artName, Path targetCardsDir, Path baseCardsDir) {
        if (artName == null || artName.isBlank()) return null;
        String base = artName.endsWith(".png") ? artName : artName + ".png";
        if (targetCardsDir != null) {
            Path p = targetCardsDir.resolve(base);
            if (Files.exists(p)) return p;
        }
        if (baseCardsDir != null) {
            Path p = baseCardsDir.resolve(base);
            if (Files.exists(p)) return p;
        }
        return null;
    }

    private static byte[] ensureDynamicHudGlyphs(byte[] rawJson) {
        String jsonStr = new String(rawJson, StandardCharsets.UTF_8);
        if (jsonStr.contains("\\udb95\\udc00") || jsonStr.contains("\uDB95\uDC00")) {
            return rawJson;
        }
        int spaceIndex = jsonStr.indexOf("{\"type\":\"space\"");
        if (spaceIndex < 0) {
            spaceIndex = jsonStr.indexOf("{\"type\": \"space\"");
        }
        if (spaceIndex < 0) {
            return rawJson;
        }

        StringBuilder dynamicProviders = new StringBuilder();
        String[] colors = {"empty", "red", "green", "yellow", "blue"};
        for (int line = 0; line < 4; line++) {
            int ascentEmpty = -8400907 - line * 12;
            int ascentWin = -8409099 - line * 12;
            for (int c = 0; c < colors.length; c++) {
                String color = colors[c];
                int ascent = ("empty".equals(color)) ? ascentEmpty : ascentWin;
                int cp = 0xF5400 + line * 5 + c;
                int high = 0xD800 + ((cp - 0x10000) >> 10);
                int low = 0xDC00 + ((cp - 0x10000) & 0x3FF);
                dynamicProviders.append(String.format(
                        "{\"type\":\"bitmap\",\"file\":\"hudengine:image_frame_%s.png\",\"ascent\":%d,\"height\":16,\"chars\":[\"\\u%04x\\u%04x\"]},",
                        color, ascent, high, low
                ));
            }
        }

        String patched = jsonStr.substring(0, spaceIndex) + dynamicProviders + jsonStr.substring(spaceIndex);
        return patched.getBytes(StandardCharsets.UTF_8);
    }

    private static Path resolveHudShadersDir(Path root) {
        Path[] candidates = new Path[]{
                root.resolve("tools").resolve("assets").resolve("hud_shaders"),
                root.resolve("rounds-core").resolve("src").resolve("main").resolve("resources").resolve("hudengine").resolve("hud_shaders")
        };
        for (Path c : candidates) {
            if (Files.isDirectory(c)) return c;
        }
        return null;
    }

    /**
     * Copies the self-contained, version-matched HUD text shaders. Every overlay directory is
     * already named after its pack-format range in pack.mcmeta, so the client picks the right
     * shader without any server-side version detection. The {@code base/} family is written to
     * the pack root; all other families become overlay directories.
     */
    private static void writeHudShaders(Path root, ZipOutputStream zos, Set<String> written) throws IOException {
        Path shaderRoot = resolveHudShadersDir(root);
        if (shaderRoot == null) {
            System.err.println("Warning: HUD shader sources not found; the HUD overlay will stay invisible.");
            return;
        }
        List<Path> files;
        try (var paths = Files.walk(shaderRoot)) {
            files = paths.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".vsh") || n.endsWith(".fsh");
                    })
                    .sorted().toList();
        }
        for (Path p : files) {
            String rel = shaderRoot.relativize(p).toString().replace('\\', '/');
            String entryName = rel.startsWith("base/") ? rel.substring("base/".length()) : rel;
            writeEntry(zos, written, entryName, Files.readAllBytes(p));
        }
    }

    /**
     * Writes smaller in-hand shield models. Legacy model format (with builtin/entity parent
     * and the blocking override) is used up to 1.21.3; 1.21.4+ uses data-driven item models
     * and gets a separate overlay with the modern display-only model.
     */
    private static void writeShieldModels(ZipOutputStream zos, Set<String> written) throws IOException {
        String legacyShield = """
                {
                  "parent": "builtin/entity",
                  "gui_light": "front",
                  "textures": { "particle": "block/dark_oak_planks" },
                  "display": {
                    "thirdperson_righthand": { "rotation": [0, 90, 0], "translation": [10, 6, -4], "scale": [0.7, 0.7, 0.7] },
                    "thirdperson_lefthand": { "rotation": [0, 90, 0], "translation": [10, 6, 12], "scale": [0.7, 0.7, 0.7] },
                    "firstperson_righthand": { "rotation": [0, 180, 5], "translation": [-10, 2, -10], "scale": [0.8, 0.8, 0.8] },
                    "firstperson_lefthand": { "rotation": [0, 180, 5], "translation": [10, 0, -10], "scale": [0.8, 0.8, 0.8] },
                    "gui": { "rotation": [15, -25, -5], "translation": [2, 3, 0], "scale": [0.65, 0.65, 0.65] },
                    "fixed": { "rotation": [0, 180, 0], "translation": [-4.5, 4.5, -5], "scale": [0.55, 0.55, 0.55] },
                    "ground": { "rotation": [0, 0, 0], "translation": [2, 4, 2], "scale": [0.25, 0.25, 0.25] }
                  },
                  "overrides": [
                    { "predicate": { "blocking": 1 }, "model": "item/shield_blocking" }
                  ]
                }
                """;

        String legacyBlocking = """
                {
                  "parent": "builtin/entity",
                  "gui_light": "front",
                  "textures": { "particle": "block/dark_oak_planks" },
                  "display": {
                    "thirdperson_righthand": { "rotation": [45, 155, 0], "translation": [-3.49, 11, -2], "scale": [0.7, 0.7, 0.7] },
                    "thirdperson_lefthand": { "rotation": [45, 155, 0], "translation": [11.51, 7, 2.5], "scale": [0.7, 0.7, 0.7] },
                    "firstperson_righthand": { "rotation": [0, 180, -5], "translation": [-15, 5, -11], "scale": [0.8, 0.8, 0.8] },
                    "firstperson_lefthand": { "rotation": [0, 180, -5], "translation": [5, 5, -11], "scale": [0.8, 0.8, 0.8] },
                    "gui": { "rotation": [15, -25, -5], "translation": [2, 3, 0], "scale": [0.65, 0.65, 0.65] }
                  }
                }
                """;

        String modernShield = """
                {
                  "gui_light": "front",
                  "textures": { "particle": "block/dark_oak_planks" },
                  "display": {
                    "thirdperson_righthand": { "rotation": [0, 90, 0], "translation": [10, 6, -4], "scale": [0.7, 0.7, 0.7] },
                    "thirdperson_lefthand": { "rotation": [0, 90, 0], "translation": [10, 6, 12], "scale": [0.7, 0.7, 0.7] },
                    "firstperson_righthand": { "rotation": [0, 180, 5], "translation": [-10, 2, -10], "scale": [0.8, 0.8, 0.8] },
                    "firstperson_lefthand": { "rotation": [0, 180, 5], "translation": [10, 0, -10], "scale": [0.8, 0.8, 0.8] },
                    "gui": { "rotation": [15, -25, -5], "translation": [2, 3, 0], "scale": [0.65, 0.65, 0.65] },
                    "fixed": { "rotation": [0, 180, 0], "translation": [-4.5, 4.5, -5], "scale": [0.55, 0.55, 0.55] },
                    "ground": { "rotation": [0, 0, 0], "translation": [2, 4, 2], "scale": [0.25, 0.25, 0.25] }
                  }
                }
                """;

        String modernBlocking = """
                {
                  "gui_light": "front",
                  "textures": { "particle": "block/dark_oak_planks" },
                  "display": {
                    "thirdperson_righthand": { "rotation": [45, 155, 0], "translation": [-3.49, 11, -2], "scale": [0.7, 0.7, 0.7] },
                    "thirdperson_lefthand": { "rotation": [45, 155, 0], "translation": [11.51, 7, 2.5], "scale": [0.7, 0.7, 0.7] },
                    "firstperson_righthand": { "rotation": [0, 180, -5], "translation": [-15, 5, -11], "scale": [0.8, 0.8, 0.8] },
                    "firstperson_lefthand": { "rotation": [0, 180, -5], "translation": [5, 5, -11], "scale": [0.8, 0.8, 0.8] },
                    "gui": { "rotation": [15, -25, -5], "translation": [2, 3, 0], "scale": [0.65, 0.65, 0.65] }
                  }
                }
                """;

        writeEntry(zos, written, "assets/minecraft/models/item/shield.json",
                legacyShield.getBytes(StandardCharsets.UTF_8));
        writeEntry(zos, written, "assets/minecraft/models/item/shield_blocking.json",
                legacyBlocking.getBytes(StandardCharsets.UTF_8));
        writeEntry(zos, written, "overlay_shield_modern/assets/minecraft/models/item/shield.json",
                modernShield.getBytes(StandardCharsets.UTF_8));
        writeEntry(zos, written, "overlay_shield_modern/assets/minecraft/models/item/shield_blocking.json",
                modernBlocking.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeCustomGuiAssets(ZipOutputStream zos, Set<String> written, String lang) throws IOException {
        boolean isEn = "EN".equalsIgnoreCase(lang);
        writeEntry(zos, written, "assets/rounds/textures/font/gui_player_menu.png", renderPlayerMenuPng(isEn));
        writeEntry(zos, written, "assets/rounds/textures/font/gui_stats_menu.png", renderStatsMenuPng(isEn));
        StringBuilder cardsProviders = new StringBuilder();
        for (int p = 1; p <= 5; p++) {
            writeEntry(zos, written, "assets/rounds/textures/font/gui_cards_p" + p + ".png", renderCardsBarPng(isEn, p));
            cardsProviders.append(",\n    { \"type\": \"bitmap\", \"file\": \"rounds:font/gui_cards_p")
                    .append(p).append(".png\", \"ascent\": 13, \"height\": 222, \"chars\": [\"\\uE91").append(p).append("\"] }");
        }
        String guiFont = "{\n" +
                "  \"providers\": [\n" +
                "    { \"type\": \"space\", \"advances\": { \"\\uF008\": -8, \"\\uF001\": -1, \"\\uF080\": -128 } },\n" +
                "    { \"type\": \"bitmap\", \"file\": \"rounds:font/gui_player_menu.png\", \"ascent\": 13, \"height\": 166, \"chars\": [\"\\uE901\"] },\n" +
                "    { \"type\": \"bitmap\", \"file\": \"rounds:font/gui_stats_menu.png\", \"ascent\": 13, \"height\": 222, \"chars\": [\"\\uE902\"] }" +
                cardsProviders + "\n" +
                "  ]\n" +
                "}\n";
        writeEntry(zos, written, "assets/rounds/font/gui.json", guiFont.getBytes(StandardCharsets.UTF_8));

        // 16x16 fully transparent item texture for invisible clickable GUI hitboxes (no paper icons).
        BufferedImage invImg = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream invBaos = new ByteArrayOutputStream();
        ImageIO.write(invImg, "PNG", invBaos);
        writeEntry(zos, written, "assets/rounds/textures/item/invisible.png", invBaos.toByteArray());
        String invModel = "{\n  \"parent\": \"minecraft:item/generated\",\n  \"textures\": { \"layer0\": \"rounds:item/invisible\" }\n}\n";
        writeEntry(zos, written, "assets/rounds/models/item/invisible.json", invModel.getBytes(StandardCharsets.UTF_8));
        // Modern item definition (1.21.4+ / 26.x)
        String invItemDef = "{\n  \"model\": { \"type\": \"minecraft:model\", \"model\": \"rounds:item/invisible\" }\n}\n";
        writeEntry(zos, written, "assets/rounds/items/invisible.json", invItemDef.getBytes(StandardCharsets.UTF_8));
        // Legacy override (1.20.4 - 1.21.3) via paper custom_model_data 71200
        String paperOverride = "{\n  \"parent\": \"minecraft:item/generated\",\n  \"textures\": { \"layer0\": \"minecraft:item/paper\" },\n  \"overrides\": [\n    { \"predicate\": { \"custom_model_data\": 71200 }, \"model\": \"rounds:item/invisible\" }\n  ]\n}\n";
        writeEntry(zos, written, "assets/minecraft/models/item/paper.json", paperOverride.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] renderPlayerMenuPng(boolean isEn) throws IOException {
        BufferedImage img = new BufferedImage(176, 166, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
        // Light vanilla-style outer frame
        drawPanel(g, 0, 0, 176, 166, new Color(0xC6, 0xC6, 0xC6), new Color(0xFF, 0xFF, 0xFF), new Color(0x55, 0x55, 0x55));
        // Title badge
        drawPanel(g, 42, 2, 92, 13, new Color(0xDC, 0xDC, 0xDC), new Color(0xFF, 0xFF, 0xFF), new Color(0x70, 0x70, 0x70));
        // Left big tile: Cards -> covers rows 0-1, cols 0-3 (x=7..85, y=17..52)
        drawTile(g, 7, 17, 78, 35, new Color(0xF5, 0xA6, 0x23), new Color(0xFF, 0xCB, 0x5B), new Color(0xB6, 0x6F, 0x0A));
        drawCardIcon(g, 36, 20);
        drawCenteredShadow(g, isEn ? "CARDS" : "\u041a\u0410\u0420\u0422\u041e\u0427\u041a\u0418", 46, 48, Color.WHITE, 9);
        // Right big tile: Stats -> covers rows 0-1, cols 5-8 (x=91..169, y=17..52)
        drawTile(g, 91, 17, 78, 35, new Color(0x2B, 0x9E, 0xD8), new Color(0x63, 0xC5, 0xF5), new Color(0x14, 0x64, 0x8F));
        drawBarsIcon(g, 119, 21);
        drawCenteredShadow(g, isEn ? "STATS" : "\u0421\u0422\u0410\u0422\u0418\u0421\u0422\u0418\u041a\u0410", 130, 48, Color.WHITE, 9);
        // Full-width red close bar under both tiles -> covers row 2, slots 18-26 (x=7..169, y=54..70)
        drawTile(g, 7, 54, 162, 16, new Color(0xC9, 0x45, 0x3C), new Color(0xE8, 0x6E, 0x65), new Color(0x82, 0x24, 0x1E));
        drawCenteredShadow(g, isEn ? "CLOSE" : "\u0417\u0410\u041a\u0420\u042b\u0422\u042c", 88, 65, Color.WHITE, 9);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }

    private static byte[] renderCardsBarPng(boolean isEn, int page) throws IOException {
        BufferedImage img = new BufferedImage(176, 222, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        // Bottom row only (slots 45..53, y=107..125); upper card slots remain transparent.
        drawTile(g, 7, 107, 52, 18, new Color(0x8E, 0x96, 0xA4), new Color(0xB8, 0xBF, 0xCB), new Color(0x56, 0x5D, 0x69));
        drawPixelCentered(g, isEn ? "BACK" : "\u041d\u0410\u0417\u0410\u0414", 33, 113, Color.WHITE, true);
        drawTile(g, 62, 107, 52, 18, new Color(0xF5, 0xA6, 0x23), new Color(0xFF, 0xCB, 0x5B), new Color(0xB6, 0x6F, 0x0A));
        String pageLabel = (isEn ? "PAGE " : "\u0421\u0422\u0420. ") + page;
        drawPixelCentered(g, pageLabel, 88, 113, Color.WHITE, true);
        drawTile(g, 117, 107, 52, 18, new Color(0xC9, 0x45, 0x3C), new Color(0xE8, 0x6E, 0x65), new Color(0x82, 0x24, 0x1E));
        drawPixelCentered(g, isEn ? "EXIT" : "\u0412\u042b\u0425\u041e\u0414", 143, 113, Color.WHITE, true);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }

    private static byte[] renderStatsMenuPng(boolean isEn) throws IOException {
        BufferedImage img = new BufferedImage(176, 222, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        // Light frame matching Player Menu
        drawPanel(g, 0, 0, 176, 222, new Color(0xC6, 0xC6, 0xC6), new Color(0xFF, 0xFF, 0xFF), new Color(0x55, 0x55, 0x55));
        // Header badge
        drawPanel(g, 38, 2, 100, 13, new Color(0xDC, 0xDC, 0xDC), new Color(0xFF, 0xFF, 0xFF), new Color(0x70, 0x70, 0x70));
        drawPixelCentered(g, isEn ? "PLAYER STATS" : "\u0421\u0422\u0410\u0422\u0418\u0421\u0422\u0418\u041a\u0410", 88, 6, new Color(0x2B, 0x2B, 0x2B), false);

        // 3 parallel vertical banners: Attack (red), Defense (blue), Bullets (gold)
        int by = 18, bh = 86, bw = 52;
        // Banner 1: Attack
        drawTile(g, 7, by, bw, bh, new Color(0xD9, 0x4E, 0x45), new Color(0xF2, 0x7C, 0x74), new Color(0x93, 0x2A, 0x24));
        drawSwordIcon(g, 25, by + 6);
        drawPixelCentered(g, isEn ? "ATTACK" : "\u0410\u0422\u0410\u041a\u0410", 33, by + 29, Color.WHITE, true);
        g.setColor(new Color(0, 0, 0, 70));
        g.fillRect(11, by + 38, bw - 8, 1);
        drawPixelCentered(g, isEn ? "DAMAGE" : "\u0423\u0420\u041e\u041d", 33, by + 46, new Color(0xFF, 0xF5, 0xF4), true);
        drawPixelCentered(g, isEn ? "ATK SPEED" : "\u0421\u041a\u041e\u0420. \u0410\u0422\u0410\u041a\u0418", 33, by + 58, new Color(0xFF, 0xF5, 0xF4), true);
        drawPixelCentered(g, isEn ? "AMMO" : "\u041f\u0410\u0422\u0420\u041e\u041d\u042b", 33, by + 70, new Color(0xFF, 0xF5, 0xF4), true);

        // Banner 2: Defense
        drawTile(g, 62, by, bw, bh, new Color(0x2B, 0x9E, 0xD8), new Color(0x63, 0xC5, 0xF5), new Color(0x14, 0x64, 0x8F));
        drawShieldIcon(g, 80, by + 6);
        drawPixelCentered(g, isEn ? "DEFENSE" : "\u0417\u0410\u0429\u0418\u0422\u0410", 88, by + 29, Color.WHITE, true);
        g.setColor(new Color(0, 0, 0, 70));
        g.fillRect(66, by + 38, bw - 8, 1);
        drawPixelCentered(g, isEn ? "HEALTH" : "\u0417\u0414\u041e\u0420\u041e\u0412\u042c\u0415", 88, by + 46, new Color(0xF0, 0xFA, 0xFF), true);
        drawPixelCentered(g, isEn ? "SHIELD" : "\u0429\u0418\u0422", 88, by + 58, new Color(0xF0, 0xFA, 0xFF), true);
        drawPixelCentered(g, isEn ? "SHIELD CD" : "\u041a\u0414 \u0429\u0418\u0422\u0410", 88, by + 70, new Color(0xF0, 0xFA, 0xFF), true);

        // Banner 3: Bullets
        drawTile(g, 117, by, bw, bh, new Color(0xF5, 0xA6, 0x23), new Color(0xFF, 0xCB, 0x5B), new Color(0xB6, 0x6F, 0x0A));
        drawArrowIcon(g, 135, by + 6);
        drawPixelCentered(g, isEn ? "BULLETS" : "\u041f\u0423\u041b\u0418", 143, by + 29, Color.WHITE, true);
        g.setColor(new Color(0, 0, 0, 70));
        g.fillRect(121, by + 38, bw - 8, 1);
        drawPixelCentered(g, isEn ? "RELOAD" : "\u041f\u0415\u0420\u0415\u0417\u0410\u0420.", 143, by + 46, new Color(0xFF, 0xFA, 0xEE), true);
        drawPixelCentered(g, isEn ? "SPEED" : "\u0421\u041a\u041e\u0420\u041e\u0421\u0422\u042c", 143, by + 58, new Color(0xFF, 0xFA, 0xEE), true);
        drawPixelCentered(g, isEn ? "BOUNCE" : "\u041e\u0422\u0421\u041a\u041e\u041a\u0418", 143, by + 70, new Color(0xFF, 0xFA, 0xEE), true);

        // Bottom control buttons (row 5: y=107..125, slots 45, 49, 53)
        drawTile(g, 7, 107, 46, 17, new Color(0x8E, 0x96, 0xA4), new Color(0xB8, 0xBF, 0xCB), new Color(0x56, 0x5D, 0x69));
        drawPixelCentered(g, isEn ? "BACK" : "\u041d\u0410\u0417\u0410\u0414", 30, 113, Color.WHITE, true);
        drawTile(g, 62, 107, 52, 17, new Color(0xF5, 0xA6, 0x23), new Color(0xFF, 0xCB, 0x5B), new Color(0xB6, 0x6F, 0x0A));
        drawPixelCentered(g, isEn ? "CARDS" : "\u041a\u0410\u0420\u0422\u042b", 88, 113, Color.WHITE, true);
        drawTile(g, 123, 107, 46, 17, new Color(0xC9, 0x45, 0x3C), new Color(0xE8, 0x6E, 0x65), new Color(0x82, 0x24, 0x1E));
        drawPixelCentered(g, isEn ? "CLOSE" : "\u0417\u0410\u041a\u0420\u042b\u0422\u042c", 146, 113, Color.WHITE, true);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }

    private static void drawPixelCentered(Graphics2D g, String text, int cx, int y, Color color, boolean shadow) {
        String upper = text.toUpperCase(java.util.Locale.ROOT);
        int width = 0;
        for (int i = 0; i < upper.length(); i++) {
            String[] glyph = pixelGlyph(upper.charAt(i));
            width += glyph[0].length() + (i < upper.length() - 1 ? 1 : 0);
        }
        int x = cx - width / 2;
        if (shadow) {
            g.setColor(new Color(0, 0, 0, 125));
            drawPixelString(g, upper, x + 1, y + 1);
        }
        g.setColor(color);
        drawPixelString(g, upper, x, y);
    }

    private static void drawPixelString(Graphics2D g, String upper, int x, int y) {
        int curX = x;
        for (int i = 0; i < upper.length(); i++) {
            String[] glyph = pixelGlyph(upper.charAt(i));
            for (int row = 0; row < glyph.length; row++) {
                String line = glyph[row];
                for (int col = 0; col < line.length(); col++) {
                    if (line.charAt(col) == '#') {
                        g.fillRect(curX + col, y + row, 1, 1);
                    }
                }
            }
            curX += glyph[0].length() + 1;
        }
    }

    private static String[] pixelGlyph(char c) {
        return switch (c) {
            case ' ' -> new String[]{"..", "..", "..", "..", ".."};
            case '.' -> new String[]{".", ".", ".", ".", "#"};
            case '0' -> new String[]{".#.", "#.#", "#.#", "#.#", ".#."};
            case '1' -> new String[]{".#.", "##.", ".#.", ".#.", "###"};
            case '2' -> new String[]{"##.", "..#", ".#.", "#..", "###"};
            case '3' -> new String[]{"##.", "..#", ".#.", "..#", "##."};
            case '4' -> new String[]{"#.#", "#.#", "###", "..#", "..#"};
            case '5' -> new String[]{"###", "#..", "##.", "..#", "##."};
            case '6' -> new String[]{".##", "#..", "###", "#.#", ".#."};
            case '7' -> new String[]{"###", "..#", ".#.", ".#.", ".#."};
            case '8' -> new String[]{".#.", "#.#", ".#.", "#.#", ".#."};
            case '9' -> new String[]{".#.", "#.#", ".##", "..#", "##."};
            case 'A', '\u0410' -> new String[]{".#.", "#.#", "###", "#.#", "#.#"};
            case 'B', '\u0412' -> new String[]{"##.", "#.#", "##.", "#.#", "##."};
            case 'C', '\u0421' -> new String[]{".##", "#..", "#..", "#..", ".##"};
            case 'D' -> new String[]{"##.", "#.#", "#.#", "#.#", "##."};
            case 'E', '\u0415' -> new String[]{"###", "#..", "##.", "#..", "###"};
            case 'F' -> new String[]{"###", "#..", "##.", "#..", "#.."};
            case 'G' -> new String[]{".##", "#..", "#.#", "#.#", ".##"};
            case 'H', '\u041d' -> new String[]{"#.#", "#.#", "###", "#.#", "#.#"};
            case 'I' -> new String[]{"###", ".#.", ".#.", ".#.", "###"};
            case 'K', '\u041a' -> new String[]{"#.#", "#.#", "##.", "#.#", "#.#"};
            case 'L' -> new String[]{"#..", "#..", "#..", "#..", "###"};
            case 'M', '\u041c' -> new String[]{"#...#", "##.##", "#.#.#", "#...#", "#...#"};
            case 'N' -> new String[]{"#..#", "##.#", "#.##", "#..#", "#..#"};
            case 'O', '\u041e' -> new String[]{".#.", "#.#", "#.#", "#.#", ".#."};
            case 'P', '\u0420' -> new String[]{"##.", "#.#", "##.", "#..", "#.."};
            case 'R' -> new String[]{"##.", "#.#", "##.", "#.#", "#.#"};
            case 'S' -> new String[]{".##", "#..", ".#.", "..#", "##."};
            case 'T', '\u0422' -> new String[]{"###", ".#.", ".#.", ".#.", ".#."};
            case 'U' -> new String[]{"#.#", "#.#", "#.#", "#.#", ".#."};
            case 'V' -> new String[]{"#.#", "#.#", "#.#", ".#.", ".#."};
            case 'W' -> new String[]{"#...#", "#...#", "#.#.#", "##.##", "#...#"};
            case 'X', '\u0425' -> new String[]{"#.#", "#.#", ".#.", "#.#", "#.#"};
            case 'Y', '\u0423' -> new String[]{"#.#", "#.#", ".##", "..#", "##."};
            case 'Z' -> new String[]{"###", "..#", ".#.", "#..", "###"};
            case '\u0411' -> new String[]{"###", "#..", "##.", "#.#", "##."};
            case '\u0413' -> new String[]{"###", "#..", "#..", "#..", "#.."};
            case '\u0414' -> new String[]{".##.", ".#.#", ".#.#", "####", "#..#"};
            case '\u0416' -> new String[]{"#.#.#", "#.#.#", ".###.", "#.#.#", "#.#.#"};
            case '\u0417' -> new String[]{"##.", "..#", ".#.", "..#", "##."};
            case '\u0418' -> new String[]{"#..#", "#.##", "##.#", "#..#", "#..#"};
            case '\u0419' -> new String[]{".#.", "#.#", "#.#", "###", "#.#"};
            case '\u041b' -> new String[]{".###", ".#.#", ".#.#", ".#.#", "#..#"};
            case '\u041f' -> new String[]{"###", "#.#", "#.#", "#.#", "#.#"};
            case '\u0424' -> new String[]{".###.", "#.#.#", ".###.", "..#..", "..#.."};
            case '\u0426' -> new String[]{"#.#.", "#.#.", "#.#.", "####", "...#"};
            case '\u0427' -> new String[]{"#.#", "#.#", "###", "..#", "..#"};
            case '\u0428' -> new String[]{"#.#.#", "#.#.#", "#.#.#", "#.#.#", "#####"};
            case '\u0429' -> new String[]{"#.#.#.", "#.#.#.", "#.#.#.", "######", ".....#"};
            case '\u042b' -> new String[]{"#..#", "#..#", "##.#", "#.##", "##.#"};
            case '\u042c' -> new String[]{"#..", "#..", "##.", "#.#", "##."};
            case '\u042d' -> new String[]{"##.", "..#", ".##", "..#", "##."};
            case '\u042e' -> new String[]{"#.###", "#.#.#", "###.#", "#.#.#", "#.###"};
            case '\u042f' -> new String[]{".##", "#.#", ".##", "#.#", "#.#"};
            default -> new String[]{".", ".", ".", ".", "."};
        };
    }

    private static void drawSwordIcon(Graphics2D g, int x, int y) {
        g.setColor(new Color(0x5A, 0x1A, 0x16));
        g.fillRect(x + 11, y + 1, 4, 4);
        g.setColor(Color.WHITE);
        for (int i = 0; i < 9; i++) {
            g.fillRect(x + 11 - i, y + 2 + i, 3, 3);
        }
        g.setColor(new Color(0xFF, 0xD1, 0x66));
        g.fillRect(x + 2, y + 10, 8, 2);
        g.fillRect(x + 4, y + 8, 2, 6);
        g.setColor(new Color(0x5C, 0x38, 0x1E));
        g.fillRect(x + 1, y + 13, 3, 3);
    }

    private static void drawShieldIcon(Graphics2D g, int x, int y) {
        g.setColor(new Color(0x0E, 0x46, 0x66));
        g.fillRect(x + 1, y + 1, 14, 10);
        g.fillRect(x + 3, y + 11, 10, 3);
        g.fillRect(x + 5, y + 14, 6, 2);
        g.setColor(Color.WHITE);
        g.fillRect(x + 2, y + 2, 12, 8);
        g.fillRect(x + 4, y + 10, 8, 3);
        g.fillRect(x + 6, y + 13, 4, 2);
        g.setColor(new Color(0x63, 0xC5, 0xF5));
        g.fillRect(x + 4, y + 4, 8, 4);
    }

    private static void drawArrowIcon(Graphics2D g, int x, int y) {
        g.setColor(new Color(0x6E, 0x43, 0x05));
        g.fillRect(x + 9, y + 1, 5, 5);
        g.setColor(Color.WHITE);
        for (int i = 0; i < 8; i++) {
            g.fillRect(x + 10 - i, y + 3 + i, 2, 2);
        }
        g.fillRect(x + 8, y + 2, 5, 2);
        g.fillRect(x + 11, y + 2, 2, 5);
        g.setColor(new Color(0xFF, 0xF2, 0xCC));
        g.fillRect(x + 1, y + 11, 4, 4);
    }

    private static void drawPanel(Graphics2D g, int x, int y, int w, int h, Color fill, Color hi, Color lo) {
        g.setColor(fill);
        g.fillRect(x, y, w, h);
        g.setColor(hi);
        g.fillRect(x, y, w, 1);
        g.fillRect(x, y, 1, h);
        g.setColor(lo);
        g.fillRect(x, y + h - 1, w, 1);
        g.fillRect(x + w - 1, y, 1, h);
    }

    private static void drawTile(Graphics2D g, int x, int y, int w, int h, Color fill, Color hi, Color lo) {
        g.setColor(new Color(0x18, 0x18, 0x18));
        g.drawRect(x, y, w - 1, h - 1);
        g.setColor(fill);
        g.fillRect(x + 1, y + 1, w - 2, h - 2);
        g.setColor(hi);
        g.fillRect(x + 1, y + 1, w - 2, 2);
        g.fillRect(x + 1, y + 1, 1, h - 2);
        g.setColor(lo);
        g.fillRect(x + 1, y + h - 3, w - 2, 2);
    }

    private static void drawCardIcon(Graphics2D g, int x, int y) {
        g.setColor(new Color(0x4A, 0x2C, 0x05));
        g.fillRect(x - 1, y + 2, 13, 17);
        g.setColor(new Color(0xFF, 0xE8, 0xB6));
        g.fillRect(x, y + 3, 11, 15);
        g.setColor(new Color(0x4A, 0x2C, 0x05));
        g.fillRect(x + 6, y - 1, 14, 18);
        g.setColor(Color.WHITE);
        g.fillRect(x + 7, y, 12, 16);
        g.setColor(new Color(0xF5, 0xA6, 0x23));
        g.fillRect(x + 8, y + 1, 10, 8);
        g.setColor(new Color(0x2B, 0x3A, 0x4A));
        g.fillRect(x + 8, y + 11, 10, 4);
    }

    private static void drawBarsIcon(Graphics2D g, int x, int y) {
        g.setColor(new Color(0x0E, 0x46, 0x66));
        g.fillRect(x - 1, y + 14, 24, 2);
        g.setColor(Color.WHITE);
        g.fillRect(x + 1, y + 7, 5, 7);
        g.fillRect(x + 9, y + 2, 5, 12);
        g.fillRect(x + 17, y + 5, 5, 9);
        g.setColor(new Color(0xFF, 0xD1, 0x66));
        g.fillRect(x + 9, y, 5, 2);
    }

    private static void drawCentered(Graphics2D g, String text, int cx, float y, Color color, float size) {
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12).deriveFont(size));
        FontMetrics fm = g.getFontMetrics();
        g.setColor(color);
        g.drawString(text, cx - fm.stringWidth(text) / 2f, y);
    }

    private static void drawCenteredShadow(Graphics2D g, String text, int cx, float y, Color color, float size) {
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12).deriveFont(size));
        FontMetrics fm = g.getFontMetrics();
        float tx = cx - fm.stringWidth(text) / 2f;
        g.setColor(new Color(0, 0, 0, 120));
        g.drawString(text, tx + 0.8f, y + 0.8f);
        g.setColor(color);
        g.drawString(text, tx, y);
    }

    private static void writeEntry(ZipOutputStream zos, Set<String> written, String entryName, byte[] data) throws IOException {
        String normalized = entryName.replace('\\', '/');
        if (written != null && !written.add(normalized)) {
            return;
        }
        ZipEntry entry = new ZipEntry(normalized);
        // Fixed timestamp keeps the generated archives byte-for-byte reproducible, so the
        // SHA-1 values published in the readme stay valid across rebuilds.
        entry.setTimeLocal(java.time.LocalDateTime.of(2020, 1, 1, 0, 0, 0));
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }

    /**
     * Ensures the weapon model declares a {@code particle} texture. Minecraft 1.21.5+ item models
     * require it, and its absence triggers a "Missing texture references ... particle" warning.
     * If missing, the particle is set to the same piton texture used by the model.
     */
    private static byte[] ensureParticleTexture(byte[] modelBytes) {
        String s = new String(modelBytes, StandardCharsets.UTF_8);
        if (s.contains("\"particle\"")) {
            return modelBytes;
        }
        s = s.replace(
                "\"1\": \"rounds:item/piton\"",
                "\"1\": \"rounds:item/piton\",\n    \"particle\": \"rounds:item/piton\""
        );
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
