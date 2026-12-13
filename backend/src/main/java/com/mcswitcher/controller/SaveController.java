package com.mcswitcher.controller;

import com.mcswitcher.model.Dtos.*;
import com.mcswitcher.service.AppStateService;
import com.mcswitcher.service.ArchiveService;
import com.mcswitcher.service.AvatarService;
import com.mcswitcher.service.SaveManagerService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api")
public class SaveController {

    private static final DateTimeFormatter ZIP_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")
            .withZone(ZoneId.systemDefault());

    private final SaveManagerService saveManagerService;
    private final ArchiveService archiveService;
    private final AvatarService avatarService;
    private final AppStateService appStateService;

    public SaveController(
            SaveManagerService saveManagerService,
            ArchiveService archiveService,
            AvatarService avatarService,
            AppStateService appStateService
    ) {
        this.saveManagerService = saveManagerService;
        this.archiveService = archiveService;
        this.avatarService = avatarService;
        this.appStateService = appStateService;
    }

    public record PathRequest(String path) {
    }

    public record ExtractRequest(String archivePath, String targetParentDir, String folderName) {
    }

    public record SwitchHostRequest(String savePath, String targetUuid) {
    }

    public record SavePathRequest(String savePath) {
    }

    public record RestoreBackupRequest(String savePath, String backupId) {
    }

    public record ExportZipRequest(String savePath, String outputDir, String mode, String targetUuid) {
    }

    public record DeployRequest(String savePath, String targetSavesDir, String folderName, boolean overwrite) {
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "app", "mc-save-switcher");
    }

    @GetMapping("/avatar/{uuid}")
    public ResponseEntity<byte[]> avatar(
            @PathVariable("uuid") String uuid,
            @RequestParam(name = "name", required = false) String name,
            @RequestParam(name = "style", defaultValue = "3d") String style
    ) throws IOException {
        byte[] png = avatarService.getAvatarPng(uuid, name, style);
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .body(png);
    }

    @GetMapping("/env/scan")
    public EnvScanDto scanEnv() {
        EnvScanDto base = saveManagerService.scanLocalEnvironment();
        AppStateService.PersistedState state = appStateService.getValidState();
        return new EnvScanDto(
                base.localAccount(),
                state.lastSavePath(),
                state.recentSaves(),
                base.instances(),
                base.discoveredSaves(),
                base.roots()
        );
    }

    @PostMapping("/env/recent/remove")
    public EnvScanDto removeRecent(@RequestBody PathRequest req) {
        if (req != null && req.path() != null) {
            appStateService.removeRecentSave(req.path());
        }
        return scanEnv();
    }

    @GetMapping("/fs/list")
    public Map<String, Object> listFs(@RequestParam(name = "path", required = false) String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            List<FsEntryDto> drives = new ArrayList<>();
            for (File root : File.listRoots()) {
                drives.add(new FsEntryDto(
                        root.getAbsolutePath(),
                        root.getAbsolutePath(),
                        true,
                        false,
                        false,
                        0L,
                        "-"
                ));
            }
            return Map.of("currentPath", "", "parentPath", "", "entries", drives);
        }

        Path dir = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        if (Files.isRegularFile(dir)) {
            dir = dir.getParent();
        }
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("目录不存在：" + rawPath);
        }

        List<FsEntryDto> entries = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                try {
                    String name = p.getFileName() != null ? p.getFileName().toString() : p.toString();
                    boolean isDir = Files.isDirectory(p);
                    boolean isSave = isDir && Files.isRegularFile(p.resolve("level.dat"));
                    boolean isArchive = !isDir && SaveManagerService.isSupportedArchive(name);
                    long size = isDir ? 0L : Files.size(p);
                    String lm = SaveManagerService.formatTime(Files.getLastModifiedTime(p).toMillis());
                    entries.add(new FsEntryDto(name, p.toString(), isDir, isSave, isArchive, size, lm));
                } catch (Exception ignored) {
                }
            }
        }

        entries.sort(Comparator
                .comparing(FsEntryDto::saveFolder).reversed()
                .thenComparing(FsEntryDto::directory).reversed()
                .thenComparing(FsEntryDto::archiveFile).reversed()
                .thenComparing(FsEntryDto::name, String.CASE_INSENSITIVE_ORDER));

        String parent = dir.getParent() != null ? dir.getParent().toString() : "";
        return Map.of("currentPath", dir.toString(), "parentPath", parent, "entries", entries);
    }

    @PostMapping("/save/inspect")
    public InspectResultDto inspect(@RequestBody PathRequest req) throws IOException {
        if (req == null || req.path() == null || req.path().isBlank()) {
            throw new IllegalArgumentException("请提供有效的存档文件夹或压缩包路径");
        }
        Path p = Path.of(req.path().trim()).toAbsolutePath().normalize();
        if (!Files.exists(p)) {
            throw new IllegalArgumentException("路径不存在：" + p);
        }

        if (Files.isRegularFile(p)) {
            if (!SaveManagerService.isSupportedArchive(p.getFileName().toString())) {
                throw new IllegalArgumentException("请选择存档文件夹（含 level.dat）或 .zip/.rar/.7z 压缩包");
            }
            String suggestedName = ArchiveService.stripArchiveExtension(p.getFileName().toString());
            String suggestedDir = p.getParent() != null ? p.getParent().toString() : p.toString();
            return new InspectResultDto(true, p.toString(), suggestedName, suggestedDir, null);
        }

        SaveInspectDto save = saveManagerService.inspectSave(p);
        appStateService.recordOpenedSave(save);
        return new InspectResultDto(false, null, null, null, save);
    }

    @PostMapping("/save/extract")
    public SaveInspectDto extract(@RequestBody ExtractRequest req) throws IOException {
        if (req == null || req.archivePath() == null || req.archivePath().isBlank()) {
            throw new IllegalArgumentException("请提供压缩包路径");
        }
        Path archive = Path.of(req.archivePath().trim());
        Path targetParent = (req.targetParentDir() == null || req.targetParentDir().isBlank())
                ? archive.toAbsolutePath().normalize().getParent()
                : Path.of(req.targetParentDir().trim());

        Path extractedSave = archiveService.extractArchive(archive, targetParent, req.folderName());
        SaveInspectDto save = saveManagerService.inspectSave(extractedSave);
        appStateService.recordOpenedSave(save);
        return save;
    }

    @PostMapping("/save/switch-host")
    public SaveInspectDto switchHost(@RequestBody SwitchHostRequest req) throws IOException {
        if (req == null || req.savePath() == null || req.targetUuid() == null) {
            throw new IllegalArgumentException("缺少存档路径或目标玩家 UUID");
        }
        return saveManagerService.switchHostToPlayer(Path.of(req.savePath().trim()), req.targetUuid().trim());
    }

    @PostMapping("/save/clear-host")
    public SaveInspectDto clearHost(@RequestBody SavePathRequest req) throws IOException {
        if (req == null || req.savePath() == null || req.savePath().isBlank()) {
            throw new IllegalArgumentException("缺少存档路径");
        }
        return saveManagerService.clearHostPlayer(Path.of(req.savePath().trim()));
    }

    @PostMapping("/save/restore-backup")
    public SaveInspectDto restoreBackup(@RequestBody RestoreBackupRequest req) throws IOException {
        if (req == null || req.savePath() == null || req.backupId() == null) {
            throw new IllegalArgumentException("缺少存档路径或备份 ID");
        }
        return saveManagerService.restoreBackup(Path.of(req.savePath().trim()), req.backupId().trim());
    }

    @PostMapping("/save/export-zip")
    public ExportZipResultDto exportZip(@RequestBody ExportZipRequest req) throws IOException {
        if (req == null || req.savePath() == null || req.savePath().isBlank()) {
            throw new IllegalArgumentException("缺少存档路径");
        }
        Path saveDir = Path.of(req.savePath().trim()).toAbsolutePath().normalize();
        Path outDir = (req.outputDir() == null || req.outputDir().isBlank())
                ? (saveDir.getParent() != null ? saveDir.getParent() : saveDir)
                : Path.of(req.outputDir().trim()).toAbsolutePath().normalize();

        String folderName = saveDir.getFileName() != null ? saveDir.getFileName().toString() : "save";
        String modeTag = "player".equalsIgnoreCase(req.mode()) ? "指定房主" : "通用无房主";
        String zipName = folderName + "_" + modeTag + "_" + ZIP_TS_FMT.format(Instant.now()) + ".zip";
        Path zipPath = outDir.resolve(zipName);

        long size = archiveService.exportShareableZip(saveDir, zipPath, req.mode(), req.targetUuid());
        return new ExportZipResultDto(zipPath.toString(), size);
    }

    @PostMapping("/save/deploy")
    public DeployResultDto deploy(@RequestBody DeployRequest req) throws IOException {
        if (req == null || req.savePath() == null || req.targetSavesDir() == null) {
            throw new IllegalArgumentException("缺少源存档路径或目标 saves 目录");
        }
        Path deployed = saveManagerService.deployToInstance(
                Path.of(req.savePath().trim()),
                Path.of(req.targetSavesDir().trim()),
                req.folderName(),
                req.overwrite()
        );
        return new DeployResultDto(deployed.toString());
    }

    @PostMapping("/fs/reveal")
    public Map<String, Object> reveal(@RequestBody PathRequest req) throws IOException {
        if (req == null || req.path() == null || req.path().isBlank()) {
            throw new IllegalArgumentException("缺少路径");
        }
        Path target = Path.of(req.path().trim()).toAbsolutePath().normalize();
        if (!Files.exists(target)) {
            throw new IllegalArgumentException("目标路径不存在：" + target);
        }
        if (Files.isRegularFile(target)) {
            new ProcessBuilder("explorer.exe", "/select," + target).start();
        } else {
            new ProcessBuilder("explorer.exe", target.toString()).start();
        }
        return Map.of("ok", true);
    }

    @PostMapping("/app/shutdown")
    public Map<String, Object> shutdown() {
        Executors.newSingleThreadScheduledExecutor().schedule(() -> System.exit(0), 300, TimeUnit.MILLISECONDS);
        return Map.of("ok", true);
    }

    @RestControllerAdvice
    public static class ApiErrorAdvice {
        @ExceptionHandler(IllegalArgumentException.class)
        public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", ex.getMessage() != null ? ex.getMessage() : "请求参数无效"));
        }

        @ExceptionHandler(IllegalStateException.class)
        public ResponseEntity<Map<String, String>> handleConflict(IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", ex.getMessage() != null ? ex.getMessage() : "操作冲突"));
        }

        @ExceptionHandler(Exception.class)
        public ResponseEntity<Map<String, String>> handleServerError(Exception ex) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", ex.getMessage() != null ? ex.getMessage() : "服务器内部错误"));
        }
    }
}
