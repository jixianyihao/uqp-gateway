package io.trino.cli.bd;

import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.TrustManagerFactorySpi;
import javax.net.ssl.X509ExtendedTrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.Provider;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Trust for the gateway's HTTPS without --truststore-path: the CA built into the jar (resource uqp-ca.crt),
 * every certificate of the CA bundle in $BD_CLI_CA_FILE (or /etc/uqp/ca/ca.crt when present), and the JVM's
 * default trust store. trino-client leaves TLS to OkHttp's platform default when no trust store is set, so
 * this registers the merged trust as the JVM's default TrustManagerFactory algorithm. An explicit
 * --truststore-path or --use-system-truststore still gets exactly that store (upstream behaviour).
 */
public final class BdTlsSupport
{
    static final String BUNDLED_CA_RESOURCE = "/uqp-ca.crt";
    static final Path DEFAULT_CA_FILE = Path.of("/etc/uqp/ca/ca.crt");
    static final String ALGORITHM = "BdCliMergedPKIX";
    private static final String DEFAULT_ALGORITHM_PROPERTY = "ssl.TrustManagerFactory.algorithm";

    private static X509ExtendedTrustManager jvmDefault;

    private BdTlsSupport() {}

    /** Makes the merged trust the default; idempotent. Fails early if $BD_CLI_CA_FILE names a missing file. */
    public static synchronized void install()
    {
        caFile();
        if (Security.getProvider(TrustProvider.NAME) == null) {
            Security.addProvider(new TrustProvider());
        }
        Security.setProperty(DEFAULT_ALGORITHM_PROPERTY, ALGORITHM);
    }

    /** The extra CA bundle: $BD_CLI_CA_FILE (must exist) or the default mount path when present. */
    static Optional<Path> caFile()
    {
        Optional<String> configured = BdEnv.get(BdEnv.CA_FILE);
        if (configured.isPresent()) {
            Path file = Path.of(configured.get());
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("找不到 CA 证书文件：" + configured.get() + "（环境变量 " + BdEnv.CA_FILE + "）");
            }
            return Optional.of(file);
        }
        return Files.isRegularFile(DEFAULT_CA_FILE) ? Optional.of(DEFAULT_CA_FILE) : Optional.empty();
    }

    /** Certificates of the built-in CA and of the CA bundle file, in that order. */
    static List<X509Certificate> platformAuthorities()
            throws IOException, GeneralSecurityException
    {
        List<X509Certificate> authorities = new ArrayList<>();
        try (InputStream bundled = BdTlsSupport.class.getResourceAsStream(BUNDLED_CA_RESOURCE)) {
            if (bundled != null) {
                authorities.addAll(readCertificates(bundled));
            }
        }
        Optional<Path> file = caFile();
        if (file.isPresent()) {
            try (InputStream in = Files.newInputStream(file.get())) {
                authorities.addAll(readCertificates(in));
            }
        }
        return authorities;
    }

    /** Every certificate in a PEM or DER stream; a bundle with an old and a new root yields both. */
    static List<X509Certificate> readCertificates(InputStream in)
            throws CertificateException
    {
        List<X509Certificate> certificates = new ArrayList<>();
        for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
            certificates.add((X509Certificate) certificate);
        }
        return certificates;
    }

    /** Trusts a chain if any platform CA root or the JVM default trust store does. */
    static X509ExtendedTrustManager mergedTrustManager(List<X509Certificate> authorities)
            throws GeneralSecurityException, IOException
    {
        if (authorities.isEmpty()) {
            return jvmDefaultTrustManager();
        }
        List<X509ExtendedTrustManager> delegates = new ArrayList<>(authorities.size() + 1);
        for (int i = 0; i < authorities.size(); i++) {
            // Isolate each CA root in its own PKIX trust manager so two rotation roots sharing a subject
            // never collide or suffer HashSet anchor ordering ambiguity inside PKIX path building.
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("uqp-ca-" + i, authorities.get(i));
            delegates.add(pkix(store));
        }
        delegates.add(jvmDefaultTrustManager());
        return new AnyOfTrustManager(delegates);
    }

    private static synchronized X509ExtendedTrustManager jvmDefaultTrustManager()
            throws GeneralSecurityException
    {
        if (jvmDefault == null) {
            jvmDefault = pkix(null);
        }
        return jvmDefault;
    }

    private static X509ExtendedTrustManager pkix(KeyStore store)
            throws GeneralSecurityException
    {
        TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
        factory.init(store);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509ExtendedTrustManager) {
                return (X509ExtendedTrustManager) manager;
            }
        }
        throw new KeyStoreException("No X509 trust manager available");
    }

    private static final class TrustProvider
            extends Provider
    {
        static final String NAME = "BdCliTrust";

        TrustProvider()
        {
            super(NAME, "1.0", "bd-cli: platform CA plus the JVM trust store");
            putService(new Service(this, "TrustManagerFactory", ALGORITHM, MergedTrustManagerFactory.class.getName(), null, null)
            {
                @Override
                public Object newInstance(Object constructorParameter)
                {
                    return new MergedTrustManagerFactory();
                }
            });
        }
    }

    /** init(null) is the default trust (OkHttp's platform trust manager); a given key store is used as is. */
    public static final class MergedTrustManagerFactory
            extends TrustManagerFactorySpi
    {
        private TrustManager[] managers;

        @Override
        protected void engineInit(KeyStore keyStore)
                throws KeyStoreException
        {
            try {
                X509ExtendedTrustManager manager = keyStore == null ? mergedTrustManager(platformAuthorities()) : pkix(keyStore);
                managers = new TrustManager[] {manager};
            }
            catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
                throw new KeyStoreException("无法加载内部 CA 证书：" + e.getMessage(), e);
            }
        }

        @Override
        protected void engineInit(ManagerFactoryParameters parameters)
                throws InvalidAlgorithmParameterException
        {
            try {
                TrustManagerFactory factory = TrustManagerFactory.getInstance("PKIX");
                factory.init(parameters);
                managers = factory.getTrustManagers();
            }
            catch (GeneralSecurityException e) {
                throw new InvalidAlgorithmParameterException(e);
            }
        }

        @Override
        protected TrustManager[] engineGetTrustManagers()
        {
            return managers.clone();
        }
    }

    private static final class AnyOfTrustManager
            extends X509ExtendedTrustManager
    {
        private final List<X509ExtendedTrustManager> delegates;

        AnyOfTrustManager(List<X509ExtendedTrustManager> delegates)
        {
            this.delegates = List.copyOf(delegates);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException
        {
            check(manager -> manager.checkClientTrusted(chain, authType));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException
        {
            check(manager -> manager.checkServerTrusted(chain, authType));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException
        {
            check(manager -> manager.checkClientTrusted(chain, authType, socket));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException
        {
            check(manager -> manager.checkServerTrusted(chain, authType, socket));
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException
        {
            check(manager -> manager.checkClientTrusted(chain, authType, engine));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException
        {
            check(manager -> manager.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public X509Certificate[] getAcceptedIssuers()
        {
            return delegates.stream()
                    .flatMap(manager -> Arrays.stream(manager.getAcceptedIssuers()))
                    .toArray(X509Certificate[]::new);
        }

        private void check(TrustCheck check)
                throws CertificateException
        {
            CertificateException primary = null;
            for (X509ExtendedTrustManager manager : delegates) {
                try {
                    check.run(manager);
                    return;
                }
                catch (CertificateException e) {
                    if (primary == null) {
                        primary = e;
                    }
                    else {
                        primary.addSuppressed(e);
                    }
                }
            }
            throw primary;
        }
    }

    @FunctionalInterface
    private interface TrustCheck
    {
        void run(X509ExtendedTrustManager manager)
                throws CertificateException;
    }

    /** Tests only: true once install() made the merged trust the JVM default. */
    static boolean installed()
    {
        return ALGORITHM.equals(TrustManagerFactory.getDefaultAlgorithm());
    }
}
