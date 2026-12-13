package io.uqp.console.auth;

import io.uqp.console.auth.InternalTokens.Caller;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalTokensTest
{
    private static final Instant T0 = Instant.parse("2026-12-01T08:00:00Z");

    /** A clock the test moves by hand. */
    private static final class MovingClock
            extends Clock
    {
        private Instant now = T0;

        @Override
        public ZoneId getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone)
        {
            return this;
        }

        @Override
        public Instant instant()
        {
            return now;
        }
    }

    @Test
    void eachTokenNamesItsOwnCaller(@TempDir Path dir)
            throws Exception
    {
        Files.writeString(dir.resolve("serving"), "s-token\n");
        Files.writeString(dir.resolve("adapter"), "  a-token ");
        Files.writeString(dir.resolve("workspace"), "w-token\n");
        InternalTokens tokens = new InternalTokens(dir, Clock.fixed(T0, ZoneOffset.UTC));
        assertEquals(Set.of(Caller.SERVING), tokens.callersOf("Bearer s-token"));
        assertEquals(Set.of(Caller.ADAPTER), tokens.callersOf(" Bearer a-token "));
        assertEquals(Set.of(Caller.WORKSPACE), tokens.callersOf("Bearer w-token"));
        assertEquals(Set.of(), tokens.callersOf("Bearer s-token2"));
        assertEquals(Set.of(), tokens.callersOf("s-token"));
        assertEquals(Set.of(), tokens.callersOf("Basic s-token"));
        assertEquals(Set.of(), tokens.callersOf(null));
        assertTrue(tokens.present(Caller.SERVING) && tokens.present(Caller.ADAPTER) && tokens.present(Caller.WORKSPACE));
    }

    @Test
    void aMissingOrEmptyFileAdmitsNobody(@TempDir Path dir)
            throws Exception
    {
        Files.writeString(dir.resolve("adapter"), "   \n");
        InternalTokens tokens = new InternalTokens(dir, Clock.fixed(T0, ZoneOffset.UTC));
        assertFalse(tokens.present(Caller.SERVING));
        assertFalse(tokens.present(Caller.ADAPTER));
        assertEquals(Set.of(), tokens.callersOf("Bearer "));
        assertEquals(Set.of(), tokens.callersOf("Bearer"));
        assertEquals(Set.of(), tokens.callersOf(""));
    }

    @Test
    void aRotatedSecretIsPickedUpWithoutARestart(@TempDir Path dir)
            throws Exception
    {
        Path file = dir.resolve("serving");
        Files.writeString(file, "old");
        MovingClock clock = new MovingClock();
        InternalTokens tokens = new InternalTokens(dir, clock);
        assertEquals(Set.of(Caller.SERVING), tokens.callersOf("Bearer old"));

        Files.writeString(file, "new");
        clock.now = T0.plusSeconds(5);
        assertEquals(Set.of(Caller.SERVING), tokens.callersOf("Bearer old"), "read again at most every 10 seconds");
        clock.now = T0.plusSeconds(11);
        assertEquals(Set.of(), tokens.callersOf("Bearer old"));
        assertEquals(Set.of(Caller.SERVING), tokens.callersOf("Bearer new"));
    }

    @Test
    void poolScopedAdapterTokensIdentifyTheirDedicatedPool(@TempDir Path dir)
            throws Exception
    {
        Files.writeString(dir.resolve("adapter"), "shared-token\n");
        Files.writeString(dir.resolve("adapter-db-flagship-1"), "flagship-pool-token\n");
        InternalTokens tokens = new InternalTokens(dir, Clock.fixed(T0, ZoneOffset.UTC));
        assertEquals(Set.of(Caller.ADAPTER), tokens.callersOf("Bearer shared-token"));
        assertTrue(tokens.adapterPoolOf("Bearer shared-token").isEmpty());
        assertEquals(Set.of(Caller.ADAPTER), tokens.callersOf("Bearer flagship-pool-token"));
        assertEquals("db-flagship-1", tokens.adapterPoolOf("Bearer flagship-pool-token").orElseThrow());
        assertTrue(tokens.adapterPoolOf("Bearer wrong").isEmpty());
    }
}
