package io.uqp.workspace;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Builds {@link HttpClient} trusting both the JVM default trust store and the platform CA certificate PEM file.
 */
public final class TlsHttpClients
{
    private TlsHttpClients() {}

    public static HttpClient withPlatformCa(Path caCertFile, Duration connectTimeout)
    {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER);
        if (caCertFile != null && Files.isRegularFile(caCertFile)) {
            builder.sslContext(buildSslContext(caCertFile));
        }
        return builder.build();
    }

    public static SSLContext buildSslContext(Path caCertFile)
    {
        try {
            X509TrustManager combined = combinedTrustManager(caCertFile);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[] {combined}, null);
            return ctx;
        }
        catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to initialize TLS context with CA " + caCertFile, e);
        }
    }

    public static X509TrustManager combinedTrustManager(Path caCertFile)
    {
        try {
            TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            defaultTmf.init((KeyStore) null);
            X509TrustManager jvmTm = findX509(defaultTmf.getTrustManagers());

            KeyStore customStore = KeyStore.getInstance(KeyStore.getDefaultType());
            customStore.load(null, null);
            try (InputStream in = Files.newInputStream(caCertFile)) {
                int idx = 0;
                for (Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                    customStore.setCertificateEntry("uqp-ca-" + idx++, cert);
                }
            }
            TrustManagerFactory customTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            customTmf.init(customStore);
            X509TrustManager customTm = findX509(customTmf.getTrustManagers());

            return new X509TrustManager()
            {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException
                {
                    try {
                        customTm.checkClientTrusted(chain, authType);
                    }
                    catch (CertificateException e) {
                        try {
                            jvmTm.checkClientTrusted(chain, authType);
                        }
                        catch (CertificateException jvmEx) {
                            jvmEx.addSuppressed(e);
                            throw jvmEx;
                        }
                    }
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType)
                        throws CertificateException
                {
                    try {
                        customTm.checkServerTrusted(chain, authType);
                    }
                    catch (CertificateException e) {
                        try {
                            jvmTm.checkServerTrusted(chain, authType);
                        }
                        catch (CertificateException jvmEx) {
                            jvmEx.addSuppressed(e);
                            throw jvmEx;
                        }
                    }
                }

                @Override
                public X509Certificate[] getAcceptedIssuers()
                {
                    List<X509Certificate> all = new ArrayList<>();
                    all.addAll(Arrays.asList(customTm.getAcceptedIssuers()));
                    all.addAll(Arrays.asList(jvmTm.getAcceptedIssuers()));
                    return all.toArray(X509Certificate[]::new);
                }
            };
        }
        catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Failed to initialize trust manager with CA " + caCertFile, e);
        }
    }

    private static X509TrustManager findX509(TrustManager[] managers)
    {
        for (TrustManager tm : managers) {
            if (tm instanceof X509TrustManager x) {
                return x;
            }
        }
        throw new IllegalStateException("No X509TrustManager found");
    }
}
