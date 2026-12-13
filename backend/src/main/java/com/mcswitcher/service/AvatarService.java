package com.mcswitcher.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves real Minecraft player skins (local .minecraft/assets/skins, Mojang profile API,
 * local client JAR default skins, or embedded classic Steve/Alex) and renders crisp
 * 3D isometric heads (with 2nd-layer hat/hair) or 2D layered face icons.
 */
@Service
public class AvatarService {

    private static final int AVATAR_SIZE = 128;
    private static final long SKIN_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000;
    private static final Pattern VALID_USERNAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final List<String> DEFAULT_SKIN_NAMES = List.of(
            "steve", "alex", "sunny", "kai", "ari", "noor", "zuri", "efe", "makena"
    );

    private final PlayerNameResolver playerNameResolver;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Path skinCacheDir;

    private final ConcurrentHashMap<String, byte[]> renderedCache = new ConcurrentHashMap<>();
    private final Set<String> negativeUsernames = ConcurrentHashMap.newKeySet();
    private volatile Map<String, BufferedImage> defaultJarSkinsCache;

    public AvatarService(PlayerNameResolver playerNameResolver, ObjectMapper objectMapper) {
        this.playerNameResolver = playerNameResolver;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(2500))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.skinCacheDir = Path.of(System.getProperty("user.home"), ".mc-save-switcher", "skins");
    }

    public byte[] getAvatarPng(String uuid, String playerName, String style) throws IOException {
        String normStyle = "2d".equalsIgnoreCase(style) ? "2d" : "3d";
        String normUuid = PlayerNameResolver.normalizeUuid(uuid);
        String cleanName = playerName != null ? playerName.trim() : "";
        String cacheKey = (normUuid != null ? normUuid : uuid) + "|" + cleanName.toLowerCase(Locale.ROOT) + "|" + normStyle;

        byte[] cached = renderedCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        BufferedImage rawSkin = resolveSkin(normUuid, cleanName);
        BufferedImage skin = normalizeSkin(rawSkin);
        byte[] rendered = "2d".equals(normStyle) ? render2dFacePng(skin) : render3dHeadPng(skin);
        renderedCache.put(cacheKey, rendered);
        return rendered;
    }

    private BufferedImage resolveSkin(String normUuid, String playerName) {
        // Tier 1 & 2: Valid online Mojang UUID (v4)
        if (normUuid != null && normUuid.charAt(14) == '4') {
            BufferedImage cached = readCachedSkin(normUuid + ".png");
            if (cached != null) return cached;

            String hex32 = normUuid.replace("-", "");
            BufferedImage fetched = fetchSkinByMojangUuid(hex32);
            if (fetched != null) {
                writeCachedSkin(normUuid + ".png", fetched);
                return fetched;
            }
        }

        // Tier 3: Username lookup for offline-mode players who happen to use a real MC username
        if (playerName != null && VALID_USERNAME.matcher(playerName).matches()) {
            String lower = playerName.toLowerCase(Locale.ROOT);
            String fileKey = "name_" + lower + ".png";
            BufferedImage cached = readCachedSkin(fileKey);
            if (cached != null) return cached;

            if (!negativeUsernames.contains(lower)) {
                String mojangId = fetchMojangUuidByName(playerName);
                if (mojangId != null) {
                    BufferedImage fetched = fetchSkinByMojangUuid(mojangId);
                    if (fetched != null) {
                        writeCachedSkin(fileKey, fetched);
                        return fetched;
                    }
                } else {
                    negativeUsernames.add(lower);
                }
            }
        }

        // Tier 4: Deterministic official default skin from local client JAR or embedded Steve/Alex
        String seed = normUuid != null ? normUuid : (playerName != null ? playerName : "steve");
        int idx = Math.floorMod(seed.hashCode(), DEFAULT_SKIN_NAMES.size());
        String skinName = DEFAULT_SKIN_NAMES.get(idx);

        Map<String, BufferedImage> jarSkins = getOrLoadDefaultJarSkins();
        BufferedImage jarSkin = jarSkins.get(skinName);
        if (jarSkin != null) {
            return jarSkin;
        }
        return buildEmbeddedDefaultSkin(idx % 2 == 0);
    }

    private BufferedImage fetchSkinByMojangUuid(String hex32) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://sessionserver.mojang.com/session/minecraft/profile/" + hex32))
                    .timeout(Duration.ofMillis(3000))
                    .header("User-Agent", "MCSaveSwitcher/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return null;
            }

            Map<String, Object> prof = objectMapper.readValue(resp.body(), new TypeReference<>() {});
            Object propsObj = prof.get("properties");
            if (!(propsObj instanceof List<?> props) || props.isEmpty()) {
                return null;
            }
            for (Object item : props) {
                if (item instanceof Map<?, ?> prop && "textures".equals(prop.get("name"))) {
                    String b64 = String.valueOf(prop.get("value"));
                    String json = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
                    Map<String, Object> texMap = objectMapper.readValue(json, new TypeReference<>() {});
                    Object textures = texMap.get("textures");
                    if (textures instanceof Map<?, ?> tm && tm.get("SKIN") instanceof Map<?, ?> skinMap) {
                        Object urlObj = skinMap.get("url");
                        if (urlObj instanceof String rawUrl && !rawUrl.isBlank()) {
                            return loadSkinFromTextureUrl(rawUrl);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String fetchMojangUuidByName(String playerName) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.mojang.com/users/profiles/minecraft/" + playerName))
                    .timeout(Duration.ofMillis(2500))
                    .header("User-Agent", "MCSaveSwitcher/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                Map<String, Object> map = objectMapper.readValue(resp.body(), new TypeReference<>() {});
                Object id = map.get("id");
                if (id instanceof String s && s.length() == 32) {
                    return s;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private BufferedImage loadSkinFromTextureUrl(String rawUrl) {
        int slash = rawUrl.lastIndexOf('/');
        String hash = slash >= 0 ? rawUrl.substring(slash + 1) : "";

        // 1. Check local .minecraft/assets/skins/<2hex>/<hash> first
        if (hash.length() >= 4) {
            String prefix = hash.substring(0, 2);
            for (Path mcRoot : playerNameResolver.findMinecraftRoots(null)) {
                Path localSkin = mcRoot.resolve("assets").resolve("skins").resolve(prefix).resolve(hash);
                if (Files.isRegularFile(localSkin)) {
                    try {
                        BufferedImage img = ImageIO.read(localSkin.toFile());
                        if (img != null) return img;
                    } catch (IOException ignored) {
                    }
                }
            }
        }

        // 2. Download over HTTPS from textures.minecraft.net
        String httpsUrl = rawUrl.startsWith("http://") ? "https://" + rawUrl.substring(7) : rawUrl;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(httpsUrl))
                    .timeout(Duration.ofMillis(3500))
                    .header("User-Agent", "MCSaveSwitcher/1.0")
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                return ImageIO.read(new ByteArrayInputStream(resp.body()));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private Map<String, BufferedImage> getOrLoadDefaultJarSkins() {
        Map<String, BufferedImage> existing = defaultJarSkinsCache;
        if (existing != null) {
            return existing;
        }
        Map<String, BufferedImage> loaded = new ConcurrentHashMap<>();
        for (Path mcRoot : playerNameResolver.findMinecraftRoots(null)) {
            Path versionsDir = mcRoot.resolve("versions");
            if (!Files.isDirectory(versionsDir)) continue;
            try (Stream<Path> verStream = Files.list(versionsDir)) {
                List<Path> dirs = verStream.filter(Files::isDirectory).toList();
                for (Path verDir : dirs) {
                    String verName = verDir.getFileName().toString();
                    Path jar = verDir.resolve(verName + ".jar");
                    if (!Files.isRegularFile(jar)) continue;
                    try (ZipFile zf = new ZipFile(jar.toFile())) {
                        for (String name : DEFAULT_SKIN_NAMES) {
                            if (loaded.containsKey(name)) continue;
                            ZipEntry entry = zf.getEntry("assets/minecraft/textures/entity/player/wide/" + name + ".png");
                            if (entry != null) {
                                try (InputStream is = zf.getInputStream(entry)) {
                                    BufferedImage img = ImageIO.read(is);
                                    if (img != null) loaded.put(name, img);
                                }
                            }
                        }
                    } catch (IOException ignored) {
                    }
                    if (loaded.size() == DEFAULT_SKIN_NAMES.size()) break;
                }
            } catch (IOException ignored) {
            }
            if (loaded.size() == DEFAULT_SKIN_NAMES.size()) break;
        }
        defaultJarSkinsCache = loaded;
        return loaded;
    }

    private BufferedImage readCachedSkin(String fileName) {
        try {
            Path p = skinCacheDir.resolve(fileName);
            if (Files.isRegularFile(p)) {
                long age = System.currentTimeMillis() - Files.getLastModifiedTime(p).toMillis();
                if (age < SKIN_CACHE_TTL_MS) {
                    return ImageIO.read(p.toFile());
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void writeCachedSkin(String fileName, BufferedImage img) {
        try {
            Files.createDirectories(skinCacheDir);
            ImageIO.write(img, "PNG", skinCacheDir.resolve(fileName).toFile());
        } catch (Exception ignored) {
        }
    }

    /**
     * Normalizes 64x32 or 64x64 skins into 64x64 ARGB and strips opaque hat regions
     * from legacy 64x32 textures (Mojang's Notch transparency hack).
     */
    static BufferedImage normalizeSkin(BufferedImage src) {
        BufferedImage out = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, 64, Math.min(64, src.getHeight()), 0, 0, Math.min(64, src.getWidth()), Math.min(64, src.getHeight()), null);
        g.dispose();

        // Check hat region [32..63, 0..31]: if every single pixel is opaque (>= 128 alpha), clear it
        boolean allOpaque = true;
        outer:
        for (int y = 0; y < 32; y++) {
            for (int x = 32; x < 64; x++) {
                int alpha = (out.getRGB(x, y) >>> 24) & 0xFF;
                if (alpha < 128) {
                    allOpaque = false;
                    break outer;
                }
            }
        }
        if (allOpaque) {
            for (int y = 0; y < 32; y++) {
                for (int x = 32; x < 64; x++) {
                    out.setRGB(x, y, 0x00000000);
                }
            }
        }
        return out;
    }

    /**
     * Renders a crisp 3D isometric Minecraft head (inner head [-1, 1]^3 + outer hat [-1.10, 1.10]^3)
     * using 2x2 supersampled orthographic ray-box casting for anti-aliased edges and sharp texels.
     */
    public static byte[] render3dHeadPng(BufferedImage skin) throws IOException {
        final int N = AVATAR_SIZE * 2; // 256x256 supersampled buffer
        final double VIEW = 1.72;
        final double az = Math.toRadians(-32.0);
        final double el = Math.toRadians(24.0);

        final double vx = Math.sin(az) * Math.cos(el);
        final double vy = Math.sin(el);
        final double vz = Math.cos(az) * Math.cos(el);

        final double rl = Math.hypot(vz, -vx);
        final double rx = vz / rl;
        final double ry = 0.0;
        final double rz = -vx / rl;

        final double ux = vy * rz - vz * ry;
        final double uy = vz * rx - vx * rz;
        final double uz = vx * ry - vy * rx;

        final double dx = -vx;
        final double dy = -vy;
        final double dz = -vz;

        double[] ssR = new double[N * N];
        double[] ssG = new double[N * N];
        double[] ssB = new double[N * N];
        double[] ssA = new double[N * N];

        for (int py = 0; py < N; py++) {
            double sy = (1.0 - (py + 0.5) / N * 2.0) * VIEW;
            for (int px = 0; px < N; px++) {
                double sx = ((px + 0.5) / N * 2.0 - 1.0) * VIEW;

                double ox = sx * rx + sy * ux + 5.0 * vx;
                double oy = sx * ry + sy * uy + 5.0 * vy;
                double oz = sx * rz + sy * uz + 5.0 * vz;

                double[] hitHat = intersectBox(ox, oy, oz, dx, dy, dz, 1.10);
                double[] hitHead = intersectBox(ox, oy, oz, dx, dy, dz, 1.00);

                double outR = 0.0, outG = 0.0, outB = 0.0, outA = 0.0;

                if (hitHead != null) {
                    double t = hitHead[0];
                    int headCol = sampleCubeFace(skin, ox + t * dx, oy + t * dy, oz + t * dz, 1.00, 0, true);
                    outR = ((headCol >> 16) & 0xFF) / 255.0;
                    outG = ((headCol >> 8) & 0xFF) / 255.0;
                    outB = (headCol & 0xFF) / 255.0;
                    outA = 1.0;

                    if (hitHat != null) {
                        double th = hitHat[0];
                        int hatCol = sampleCubeFace(skin, ox + th * dx, oy + th * dy, oz + th * dz, 1.10, 32, true);
                        double ha = ((hatCol >>> 24) & 0xFF) / 255.0;
                        if (ha > 0.0) {
                            double hr = ((hatCol >> 16) & 0xFF) / 255.0;
                            double hg = ((hatCol >> 8) & 0xFF) / 255.0;
                            double hb = (hatCol & 0xFF) / 255.0;
                            outR = hr * ha + outR * (1.0 - ha);
                            outG = hg * ha + outG * (1.0 - ha);
                            outB = hb * ha + outB * (1.0 - ha);
                        }
                    }
                } else if (hitHat != null) {
                    // Back inner wall of hat
                    double tf = hitHat[1];
                    int backCol = sampleCubeFace(skin, ox + tf * dx, oy + tf * dy, oz + tf * dz, 1.10, 32, false);
                    double ba = ((backCol >>> 24) & 0xFF) / 255.0;
                    if (ba > 0.0) {
                        double br = ((backCol >> 16) & 0xFF) / 255.0;
                        double bg = ((backCol >> 8) & 0xFF) / 255.0;
                        double bb = (backCol & 0xFF) / 255.0;
                        outR = br * ba;
                        outG = bg * ba;
                        outB = bb * ba;
                        outA = ba;
                    }

                    // Front outer wall of hat
                    double tn = hitHat[0];
                    int frontCol = sampleCubeFace(skin, ox + tn * dx, oy + tn * dy, oz + tn * dz, 1.10, 32, true);
                    double fa = ((frontCol >>> 24) & 0xFF) / 255.0;
                    if (fa > 0.0) {
                        double fr = ((frontCol >> 16) & 0xFF) / 255.0;
                        double fg = ((frontCol >> 8) & 0xFF) / 255.0;
                        double fb = (frontCol & 0xFF) / 255.0;
                        outR = fr * fa + outR * (1.0 - fa);
                        outG = fg * fa + outG * (1.0 - fa);
                        outB = fb * fa + outB * (1.0 - fa);
                        outA = fa + outA * (1.0 - fa);
                    }
                }

                int idx = py * N + px;
                ssR[idx] = outR;
                ssG[idx] = outG;
                ssB[idx] = outB;
                ssA[idx] = outA;
            }
        }

        BufferedImage out = new BufferedImage(AVATAR_SIZE, AVATAR_SIZE, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < AVATAR_SIZE; y++) {
            for (int x = 0; x < AVATAR_SIZE; x++) {
                double r = 0, g = 0, b = 0, a = 0;
                for (int sy = 0; sy < 2; sy++) {
                    for (int sx = 0; sx < 2; sx++) {
                        int idx = (y * 2 + sy) * N + (x * 2 + sx);
                        r += ssR[idx];
                        g += ssG[idx];
                        b += ssB[idx];
                        a += ssA[idx];
                    }
                }
                r *= 0.25;
                g *= 0.25;
                b *= 0.25;
                a *= 0.25;
                if (a <= 0.002) {
                    out.setRGB(x, y, 0x00000000);
                } else {
                    int ia = clamp255((int) Math.round(a * 255.0));
                    int ir = clamp255((int) Math.round((r / a) * 255.0));
                    int ig = clamp255((int) Math.round((g / a) * 255.0));
                    int ib = clamp255((int) Math.round((b / a) * 255.0));
                    out.setRGB(x, y, (ia << 24) | (ir << 16) | (ig << 8) | ib);
                }
            }
        }
        return toPngBytes(out);
    }

    /**
     * Renders a crisp 2D front-facing Minecraft head (PCL2 style):
     * 8x8 base face + soft drop shadow from 8x8 hat layer + overlapping 8x8 hat layer.
     */
    public static byte[] render2dFacePng(BufferedImage skin) throws IOException {
        BufferedImage out = new BufferedImage(AVATAR_SIZE, AVATAR_SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);

        // 1. Base 8x8 face -> (8, 8, 112, 112)
        g.drawImage(skin, 8, 8, 120, 120, 8, 8, 16, 16, null);

        // 2. Subtle hat drop shadow clipped to the inner face
        g.setClip(8, 8, 112, 112);
        for (int ty = 0; ty < 8; ty++) {
            for (int tx = 0; tx < 8; tx++) {
                int alpha = (skin.getRGB(40 + tx, 8 + ty) >>> 24) & 0xFF;
                if (alpha > 20) {
                    int shAlpha = Math.min(72, (alpha * 72) / 255);
                    g.setColor(new Color(0, 0, 0, shAlpha));
                    g.fillRect(tx * 16 + 3, ty * 16 + 4, 16, 16);
                }
            }
        }
        g.setClip(null);

        // 3. Outer 8x8 hat layer -> full (0, 0, 128, 128)
        g.drawImage(skin, 0, 0, AVATAR_SIZE, AVATAR_SIZE, 40, 8, 48, 16, null);
        g.dispose();
        return toPngBytes(out);
    }

    private static double[] intersectBox(double ox, double oy, double oz, double dx, double dy, double dz, double s) {
        double tMin = Double.NEGATIVE_INFINITY;
        double tMax = Double.POSITIVE_INFINITY;

        double[] o = {ox, oy, oz};
        double[] d = {dx, dy, dz};
        for (int i = 0; i < 3; i++) {
            if (Math.abs(d[i]) < 1e-9) {
                if (o[i] < -s || o[i] > s) return null;
            } else {
                double inv = 1.0 / d[i];
                double t1 = (-s - o[i]) * inv;
                double t2 = (s - o[i]) * inv;
                if (t1 > t2) {
                    double tmp = t1; t1 = t2; t2 = tmp;
                }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return null;
            }
        }
        if (tMax < 0) return null;
        return new double[]{tMin, tMax};
    }

    private static int sampleCubeFace(BufferedImage skin, double px, double py, double pz, double s, int offsetX, boolean isEntry) {
        double ax = Math.abs(px);
        double ay = Math.abs(py);
        double az = Math.abs(pz);

        int texX, texY;
        double shade;
        if (az >= ax && az >= ay) {
            if (pz >= 0) { // +Z Front
                texX = 8 + offsetX + clamp7((int) Math.floor((px / s + 1.0) * 4.0));
                texY = 8 + clamp7((int) Math.floor((1.0 - py / s) * 4.0));
                shade = 0.97;
            } else { // -Z Back
                texX = 24 + offsetX + clamp7((int) Math.floor((1.0 - px / s) * 4.0));
                texY = 8 + clamp7((int) Math.floor((1.0 - py / s) * 4.0));
                shade = 0.72;
            }
        } else if (ax >= ay) {
            if (px < 0) { // -X Right side
                texX = offsetX + clamp7((int) Math.floor((pz / s + 1.0) * 4.0));
                texY = 8 + clamp7((int) Math.floor((1.0 - py / s) * 4.0));
                shade = 0.80;
            } else { // +X Left side
                texX = 16 + offsetX + clamp7((int) Math.floor((1.0 - pz / s) * 4.0));
                texY = 8 + clamp7((int) Math.floor((1.0 - py / s) * 4.0));
                shade = 0.80;
            }
        } else {
            if (py >= 0) { // +Y Top
                texX = 8 + offsetX + clamp7((int) Math.floor((px / s + 1.0) * 4.0));
                texY = clamp7((int) Math.floor((pz / s + 1.0) * 4.0));
                shade = 1.05;
            } else { // -Y Bottom
                texX = 16 + offsetX + clamp7((int) Math.floor((px / s + 1.0) * 4.0));
                texY = clamp7((int) Math.floor((1.0 - pz / s) * 4.0));
                shade = 0.68;
            }
        }

        if (!isEntry) {
            shade *= 0.75;
        }

        int argb = skin.getRGB(texX, texY);
        int a = (argb >>> 24) & 0xFF;
        if (a == 0) return 0;
        int r = clamp255((int) Math.round(((argb >> 16) & 0xFF) * shade));
        int g = clamp255((int) Math.round(((argb >> 8) & 0xFF) * shade));
        int b = clamp255((int) Math.round((argb & 0xFF) * shade));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * Pixel-accurate fallback Classic Steve / Alex 64x64 texture used only if offline
     * and no .minecraft client JAR is present.
     */
    static BufferedImage buildEmbeddedDefaultSkin(boolean steve) {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        int hair = steve ? 0xFF2F2015 : 0xFFD97834;
        int hairDark = steve ? 0xFF23170F : 0xFFB85C22;
        int skin = steve ? 0xFFC69276 : 0xFFF2C9AC;
        int skinShade = steve ? 0xFFB47E63 : 0xFFE3B697;
        int eye = steve ? 0xFF4B3A9E : 0xFF3E6B38;
        int white = 0xFFFFFFFF;
        int nose = steve ? 0xFF8C5A43 : 0xFFD49E82;
        int mouth = steve ? 0xFF6B3E2B : 0xFFB56E55;

        // Fill top, sides, back with hair
        fillRect(img, 8, 0, 8, 8, hair);
        fillRect(img, 0, 8, 8, 8, hair);
        fillRect(img, 16, 8, 8, 8, hair);
        fillRect(img, 24, 8, 8, 8, hairDark);
        fillRect(img, 16, 0, 8, 8, skinShade);

        // Side hair trim
        fillRect(img, 2, 10, 6, 6, skinShade);
        fillRect(img, 16, 10, 6, 6, skinShade);
        if (!steve) {
            fillRect(img, 2, 10, 3, 6, hair);
            fillRect(img, 19, 10, 3, 6, hair);
        }

        // Front face (8,8..15,15)
        fillRect(img, 8, 8, 8, 8, skin);
        fillRect(img, 8, 8, 8, 2, hair);
        if (steve) {
            img.setRGB(8, 10, hair);
            img.setRGB(15, 10, hair);
            // Beard/mouth
            fillRect(img, 10, 14, 4, 2, hairDark);
            fillRect(img, 11, 14, 2, 1, mouth);
        } else {
            img.setRGB(8, 10, hair);
            img.setRGB(9, 10, hair);
            img.setRGB(14, 10, hair);
            img.setRGB(15, 10, hair);
            fillRect(img, 11, 14, 2, 1, mouth);
        }
        // Eyes
        img.setRGB(9, 12, white);
        img.setRGB(10, 12, eye);
        img.setRGB(13, 12, eye);
        img.setRGB(14, 12, white);
        // Nose
        img.setRGB(11, 13, nose);
        img.setRGB(12, 13, nose);

        return img;
    }

    private static void fillRect(BufferedImage img, int x, int y, int w, int h, int argb) {
        for (int yy = y; yy < y + h; yy++) {
            for (int xx = x; xx < x + w; xx++) {
                img.setRGB(xx, yy, argb);
            }
        }
    }

    private static int clamp7(int v) {
        return Math.max(0, Math.min(7, v));
    }

    private static int clamp255(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static byte[] toPngBytes(BufferedImage img) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        ImageIO.write(img, "PNG", baos);
        return baos.toByteArray();
    }
}
