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
package io.trino.gateway.uqp.config;

import io.airlift.log.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

public final class PemTrust
{
    private static final Logger log = Logger.get(PemTrust.class);

    /** The platform CA bundle ({@code uqp-ca-bundle}); it may hold two roots while the CA rotates. */
    public static final Path DEFAULT_CA_BUNDLE = Path.of("/etc/uqp/ca/ca.crt");

    private PemTrust() {}

    /**
     * Trusts every certificate in the bundle, so both roots work while the platform CA rotates (LLD 8.4).
     */
    public static SSLContext from(Path caBundle)
            throws IOException, GeneralSecurityException
    {
        Collection<? extends Certificate> certificates;
        try (InputStream in = Files.newInputStream(caBundle)) {
            certificates = CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
        if (certificates.isEmpty()) {
            throw new IOException("no certificate in " + caBundle);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        int i = 0;
        Set<Certificate> seen = new HashSet<>();
        for (Certificate certificate : certificates) {
            if (seen.add(certificate)) {
                trustStore.setCertificateEntry("uqp-ca-" + i++, certificate);
            }
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }

    /**
     * Configures {@code builder} to trust {@code caBundle} when the file exists on disk.
     */
    public static HttpClient.Builder configureTls(HttpClient.Builder builder, Path caBundle)
    {
        if (caBundle != null && Files.isRegularFile(caBundle)) {
            try {
                builder.sslContext(from(caBundle));
            }
            catch (Exception e) {
                log.warn(e, "Cannot read the CA bundle %s; internal TLS certificates may not be trusted", caBundle);
            }
        }
        return builder;
    }
}
