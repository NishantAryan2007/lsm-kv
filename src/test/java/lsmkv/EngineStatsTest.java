package lsmkv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EngineStatsTest {
    @TempDir
    Path dir;

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void countsUserBytesAndLogBytesExactly() throws IOException {
        try (LsmEngine db = LsmEngine.open(dir, LsmOptions.defaults())) {
            db.put(b("ab"), b("cde"));
            db.delete(b("ab"));
            EngineStats s = db.stats();
            assertEquals(2 + 3 + 2, s.userBytes());
            assertEquals((25 + 2 + 3) + (25 + 2), s.walBytes());   // 8 header + 17 fixed + key + value
            assertEquals(0, s.tableBytes());
            assertEquals(0, s.flushes());
            assertEquals(0.0, LsmEngine.open(dir.resolve("empty"), LsmOptions.defaults()).stats().writeAmplification());
        }
    }

    @Test
    void writeAmplificationIsMeasuredAcrossFlushesAndCompactions() throws IOException {
        LsmOptions o = LsmOptions.defaults().withMemtableBytes(2048).withCompactionTrigger(3);
        try (LsmEngine db = LsmEngine.open(dir, o)) {
            for (int i = 0; i < 5_000; i++) {
                db.put(b("key-" + i), b("value-" + i));
            }
            EngineStats s = db.stats();
            assertTrue(s.flushes() > 0 && s.compactions() > 0, "expected flushes and compactions");
            assertTrue(s.tableBytes() > 0);
            assertTrue(s.stallNanos() > 0);
            assertTrue(s.writeAmplification() > 2.0, "write amplification was " + s.writeAmplification());
        }
    }

    @Test
    void bloomFilterCanBeSwitchedOff() throws IOException {
        long withFilter = tableBytesWrittenWith(dir.resolve("on"), 10);
        long withoutFilter = tableBytesWrittenWith(dir.resolve("off"), 0);
        assertTrue(withoutFilter < withFilter, "tables without filters should be smaller");
    }

    private long tableBytesWrittenWith(Path d, int bitsPerKey) throws IOException {
        LsmOptions o = LsmOptions.defaults()
                .withMemtableBytes(4096)
                .withCompactionTrigger(Integer.MAX_VALUE)
                .withBloomBitsPerKey(bitsPerKey);
        try (LsmEngine db = LsmEngine.open(d, o)) {
            for (int i = 0; i < 2_000; i++) {
                db.put(b("key-" + i), b("value-" + i));
            }
            for (int i = 0; i < 2_000; i++) {
                assertTrue(db.get(b("key-" + i)).isPresent(), "key-" + i + " missing with bits=" + bitsPerKey);
            }
            assertFalse(db.get(b("no-such-key")).isPresent());
            return db.stats().tableBytes();
        }
    }

    @Test
    void optionsRejectNonsense() {
        assertThrows(IllegalArgumentException.class, () -> LsmOptions.defaults().withCompactionTrigger(1));
        assertThrows(IllegalArgumentException.class, () -> LsmOptions.defaults().withMemtableBytes(0));
        assertThrows(IllegalArgumentException.class, () -> LsmOptions.defaults().withBloomBitsPerKey(-1));
    }
}