package io.uqp.adapter;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTCreator;
import com.auth0.jwt.algorithms.Algorithm;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.util.Base64;
import java.util.Date;
import java.util.function.UnaryOperator;

/** An RSA forward-signing key like the gateway's: public key as {@code <kid>.pem}, tokens signed with the private key. */
final class TestKeys
{
    final String kid;
    private final KeyPair pair;

    TestKeys(String kid)
            throws Exception
    {
        this.kid = kid;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        this.pair = generator.generateKeyPair();
    }

    /** The public key as X.509 ({@code PUBLIC KEY}), as the gateway's key Secret holds it. */
    void writePublicKey(Path dir)
            throws Exception
    {
        Files.writeString(dir.resolve(kid + ".pem"), pem("PUBLIC KEY", pair.getPublic().getEncoded()));
    }

    /** The public key as PKCS#1 ({@code RSA PUBLIC KEY}), as {@code openssl rsa -RSAPublicKey_out} writes it. */
    void writePkcs1PublicKey(Path dir)
            throws Exception
    {
        byte[] pkcs1 = SubjectPublicKeyInfo.getInstance(pair.getPublic().getEncoded()).parsePublicKey().getEncoded();
        Files.writeString(dir.resolve(kid + ".pem"), pem("RSA PUBLIC KEY", pkcs1));
    }

    /** The private key as PKCS#1 ({@code RSA PRIVATE KEY}). */
    String pkcs1PrivateKeyPem()
            throws Exception
    {
        return pem("RSA PRIVATE KEY", PrivateKeyInfo.getInstance(pair.getPrivate().getEncoded()).parsePrivateKey().toASN1Primitive().getEncoded());
    }

    static String pem(String type, byte[] der)
    {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    /** A valid forward JWT for the subject. */
    String sign(String subject)
    {
        return sign(subject, b -> b);
    }

    /** A forward JWT with the gateway's claims, adjusted by the customizer. */
    String sign(String subject, UnaryOperator<JWTCreator.Builder> customizer)
    {
        long now = System.currentTimeMillis();
        JWTCreator.Builder builder = JWT.create()
                .withKeyId(kid)
                .withIssuer("uqp-gateway")
                .withAudience("uqp-backend")
                .withSubject(subject)
                .withIssuedAt(new Date(now))
                .withExpiresAt(new Date(now + 300_000));
        return customizer.apply(builder).sign(Algorithm.RSA256(null, (RSAPrivateKey) pair.getPrivate()));
    }

    /** A token without exp. */
    String signWithoutExpiry(String subject)
    {
        return JWT.create()
                .withKeyId(kid)
                .withIssuer("uqp-gateway")
                .withAudience("uqp-backend")
                .withSubject(subject)
                .sign(Algorithm.RSA256(null, (RSAPrivateKey) pair.getPrivate()));
    }
}
