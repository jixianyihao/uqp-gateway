/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.auth;

import io.airlift.log.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static io.airlift.security.pem.PemReader.loadPrivateKey;
import static io.airlift.security.pem.PemReader.loadPublicKey;

/**
 * Reads RSA keys from PEM files with Airlift's PemReader: private keys in PKCS#8 or PKCS#1 form, public keys in X.509 or
 * PKCS#1 form.
 */
public final class PemKeyLoader
{
    private static final Logger log = Logger.get(PemKeyLoader.class);

    private PemKeyLoader() {}

    public static Map<String, RSAPublicKey> loadPublicKeys(String dirPath)
    {
        Map<String, RSAPublicKey> keys = new HashMap<>();
        if (dirPath == null || dirPath.isBlank()) {
            return Map.of();
        }
        Path dir = Path.of(dirPath);
        if (!Files.isDirectory(dir)) {
            return Map.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".pem"))
                    .forEach(p -> {
                        String fileName = p.getFileName().toString();
                        String kid = fileName.substring(0, fileName.length() - 4);
                        try {
                            keys.put(kid, readRsaPublicKey(p));
                        }
                        catch (Exception e) {
                            log.warn(e, "Failed loading public key %s", p);
                        }
                    });
        }
        catch (Exception e) {
            log.warn(e, "Failed listing public key dir %s", dirPath);
        }
        return Map.copyOf(keys);
    }

    public static RSAPublicKey readRsaPublicKey(Path path)
            throws IOException, GeneralSecurityException
    {
        PublicKey key = loadPublicKey(path.toFile());
        if (key instanceof RSAPublicKey rsaKey) {
            return rsaKey;
        }
        throw new KeyException("Not an RSA public key: " + key.getAlgorithm());
    }

    public static RSAPrivateKey readRsaPrivateKey(Path path)
            throws IOException, GeneralSecurityException
    {
        PrivateKey key = loadPrivateKey(path.toFile(), Optional.empty());
        if (key instanceof RSAPrivateKey rsaKey) {
            return rsaKey;
        }
        throw new KeyException("Not an RSA private key: " + key.getAlgorithm());
    }
}
