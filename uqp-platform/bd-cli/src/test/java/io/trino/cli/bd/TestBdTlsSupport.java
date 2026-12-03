package io.trino.cli.bd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBdTlsSupport
{
    @AfterEach
    void restoreEnvironment()
    {
        BdEnv.override(null);
    }

    private static List<X509Certificate> bundle()
            throws Exception
    {
        try (InputStream in = Files.newInputStream(TestCerts.rotationBundle())) {
            return BdTlsSupport.readCertificates(in);
        }
    }

    @Test
    void everyCertificateOfARotationBundleIsTrustedNextToTheJvmDefaults()
            throws Exception
    {
        List<X509Certificate> roots = bundle();
        assertThat(roots).hasSize(2);
        // both roots carry the same subject; a store keyed by subject would keep only one of them
        assertThat(roots.get(0).getSubjectX500Principal()).isEqualTo(roots.get(1).getSubjectX500Principal());
        X509ExtendedTrustManager merged = BdTlsSupport.mergedTrustManager(roots);
        List<X509Certificate> issuers = Arrays.asList(merged.getAcceptedIssuers());
        assertThat(issuers).containsAll(roots);
        assertThat(issuers.size()).as("JVM default CAs stay trusted").isGreaterThan(roots.size());
    }

    @Test
    void installMakesTheMergedTrustTheDefaultAndKeepsExplicitStores()
            throws Exception
    {
        BdEnv.override(Map.of(BdEnv.CA_FILE, TestCerts.rotationBundle().toString()));
        BdTlsSupport.install();
        assertThat(BdTlsSupport.installed()).isTrue();
        TrustManagerFactory defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        defaults.init((KeyStore) null);
        X509ExtendedTrustManager merged = (X509ExtendedTrustManager) defaults.getTrustManagers()[0];
        assertThat(Arrays.asList(merged.getAcceptedIssuers())).containsAll(bundle());

        // an explicit trust store (--truststore-path) is used as is, as upstream does
        KeyStore explicit = KeyStore.getInstance(KeyStore.getDefaultType());
        explicit.load(null, null);
        explicit.setCertificateEntry("only", bundle().get(0));
        TrustManagerFactory exact = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        exact.init(explicit);
        assertThat(((X509ExtendedTrustManager) exact.getTrustManagers()[0]).getAcceptedIssuers()).containsExactly(bundle().get(0));
    }

    @Test
    void configuredCaFileMustExist()
    {
        BdEnv.override(Map.of(BdEnv.CA_FILE, "/no/such/ca.crt"));
        assertThatThrownBy(BdTlsSupport::install).hasMessageContaining("找不到 CA 证书文件：/no/such/ca.crt");
    }

    @Test
    void caBuiltIntoTheJarIsTrusted(@TempDir Path temp)
            throws Exception
    {
        // the jar as the embed-ca profile builds it: uqp-ca.crt at the root, next to the bd-cli classes
        Path resources = Files.createDirectories(temp.resolve("jar-root"));
        Files.copy(TestCerts.directory().resolve("ca2.pem"), resources.resolve("uqp-ca.crt"));
        URL classes = BdTlsSupport.class.getProtectionDomain().getCodeSource().getLocation();
        X509Certificate builtIn;
        try (InputStream in = Files.newInputStream(resources.resolve("uqp-ca.crt"))) {
            builtIn = BdTlsSupport.readCertificates(in).get(0);
        }
        try (URLClassLoader jar = new URLClassLoader(new URL[] {resources.toUri().toURL(), classes}, ClassLoader.getPlatformClassLoader())) {
            Method authorities = Class.forName(BdTlsSupport.class.getName(), true, jar).getDeclaredMethod("platformAuthorities");
            authorities.setAccessible(true);
            assertThat((List<?>) authorities.invoke(null)).first().isEqualTo(builtIn);
        }
    }
}
