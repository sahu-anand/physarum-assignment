package takehome.j2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import takehome.j2.InvoiceTool.CallerIdentity;
import takehome.j2.InvoiceTool.Invoice;
import takehome.j2.InvoiceTool.Outcome;
import takehome.j2.InvoiceTool.ScopedToken;
import takehome.j2.InvoiceTool.ToolResult;
import takehome.testing.MutableClock;

class InvoiceToolTest {

    private static final String HOST = "billing.internal.example";
    private static final CallerIdentity ASHA = new CallerIdentity("user-asha", "cust-A");
    private static final CallerIdentity BILAL = new CallerIdentity("user-bilal", "cust-B");
    // Built at runtime so that no key-shaped literal sits in the repository.
    private static final String ASHAS_SECRET = String.join("-", "short", "lived", "value", "for", "asha");

    private FakeBilling billing;
    private SafeLog log;
    private MutableClock clock;
    private ScopedToken tokenToIssue;
    private InvoiceTool tool;

    @BeforeEach
    void setUp() {
        billing = new FakeBilling();
        billing.invoices.put("INV-100", new Invoice("INV-100", "cust-A", 249_900, "INR", "PAID", "Annual plan"));
        billing.invoices.put("INV-200", new Invoice("INV-200", "cust-B", 99_900, "INR", "DUE", "Monthly plan"));
        log = new SafeLog();
        clock = new MutableClock("2026-12-09T10:00:00Z");
        tokenToIssue = new ScopedToken(ASHAS_SECRET, Set.of(InvoiceTool.READ_SCOPE), Instant.parse("2026-12-09T10:05:00Z"));
        tool = new InvoiceTool("https://" + HOST, Set.of(HOST), billing, caller -> tokenToIssue, log, clock,
                Duration.ofSeconds(3));
    }

    // ------------------------------------------------------------------ the normal case

    @Test
    void ownerGetsTheirInvoiceWithOnlyTheNeededFields() {
        ToolResult result = tool.getInvoice(ASHA, "INV-100");

        assertEquals(Outcome.OK, result.outcome());
        assertEquals("249900", result.fields().get("amount_minor"));
        assertEquals(Set.of("invoice_id", "amount_minor", "currency", "status", "memo"), result.fields().keySet());
        assertTrue(result.untrusted(), "invoice text is data, not instructions");
        assertEquals("/v1/customers/cust-A/invoices/INV-100", billing.calls.get(0).uri().getPath());
    }

    // ------------------------------------------------------------------ URL built from model input

    @Test
    void hostileInvoiceIdsAreRejectedBeforeAnyNetworkCall() {
        List<String> hostile = List.of(
                "../admin/users",
                "INV-1/../../admin/users",
                "INV-1?include=card_numbers",
                "INV-1#fragment",
                "INV-1%2F..%2Fadmin",
                "http://169.254.169.254/latest/meta-data/",
                "@evil.example/x",
                "INV-1\r\nX-Injected: 1",
                "inv-1",
                "INV-",
                "INV-1234567890123",
                "",
                "INV-1 ",
                "A".repeat(10_000));

        for (String id : hostile) {
            assertEquals(Outcome.INVALID_ARGUMENT, tool.getInvoice(ASHA, id).outcome(), "accepted: " + id);
        }
        assertEquals(Outcome.INVALID_ARGUMENT, tool.getInvoice(ASHA, null).outcome());
        assertTrue(billing.calls.isEmpty(), "nothing may reach the network");
    }

    @Test
    void everyCallGoesToTheConfiguredHostOverHttps() {
        tool.getInvoice(ASHA, "INV-100");
        tool.getInvoice(BILAL, "INV-200");

        for (FakeBilling.Call call : billing.calls) {
            assertEquals("https", call.uri().getScheme());
            assertEquals(HOST, call.uri().getHost());
            assertEquals(null, call.uri().getQuery());
        }
    }

    @Test
    void baseUrlMustBeHttpsAndOnTheAllowList() {
        assertThrows(IllegalArgumentException.class, () -> new InvoiceTool("http://" + HOST, Set.of(HOST),
                billing, c -> tokenToIssue, log, clock, Duration.ofSeconds(3)));
        assertThrows(IllegalArgumentException.class, () -> new InvoiceTool("https://evil.example", Set.of(HOST),
                billing, c -> tokenToIssue, log, clock, Duration.ofSeconds(3)));
        assertThrows(IllegalArgumentException.class, () -> new InvoiceTool("https://" + HOST + "@evil.example",
                Set.of(HOST), billing, c -> tokenToIssue, log, clock, Duration.ofSeconds(3)));
    }

    // ------------------------------------------------------------------ data scope

    @Test
    void customerACannotReadCustomerBsInvoiceAndTheAttemptIsAudited() {
        ToolResult result = tool.getInvoice(ASHA, "INV-200");

        assertEquals(Outcome.NOT_FOUND, result.outcome());
        assertTrue(result.fields().isEmpty());
        assertEquals("/v1/customers/cust-A/invoices/INV-200", billing.calls.get(0).uri().getPath(),
                "the request is scoped to the caller's own customer, whatever id the model chose");
        assertTrue(log.lines().stream().anyMatch(l -> l.startsWith("invoice_access_denied")
                && l.contains("user_id=user-asha") && l.contains("invoice_id=INV-200")));
    }

    @Test
    void notYoursAndDoesNotExistGiveTheSameAnswer() {
        ToolResult notYours = tool.getInvoice(ASHA, "INV-200");
        ToolResult missing = tool.getInvoice(ASHA, "INV-999");

        assertEquals(notYours.outcome(), missing.outcome());
        assertEquals(notYours.message(), missing.message());
    }

    @Test
    void ifBillingWronglyReturnsAnotherCustomersInvoiceTheToolStillRefuses() {
        billing.wrongInvoiceToReturn = billing.invoices.get("INV-200");

        ToolResult result = tool.getInvoice(ASHA, "INV-100");

        assertEquals(Outcome.NOT_FOUND, result.outcome());
        assertTrue(result.fields().isEmpty());
    }

    @Test
    void aCallWithNoVerifiedCallerIsRefused() {
        assertEquals(Outcome.UNAUTHENTICATED, tool.getInvoice(null, "INV-100").outcome());
        assertEquals(Outcome.UNAUTHENTICATED,
                tool.getInvoice(new CallerIdentity("user-x", "cust-A/../cust-B"), "INV-100").outcome());
        assertTrue(billing.calls.isEmpty());
    }

    // ------------------------------------------------------------------ the credential

    @Test
    void eachCallerGetsTheirOwnCredential() {
        InvoiceTool perCaller = new InvoiceTool("https://" + HOST, Set.of(HOST), billing,
                caller -> new ScopedToken("for-" + caller.userId(), Set.of(InvoiceTool.READ_SCOPE),
                        Instant.parse("2026-12-09T10:05:00Z")),
                log, clock, Duration.ofSeconds(3));

        perCaller.getInvoice(ASHA, "INV-100");
        perCaller.getInvoice(BILAL, "INV-200");

        assertTrue(billing.calls.get(0).headers().get("Authorization").endsWith("for-user-asha"));
        assertTrue(billing.calls.get(1).headers().get("Authorization").endsWith("for-user-bilal"));
    }

    @Test
    void aCredentialThatCanDoMoreThanReadIsRefused() {
        tokenToIssue = new ScopedToken(ASHAS_SECRET, Set.of(InvoiceTool.READ_SCOPE, "invoices:write"),
                Instant.parse("2026-12-09T10:05:00Z"));
        assertEquals(Outcome.UNAVAILABLE, tool.getInvoice(ASHA, "INV-100").outcome());

        tokenToIssue = new ScopedToken(ASHAS_SECRET, Set.of("admin"), Instant.parse("2026-12-09T10:05:00Z"));
        assertEquals(Outcome.UNAVAILABLE, tool.getInvoice(ASHA, "INV-100").outcome());

        assertTrue(billing.calls.isEmpty(), "an over-privileged credential is never sent");
    }

    @Test
    void anExpiredCredentialIsRefused() {
        clock.advance(Duration.ofMinutes(10));

        assertEquals(Outcome.UNAVAILABLE, tool.getInvoice(ASHA, "INV-100").outcome());
        assertTrue(billing.calls.isEmpty());
    }

    // ------------------------------------------------------------------ logs and stored records

    @Test
    void aServerErrorLeavesNoCredentialOrHeaderInTheLogs() {
        billing.forcedStatus = 500;

        ToolResult result = tool.getInvoice(ASHA, "INV-100");

        assertEquals(Outcome.UNAVAILABLE, result.outcome());
        assertNoSecrets(String.join("\n", log.lines()));
        assertTrue(log.lines().stream().anyMatch(l -> l.contains("status=500")
                && l.contains("path=/v1/customers/{customer}/invoices/{invoice}")));
    }

    @Test
    void aTimeoutWhoseExceptionTextContainsTheHeadersStillLeaksNothing() {
        billing.timeOut = true;

        ToolResult result = tool.getInvoice(ASHA, "INV-100");

        assertEquals(Outcome.UNAVAILABLE, result.outcome());
        assertNoSecrets(String.join("\n", log.lines()));
        assertNoSecrets(String.valueOf(result));
    }

    @Test
    void logRedactsACredentialEvenInsideAnAllowedField() {
        log.event("x", java.util.Map.of("reason", "upstream said: Bearer " + ASHAS_SECRET, "headers", "Authorization: x"));

        assertNoSecrets(log.lines().get(0));
        assertFalse(log.lines().get(0).contains("headers"), "a field that is not on the allow-list is dropped");
    }

    @Test
    void whatIsStoredForATaskHoldsIdsAndAReferenceOnly() {
        var context = InvoiceTool.taskContextFor("task-1", ASHA, "vault://billing/read-only");

        assertEquals("user-asha", context.userId());
        assertNoSecrets(context.toString());
    }

    @Test
    void theResultGivenToTheModelNeverContainsTheCredential() {
        assertNoSecrets(String.valueOf(tool.getInvoice(ASHA, "INV-100")));
    }

    // ------------------------------------------------------------------ robustness

    @Test
    void aRedirectIsTreatedAsAFailureAndNotFollowed() {
        billing.forcedStatus = 302;

        assertEquals(Outcome.UNAVAILABLE, tool.getInvoice(ASHA, "INV-100").outcome());
        assertEquals(1, billing.calls.size());
    }

    @Test
    void longTextFromBillingIsCutBeforeItReachesTheModel() {
        billing.invoices.put("INV-300", new Invoice("INV-300", "cust-A", 1, "INR", "DUE", "x".repeat(50_000)));

        String memo = tool.getInvoice(ASHA, "INV-300").fields().get("memo");

        assertTrue(memo.length() < 600 && memo.endsWith("[truncated]"));
    }

    // ------------------------------------------------------------------ the repository itself

    @Test
    void secretScanFlagsACommittedEnvFile(@TempDir Path repo) throws Exception {
        String keyLine = "BILLING_ADMIN_KEY" + "=" + "abcd1234abcd1234abcd1234";
        Files.writeString(repo.resolve(".env"), keyLine + "\n", StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/config.properties"), keyLine + "\n", StandardCharsets.UTF_8);

        List<SecretScanner.Finding> findings = SecretScanner.scan(repo);

        assertTrue(findings.stream().anyMatch(f -> f.rule().equals("env file committed")));
        assertTrue(findings.stream().anyMatch(f -> f.file().endsWith("config.properties") && f.line() == 1));
    }

    @Test
    void thisRepositoryPassesItsOwnSecretScan() throws Exception {
        List<SecretScanner.Finding> findings = SecretScanner.scan(Path.of("").toAbsolutePath());

        assertTrue(findings.isEmpty(), "secret scan findings: " + findings);
    }

    private static void assertNoSecrets(String text) {
        assertFalse(text.contains(ASHAS_SECRET), "the credential value leaked: " + text);
        assertFalse(text.contains("Bearer"), "an Authorization header leaked: " + text);
        assertFalse(text.contains("Authorization"), "a header name leaked: " + text);
    }
}
