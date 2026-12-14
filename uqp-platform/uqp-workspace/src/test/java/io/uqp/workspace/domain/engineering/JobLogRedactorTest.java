package io.uqp.workspace.domain.engineering;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobLogRedactorTest
{
    @Test
    void removesWholeHeadersAndStandaloneCredentials()
    {
        String redacted = JobLogRedactor.redact("""
                [worker] Authorization: Bearer sensitive.jwt
                proxy-authorization: Basic sensitive.base64
                COOKIE: user=sensitive.one; session=sensitive.two
                Cookie: "sensitive.first"; other=sensitive.second
                Set-Cookie: uqp_console_session=sensitive.cookie; HttpOnly
                uqp_console_session=sensitive.direct
                uqp_workspace_session=sensitive.workspace
                HTTP 401: bEaReR sensitive.raw
                rejected Basic sensitive.raw
                INFO retry in 10s""");
        assertFalse(redacted.contains("sensitive"));
        assertTrue(redacted.contains("HTTP 401"));
        assertTrue(redacted.endsWith("INFO retry in 10s"));
    }

    @Test
    void retainsDiagnosticsAlongsideJsonDictionaryAndUrlSecrets()
    {
        String redacted = JobLogRedactor.redact("""
                {"sessionCookie":"sensitive\\"cookie","bearerToken":"sensitive.token","attempt":3}
                {'password': 'sensitive \\' pass', 'client_secret': 'sensitive.secret', 'status': 'retry'}
                GET /api?access_token=sensitive%2Ftoken&secret=sensitive.key&run=42
                payload={\\"accessToken\\":\\"sensitive.escaped\\"}
                """);
        assertFalse(redacted.contains("sensitive"));
        assertFalse(redacted.contains("cookie\""));
        assertFalse(redacted.contains("pass'"));
        assertTrue(redacted.contains("\"attempt\":3"));
        assertTrue(redacted.contains("'status': 'retry'"));
        assertTrue(redacted.contains("&run=42"));
        assertEquals(redacted, JobLogRedactor.redact(redacted));
    }

    @Test
    void masksSqlPayloadsAndContinuationLinesUntilTheNextLogEntry()
    {
        String redacted = JobLogRedactor.redact("""
                INFO runId=run-7 {"sql":"CALL hidden_proc('x')"}
                [2026-12-12 12:34:56] INFO - Running statement: SELECT hidden_column
                FROM hidden_table
                WHERE hidden_column = 'private; value'
                INFO task_id=step2 INSERT INTO hidden_target VALUES (123)
                INFO WITH hidden_source AS (SELECT 1) SELECT * FROM hidden_source
                INFO CALL hidden_proc(42)
                INFO SHOW CREATE TABLE hidden_table
                INFO worker SQL:
                    CALL hidden_procedure('123')
                ERROR task_id=step2 failed SQLSTATE=42501""");
        assertFalse(redacted.contains("hidden"));
        assertFalse(redacted.contains("private"));
        assertFalse(redacted.contains("SELECT"));
        assertTrue(redacted.contains("runId=run-7"));
        assertTrue(redacted.contains("task_id=step2"));
        assertTrue(redacted.endsWith("ERROR task_id=step2 failed SQLSTATE=42501"));
        assertEquals(redacted, JobLogRedactor.redact(redacted));
    }

    @Test
    void hidesUnterminatedValuesAndDoesNotLoseTheFollowingLogRecord()
    {
        String redacted = JobLogRedactor.redact("password: \r\n  sensitive1\r\nINFO dbPassword=\"sensitive2\nsensitive3\nWARN retry");
        assertFalse(redacted.contains("sensitive"));
        assertTrue(redacted.endsWith("WARN retry"));
    }

    @Test
    void preservesOrdinaryRunDiagnostics()
    {
        assertEquals("", JobLogRedactor.redact(null));
        assertEquals("", JobLogRedactor.redact(""));
        String log = "INFO 执行作业 task=step_3 sqlState=0 queryId=abc\nWARN SQL execution timed out after 60s";
        assertEquals(log, JobLogRedactor.redact(log));
    }

    @Test
    void limitsBothLongFieldsAndOrdinaryLogsWithoutSplittingSurrogatePairs()
    {
        assertTimeout(Duration.ofSeconds(3), () -> {
            String redacted = JobLogRedactor.redact("INFO password=\"" + "\\\"".repeat(200_000) + "sensitive");
            assertTrue(redacted.length() <= 8000);
            assertTrue(redacted.endsWith("[truncated]"));
            assertFalse(redacted.contains("sensitive"));
            String diagnostic = JobLogRedactor.redact("a" + "🌐".repeat(100_000));
            assertTrue(diagnostic.length() <= 8000);
            assertFalse(Character.isHighSurrogate(diagnostic.charAt(diagnostic.indexOf('\n') - 1)));
        });
    }
}
