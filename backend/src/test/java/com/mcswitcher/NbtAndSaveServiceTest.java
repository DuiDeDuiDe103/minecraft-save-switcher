package com.mcswitcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mcswitcher.model.Dtos.SaveInspectDto;
import com.mcswitcher.nbt.NbtBinaryCodec;
import com.mcswitcher.service.AppStateService;
import com.mcswitcher.service.ArchiveService;
import com.mcswitcher.service.AvatarService;
import com.mcswitcher.service.PlayerNameResolver;
import com.mcswitcher.service.SaveManagerService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class NbtAndSaveServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PlayerNameResolver resolver = new PlayerNameResolver(objectMapper);
    private final SaveManagerService saveService = new SaveManagerService(resolver, objectMapper);
    private final ArchiveService archiveService = new ArchiveService();

    @Test
    void testLosslessSwitchClearReinsertRestoreAndExport(@TempDir Path tempDir) throws Exception {
        UUID uuidA = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID uuidB = UUID.fromString("22222222-2222-4222-8222-222222222222");

        byte[] playerARaw = buildPlayerNbt(uuidA, 42, "minecraft:diamond_sword", 12, 10.5);
        byte[] playerBRaw = buildPlayerNbt(uuidB, 99, "minecraft:netherite_pickaxe", 25, -320.25);

        // Make PlayerA in level.dat slightly newer/different from playerdata/A.dat (simulating unsynced host edit)
        byte[] playerAInLevelRaw = buildPlayerNbt(uuidA, 55, "minecraft:emerald", 18, 99.0);
        byte[] levelRaw = buildSyntheticLevelNbt("SyntheticWorld", playerAInLevelRaw);

        Path saveDir = tempDir.resolve("TestWorld");
        Files.createDirectories(saveDir.resolve("playerdata"));
        Files.createDirectories(saveDir.resolve("ftbteams").resolve("player"));

        Files.write(saveDir.resolve("level.dat"), NbtBinaryCodec.compressGzip(levelRaw));
        Files.write(saveDir.resolve("level.dat_old"), NbtBinaryCodec.compressGzip(levelRaw));
        Files.write(saveDir.resolve("playerdata").resolve(uuidA + ".dat"), NbtBinaryCodec.compressGzip(playerARaw));
        Files.write(saveDir.resolve("playerdata").resolve(uuidB + ".dat"), NbtBinaryCodec.compressGzip(playerBRaw));
        // Touch level.dat newer than A.dat
        Files.setLastModifiedTime(saveDir.resolve("level.dat"),
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));

        Files.writeString(saveDir.resolve("ftbteams/player/" + uuidA + ".snbt"),
                "{\n\tid: \"" + uuidA + "\"\n\tplayer_name: \"Alice\"\n}\n");
        Files.writeString(saveDir.resolve("ftbteams/player/" + uuidB + ".snbt"),
                "{\n\tid: \"" + uuidB + "\"\n\tplayer_name: \"Bob\"\n}\n");

        // 1. Inspect initial state
        SaveInspectDto initial = saveService.inspectSave(saveDir);
        assertTrue(initial.hasHostPlayer());
        assertEquals("SyntheticWorld", initial.levelName());
        assertEquals(uuidA.toString(), initial.hostPlayer().uuid());
        assertEquals(55, initial.hostPlayer().xpLevel());
        assertEquals(2, initial.players().size());

        // 2. Switch host to Bob -> Alice's newer XpLevel=55 must be synced back to playerdata/A.dat
        SaveInspectDto afterSwitch = saveService.switchHostToPlayer(saveDir, uuidB.toString());
        assertTrue(afterSwitch.hasHostPlayer());
        assertEquals(uuidB.toString(), afterSwitch.hostPlayer().uuid());
        assertEquals(99, afterSwitch.hostPlayer().xpLevel());
        assertFalse(afterSwitch.backups().isEmpty());

        byte[] syncedARaw = NbtBinaryCodec.decompressGzip(saveDir.resolve("playerdata").resolve(uuidA + ".dat"));
        assertArrayEquals(playerAInLevelRaw, syncedARaw, "Previous host data should be synced before switching");

        byte[] newLevelRaw = NbtBinaryCodec.decompressGzip(saveDir.resolve("level.dat"));
        assertTrue(NbtBinaryCodec.isDataPlayerPayloadIdentical(newLevelRaw, playerBRaw));
        // Untouched world tags remain intact
        Map<String, Object> parsedLevel = NbtBinaryCodec.parseCompound(newLevelRaw);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) parsedLevel.get("Data");
        assertEquals("SyntheticWorld", data.get("LevelName"));
        assertArrayEquals(new long[]{100L, 200L}, (long[]) data.get("LongArrSample"));

        // 3. Clear host player (Universal mode)
        SaveInspectDto afterClear = saveService.clearHostPlayer(saveDir);
        assertFalse(afterClear.hasHostPlayer());
        assertNull(afterClear.hostPlayer());
        assertTrue(Files.isRegularFile(saveDir.resolve("playerdata").resolve(uuidB + ".dat")));

        // 4. Re-insert Alice when Data.Player is absent
        SaveInspectDto afterReinsert = saveService.switchHostToPlayer(saveDir, uuidA.toString());
        assertTrue(afterReinsert.hasHostPlayer());
        assertEquals(uuidA.toString(), afterReinsert.hostPlayer().uuid());
        assertEquals(55, afterReinsert.hostPlayer().xpLevel());

        // 5. Export universal zip without altering disk saveDir
        Path outZip = tempDir.resolve("share.zip");
        long zipSize = archiveService.exportShareableZip(saveDir, outZip, "universal", null);
        assertTrue(zipSize > 0);
        try (ZipFile zf = new ZipFile(outZip.toFile())) {
            ZipEntry lvlEntry = zf.getEntry("TestWorld/level.dat");
            assertNotNull(lvlEntry);
            byte[] zippedLvlRaw = NbtBinaryCodec.decompressGzip(zf.getInputStream(lvlEntry).readAllBytes());
            assertNull(NbtBinaryCodec.extractHostPlayerAsStandaloneDat(zippedLvlRaw));
        }
        // Disk saveDir still has Alice as host
        assertTrue(saveService.inspectSave(saveDir).hasHostPlayer());

        // 6. Restore very first backup (oldest in list -> initial state with XpLevel 55 and Alice)
        String oldestBackupId = afterReinsert.backups().get(afterReinsert.backups().size() - 1).id();
        SaveInspectDto restored = saveService.restoreBackup(saveDir, oldestBackupId);
        assertTrue(restored.hasHostPlayer());
        assertEquals(uuidA.toString(), restored.hostPlayer().uuid());
    }

    @Test
    void testAvatar3dAnd2dPngRendering() throws Exception {
        AvatarService avatarService = new AvatarService(resolver, objectMapper);
        // Offline v3 UUID avoids network dependency and exercises default skin + renderer
        String offlineUuid = "00000000-0000-3005-998f-503098da5945";

        byte[] png3d = avatarService.getAvatarPng(offlineUuid, "TestOfflineUser", "3d");
        assertTrue(png3d.length > 500);
        assertEquals((byte) 0x89, png3d[0]);
        assertEquals((byte) 'P', png3d[1]);
        BufferedImage img3d = ImageIO.read(new ByteArrayInputStream(png3d));
        assertNotNull(img3d);
        assertEquals(128, img3d.getWidth());
        assertEquals(128, img3d.getHeight());
        assertTrue(((img3d.getRGB(64, 64) >>> 24) & 0xFF) > 200, "Center of 3D head should be opaque");
        assertEquals(0, (img3d.getRGB(0, 0) >>> 24) & 0xFF, "Corner of 3D head should be transparent");

        byte[] png2d = avatarService.getAvatarPng(offlineUuid, "TestOfflineUser", "2d");
        assertTrue(png2d.length > 500);
        BufferedImage img2d = ImageIO.read(new ByteArrayInputStream(png2d));
        assertNotNull(img2d);
        assertEquals(128, img2d.getWidth());
        assertEquals(128, img2d.getHeight());
        assertTrue(((img2d.getRGB(64, 64) >>> 24) & 0xFF) > 200, "Center of 2D head should be opaque");
    }

    @Test
    void testAppStatePersistenceAndValidation(@TempDir Path tempDir) throws Exception {
        Path saveA = tempDir.resolve("SaveA");
        Path saveB = tempDir.resolve("SaveB");
        Files.createDirectories(saveA);
        Files.createDirectories(saveB);
        Files.writeString(saveA.resolve("level.dat"), "dummyA");
        Files.writeString(saveB.resolve("level.dat"), "dummyB");

        AppStateService stateService = new AppStateService(objectMapper, tempDir.resolve("state.json"));
        SaveInspectDto dtoA = new SaveInspectDto(saveA.toString(), "SaveA", "World A", "1.21.1", 0, false, 1, "-", false, null, null, List.of(), List.of());
        SaveInspectDto dtoB = new SaveInspectDto(saveB.toString(), "SaveB", "World B", "1.21.1", 0, false, 2, "-", false, null, null, List.of(), List.of());

        stateService.recordOpenedSave(dtoA);
        stateService.recordOpenedSave(dtoB);
        AppStateService.PersistedState s1 = stateService.getValidState();
        assertEquals(saveB.toString(), s1.lastSavePath());
        assertEquals(2, s1.recentSaves().size());
        assertEquals("World B", s1.recentSaves().get(0).levelName());

        // Re-opening A moves A to index 0 without duplicating
        stateService.recordOpenedSave(dtoA);
        AppStateService.PersistedState s2 = stateService.getValidState();
        assertEquals(saveA.toString(), s2.lastSavePath());
        assertEquals(2, s2.recentSaves().size());
        assertEquals("World A", s2.recentSaves().get(0).levelName());

        // Deleting A's level.dat automatically falls back lastSavePath to B
        Files.delete(saveA.resolve("level.dat"));
        AppStateService.PersistedState s3 = stateService.getValidState();
        assertEquals(saveB.toString(), s3.lastSavePath());
        assertEquals(1, s3.recentSaves().size());

        // Removing B leaves empty state
        AppStateService.PersistedState s4 = stateService.removeRecentSave(saveB.toString());
        assertNull(s4.lastSavePath());
        assertTrue(s4.recentSaves().isEmpty());
    }

    private static byte[] buildPlayerNbt(UUID uuid, int xpLevel, String itemId, int invCount, double posX) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeByte(10); // Root compound
        dos.writeUTF("");

        writeIntArrayTag(dos, "UUID", uuidToInts(uuid));
        writeIntTag(dos, "XpLevel", xpLevel);
        writeIntTag(dos, "playerGameType", 0);
        writeFloatTag(dos, "Health", 20.0f);
        writeIntTag(dos, "foodLevel", 20);
        writeStringTag(dos, "Dimension", "minecraft:overworld");

        // Pos TAG_List of TAG_Double
        dos.writeByte(9);
        dos.writeUTF("Pos");
        dos.writeByte(6);
        dos.writeInt(3);
        dos.writeDouble(posX);
        dos.writeDouble(67.0);
        dos.writeDouble(1.2);

        // Inventory TAG_List of TAG_Compound
        dos.writeByte(9);
        dos.writeUTF("Inventory");
        dos.writeByte(10);
        dos.writeInt(invCount);
        for (int i = 0; i < invCount; i++) {
            writeByteTag(dos, "Slot", (byte) i);
            writeStringTag(dos, "id", itemId);
            writeIntTag(dos, "count", 1);
            dos.writeByte(0);
        }

        // Empty EnderItems TAG_List of TAG_Byte (0 elements)
        dos.writeByte(9);
        dos.writeUTF("EnderItems");
        dos.writeByte(0);
        dos.writeInt(0);

        dos.writeByte(0); // End root
        dos.flush();
        return baos.toByteArray();
    }

    private static byte[] buildSyntheticLevelNbt(String levelName, byte[] playerNbtRaw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeByte(10);
        dos.writeUTF("");

        dos.writeByte(10);
        dos.writeUTF("Data");

        writeByteTag(dos, "initialized", (byte) 1);
        writeShortTag(dos, "ShortSample", (short) 123);
        writeIntTag(dos, "GameType", 0);
        writeIntTag(dos, "allowCommands", 1);
        writeLongTag(dos, "DayTime", 48000L);
        writeFloatTag(dos, "FloatSample", 1.5f);
        writeDoubleTag(dos, "DoubleSample", 2.5);
        writeStringTag(dos, "LevelName", levelName);

        // ByteArray sample (tag 7)
        dos.writeByte(7);
        dos.writeUTF("ByteArrSample");
        dos.writeInt(3);
        dos.write(new byte[]{1, 2, 3});

        // LongArray sample (tag 12)
        dos.writeByte(12);
        dos.writeUTF("LongArrSample");
        dos.writeInt(2);
        dos.writeLong(100L);
        dos.writeLong(200L);

        // Version compound
        dos.writeByte(10);
        dos.writeUTF("Version");
        writeStringTag(dos, "Name", "1.21.1");
        dos.writeByte(0);

        // Player compound (embedded before Data end)
        dos.writeByte(10);
        dos.writeUTF("Player");
        byte[] payload = NbtBinaryCodec.getRootCompoundPayload(playerNbtRaw);
        dos.write(payload);

        dos.writeByte(0); // End Data
        dos.writeByte(0); // End Root
        dos.flush();
        return baos.toByteArray();
    }

    private static int[] uuidToInts(UUID u) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(u.getMostSignificantBits());
        bb.putLong(u.getLeastSignificantBits());
        bb.flip();
        return new int[]{bb.getInt(), bb.getInt(), bb.getInt(), bb.getInt()};
    }

    private static void writeByteTag(DataOutputStream dos, String name, byte val) throws IOException {
        dos.writeByte(1); dos.writeUTF(name); dos.writeByte(val);
    }

    private static void writeShortTag(DataOutputStream dos, String name, short val) throws IOException {
        dos.writeByte(2); dos.writeUTF(name); dos.writeShort(val);
    }

    private static void writeIntTag(DataOutputStream dos, String name, int val) throws IOException {
        dos.writeByte(3); dos.writeUTF(name); dos.writeInt(val);
    }

    private static void writeLongTag(DataOutputStream dos, String name, long val) throws IOException {
        dos.writeByte(4); dos.writeUTF(name); dos.writeLong(val);
    }

    private static void writeFloatTag(DataOutputStream dos, String name, float val) throws IOException {
        dos.writeByte(5); dos.writeUTF(name); dos.writeFloat(val);
    }

    private static void writeDoubleTag(DataOutputStream dos, String name, double val) throws IOException {
        dos.writeByte(6); dos.writeUTF(name); dos.writeDouble(val);
    }

    private static void writeStringTag(DataOutputStream dos, String name, String val) throws IOException {
        dos.writeByte(8); dos.writeUTF(name); dos.writeUTF(val);
    }

    private static void writeIntArrayTag(DataOutputStream dos, String name, int[] arr) throws IOException {
        dos.writeByte(11); dos.writeUTF(name); dos.writeInt(arr.length);
        for (int v : arr) dos.writeInt(v);
    }
}
