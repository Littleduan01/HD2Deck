package com.myhd2.hd2deck;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.zip.InflaterInputStream;

/** Runs without a server on the same files used by the deployed plugin. */
public final class DeckContractTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws IOException {
        check(HD2Deck.VOID.contains("\"minecraft:air\"") && !HD2Deck.VOID.contains("bedrock"),
                "Deck void generator must use air layer, not bedrock: " + HD2Deck.VOID);
        checkLift();
        double previousX = Cryo.CELL_X;
        for (int t = 0; t <= Cryo.END; t++) {
            double x = Cryo.playerX(t), door = Cryo.doorOffset(t);
            check(x <= previousX && previousX - x < .19, "Exit path at tick " + t);
            check(door >= 0 && door <= .7, "Door range");
            if (t >= Cryo.WALK && t <= Cryo.RELEASE) check(door == .7, "Door clearance");
            if (t <= Cryo.WALK) check(x == Cryo.CELL_X, "Left the cell early");
            if (t >= Cryo.RELEASE) check(x == Cryo.EXIT_X, "Did not reach the exit");
            previousX = x;
        }
        check(Cryo.doorOffset(Cryo.END) == 0, "Door did not close");
        Path tmp = Files.createTempDirectory("hd2deck-contract");
        try {
            DeckTemplate source = new DeckTemplate();
            String one = "hd2deck_r31_1", two = "hd2deck_r31_2";
            Path original = tmp.resolve(one).resolve("region/r.0.0.mca");
            source.prepare(tmp, one);
            source.prepare(tmp, two);
            Set<UUID> a = ids(tmp.resolve(one)), b = ids(tmp.resolve(two));
            check(Collections.disjoint(a, b), "Cross-world UUID reuse");
            check(Files.mismatch(original, tmp.resolve(two).resolve("region/r.0.0.mca")) == -1, "Deck mismatch");
            Files.writeString(original, "modified");
            source.prepare(tmp, one);
            check(Files.mismatch(original, tmp.resolve(two).resolve("region/r.0.0.mca")) == -1, "Slot not restored");
            check(Collections.disjoint(a, ids(tmp.resolve(one))), "Old display identities survived reuse");
            Files.createDirectory(tmp.resolve("hd2deck_r31_3"));
            for (String name : new String[]{"hd2deck_r31_3", "../hd2deck_r31_3", "world", "mission_01234567"}) {
                try {
                    source.prepare(tmp, name);
                    throw new AssertionError("Accepted foreign world " + name);
                } catch (IOException expected) {
                    check(!Files.exists(tmp.resolve("hd2deck_r31_3/region")), "Foreign slot modified");
                }
            }
        } finally {
            try (var paths = Files.walk(tmp)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
        System.out.println("R3.1 PASS: 108 cryo ticks, 96 lift ticks, independent 558-display worlds, reset, path guards");
    }

    private static void checkLift() {
        UUID mission = UUID.randomUUID(), owner = UUID.randomUUID();
        String claim = mission + "|" + owner + "|";
        check(ReturnLift.Route.accepts(claim, owner), "Empty optional card data");
        check(ReturnLift.Route.accepts(claim + "abZ0_-", owner), "URL-safe cards");
        check(ReturnLift.Route.accepts(claim + "a".repeat(2048), owner), "Maximum card data");
        check(!ReturnLift.Route.accepts(claim, UUID.randomUUID()), "Foreign deck owner");
        check(!ReturnLift.Route.accepts(null, owner), "Normal visit");
        for (String bad : new String[]{"", claim + "!", claim + "|123", claim + "a".repeat(2049),
                "x" + claim.substring(1), claim.replace('|', ' '), claim.substring(0, 73)}) {
            check(!ReturnLift.Route.accepts(bad, owner), "Malformed lift claim");
        }
        int floor = 0, guard = 0;
        for (int x = 36; x <= 48; x++) for (int z = 85; z <= 108; z++) for (int y = 64; y <= 76; y++) {
            if (!ReturnLift.Route.barrier(x, y, z)) continue;
            if (y == 72) floor++;
            else if (y == 73) guard++;
            else throw new AssertionError("Unexpected barrier");
        }
        check(floor == 63 && guard == 15 && !ReturnLift.Route.barrier(42, 73, 91),
                "Pinned R3.1 lift barriers");
        check(ReturnLift.Route.DURATION == 96, "Client timing");
        check(ReturnLift.Route.barrier(42, (int)ReturnLift.Route.STAND_Y-1, (int)ReturnLift.Route.STAND_Z)
                && ReturnLift.Route.STAND_Y == ReturnLift.Route.y(96)
                && ReturnLift.Route.STAND_Z == ReturnLift.Route.z(96) + .9, "Fixed supported return position");
        check(ReturnLift.Route.y(-1) == 66 && ReturnLift.Route.z(-1) == 102.5, "Below deck");
        check(ReturnLift.Route.y(48) == 69.5 && ReturnLift.Route.z(48) == 96.5, "Lift midpoint");
        check(ReturnLift.Route.y(97) == 73 && ReturnLift.Route.z(97) == 90.5, "Flush with deck");
        for (int t = 1; t <= 96; t++) {
            double dy = ReturnLift.Route.y(t) - ReturnLift.Route.y(t - 1);
            double dz = ReturnLift.Route.z(t - 1) - ReturnLift.Route.z(t);
            check(dy > 0 && dy < .11 && dz > 0 && dz < .19, "Lift step at " + t);
            int step = ReturnLift.Route.STRIDE;
            int left = t - t % step;
            double alpha = (t % step) / (double) step;
            double display = ReturnLift.Route.ease(left) * (1 - alpha) + ReturnLift.Route.ease(left + step) * alpha;
            check(Math.abs(display - ReturnLift.Route.ease(t)) * 12 < .01, "Rider alignment at " + t);
        }
    }

    private static Set<UUID> ids(Path dir) throws IOException {
        byte[] region = Files.readAllBytes(dir.resolve("entities/r.0.0.mca"));
        ByteBuffer header = ByteBuffer.wrap(region);
        Set<UUID> ids = new HashSet<>();
        int left = 0, right = 0, terminals = 0, panels = 0;
        for (int i = 0; i < 4096; i += 4) {
            int offset = (header.getInt(i) >>> 8) * 4096;
            if (offset == 0) continue;
            byte[] bytes;
            try (var in = new InflaterInputStream(new ByteArrayInputStream(
                    region, offset + 5, header.getInt(offset) - 1))) {
                bytes = in.readAllBytes();
            }
            String text = new String(bytes, StandardCharsets.ISO_8859_1);
            left += text.split("cryo3_leaf_l", -1).length - 1;
            right += text.split("cryo3_leaf_r", -1).length - 1;
            terminals += text.split("eclipse_terminal", -1).length - 1;
            panels += text.split("return_lift\\b", -1).length - 1;
            for (int at = text.indexOf("UUID"); at >= 0; at = text.indexOf("UUID", at + 4)) {
                if (!Arrays.equals(bytes, at + 4, at + 8, new byte[]{0,0,0,4}, 0, 4)) continue;
                ByteBuffer id = ByteBuffer.wrap(bytes, at + 8, 16);
                check(ids.add(new UUID(id.getLong(), id.getLong())), "Duplicate display UUID");
            }
        }
        check(ids.size() == 558 && left == 1 && right == 1 && terminals == 53 && panels == 6, "Incomplete scene");
        return ids;
    }
}
