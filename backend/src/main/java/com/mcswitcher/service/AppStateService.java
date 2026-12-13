package com.mcswitcher.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mcswitcher.model.Dtos.RecentSaveDto;
import com.mcswitcher.model.Dtos.SaveInspectDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Persists the last opened save path and recent saves history in ~/.mc-save-switcher/state.json
 * so reopening the application automatically restores the last selected save.
 */
@Service
public class AppStateService {

    private static final int MAX_RECENT_SAVES = 12;

    public record PersistedState(
            String lastSavePath,
            List<RecentSaveDto> recentSaves
    ) {
    }

    private final ObjectMapper objectMapper;
    private final Path stateFile;

    @Autowired
    public AppStateService(ObjectMapper objectMapper) {
        this(objectMapper, Path.of(System.getProperty("user.home"), ".mc-save-switcher", "state.json"));
    }

    public AppStateService(ObjectMapper objectMapper, Path stateFile) {
        this.objectMapper = objectMapper;
        this.stateFile = stateFile;
    }

    public synchronized void recordOpenedSave(SaveInspectDto save) {
        if (save == null || save.savePath() == null || save.savePath().isBlank()) {
            return;
        }
        String normPath = Path.of(save.savePath()).toAbsolutePath().normalize().toString();
        PersistedState current = readRawState();

        List<RecentSaveDto> updated = new ArrayList<>();
        updated.add(new RecentSaveDto(
                normPath,
                save.levelName(),
                save.mcVersion(),
                SaveManagerService.formatTime(System.currentTimeMillis())
        ));

        for (RecentSaveDto item : current.recentSaves()) {
            if (item != null && item.path() != null && !samePath(item.path(), normPath)) {
                updated.add(item);
                if (updated.size() >= MAX_RECENT_SAVES) {
                    break;
                }
            }
        }

        writeState(new PersistedState(normPath, updated));
    }

    public synchronized PersistedState getValidState() {
        PersistedState raw = readRawState();
        List<RecentSaveDto> validRecents = new ArrayList<>();
        for (RecentSaveDto item : raw.recentSaves()) {
            if (item != null && item.path() != null && isValidSaveDir(item.path())) {
                String norm = Path.of(item.path()).toAbsolutePath().normalize().toString();
                validRecents.add(new RecentSaveDto(norm, item.levelName(), item.mcVersion(), item.lastOpenedAt()));
            }
        }

        String validLast = null;
        if (raw.lastSavePath() != null && isValidSaveDir(raw.lastSavePath())) {
            validLast = Path.of(raw.lastSavePath()).toAbsolutePath().normalize().toString();
        } else if (!validRecents.isEmpty()) {
            validLast = validRecents.get(0).path();
        }

        return new PersistedState(validLast, validRecents);
    }

    public synchronized PersistedState removeRecentSave(String targetPath) {
        if (targetPath == null || targetPath.isBlank()) {
            return getValidState();
        }
        String normTarget = Path.of(targetPath.trim()).toAbsolutePath().normalize().toString();
        PersistedState current = readRawState();

        List<RecentSaveDto> remaining = new ArrayList<>();
        for (RecentSaveDto item : current.recentSaves()) {
            if (item != null && item.path() != null && !samePath(item.path(), normTarget)) {
                remaining.add(item);
            }
        }

        String nextLast = current.lastSavePath();
        if (nextLast != null && samePath(nextLast, normTarget)) {
            nextLast = remaining.isEmpty() ? null : remaining.get(0).path();
        }

        writeState(new PersistedState(nextLast, remaining));
        return getValidState();
    }

    private PersistedState readRawState() {
        if (!Files.isRegularFile(stateFile)) {
            return new PersistedState(null, List.of());
        }
        try {
            PersistedState parsed = objectMapper.readValue(stateFile.toFile(), PersistedState.class);
            List<RecentSaveDto> list = parsed.recentSaves() != null ? parsed.recentSaves() : List.of();
            return new PersistedState(parsed.lastSavePath(), list);
        } catch (Exception e) {
            return new PersistedState(null, List.of());
        }
    }

    private void writeState(PersistedState state) {
        try {
            byte[] json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(state);
            SaveManagerService.atomicWrite(stateFile, json);
        } catch (IOException ignored) {
        }
    }

    private static boolean isValidSaveDir(String rawPath) {
        try {
            Path p = Path.of(rawPath);
            return Files.isDirectory(p) && Files.isRegularFile(p.resolve("level.dat"));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean samePath(String a, String b) {
        return a.toLowerCase(Locale.ROOT).equals(b.toLowerCase(Locale.ROOT));
    }
}
