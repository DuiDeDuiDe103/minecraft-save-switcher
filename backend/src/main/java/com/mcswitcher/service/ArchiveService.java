package com.mcswitcher.service;

import com.mcswitcher.nbt.NbtBinaryCodec;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

@Service
public class ArchiveService {

    private static final String WINDOWS_TAR = "C:\\Windows\\System32\\tar.exe";

    public Path extractArchive(Path archivePath, Path destinationParentDir, String folderName) throws IOException {
        Path src = archivePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(src)) {
            throw new IllegalArgumentException("压缩包不存在：" + src);
        }

        String rawName = src.getFileName().toString();
        String baseFolderName = (folderName == null || folderName.isBlank())
                ? stripArchiveExtension(rawName)
                : folderName.trim();

        Path parentDir = destinationParentDir != null
                ? destinationParentDir.toAbsolutePath().normalize()
                : src.getParent();
        Files.createDirectories(parentDir);

        Path targetDir = parentDir.resolve(baseFolderName);
        if (Files.exists(targetDir)) {
            throw new IllegalStateException("目标目录已存在「" + targetDir + "」，请更换解压文件夹名或直接加载已有目录。");
        }
        Files.createDirectories(targetDir);

        boolean ok = false;
        try {
            if (rawName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                extractZip(src, targetDir);
            } else {
                extractWithWindowsTar(src, targetDir);
            }

            if (!Files.isRegularFile(targetDir.resolve("level.dat"))) {
                // Check if archive wrapped level.dat inside one nested folder
                Path found = findLevelDatDepth1(targetDir);
                if (found != null) {
                    ok = true;
                    return found;
                }
                throw new IllegalArgumentException("解压完成，但未在存档内找到 level.dat，请确认该压缩包是否为有效的 Minecraft 存档。");
            }
            ok = true;
            return targetDir;
        } finally {
            if (!ok) {
                deleteRecursivelyQuietly(targetDir);
            }
        }
    }

    public long exportShareableZip(Path saveDir, Path outputZipPath, String mode, String targetUuid) throws IOException {
        Path src = saveDir.toAbsolutePath().normalize();
        Path levelPath = src.resolve("level.dat");
        if (!Files.isRegularFile(levelPath)) {
            throw new IllegalArgumentException("未找到 level.dat：" + src);
        }

        byte[] levelRaw = NbtBinaryCodec.decompressGzip(levelPath);
        byte[] exportLevelGz = null;
        String extraPlayerFilename = null;
        byte[] extraPlayerGz = null;

        String effectiveMode = (mode == null || mode.isBlank()) ? "universal" : mode.toLowerCase(Locale.ROOT);
        switch (effectiveMode) {
            case "universal" -> {
                byte[] hostDat = NbtBinaryCodec.extractHostPlayerAsStandaloneDat(levelRaw);
                if (hostDat != null) {
                    Map<String, Object> hostMap = NbtBinaryCodec.parseCompound(hostDat);
                    String hostUuid = NbtBinaryCodec.extractUuid(hostMap, null);
                    if (hostUuid != null) {
                        Path existingHostFile = src.resolve("playerdata").resolve(hostUuid + ".dat");
                        if (!Files.isRegularFile(existingHostFile)) {
                            extraPlayerFilename = "playerdata/" + hostUuid + ".dat";
                            extraPlayerGz = NbtBinaryCodec.compressGzip(hostDat);
                        }
                    }
                }
                exportLevelGz = NbtBinaryCodec.compressGzip(NbtBinaryCodec.removeDataPlayer(levelRaw));
            }
            case "player" -> {
                String normUuid = PlayerNameResolver.normalizeUuid(targetUuid);
                if (normUuid == null) {
                    throw new IllegalArgumentException("指定房主模式需要有效的玩家 UUID");
                }
                Path targetDat = src.resolve("playerdata").resolve(normUuid + ".dat");
                if (!Files.isRegularFile(targetDat)) {
                    throw new IllegalArgumentException("找不到玩家数据：" + targetDat.getFileName());
                }
                byte[] targetRaw = NbtBinaryCodec.decompressGzip(targetDat);
                exportLevelGz = NbtBinaryCodec.compressGzip(NbtBinaryCodec.replaceDataPlayer(levelRaw, targetRaw));
            }
            case "as_is" -> exportLevelGz = null;
            default -> throw new IllegalArgumentException("不支持的导出模式：" + mode);
        }

        if (outputZipPath.getParent() != null) {
            Files.createDirectories(outputZipPath.getParent());
        }

        String rootFolder = src.getFileName() != null ? src.getFileName().toString() : "world";
        final byte[] finalLevelGz = exportLevelGz;
        final String finalExtraPlayerPath = extraPlayerFilename;
        final byte[] finalExtraPlayerGz = extraPlayerGz;

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputZipPath), StandardCharsets.UTF_8)) {
            Files.walkFileTree(src, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String fn = dir.getFileName() != null ? dir.getFileName().toString() : "";
                    if (SaveManagerService.BACKUP_DIR_NAME.equals(fn)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String fn = file.getFileName().toString();
                    if ("session.lock".equals(fn)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String rel = src.relativize(file).toString().replace('\\', '/');
                    String entryName = rootFolder + "/" + rel;
                    zos.putNextEntry(new ZipEntry(entryName));
                    if (finalLevelGz != null && ("level.dat".equals(rel) || "level.dat_old".equals(rel))) {
                        zos.write(finalLevelGz);
                    } else {
                        Files.copy(file, zos);
                    }
                    zos.closeEntry();
                    return FileVisitResult.CONTINUE;
                }
            });

            if (finalExtraPlayerPath != null && finalExtraPlayerGz != null) {
                zos.putNextEntry(new ZipEntry(rootFolder + "/" + finalExtraPlayerPath));
                zos.write(finalExtraPlayerGz);
                zos.closeEntry();
            }
        }

        return Files.size(outputZipPath);
    }

    private void extractZip(Path zipPath, Path targetDir) throws IOException {
        try (ZipFile zf = openZipWithFallback(zipPath)) {
            List<ZipEntry> entries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zf.entries();
            Set<String> topLevels = new LinkedHashSet<>();
            boolean hasRootLevelDat = false;
            String singleTopPrefix = null;

            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                entries.add(entry);
                String name = entry.getName().replace('\\', '/');
                if (name.equals("level.dat")) {
                    hasRootLevelDat = true;
                }
                int slash = name.indexOf('/');
                if (slash > 0) {
                    topLevels.add(name.substring(0, slash));
                } else if (!name.isBlank()) {
                    topLevels.add(name);
                }
            }

            if (!hasRootLevelDat && topLevels.size() == 1) {
                String candidate = topLevels.iterator().next();
                for (ZipEntry e : entries) {
                    if (e.getName().replace('\\', '/').equals(candidate + "/level.dat")) {
                        singleTopPrefix = candidate + "/";
                        break;
                    }
                }
            }

            for (ZipEntry entry : entries) {
                String name = entry.getName().replace('\\', '/');
                if (singleTopPrefix != null) {
                    if (!name.startsWith(singleTopPrefix)) continue;
                    name = name.substring(singleTopPrefix.length());
                }
                if (name.isBlank()) continue;

                Path outPath = targetDir.resolve(name).normalize();
                if (!outPath.startsWith(targetDir)) {
                    throw new IOException("Zip entry escapes target dir: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    if (outPath.getParent() != null) {
                        Files.createDirectories(outPath.getParent());
                    }
                    try (InputStream is = zf.getInputStream(entry)) {
                        Files.copy(is, outPath);
                    }
                }
            }
        }
    }

    private ZipFile openZipWithFallback(Path zipPath) throws IOException {
        try {
            ZipFile zf = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                en.nextElement().getName();
            }
            return zf;
        } catch (IllegalArgumentException ex) {
            return new ZipFile(zipPath.toFile(), Charset.forName("GBK"));
        }
    }

    private void extractWithWindowsTar(Path archivePath, Path targetDir) throws IOException {
        if (!Files.isExecutable(Path.of(WINDOWS_TAR))) {
            throw new IOException("系统缺少 C:\\Windows\\System32\\tar.exe，无法解压该格式压缩包（请改为 .zip 格式）");
        }

        Process listProc = new ProcessBuilder(WINDOWS_TAR, "-tf", archivePath.toString())
                .redirectErrorStream(true)
                .start();
        byte[] listOut = listProc.getInputStream().readAllBytes();
        int listRc;
        try {
            listRc = listProc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("解压列表读取被中断", e);
        }
        if (listRc != 0) {
            String err = new String(listOut, Charset.forName("GBK"));
            throw new IOException("无法读取压缩包内容：" + err);
        }

        String listing = new String(listOut, Charset.forName("GBK"));
        boolean stripOne = false;
        boolean hasRootLevel = false;
        Set<String> topFolders = new LinkedHashSet<>();

        for (String line : listing.split("\\r?\\n")) {
            String trimmed = line.trim().replace('\\', '/');
            if (trimmed.isEmpty()) continue;
            if (trimmed.equals("level.dat")) hasRootLevel = true;
            int idx = trimmed.indexOf('/');
            if (idx > 0) {
                topFolders.add(trimmed.substring(0, idx));
            }
            if (trimmed.endsWith("/level.dat") && trimmed.indexOf('/') == trimmed.lastIndexOf('/')) {
                stripOne = true;
            }
        }
        if (hasRootLevel || topFolders.size() > 1) {
            stripOne = false;
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(WINDOWS_TAR);
        cmd.add("-xf");
        cmd.add(archivePath.toString());
        cmd.add("-C");
        cmd.add(targetDir.toString());
        if (stripOne) {
            cmd.add("--strip-components=1");
        }

        Process extProc = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start();
        byte[] extOut = extProc.getInputStream().readAllBytes();
        int extRc;
        try {
            extRc = extProc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("解压过程被中断", e);
        }
        if (extRc != 0) {
            throw new IOException("解压失败：" + new String(extOut, Charset.forName("GBK")));
        }
    }

    private Path findLevelDatDepth1(Path targetDir) throws IOException {
        try (var s = Files.list(targetDir)) {
            for (Path sub : s.toList()) {
                if (Files.isDirectory(sub) && Files.isRegularFile(sub.resolve("level.dat"))) {
                    return sub;
                }
            }
        }
        return null;
    }

    private void deleteRecursivelyQuietly(Path dir) {
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }

    public static String stripArchiveExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String ext : List.of(".tar.gz", ".tgz", ".zip", ".rar", ".7z", ".tar")) {
            if (lower.endsWith(ext)) {
                return fileName.substring(0, fileName.length() - ext.length());
            }
        }
        return fileName;
    }
}
