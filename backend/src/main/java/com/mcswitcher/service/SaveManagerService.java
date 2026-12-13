package com.mcswitcher.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mcswitcher.model.Dtos.*;
import com.mcswitcher.nbt.NbtBinaryCodec;
import com.mcswitcher.nbt.NbtBinaryCodec.PlayerMeta;
import com.mcswitcher.nbt.NbtBinaryCodec.WorldMeta;
import com.mcswitcher.service.PlayerNameResolver.ResolutionResult;
import com.mcswitcher.service.PlayerNameResolver.ResolvedName;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

@Service
public class SaveManagerService {

    public static final String BACKUP_DIR_NAME = ".mc-switcher-backups";
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
            .withZone(ZoneId.systemDefault());

    private final PlayerNameResolver playerNameResolver;
    private final ObjectMapper objectMapper;

    public SaveManagerService(PlayerNameResolver playerNameResolver, ObjectMapper objectMapper) {
        this.playerNameResolver = playerNameResolver;
        this.objectMapper = objectMapper;
    }

    public void checkNotLockedByMinecraft(Path saveDir) {
        Path lockFile = saveDir.resolve("session.lock");
        if (!Files.exists(lockFile)) {
            return;
        }
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = ch.tryLock();
            if (lock == null) {
                throw new IllegalStateException("检测到该存档正在 Minecraft 游戏中运行（session.lock 被占用），请先退出到游戏主菜单后再操作！");
            }
            lock.release();
        } catch (OverlappingFileLockException e) {
            throw new IllegalStateException("检测到该存档正在 Minecraft 游戏中运行（session.lock 被占用），请先退出到游戏主菜单后再操作！");
        } catch (IOException e) {
            // On Windows, if MC holds an exclusive lock on session.lock, opening or locking throws IOException
            String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
            if (msg.contains("lock") || msg.contains("process cannot access") || msg.contains("另一个程序") || msg.contains("锁定")) {
                throw new IllegalStateException("检测到该存档正在 Minecraft 游戏中运行（session.lock 被占用），请先退出到游戏主菜单后再操作！");
            }
        }
    }

    public SaveInspectDto inspectSave(Path saveDir) throws IOException {
        Path normDir = saveDir.toAbsolutePath().normalize();
        Path levelPath = normDir.resolve("level.dat");
        if (!Files.isRegularFile(levelPath)) {
            throw new IllegalArgumentException("目录中未找到 level.dat，请确认选择的是有效的 Minecraft 存档文件夹：" + normDir);
        }

        byte[] levelRaw = NbtBinaryCodec.decompressGzip(levelPath);
        Map<String, Object> levelRoot = NbtBinaryCodec.parseCompound(levelRaw);
        WorldMeta worldMeta = NbtBinaryCodec.extractWorldMeta(levelRoot);

        ResolutionResult res = playerNameResolver.resolveForSave(normDir);
        Map<String, ResolvedName> namesByUuid = res.namesByUuid();
        LocalAccountDto localAccount = res.localAccount();

        byte[] hostDatRaw = NbtBinaryCodec.extractHostPlayerAsStandaloneDat(levelRaw);
        boolean hasHostPlayer = hostDatRaw != null;
        PlayerMeta hostMeta = null;
        String hostUuidLower = null;
        if (hostDatRaw != null) {
            Map<String, Object> hostMap = NbtBinaryCodec.parseCompound(hostDatRaw);
            hostMeta = NbtBinaryCodec.extractPlayerMeta(hostMap, "host-player");
            hostUuidLower = hostMeta.uuid() != null ? hostMeta.uuid().toLowerCase(Locale.ROOT) : null;
        }

        List<PlayerSummaryDto> players = new ArrayList<>();
        Path playerDataDir = normDir.resolve("playerdata");
        if (Files.isDirectory(playerDataDir)) {
            List<Path> datFiles;
            try (Stream<Path> s = Files.list(playerDataDir)) {
                datFiles = s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".dat"))
                        .sorted()
                        .toList();
            }
            for (Path datFile : datFiles) {
                String fn = datFile.getFileName().toString();
                String stemUuid = fn.substring(0, fn.length() - 4);
                try {
                    byte[] pRaw = NbtBinaryCodec.decompressGzip(datFile);
                    Map<String, Object> pMap = NbtBinaryCodec.parseCompound(pRaw);
                    PlayerMeta pm = NbtBinaryCodec.extractPlayerMeta(pMap, stemUuid);
                    String uuid = pm.uuid() != null ? pm.uuid() : stemUuid;
                    String uuidLower = uuid.toLowerCase(Locale.ROOT);

                    ResolvedName rn = namesByUuid.get(uuidLower);
                    String playerName = rn != null ? rn.name() : "未知玩家 (" + uuid.substring(0, Math.min(8, uuid.length())) + ")";
                    String nameSource = rn != null ? rn.source() : "uuid";

                    boolean isCurrentHost = hostUuidLower != null && hostUuidLower.equals(uuidLower);
                    boolean matchesHost = hasHostPlayer && NbtBinaryCodec.isDataPlayerPayloadIdentical(levelRaw, pRaw);
                    boolean isLocal = localAccount != null && localAccount.uuid() != null
                            && localAccount.uuid().equalsIgnoreCase(uuid);

                    players.add(new PlayerSummaryDto(
                            uuid,
                            playerName,
                            nameSource,
                            isCurrentHost,
                            matchesHost,
                            isLocal,
                            pm.inventoryCount(),
                            pm.inventoryPreview(),
                            pm.enderChestCount(),
                            pm.hasCurios(),
                            pm.xpLevel(),
                            pm.health(),
                            pm.foodLevel(),
                            pm.gameMode(),
                            pm.dimension(),
                            pm.pos(),
                            formatTime(Files.getLastModifiedTime(datFile).toMillis())
                    ));
                } catch (Exception ignored) {
                }
            }
        }

        PlayerSummaryDto hostPlayerDto = null;
        if (hostMeta != null) {
            String hu = hostMeta.uuid() != null ? hostMeta.uuid() : "unknown";
            String huLower = hu.toLowerCase(Locale.ROOT);
            ResolvedName rn = namesByUuid.get(huLower);
            String playerName = rn != null ? rn.name() : "当前房主 (" + hu.substring(0, Math.min(8, hu.length())) + ")";
            String nameSource = rn != null ? rn.source() : "level.dat";
            boolean isLocal = localAccount != null && localAccount.uuid() != null && localAccount.uuid().equalsIgnoreCase(hu);
            boolean matchesPlayerData = players.stream()
                    .filter(p -> p.uuid().equalsIgnoreCase(hu))
                    .anyMatch(PlayerSummaryDto::matchesHostData);
            hostPlayerDto = new PlayerSummaryDto(
                    hu,
                    playerName,
                    nameSource,
                    true,
                    matchesPlayerData,
                    isLocal,
                    hostMeta.inventoryCount(),
                    hostMeta.inventoryPreview(),
                    hostMeta.enderChestCount(),
                    hostMeta.hasCurios(),
                    hostMeta.xpLevel(),
                    hostMeta.health(),
                    hostMeta.foodLevel(),
                    hostMeta.gameMode(),
                    hostMeta.dimension(),
                    hostMeta.pos(),
                    formatTime(Files.getLastModifiedTime(levelPath).toMillis())
            );
        }

        players.sort(Comparator
                .comparing(PlayerSummaryDto::isLocalUser).reversed()
                .thenComparing(PlayerSummaryDto::isCurrentHost).reversed()
                .thenComparingInt(PlayerSummaryDto::inventoryCount).reversed()
                .thenComparing(PlayerSummaryDto::playerName, String.CASE_INSENSITIVE_ORDER));

        List<BackupEntryDto> backups = listBackups(normDir);
        long worldDay = worldMeta.dayTime() / 24000L;
        String lastPlayedStr = worldMeta.lastPlayed() > 0
                ? formatTime(worldMeta.lastPlayed())
                : formatTime(Files.getLastModifiedTime(levelPath).toMillis());

        return new SaveInspectDto(
                normDir.toString(),
                normDir.getFileName() != null ? normDir.getFileName().toString() : normDir.toString(),
                worldMeta.levelName(),
                worldMeta.mcVersion(),
                worldMeta.gameType(),
                worldMeta.allowCommands(),
                worldDay,
                lastPlayedStr,
                hasHostPlayer,
                hostPlayerDto,
                localAccount,
                players,
                backups
        );
    }

    public SaveInspectDto switchHostToPlayer(Path saveDir, String targetUuid) throws IOException {
        Path normDir = saveDir.toAbsolutePath().normalize();
        checkNotLockedByMinecraft(normDir);

        String normalizedUuid = PlayerNameResolver.normalizeUuid(targetUuid);
        if (normalizedUuid == null) {
            throw new IllegalArgumentException("无效的玩家 UUID：" + targetUuid);
        }

        Path levelPath = normDir.resolve("level.dat");
        Path levelOldPath = normDir.resolve("level.dat_old");
        Path targetDatPath = normDir.resolve("playerdata").resolve(normalizedUuid + ".dat");
        if (!Files.isRegularFile(levelPath)) {
            throw new IllegalArgumentException("未找到 level.dat");
        }
        if (!Files.isRegularFile(targetDatPath)) {
            throw new IllegalArgumentException("未找到目标玩家的 playerdata 文件：" + targetDatPath.getFileName());
        }

        byte[] levelRaw = NbtBinaryCodec.decompressGzip(levelPath);
        byte[] targetRaw = NbtBinaryCodec.decompressGzip(targetDatPath);

        ResolutionResult res = playerNameResolver.resolveForSave(normDir);
        ResolvedName targetName = res.namesByUuid().get(normalizedUuid.toLowerCase(Locale.ROOT));
        String actionLabel = "切换房主 -> " + (targetName != null ? targetName.name() : normalizedUuid);

        createBackupAndSyncPreviousHost(normDir, levelPath, levelRaw, actionLabel, res.namesByUuid());

        byte[] updatedLevelRaw = NbtBinaryCodec.replaceDataPlayer(levelRaw, targetRaw);
        byte[] compressed = NbtBinaryCodec.compressGzip(updatedLevelRaw);

        atomicWrite(levelPath, compressed);
        if (Files.exists(levelOldPath)) {
            atomicWrite(levelOldPath, compressed);
        }

        return inspectSave(normDir);
    }

    public SaveInspectDto clearHostPlayer(Path saveDir) throws IOException {
        Path normDir = saveDir.toAbsolutePath().normalize();
        checkNotLockedByMinecraft(normDir);

        Path levelPath = normDir.resolve("level.dat");
        Path levelOldPath = normDir.resolve("level.dat_old");
        if (!Files.isRegularFile(levelPath)) {
            throw new IllegalArgumentException("未找到 level.dat");
        }

        byte[] levelRaw = NbtBinaryCodec.decompressGzip(levelPath);
        ResolutionResult res = playerNameResolver.resolveForSave(normDir);
        createBackupAndSyncPreviousHost(normDir, levelPath, levelRaw, "清除房主绑定（通用发档模式）", res.namesByUuid());

        byte[] updatedLevelRaw = NbtBinaryCodec.removeDataPlayer(levelRaw);
        byte[] compressed = NbtBinaryCodec.compressGzip(updatedLevelRaw);

        atomicWrite(levelPath, compressed);
        if (Files.exists(levelOldPath)) {
            atomicWrite(levelOldPath, compressed);
        }

        return inspectSave(normDir);
    }

    public SaveInspectDto restoreBackup(Path saveDir, String backupId) throws IOException {
        Path normDir = saveDir.toAbsolutePath().normalize();
        checkNotLockedByMinecraft(normDir);

        if (backupId == null || backupId.contains("..") || backupId.contains("/") || backupId.contains("\\")) {
            throw new IllegalArgumentException("非法的备份 ID");
        }

        Path backupDir = normDir.resolve(BACKUP_DIR_NAME).resolve(backupId);
        Path backedLevel = backupDir.resolve("level.dat");
        if (!Files.isRegularFile(backedLevel)) {
            throw new IllegalArgumentException("备份目录中不存在 level.dat：" + backupId);
        }

        atomicWrite(normDir.resolve("level.dat"), Files.readAllBytes(backedLevel));
        Path backedOld = backupDir.resolve("level.dat_old");
        if (Files.isRegularFile(backedOld)) {
            atomicWrite(normDir.resolve("level.dat_old"), Files.readAllBytes(backedOld));
        }

        Path playerDataDir = normDir.resolve("playerdata");
        Files.createDirectories(playerDataDir);
        try (Stream<Path> s = Files.list(backupDir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".dat") && !p.getFileName().toString().equals("level.dat"))
                    .forEach(p -> {
                        try {
                            atomicWrite(playerDataDir.resolve(p.getFileName().toString()), Files.readAllBytes(p));
                        } catch (IOException ignored) {
                        }
                    });
        }

        return inspectSave(normDir);
    }

    private void createBackupAndSyncPreviousHost(
            Path saveDir,
            Path levelPath,
            byte[] levelRaw,
            String actionLabel,
            Map<String, ResolvedName> namesByUuid
    ) throws IOException {
        String id = ID_FMT.format(Instant.now());
        Path backupDir = saveDir.resolve(BACKUP_DIR_NAME).resolve(id);
        Files.createDirectories(backupDir);

        Files.copy(levelPath, backupDir.resolve("level.dat"), StandardCopyOption.REPLACE_EXISTING);
        Path levelOldPath = saveDir.resolve("level.dat_old");
        if (Files.isRegularFile(levelOldPath)) {
            Files.copy(levelOldPath, backupDir.resolve("level.dat_old"), StandardCopyOption.REPLACE_EXISTING);
        }

        String prevUuid = null;
        String prevName = null;

        byte[] hostDatRaw = NbtBinaryCodec.extractHostPlayerAsStandaloneDat(levelRaw);
        if (hostDatRaw != null) {
            Map<String, Object> hostMap = NbtBinaryCodec.parseCompound(hostDatRaw);
            prevUuid = NbtBinaryCodec.extractUuid(hostMap, null);
            if (prevUuid != null) {
                ResolvedName rn = namesByUuid.get(prevUuid.toLowerCase(Locale.ROOT));
                prevName = rn != null ? rn.name() : prevUuid;

                Path playerDataDir = saveDir.resolve("playerdata");
                Files.createDirectories(playerDataDir);
                Path prevPlayerDat = playerDataDir.resolve(prevUuid + ".dat");

                boolean shouldSync = false;
                if (!Files.isRegularFile(prevPlayerDat)) {
                    shouldSync = true;
                } else {
                    byte[] existingRaw = NbtBinaryCodec.decompressGzip(prevPlayerDat);
                    if (!Arrays.equals(hostDatRaw, existingRaw)) {
                        long lvlTime = Files.getLastModifiedTime(levelPath).toMillis();
                        long pTime = Files.getLastModifiedTime(prevPlayerDat).toMillis();
                        if (lvlTime >= pTime - 2000) {
                            shouldSync = true;
                        }
                    }
                }

                if (shouldSync) {
                    if (Files.isRegularFile(prevPlayerDat)) {
                        Files.copy(prevPlayerDat, backupDir.resolve(prevUuid + ".dat"), StandardCopyOption.REPLACE_EXISTING);
                    }
                    atomicWrite(prevPlayerDat, NbtBinaryCodec.compressGzip(hostDatRaw));
                }
            }
        }

        BackupEntryDto meta = new BackupEntryDto(
                id,
                TS_FMT.format(Instant.now()),
                actionLabel,
                prevUuid,
                prevName
        );
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(backupDir.resolve("meta.json").toFile(), meta);
    }

    private List<BackupEntryDto> listBackups(Path saveDir) {
        Path root = saveDir.resolve(BACKUP_DIR_NAME);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<BackupEntryDto> result = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .limit(20)
                    .forEach(dir -> {
                        Path metaFile = dir.resolve("meta.json");
                        if (Files.isRegularFile(metaFile)) {
                            try {
                                result.add(objectMapper.readValue(metaFile.toFile(), BackupEntryDto.class));
                                return;
                            } catch (Exception ignored) {
                            }
                        }
                        result.add(new BackupEntryDto(dir.getFileName().toString(), dir.getFileName().toString(), "自动备份", null, null));
                    });
        } catch (IOException ignored) {
        }
        return result;
    }

    public EnvScanDto scanLocalEnvironment() {
        Set<Path> mcRoots = playerNameResolver.findMinecraftRoots(null);
        Set<Path> instanceDirs = new LinkedHashSet<>();
        List<McInstanceDto> instances = new ArrayList<>();
        List<DiscoveredSaveDto> discoveredSaves = new ArrayList<>();
        Set<Path> seenSavePaths = new LinkedHashSet<>();

        for (Path mcRoot : mcRoots) {
            instanceDirs.add(mcRoot);
            Path rootSaves = mcRoot.resolve("saves");
            if (Files.isDirectory(rootSaves)) {
                int count = collectSavesInDir(rootSaves, "默认 .minecraft", discoveredSaves, seenSavePaths);
                instances.add(new McInstanceDto(".minecraft (默认)", mcRoot.toString(), rootSaves.toString(), count));
            }

            Path versionsDir = mcRoot.resolve("versions");
            if (Files.isDirectory(versionsDir)) {
                try (Stream<Path> s = Files.list(versionsDir)) {
                    s.filter(Files::isDirectory).sorted().forEach(verDir -> {
                        instanceDirs.add(verDir);
                        Path verSaves = verDir.resolve("saves");
                        if (Files.isDirectory(verSaves)) {
                            String instName = verDir.getFileName().toString();
                            int count = collectSavesInDir(verSaves, instName, discoveredSaves, seenSavePaths);
                            instances.add(new McInstanceDto(instName, verDir.toString(), verSaves.toString(), count));
                        }
                    });
                } catch (IOException ignored) {
                }
            }

            // Also inspect sibling folders under .minecraft's parent (e.g., D:\Game\Minecraft\ATM存档)
            Path mcParent = mcRoot.getParent();
            if (mcParent != null && Files.isDirectory(mcParent)) {
                try (Stream<Path> s = Files.list(mcParent)) {
                    s.filter(Files::isDirectory).forEach(sub -> {
                        String n = sub.getFileName().toString();
                        if (!n.equalsIgnoreCase(".minecraft") && (n.contains("存档") || n.toLowerCase(Locale.ROOT).contains("save"))) {
                            collectSavesInDir(sub, n + " (外部目录)", discoveredSaves, seenSavePaths);
                        }
                    });
                } catch (IOException ignored) {
                }
            }
        }

        instances.sort(Comparator.comparingInt(McInstanceDto::saveCount).reversed()
                .thenComparing(McInstanceDto::name, String.CASE_INSENSITIVE_ORDER));

        discoveredSaves.sort(Comparator
                .comparing(DiscoveredSaveDto::isArchive)
                .thenComparing(Comparator.comparing(DiscoveredSaveDto::lastModified).reversed()));

        LocalAccountDto localAccount = playerNameResolver.detectLocalAccount(null, instanceDirs);
        List<String> rootStrings = mcRoots.stream().map(Path::toString).toList();
        return new EnvScanDto(localAccount, null, List.of(), instances, discoveredSaves, rootStrings);
    }

    private int collectSavesInDir(Path dir, String sourceLabel, List<DiscoveredSaveDto> out, Set<Path> seen) {
        int count = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path entry : s.sorted().toList()) {
                Path norm = entry.toAbsolutePath().normalize();
                if (!seen.add(norm)) continue;
                String name = entry.getFileName().toString();
                if (Files.isDirectory(entry) && Files.isRegularFile(entry.resolve("level.dat"))) {
                    String levelName = quickReadLevelName(entry.resolve("level.dat"), name);
                    out.add(new DiscoveredSaveDto(name, levelName, norm.toString(), sourceLabel, false,
                            formatTime(Files.getLastModifiedTime(entry.resolve("level.dat")).toMillis())));
                    count++;
                } else if (Files.isRegularFile(entry) && isSupportedArchive(name)) {
                    out.add(new DiscoveredSaveDto(name, name, norm.toString(), sourceLabel + " (压缩包)", true,
                            formatTime(Files.getLastModifiedTime(entry).toMillis())));
                }
            }
        } catch (IOException ignored) {
        }
        return count;
    }

    private String quickReadLevelName(Path levelDat, String fallback) {
        try {
            byte[] raw = NbtBinaryCodec.decompressGzip(levelDat);
            Map<String, Object> root = NbtBinaryCodec.parseCompound(raw);
            return NbtBinaryCodec.extractWorldMeta(root).levelName();
        } catch (Exception e) {
            return fallback;
        }
    }

    public Path deployToInstance(Path sourceSaveDir, Path targetInstanceSavesDir, String targetFolderName, boolean overwrite) throws IOException {
        Path src = sourceSaveDir.toAbsolutePath().normalize();
        if (!Files.isRegularFile(src.resolve("level.dat"))) {
            throw new IllegalArgumentException("源目录不是有效的 Minecraft 存档：" + src);
        }
        String safeName = (targetFolderName == null || targetFolderName.isBlank())
                ? src.getFileName().toString()
                : targetFolderName.trim();

        Files.createDirectories(targetInstanceSavesDir);
        Path dst = targetInstanceSavesDir.toAbsolutePath().normalize().resolve(safeName);

        if (src.equals(dst)) {
            throw new IllegalArgumentException("目标路径与当前存档路径相同，无需重复部署。");
        }

        if (Files.exists(dst)) {
            if (!overwrite) {
                throw new IllegalStateException("目标位置已存在同名存档「" + safeName + "」，如需覆盖请勾选“覆盖同名存档”。");
            }
            checkNotLockedByMinecraft(dst);
            // Backup existing target level.dat before overwriting
            Path dstLevel = dst.resolve("level.dat");
            if (Files.isRegularFile(dstLevel)) {
                Path bak = dst.resolve(BACKUP_DIR_NAME).resolve("pre-deploy-" + ID_FMT.format(Instant.now()));
                Files.createDirectories(bak);
                Files.copy(dstLevel, bak.resolve("level.dat"), StandardCopyOption.REPLACE_EXISTING);
            }
        }

        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String fn = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (BACKUP_DIR_NAME.equals(fn)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path rel = src.relativize(dir);
                Files.createDirectories(dst.resolve(rel));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String fn = file.getFileName().toString();
                if ("session.lock".equals(fn)) {
                    return FileVisitResult.CONTINUE;
                }
                Path rel = src.relativize(file);
                Files.copy(file, dst.resolve(rel), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });

        return dst;
    }

    public static boolean isSupportedArchive(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z")
                || lower.endsWith(".tar") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz");
    }

    public static void atomicWrite(Path target, byte[] data) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static String formatTime(long millis) {
        if (millis <= 0) return "-";
        return TS_FMT.format(Instant.ofEpochMilli(millis));
    }
}
