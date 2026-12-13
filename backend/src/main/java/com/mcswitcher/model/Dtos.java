package com.mcswitcher.model;

import java.util.List;

public final class Dtos {

    private Dtos() {
    }

    public record ItemPreviewDto(
            int slot,
            String id,
            int count
    ) {
    }

    public record PlayerSummaryDto(
            String uuid,
            String playerName,
            String nameSource,
            boolean isCurrentHost,
            boolean matchesHostData,
            boolean isLocalUser,
            int inventoryCount,
            List<ItemPreviewDto> inventoryPreview,
            int enderChestCount,
            boolean hasCurios,
            int xpLevel,
            double health,
            int foodLevel,
            int gameMode,
            String dimension,
            List<Double> pos,
            String lastModified
    ) {
    }

    public record LocalAccountDto(
            String playerName,
            String uuid,
            String source
    ) {
    }

    public record BackupEntryDto(
            String id,
            String createdAt,
            String action,
            String previousHostUuid,
            String previousHostName
    ) {
    }

    public record SaveInspectDto(
            String savePath,
            String folderName,
            String levelName,
            String mcVersion,
            int worldGameMode,
            boolean allowCommands,
            long worldDay,
            String lastPlayed,
            boolean hasHostPlayer,
            PlayerSummaryDto hostPlayer,
            LocalAccountDto localAccount,
            List<PlayerSummaryDto> players,
            List<BackupEntryDto> backups
    ) {
    }

    public record McInstanceDto(
            String name,
            String instancePath,
            String savesPath,
            int saveCount
    ) {
    }

    public record DiscoveredSaveDto(
            String name,
            String levelName,
            String path,
            String sourceLabel,
            boolean isArchive,
            String lastModified
    ) {
    }

    public record RecentSaveDto(
            String path,
            String levelName,
            String mcVersion,
            String lastOpenedAt
    ) {
    }

    public record FsEntryDto(
            String name,
            String path,
            boolean directory,
            boolean saveFolder,
            boolean archiveFile,
            long size,
            String lastModified
    ) {
    }

    public record EnvScanDto(
            LocalAccountDto localAccount,
            String lastSavePath,
            List<RecentSaveDto> recentSaves,
            List<McInstanceDto> instances,
            List<DiscoveredSaveDto> discoveredSaves,
            List<String> roots
    ) {
    }

    public record InspectResultDto(
            boolean isArchive,
            String archivePath,
            String suggestedName,
            String suggestedTargetDir,
            SaveInspectDto save
    ) {
    }

    public record ExportZipResultDto(
            String zipPath,
            long sizeBytes
    ) {
    }

    public record DeployResultDto(
            String deployedPath
    ) {
    }
}
