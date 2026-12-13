package com.mcswitcher.nbt;

import com.mcswitcher.model.Dtos.ItemPreviewDto;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Lossless binary NBT splicer plus read-only NBT tree parser for UI summaries.
 */
public final class NbtBinaryCodec {

    private static final byte TAG_END = 0;
    private static final byte TAG_BYTE = 1;
    private static final byte TAG_SHORT = 2;
    private static final byte TAG_INT = 3;
    private static final byte TAG_LONG = 4;
    private static final byte TAG_FLOAT = 5;
    private static final byte TAG_DOUBLE = 6;
    private static final byte TAG_BYTE_ARRAY = 7;
    private static final byte TAG_STRING = 8;
    private static final byte TAG_LIST = 9;
    private static final byte TAG_COMPOUND = 10;
    private static final byte TAG_INT_ARRAY = 11;
    private static final byte TAG_LONG_ARRAY = 12;

    private NbtBinaryCodec() {
    }

    public record DataPlayerSpan(
            boolean found,
            int playerEntryStart,
            int playerPayloadStart,
            int playerPayloadEnd,
            int dataEndTagPos
    ) {
    }

    public record WorldMeta(
            String levelName,
            long lastPlayed,
            int gameType,
            boolean allowCommands,
            long dayTime,
            long time,
            String mcVersion
    ) {
    }

    public record PlayerMeta(
            String uuid,
            int inventoryCount,
            List<ItemPreviewDto> inventoryPreview,
            int enderChestCount,
            boolean hasCurios,
            int xpLevel,
            double health,
            int foodLevel,
            int gameMode,
            String dimension,
            List<Double> pos
    ) {
    }

    public static byte[] decompressGzip(Path file) throws IOException {
        return decompressGzip(Files.readAllBytes(file));
    }

    public static byte[] decompressGzip(byte[] gz) throws IOException {
        if (gz.length >= 2 && (gz[0] & 0xFF) == 0x1F && (gz[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gz))) {
                return gis.readAllBytes();
            }
        }
        if (gz.length >= 4 && gz[0] == TAG_COMPOUND) {
            return gz;
        }
        throw new IOException("Invalid NBT/GZip file header");
    }

    public static byte[] compressGzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length / 2 + 64);
        try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(raw);
        }
        return baos.toByteArray();
    }

    public static int skipPayload(byte[] buf, int pos, int tagType) {
        return switch (tagType) {
            case TAG_BYTE -> pos + 1;
            case TAG_SHORT -> pos + 2;
            case TAG_INT, TAG_FLOAT -> pos + 4;
            case TAG_LONG, TAG_DOUBLE -> pos + 8;
            case TAG_BYTE_ARRAY -> {
                int n = readInt(buf, pos);
                if (n < 0) throw new IllegalArgumentException("Negative byte array length at " + pos);
                yield pos + 4 + n;
            }
            case TAG_STRING -> {
                int len = readU16(buf, pos);
                yield pos + 2 + len;
            }
            case TAG_LIST -> {
                int elemType = buf[pos] & 0xFF;
                int count = readInt(buf, pos + 1);
                int p = pos + 5;
                if (count > 0) {
                    for (int i = 0; i < count; i++) {
                        p = skipPayload(buf, p, elemType);
                    }
                }
                yield p;
            }
            case TAG_COMPOUND -> {
                int p = pos;
                while (true) {
                    int t = buf[p] & 0xFF;
                    p++;
                    if (t == TAG_END) {
                        yield p;
                    }
                    int nameLen = readU16(buf, p);
                    p += 2 + nameLen;
                    p = skipPayload(buf, p, t);
                }
            }
            case TAG_INT_ARRAY -> {
                int n = readInt(buf, pos);
                if (n < 0) throw new IllegalArgumentException("Negative int array length at " + pos);
                yield pos + 4 + 4 * n;
            }
            case TAG_LONG_ARRAY -> {
                int n = readInt(buf, pos);
                if (n < 0) throw new IllegalArgumentException("Negative long array length at " + pos);
                yield pos + 4 + 8 * n;
            }
            default -> throw new IllegalArgumentException("Unknown NBT tag type " + tagType + " at " + pos);
        };
    }

    public static void verifyValidRootCompound(byte[] raw) {
        if (raw == null || raw.length < 4 || raw[0] != TAG_COMPOUND) {
            throw new IllegalArgumentException("NBT root is not a valid TAG_Compound");
        }
        int rnl = readU16(raw, 1);
        int endPos = skipPayload(raw, 3 + rnl, TAG_COMPOUND);
        if (endPos != raw.length) {
            throw new IllegalArgumentException("NBT root compound EOF mismatch: expected " + raw.length + ", got " + endPos);
        }
    }

    public static DataPlayerSpan locateDataPlayer(byte[] levelRaw) {
        verifyValidRootCompound(levelRaw);
        int rnl = readU16(levelRaw, 1);
        int p = 3 + rnl;
        while (p < levelRaw.length) {
            int t = levelRaw[p] & 0xFF;
            p++;
            if (t == TAG_END) {
                break;
            }
            int nl = readU16(levelRaw, p);
            String name = new String(levelRaw, p + 2, nl, StandardCharsets.UTF_8);
            p += 2 + nl;
            if ("Data".equals(name)) {
                if (t != TAG_COMPOUND) {
                    throw new IllegalArgumentException("level.dat Data tag is not TAG_Compound");
                }
                int playerEntryStart = -1;
                int playerPayloadStart = -1;
                int playerPayloadEnd = -1;
                boolean found = false;

                while (true) {
                    int entryStart = p;
                    int ct = levelRaw[p] & 0xFF;
                    p++;
                    if (ct == TAG_END) {
                        return new DataPlayerSpan(found, playerEntryStart, playerPayloadStart, playerPayloadEnd, entryStart);
                    }
                    int cnl = readU16(levelRaw, p);
                    String cname = new String(levelRaw, p + 2, cnl, StandardCharsets.UTF_8);
                    p += 2 + cnl;
                    int end = skipPayload(levelRaw, p, ct);
                    if ("Player".equals(cname)) {
                        if (ct != TAG_COMPOUND) {
                            throw new IllegalArgumentException("Data.Player is not TAG_Compound");
                        }
                        found = true;
                        playerEntryStart = entryStart;
                        playerPayloadStart = p;
                        playerPayloadEnd = end;
                    }
                    p = end;
                }
            } else {
                p = skipPayload(levelRaw, p, t);
            }
        }
        throw new IllegalArgumentException("level.dat does not contain Data compound");
    }

    public static byte[] extractHostPlayerAsStandaloneDat(byte[] levelRaw) {
        DataPlayerSpan span = locateDataPlayer(levelRaw);
        if (!span.found()) {
            return null;
        }
        int payloadLen = span.playerPayloadEnd() - span.playerPayloadStart();
        byte[] out = new byte[3 + payloadLen];
        out[0] = TAG_COMPOUND;
        out[1] = 0;
        out[2] = 0;
        System.arraycopy(levelRaw, span.playerPayloadStart(), out, 3, payloadLen);
        verifyValidRootCompound(out);
        return out;
    }

    public static byte[] getRootCompoundPayload(byte[] standaloneDatRaw) {
        verifyValidRootCompound(standaloneDatRaw);
        int rnl = readU16(standaloneDatRaw, 1);
        return Arrays.copyOfRange(standaloneDatRaw, 3 + rnl, standaloneDatRaw.length);
    }

    public static byte[] replaceDataPlayer(byte[] levelRaw, byte[] targetPlayerDatRaw) {
        verifyValidRootCompound(targetPlayerDatRaw);
        int targetRnl = readU16(targetPlayerDatRaw, 1);
        int targetPayloadStart = 3 + targetRnl;
        int targetPayloadLen = targetPlayerDatRaw.length - targetPayloadStart;

        DataPlayerSpan span = locateDataPlayer(levelRaw);
        byte[] out;
        if (span.found()) {
            int beforeLen = span.playerPayloadStart();
            int afterStart = span.playerPayloadEnd();
            int afterLen = levelRaw.length - afterStart;
            out = new byte[beforeLen + targetPayloadLen + afterLen];
            System.arraycopy(levelRaw, 0, out, 0, beforeLen);
            System.arraycopy(targetPlayerDatRaw, targetPayloadStart, out, beforeLen, targetPayloadLen);
            System.arraycopy(levelRaw, afterStart, out, beforeLen + targetPayloadLen, afterLen);
        } else {
            byte[] header = new byte[]{TAG_COMPOUND, 0, 6, 'P', 'l', 'a', 'y', 'e', 'r'};
            int beforeLen = span.dataEndTagPos();
            int afterLen = levelRaw.length - beforeLen;
            out = new byte[beforeLen + header.length + targetPayloadLen + afterLen];
            System.arraycopy(levelRaw, 0, out, 0, beforeLen);
            System.arraycopy(header, 0, out, beforeLen, header.length);
            System.arraycopy(targetPlayerDatRaw, targetPayloadStart, out, beforeLen + header.length, targetPayloadLen);
            System.arraycopy(levelRaw, beforeLen, out, beforeLen + header.length + targetPayloadLen, afterLen);
        }
        verifyValidRootCompound(out);
        return out;
    }

    public static byte[] removeDataPlayer(byte[] levelRaw) {
        DataPlayerSpan span = locateDataPlayer(levelRaw);
        if (!span.found()) {
            return levelRaw;
        }
        int beforeLen = span.playerEntryStart();
        int afterStart = span.playerPayloadEnd();
        int afterLen = levelRaw.length - afterStart;
        byte[] out = new byte[beforeLen + afterLen];
        System.arraycopy(levelRaw, 0, out, 0, beforeLen);
        System.arraycopy(levelRaw, afterStart, out, beforeLen, afterLen);
        verifyValidRootCompound(out);
        return out;
    }

    public static boolean isDataPlayerPayloadIdentical(byte[] levelRaw, byte[] playerDatRaw) {
        DataPlayerSpan span = locateDataPlayer(levelRaw);
        if (!span.found()) {
            return false;
        }
        verifyValidRootCompound(playerDatRaw);
        int targetRnl = readU16(playerDatRaw, 1);
        int targetPayloadStart = 3 + targetRnl;
        int len = span.playerPayloadEnd() - span.playerPayloadStart();
        if (len != playerDatRaw.length - targetPayloadStart) {
            return false;
        }
        return Arrays.equals(
                levelRaw, span.playerPayloadStart(), span.playerPayloadEnd(),
                playerDatRaw, targetPayloadStart, playerDatRaw.length
        );
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseCompound(byte[] raw) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
            int rootType = dis.readUnsignedByte();
            if (rootType != TAG_COMPOUND) {
                throw new IOException("Root NBT tag is not TAG_Compound: " + rootType);
            }
            dis.readUTF();
            return (Map<String, Object>) readPayload(dis, TAG_COMPOUND);
        }
    }

    private static Object readPayload(DataInputStream dis, int tagType) throws IOException {
        return switch (tagType) {
            case TAG_BYTE -> dis.readByte();
            case TAG_SHORT -> dis.readShort();
            case TAG_INT -> dis.readInt();
            case TAG_LONG -> dis.readLong();
            case TAG_FLOAT -> dis.readFloat();
            case TAG_DOUBLE -> dis.readDouble();
            case TAG_BYTE_ARRAY -> {
                int len = dis.readInt();
                byte[] arr = new byte[len];
                dis.readFully(arr);
                yield arr;
            }
            case TAG_STRING -> dis.readUTF();
            case TAG_LIST -> {
                int elemType = dis.readUnsignedByte();
                int len = dis.readInt();
                List<Object> list = new ArrayList<>(Math.max(0, Math.min(len, 4096)));
                for (int i = 0; i < len; i++) {
                    list.add(readPayload(dis, elemType));
                }
                yield list;
            }
            case TAG_COMPOUND -> {
                Map<String, Object> map = new LinkedHashMap<>();
                while (true) {
                    int t = dis.readUnsignedByte();
                    if (t == TAG_END) {
                        break;
                    }
                    String name = dis.readUTF();
                    map.put(name, readPayload(dis, t));
                }
                yield map;
            }
            case TAG_INT_ARRAY -> {
                int len = dis.readInt();
                int[] arr = new int[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = dis.readInt();
                }
                yield arr;
            }
            case TAG_LONG_ARRAY -> {
                int len = dis.readInt();
                long[] arr = new long[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = dis.readLong();
                }
                yield arr;
            }
            default -> throw new IOException("Unsupported NBT tag type: " + tagType);
        };
    }

    @SuppressWarnings("unchecked")
    public static WorldMeta extractWorldMeta(Map<String, Object> levelRoot) {
        Map<String, Object> data = asMap(levelRoot.get("Data"));
        if (data == null) {
            return new WorldMeta("Unknown", 0L, 0, false, 0L, 0L, "Unknown");
        }
        String levelName = asString(data.get("LevelName"), "Unknown");
        long lastPlayed = asLong(data.get("LastPlayed"), 0L);
        int gameType = asInt(data.get("GameType"), 0);
        boolean allowCommands = asInt(data.get("allowCommands"), 0) != 0;
        long dayTime = asLong(data.get("DayTime"), 0L);
        long time = asLong(data.get("Time"), 0L);
        Map<String, Object> verMap = asMap(data.get("Version"));
        String mcVersion = verMap != null ? asString(verMap.get("Name"), "Unknown") : "Unknown";
        return new WorldMeta(levelName, lastPlayed, gameType, allowCommands, dayTime, time, mcVersion);
    }

    @SuppressWarnings("unchecked")
    public static PlayerMeta extractPlayerMeta(Map<String, Object> playerMap, String fallbackUuid) {
        if (playerMap == null) {
            return new PlayerMeta(fallbackUuid, 0, List.of(), 0, false, 0, 20.0, 20, 0, "minecraft:overworld", List.of());
        }
        String uuid = extractUuid(playerMap, fallbackUuid);

        List<Object> invRaw = asList(playerMap.get("Inventory"));
        int invCount = invRaw != null ? invRaw.size() : 0;
        List<ItemPreviewDto> preview = new ArrayList<>();
        if (invRaw != null) {
            for (int i = 0; i < Math.min(12, invRaw.size()); i++) {
                Map<String, Object> item = asMap(invRaw.get(i));
                if (item != null) {
                    int slot = asInt(item.get("Slot"), i);
                    String id = asString(item.get("id"), "minecraft:air");
                    int count = item.containsKey("count") ? asInt(item.get("count"), 1) : asInt(item.get("Count"), 1);
                    preview.add(new ItemPreviewDto(slot, id, count));
                }
            }
        }

        List<Object> enderRaw = asList(playerMap.get("EnderItems"));
        int enderCount = enderRaw != null ? enderRaw.size() : 0;

        boolean hasCurios = false;
        Map<String, Object> neoAttach = asMap(playerMap.get("neoforge:attachments"));
        if (neoAttach != null && neoAttach.containsKey("curios:inventory")) {
            hasCurios = true;
        }
        Map<String, Object> forgeCaps = asMap(playerMap.get("ForgeCaps"));
        if (forgeCaps != null && forgeCaps.containsKey("curios:inventory")) {
            hasCurios = true;
        }
        Map<String, Object> cc = asMap(playerMap.get("cardinal_components"));
        if (cc != null && cc.containsKey("trinkets:trinkets")) {
            hasCurios = true;
        }

        int xpLevel = asInt(playerMap.get("XpLevel"), 0);
        double health = asDouble(playerMap.get("Health"), 20.0);
        int foodLevel = asInt(playerMap.get("foodLevel"), 20);
        int gameMode = asInt(playerMap.get("playerGameType"), 0);

        Object dimObj = playerMap.get("Dimension");
        String dimension;
        if (dimObj instanceof Number n) {
            dimension = switch (n.intValue()) {
                case 0 -> "minecraft:overworld";
                case -1 -> "minecraft:the_nether";
                case 1 -> "minecraft:the_end";
                default -> "dim:" + n.intValue();
            };
        } else {
            dimension = asString(dimObj, "minecraft:overworld");
        }

        List<Double> pos = new ArrayList<>();
        List<Object> posRaw = asList(playerMap.get("Pos"));
        if (posRaw != null) {
            for (int i = 0; i < Math.min(3, posRaw.size()); i++) {
                double v = asDouble(posRaw.get(i), 0.0);
                pos.add(Math.round(v * 10.0) / 10.0);
            }
        }

        return new PlayerMeta(uuid, invCount, preview, enderCount, hasCurios, xpLevel, Math.round(health * 10.0) / 10.0, foodLevel, gameMode, dimension, pos);
    }

    public static String extractUuid(Map<String, Object> playerMap, String fallbackUuid) {
        if (playerMap == null) {
            return fallbackUuid;
        }
        Object uuidObj = playerMap.get("UUID");
        if (uuidObj instanceof int[] arr && arr.length == 4) {
            ByteBuffer bb = ByteBuffer.allocate(16);
            for (int v : arr) {
                bb.putInt(v);
            }
            bb.flip();
            long hi = bb.getLong();
            long lo = bb.getLong();
            return new UUID(hi, lo).toString();
        }
        Object most = playerMap.get("UUIDMost");
        Object least = playerMap.get("UUIDLeast");
        if (most instanceof Number m && least instanceof Number l) {
            return new UUID(m.longValue(), l.longValue()).toString();
        }
        return fallbackUuid;
    }

    private static int readU16(byte[] buf, int pos) {
        return ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
    }

    private static int readInt(byte[] buf, int pos) {
        return ((buf[pos] & 0xFF) << 24)
                | ((buf[pos + 1] & 0xFF) << 16)
                | ((buf[pos + 2] & 0xFF) << 8)
                | (buf[pos + 3] & 0xFF);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object obj) {
        return obj instanceof List<?> l ? (List<Object>) l : null;
    }

    private static String asString(Object obj, String def) {
        return obj instanceof String s ? s : def;
    }

    private static int asInt(Object obj, int def) {
        return obj instanceof Number n ? n.intValue() : def;
    }

    private static long asLong(Object obj, long def) {
        return obj instanceof Number n ? n.longValue() : def;
    }

    private static double asDouble(Object obj, double def) {
        return obj instanceof Number n ? n.doubleValue() : def;
    }
}
