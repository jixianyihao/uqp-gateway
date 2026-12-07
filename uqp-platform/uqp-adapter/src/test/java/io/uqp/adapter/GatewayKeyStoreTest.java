package io.uqp.adapter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class GatewayKeyStoreTest
{
    @TempDir
    Path dir;

    @Test
    void acceptsOnlyGatewayForwardTokens()
            throws Exception
    {
        TestKeys keys = new TestKeys("k1");
        keys.writePublicKey(dir);
        GatewayKeyStore store = new GatewayKeyStore(dir);
        assertEquals(1, store.reload());

        assertEquals("alice", store.verify(keys.sign("alice")).getSubject());
        assertNull(store.verify(null));
        assertNull(store.verify("not-a-jwt"));
        assertNull(store.verify(keys.sign("alice", b -> b.withIssuer("someone-else"))));
        assertNull(store.verify(keys.sign("alice", b -> b.withAudience("other-backend"))));
        assertNull(store.verify(keys.sign("alice", b -> b.withKeyId(null))));
        assertNull(store.verify(keys.sign("alice", b -> b.withExpiresAt(new Date(System.currentTimeMillis() - 120_000)))));
        assertNull(store.verify(keys.signWithoutExpiry("alice")));
    }

    @Test
    void keyRemovedFromTheDirectoryIsNoLongerTrusted()
            throws Exception
    {
        // LLD §8.4 retires the old key after the rotation
        TestKeys old = new TestKeys("k1");
        TestKeys current = new TestKeys("k2");
        old.writePublicKey(dir);
        current.writePublicKey(dir);
        GatewayKeyStore store = new GatewayKeyStore(dir);
        assertEquals(2, store.reload());
        String oldToken = old.sign("alice");
        assertNotNull(store.verify(oldToken));
        // Repeated verification hits the verified-token cache
        assertEquals("alice", store.verify(oldToken).getSubject());

        Files.delete(dir.resolve("k1.pem"));
        assertEquals(1, store.reload());
        // Cache is invalidated when keys reload so retired keys are rejected immediately
        assertNull(store.verify(oldToken));
        assertNotNull(store.verify(current.sign("alice")));
    }

    @Test
    void newKeyIsPickedUpOnFirstUse()
            throws Exception
    {
        GatewayKeyStore store = new GatewayKeyStore(dir);
        assertEquals(0, store.reload());
        TestKeys added = new TestKeys("k3");
        added.writePublicKey(dir);
        assertNotNull(store.verify(added.sign("alice")));
    }

    @Test
    void pkcs1PublicKeyIsReadToo()
            throws Exception
    {
        // openssl's RSA PUBLIC KEY form needs no conversion
        TestKeys keys = new TestKeys("k1");
        keys.writePkcs1PublicKey(dir);
        GatewayKeyStore store = new GatewayKeyStore(dir);
        assertEquals(1, store.reload());
        assertEquals("alice", store.verify(keys.sign("alice")).getSubject());
    }

    @Test
    void onlyRsaPublicKeysAreTrusted()
            throws Exception
    {
        TestKeys k1 = new TestKeys("k1");
        k1.writePublicKey(dir);
        Path k1File = dir.resolve("k1.pem");
        Files.writeString(k1File, "Forward-JWT key of the gateway\n" + Files.readString(k1File));
        TestKeys k2 = new TestKeys("k2");
        Files.writeString(dir.resolve("k2.pem"), k2.pkcs1PrivateKeyPem());
        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(256);
        Files.writeString(dir.resolve("k3.pem"), TestKeys.pem("PUBLIC KEY", ec.generateKeyPair().getPublic().getEncoded()));
        Files.writeString(dir.resolve("k4.pem"), "not a key");

        GatewayKeyStore store = new GatewayKeyStore(dir);
        assertEquals(1, store.reload(), "text around a key is ignored; a private key, an EC key and junk are skipped");
        assertNotNull(store.verify(k1.sign("alice")));
        assertNull(store.verify(k2.sign("alice")));
    }
}
