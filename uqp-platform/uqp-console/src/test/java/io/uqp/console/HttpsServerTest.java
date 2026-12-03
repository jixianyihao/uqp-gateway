package io.uqp.console;

import io.javalin.Javalin;
import io.uqp.console.http.WebServer;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.sec.ECPrivateKey;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.uqp.console.http.Router.Access.PUBLIC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1: the console serves HTTPS from the PEM files of Secret uqp-console-tls (an EC P-256 PKCS#8 key, as
 * init-certs-and-secrets.py writes them; PKCS#1 RSA and SEC1 EC keys work too). The certificate is made with the JDK's keytool.
 */
class HttpsServerTest
{
    private record Pem(Path cert, Path key, Certificate certificate, PrivateKey privateKey) {}

    private static Pem selfSigned(Path dir, String keyAlg, String... extra)
            throws Exception
    {
        Path store = dir.resolve(keyAlg + ".p12");
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "console", "-keyalg", keyAlg,
                "-dname", "CN=uqp-console", "-ext", "SAN=dns:uqp-console,dns:localhost,ip:127.0.0.1", "-validity", "2",
                "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", "changeit", "-keypass", "changeit"));
        command.addAll(List.of(extra));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "keytool failed: " + out);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, "changeit".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("console", "changeit".toCharArray());
        Certificate cert = ks.getCertificate("console");
        Base64.Encoder b64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
        Path certFile = dir.resolve(keyAlg + ".crt");
        Path keyFile = dir.resolve(keyAlg + ".key");
        Files.writeString(certFile, "-----BEGIN CERTIFICATE-----\n" + b64.encodeToString(cert.getEncoded()) + "\n-----END CERTIFICATE-----\n");
        Files.writeString(keyFile, "-----BEGIN PRIVATE KEY-----\n" + b64.encodeToString(key.getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        return new Pem(certFile, keyFile, cert, key);
    }

    private static HttpClient trusting(Certificate cert)
            throws Exception
    {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("console", cert);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        return HttpClient.newBuilder().sslContext(ssl).build();
    }

    private static Javalin console(Path certFile, Path keyFile)
            throws IOException
    {
        return WebServer.create(_ -> {}, router -> router.get("/healthz", PUBLIC, _ -> Map.of("status", "ok")), WebServer.https(certFile, keyFile, 0));
    }

    @Test
    void servesHttpsWithThePemCertificate(@TempDir Path dir)
            throws Exception
    {
        Pem pem = selfSigned(dir, "EC", "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA");
        Javalin server = console(pem.cert(), pem.key()).start();
        try {
            URI uri = URI.create("https://127.0.0.1:" + server.port() + "/healthz");
            HttpResponse<String> ok = trusting(pem.certificate()).send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            assertEquals("{\"status\":\"ok\"}", ok.body());
            assertEquals("TLSv1.3", ok.sslSession().orElseThrow().getProtocol());

            // A client that does not trust the platform CA cannot talk to it, and there is no plain-HTTP listener.
            assertThrows(SSLHandshakeException.class, () -> HttpClient.newHttpClient()
                    .send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString()));
            URI plain = URI.create("http://127.0.0.1:" + server.port() + "/healthz");
            assertThrows(IOException.class, () -> HttpClient.newHttpClient()
                    .send(HttpRequest.newBuilder(plain).timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString()));
        }
        finally {
            server.stop();
        }
    }

    @Test
    void readsPkcs1AndSec1KeysToo(@TempDir Path dir)
            throws Exception
    {
        Pem rsa = selfSigned(dir, "RSA", "-keysize", "2048");
        Path pkcs1 = dir.resolve("rsa-pkcs1.key");
        try (Writer out = Files.newBufferedWriter(pkcs1, StandardCharsets.US_ASCII); JcaPEMWriter pemWriter = new JcaPEMWriter(out)) {
            pemWriter.writeObject(rsa.privateKey());
        }
        assertTrue(Files.readString(pkcs1).startsWith("-----BEGIN RSA PRIVATE KEY-----"), "PKCS#1");
        assertServes(rsa, pkcs1);

        // An EC key as `openssl ecparam -genkey` writes it: SEC1 with the curve named inside.
        Pem ec = selfSigned(dir, "EC", "-groupname", "secp256r1");
        PrivateKeyInfo info = PrivateKeyInfo.getInstance(ec.privateKey().getEncoded());
        ECPrivateKey inner = ECPrivateKey.getInstance(info.parsePrivateKey());
        Path sec1 = dir.resolve("ec-sec1.key");
        try (Writer out = Files.newBufferedWriter(sec1, StandardCharsets.US_ASCII); JcaPEMWriter pemWriter = new JcaPEMWriter(out)) {
            pemWriter.writeObject(new PemObject("EC PRIVATE KEY",
                    new ECPrivateKey(256, inner.getKey(), inner.getPublicKey(), info.getPrivateKeyAlgorithm().getParameters()).getEncoded()));
        }
        assertServes(ec, sec1);
    }

    private static void assertServes(Pem pem, Path keyFile)
            throws Exception
    {
        Javalin server = console(pem.cert(), keyFile).start();
        try {
            URI uri = URI.create("https://127.0.0.1:" + server.port() + "/healthz");
            HttpResponse<String> ok = trusting(pem.certificate()).send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode(), keyFile.toString());
            assertEquals("TLSv1.3", ok.sslSession().orElseThrow().getProtocol(), keyFile.toString());
        }
        finally {
            server.stop();
        }
    }

    @Test
    void refusesToStartWithoutAUsableCertificate(@TempDir Path dir)
            throws Exception
    {
        IOException missing = assertThrows(IOException.class, () -> WebServer.https(dir.resolve("tls.crt"), dir.resolve("tls.key"), 0));
        assertTrue(missing.getMessage().contains("uqp-console-tls"), missing.getMessage());

        Pem pem = selfSigned(dir, "EC", "-groupname", "secp256r1");
        Path broken = dir.resolve("broken.key");
        Files.writeString(broken, "-----BEGIN EC PRIVATE KEY-----\nMHcCAQEE\n-----END EC PRIVATE KEY-----\n");
        RuntimeException unusable = assertThrows(RuntimeException.class, () -> console(pem.cert(), broken));
        assertTrue(unusable.getMessage().contains("uqp-console-tls") && unusable.getMessage().contains("broken.key"), unusable.getMessage());
    }
}
