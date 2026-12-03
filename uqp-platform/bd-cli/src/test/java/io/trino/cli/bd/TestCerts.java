package io.trino.cli.bd;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Test PKI, made once per JVM with the JDK's keytool: two CA roots with the same subject (a CA rotation),
 * and a server certificate for 127.0.0.1 / localhost signed by the second root.
 */
final class TestCerts
{
    private static final String PASSWORD = "changeit";
    private static Path directory;

    private TestCerts() {}

    static synchronized Path directory()
            throws Exception
    {
        if (directory == null) {
            Path dir = Files.createTempDirectory("bd-cli-test-pki");
            for (String ca : List.of("ca1", "ca2")) {
                keytool(dir, "-genkeypair", "-alias", ca, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=uqp-test-root",
                        "-ext", "bc:c", "-validity", "2", "-keystore", ca + ".p12", "-storetype", "PKCS12", "-storepass", PASSWORD);
                keytool(dir, "-exportcert", "-rfc", "-alias", ca, "-keystore", ca + ".p12", "-storepass", PASSWORD, "-file", ca + ".pem");
            }
            keytool(dir, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost",
                    "-validity", "2", "-keystore", "server.p12", "-storetype", "PKCS12", "-storepass", PASSWORD);
            keytool(dir, "-certreq", "-alias", "server", "-keystore", "server.p12", "-storepass", PASSWORD, "-file", "server.csr");
            keytool(dir, "-gencert", "-alias", "ca2", "-keystore", "ca2.p12", "-storepass", PASSWORD, "-infile", "server.csr",
                    "-outfile", "server.pem", "-rfc", "-validity", "2", "-ext", "san=ip:127.0.0.1,dns:localhost");
            keytool(dir, "-importcert", "-alias", "ca2", "-file", "ca2.pem", "-keystore", "server.p12", "-storepass", PASSWORD, "-noprompt");
            keytool(dir, "-importcert", "-alias", "server", "-file", "server.pem", "-keystore", "server.p12", "-storepass", PASSWORD, "-noprompt");
            Files.writeString(dir.resolve("bundle.pem"), Files.readString(dir.resolve("ca1.pem")) + Files.readString(dir.resolve("ca2.pem")));
            directory = dir;
        }
        return directory;
    }

    /** The old root only: the server is not trusted with it. */
    static Path oldRoot()
            throws Exception
    {
        return directory().resolve("ca1.pem");
    }

    /** Old and new root with the same subject, as during a CA rotation. */
    static Path rotationBundle()
            throws Exception
    {
        return directory().resolve("bundle.pem");
    }

    static SSLContext serverContext()
            throws Exception
    {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(directory().resolve("server.p12"))) {
            keys.load(in, PASSWORD.toCharArray());
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }

    private static void keytool(Path dir, String... args)
            throws Exception
    {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(Arrays.asList(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("keytool " + String.join(" ", args) + "\n" + output);
        }
    }
}
