package com.mcswitcher.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mcswitcher.model.Dtos.LocalAccountDto;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Resolves Minecraft player names and the local user's active account UUID from
 * ftbteams, usercache.json, usernamecache.json, and launcher logs.
 */
@Service
public class PlayerNameResolver {

    private static final Pattern FTB_ID_PATTERN = Pattern.compile("id:\\s*\"([0-9a-fA-F-]{36})\"");
    private static final Pattern FTB_NAME_PATTERN = Pattern.compile("player_name:\\s*\"([^\"]+)\"");
    private static final Pattern LOG_USERNAME_PATTERN = Pattern.compile("--username,\\s*([^,\\]\\r\\n]+)");
    private static final Pattern LOG_UUID_PATTERN = Pattern.compile("--uuid,\\s*([0-9a-fA-F-]{32,36})");

    private final ObjectMapper objectMapper;

    public PlayerNameResolver(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record ResolvedName(String name, String source) {
    }

    public record ResolutionResult(Map<String, ResolvedName> namesByUuid, LocalAccountDto localAccount) {
    }

    public ResolutionResult resolveForSave(Path saveDir) {
        Map<String, ResolvedName> names = new LinkedHashMap<>();

        // 1. Highest priority: save-local ftbteams/player/*.snbt
        if (saveDir != null) {
            Path ftbPlayerDir = saveDir.resolve("ftbteams").resolve("player");
            if (Files.isDirectory(ftbPlayerDir)) {
                try (Stream<Path> stream = Files.list(ftbPlayerDir)) {
                    stream.filter(p -> p.getFileName().toString().endsWith(".snbt"))
                            .forEach(p -> parseFtbPlayerSnbt(p, names));
                } catch (IOException ignored) {
                }
            }
        }

        // 2. Collect candidate instance dirs and .minecraft roots
        Set<Path> instanceDirs = new LinkedHashSet<>();
        Set<Path> mcRoots = findMinecraftRoots(saveDir);

        if (saveDir != null) {
            Path p = saveDir.toAbsolutePath().normalize();
            for (int i = 0; i < 4 && p != null; i++) {
                if (Files.isDirectory(p)) {
                    instanceDirs.add(p);
                }
                p = p.getParent();
            }
        }

        for (Path mcRoot : mcRoots) {
            instanceDirs.add(mcRoot);
            Path versionsDir = mcRoot.resolve("versions");
            if (Files.isDirectory(versionsDir)) {
                try (Stream<Path> stream = Files.list(versionsDir)) {
                    stream.filter(Files::isDirectory).forEach(instanceDirs::add);
                } catch (IOException ignored) {
                }
            }
        }

        // 3. Parse usercache.json & usernamecache.json across discovered directories
        for (Path dir : instanceDirs) {
            parseUserCacheJson(dir.resolve("usercache.json"), names);
            parseUsernameCacheJson(dir.resolve("usernamecache.json"), names);
        }

        // 4. Detect active local account from logs/latest.log (prioritizing parent instance of saveDir)
        LocalAccountDto localAccount = detectLocalAccount(saveDir, instanceDirs);
        if (localAccount != null && localAccount.uuid() != null && localAccount.playerName() != null) {
            names.putIfAbsent(localAccount.uuid().toLowerCase(Locale.ROOT),
                    new ResolvedName(localAccount.playerName(), "latest.log"));
        }

        // 5. Fill offline UUIDs for any discovered names if not already mapped
        List<ResolvedName> knownNames = new ArrayList<>(names.values());
        for (ResolvedName rn : knownNames) {
            if (rn.name() != null && !rn.name().isBlank()) {
                String offlineUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + rn.name()).getBytes(StandardCharsets.UTF_8))
                        .toString().toLowerCase(Locale.ROOT);
                names.putIfAbsent(offlineUuid, new ResolvedName(rn.name() + " (离线UUID)", "offline-md5"));
            }
        }

        return new ResolutionResult(names, localAccount);
    }

    public LocalAccountDto detectLocalAccount(Path saveDir, Set<Path> instanceDirs) {
        // First check if saveDir sits directly inside an instance (<instance>/saves/<saveName>)
        if (saveDir != null) {
            Path parent = saveDir.toAbsolutePath().normalize().getParent();
            if (parent != null && "saves".equalsIgnoreCase(parent.getFileName() != null ? parent.getFileName().toString() : "")) {
                Path directInstance = parent.getParent();
                if (directInstance != null) {
                    LocalAccountDto hit = parseLatestLog(directInstance.resolve("logs").resolve("latest.log"),
                            directInstance.getFileName().toString() + "/logs/latest.log");
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }

        // Otherwise check all instance logs sorted by most recently modified
        List<Path> logFiles = new ArrayList<>();
        for (Path dir : instanceDirs) {
            Path log = dir.resolve("logs").resolve("latest.log");
            if (Files.isRegularFile(log)) {
                logFiles.add(log);
            }
        }
        logFiles.sort(Comparator.comparingLong(this::lastModifiedMillis).reversed());
        for (Path log : logFiles) {
            String instName = log.getParent() != null && log.getParent().getParent() != null
                    ? log.getParent().getParent().getFileName().toString()
                    : "latest.log";
            LocalAccountDto hit = parseLatestLog(log, instName + "/logs/latest.log");
            if (hit != null) {
                return hit;
            }
        }

        // Fallback: launcher_accounts.json in .minecraft
        for (Path dir : instanceDirs) {
            LocalAccountDto hit = parseLauncherAccountsJson(dir.resolve("launcher_accounts.json"));
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    public Set<Path> findMinecraftRoots(Path hintDir) {
        Set<Path> roots = new LinkedHashSet<>();

        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            Path p = Path.of(appData, ".minecraft");
            if (Files.isDirectory(p)) roots.add(p.toAbsolutePath().normalize());
        }

        if (hintDir != null) {
            Path cur = hintDir.toAbsolutePath().normalize();
            for (int i = 0; i < 6 && cur != null; i++) {
                Path dotMc = cur.resolve(".minecraft");
                if (Files.isDirectory(dotMc)) roots.add(dotMc);
                if (cur.getFileName() != null && ".minecraft".equalsIgnoreCase(cur.getFileName().toString())) {
                    roots.add(cur);
                }
                cur = cur.getParent();
            }
        }

        // Fast check of common Minecraft folders on fixed drives (depth <= 2)
        for (Path root : java.nio.file.FileSystems.getDefault().getRootDirectories()) {
            try {
                if (!Files.isDirectory(root)) continue;
                addIfDir(roots, root.resolve(".minecraft"));
                addIfDir(roots, root.resolve("Minecraft").resolve(".minecraft"));
                addIfDir(roots, root.resolve("Game").resolve("Minecraft").resolve(".minecraft"));
                addIfDir(roots, root.resolve("Games").resolve("Minecraft").resolve(".minecraft"));
                try (Stream<Path> top = Files.list(root)) {
                    top.filter(Files::isDirectory).limit(30).forEach(d -> {
                        String n = d.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (n.contains("game") || n.contains("minecraft") || n.equals("mc")) {
                            addIfDir(roots, d.resolve(".minecraft"));
                            addIfDir(roots, d.resolve("Minecraft").resolve(".minecraft"));
                        }
                    });
                } catch (IOException ignored) {
                }
            } catch (Exception ignored) {
            }
        }
        return roots;
    }

    private void addIfDir(Set<Path> set, Path p) {
        if (Files.isDirectory(p)) {
            set.add(p.toAbsolutePath().normalize());
        }
    }

    private void parseFtbPlayerSnbt(Path file, Map<String, ResolvedName> names) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Matcher idM = FTB_ID_PATTERN.matcher(text);
            Matcher nameM = FTB_NAME_PATTERN.matcher(text);
            if (idM.find() && nameM.find()) {
                String uuid = idM.group(1).toLowerCase(Locale.ROOT);
                String name = nameM.group(1).trim();
                if (!name.isEmpty()) {
                    names.putIfAbsent(uuid, new ResolvedName(name, "ftbteams"));
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void parseUserCacheJson(Path file, Map<String, ResolvedName> names) {
        if (!Files.isRegularFile(file)) return;
        try {
            List<Map<String, Object>> list = objectMapper.readValue(file.toFile(), new TypeReference<>() {});
            for (Map<String, Object> item : list) {
                Object nameObj = item.get("name");
                Object uuidObj = item.get("uuid");
                if (nameObj instanceof String n && uuidObj instanceof String u) {
                    String norm = normalizeUuid(u);
                    if (norm != null && !n.isBlank()) {
                        names.putIfAbsent(norm, new ResolvedName(n.trim(), "usercache.json"));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void parseUsernameCacheJson(Path file, Map<String, ResolvedName> names) {
        if (!Files.isRegularFile(file)) return;
        try {
            Map<String, String> map = objectMapper.readValue(file.toFile(), new TypeReference<>() {});
            for (Map.Entry<String, String> e : map.entrySet()) {
                String norm = normalizeUuid(e.getKey());
                if (norm != null && e.getValue() != null && !e.getValue().isBlank()) {
                    names.putIfAbsent(norm, new ResolvedName(e.getValue().trim(), "usernamecache.json"));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private LocalAccountDto parseLatestLog(Path file, String sourceLabel) {
        if (!Files.isRegularFile(file)) return null;
        try {
            List<String> lines = readFirstLines(file, 35);
            String username = null;
            String uuid = null;
            for (String line : lines) {
                if (username == null) {
                    Matcher um = LOG_USERNAME_PATTERN.matcher(line);
                    if (um.find()) username = um.group(1).trim();
                }
                if (uuid == null) {
                    Matcher idm = LOG_UUID_PATTERN.matcher(line);
                    if (idm.find()) uuid = normalizeUuid(idm.group(1).trim());
                }
                if (username != null && uuid != null) {
                    return new LocalAccountDto(username, uuid, sourceLabel);
                }
            }
            if (username != null) {
                String off = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8)).toString();
                return new LocalAccountDto(username, off, sourceLabel + " (offline)");
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private LocalAccountDto parseLauncherAccountsJson(Path file) {
        if (!Files.isRegularFile(file)) return null;
        try {
            Map<String, Object> root = objectMapper.readValue(file.toFile(), new TypeReference<>() {});
            Object accountsObj = root.get("accounts");
            if (accountsObj instanceof Map<?, ?> accounts) {
                Object activeId = root.get("activeAccountLocalId");
                if (activeId != null && accounts.containsKey(activeId)) {
                    Map<String, Object> acc = (Map<String, Object>) accounts.get(activeId);
                    return accountFromMap(acc);
                }
                for (Object val : accounts.values()) {
                    if (val instanceof Map<?, ?> m) {
                        LocalAccountDto dto = accountFromMap((Map<String, Object>) m);
                        if (dto != null) return dto;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private LocalAccountDto accountFromMap(Map<String, Object> acc) {
        if (acc == null) return null;
        Object profileObj = acc.get("minecraftProfile");
        if (profileObj instanceof Map<?, ?> p) {
            String id = normalizeUuid(String.valueOf(p.get("id")));
            Object name = p.get("name");
            if (id != null && name instanceof String s && !s.isBlank()) {
                return new LocalAccountDto(s, id, "launcher_accounts.json");
            }
        }
        return null;
    }

    private List<String> readFirstLines(Path file, int limit) throws IOException {
        List<String> lines = new ArrayList<>(limit);
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while (lines.size() < limit && (line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }

    private long lastModifiedMillis(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    public static String normalizeUuid(String raw) {
        if (raw == null) return null;
        String hex = raw.trim().replace("-", "").toLowerCase(Locale.ROOT);
        if (hex.length() != 32 || !hex.matches("[0-9a-f]{32}")) {
            return null;
        }
        return hex.substring(0, 8) + "-"
                + hex.substring(8, 12) + "-"
                + hex.substring(12, 16) + "-"
                + hex.substring(16, 20) + "-"
                + hex.substring(20, 32);
    }
}
