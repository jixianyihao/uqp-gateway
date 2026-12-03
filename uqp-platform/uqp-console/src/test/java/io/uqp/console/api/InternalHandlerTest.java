package io.uqp.console.api;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R28 remainder: the connection endpoint answers with an ETag that changes whenever the stored credential changes,
 * so an adapter polling with If-None-Match gets 304 (and no decryption) while nothing changed.
 */
class InternalHandlerTest
{
    private static final byte[] CT = "ciphertext-1".getBytes(StandardCharsets.UTF_8);

    @Test
    void connectionEtagFollowsEveryChangeOfTheStoredCredential()
    {
        String etag = InternalHandler.connectionEtag("MYSQL", 1, 3, CT);
        assertTrue(etag.matches("\"[0-9a-f]{24}\""), etag);
        assertEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 3, CT.clone()), "stable for the same row");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 4, CT), "new secret version");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 2, 3, CT), "re-encrypted under another master key");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 3, "ciphertext-2".getBytes(StandardCharsets.UTF_8)), "new ciphertext");
        assertNotEquals(etag, InternalHandler.connectionEtag("DORIS", 1, 3, CT), "another engine");
    }

    @Test
    void ifNoneMatchAcceptsListsWeakTagsAndStar()
    {
        String etag = "\"abc\"";
        assertTrue(InternalHandler.notModified("\"abc\"", etag));
        assertTrue(InternalHandler.notModified("W/\"abc\"", etag));
        assertTrue(InternalHandler.notModified("\"x\", \"abc\"", etag));
        assertTrue(InternalHandler.notModified("*", etag));
        assertFalse(InternalHandler.notModified("\"abd\"", etag));
        assertFalse(InternalHandler.notModified("abc", etag), "an unquoted value is not the same tag");
        assertFalse(InternalHandler.notModified("", etag));
        assertFalse(InternalHandler.notModified(null, etag));
    }
}
