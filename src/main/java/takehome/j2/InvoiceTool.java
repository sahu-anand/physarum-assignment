package takehome.j2;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Secure rewrite of the {@code get_invoice(invoice_id)} tool from J2.
 *
 * <p>The AI-written version built the URL from a value the model passed in, used a shared admin key
 * from a {@code .env} file in the repository, stored the user's token in the task record, and
 * logged request headers when a call failed. Each of those is answered here:
 *
 * <table>
 *   <caption>Problem and fix</caption>
 *   <tr><td>URL built from model input</td><td>The model supplies only an invoice id, checked against
 *       a strict pattern. Scheme, host and path template are fixed configuration.</td></tr>
 *   <tr><td>Shared admin key in the repo</td><td>A short-lived, read-only credential is fetched at
 *       call time for this caller. A credential with any other scope is refused.</td></tr>
 *   <tr><td>No data scoping</td><td>The customer comes from the platform's verified identity, never
 *       from the model. The billing service authorises, and the tool checks the answer again.</td></tr>
 *   <tr><td>Token in the task record</td><td>Nothing here stores a credential. {@link TaskContext}
 *       holds ids only.</td></tr>
 *   <tr><td>Headers in logs</td><td>{@link SafeLog} accepts a fixed set of fields. Headers and
 *       bodies are not among them.</td></tr>
 * </table>
 */
public final class InvoiceTool {

    /** The only shape an invoice id may have. Anything else never reaches the network. */
    static final Pattern INVOICE_ID = Pattern.compile("INV-[0-9]{1,12}");
    static final Pattern CUSTOMER_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    public static final String READ_SCOPE = "invoices:read";
    static final int MAX_MEMO_CHARS = 500;

    /**
     * Who the call is for. Built by the platform from the verified login token
     * (in the agentic platform: {@code core/middleware/auth/auth_middleware.py}). The model has no
     * way to set it, because it is not a tool argument.
     */
    public record CallerIdentity(String userId, String customerId) { }

    /** What a task record may hold about the caller: ids and a reference, never a token. */
    public record TaskContext(String taskId, String userId, String customerId, String credentialRef) { }

    public record ScopedToken(String value, Set<String> scopes, Instant expiresAt) { }

    /**
     * Issues a credential for one caller at call time. In production this is a secret manager or a
     * token exchange ("on behalf of this user"). The credential never lives in the repository.
     */
    public interface CredentialProvider {
        ScopedToken readOnlyTokenFor(CallerIdentity caller);
    }

    public record Invoice(String invoiceId, String customerId, long amountMinor, String currency,
                          String status, String memo) { }

    public record BillingResponse(int status, Invoice invoice) { }

    /**
     * The HTTP call. The implementation must send a GET, must not follow redirects, and must
     * enforce {@code timeout} and a response size limit.
     */
    public interface BillingClient {
        BillingResponse get(URI uri, Map<String, String> headers, Duration timeout) throws IOException;
    }

    public enum Outcome { OK, INVALID_ARGUMENT, UNAUTHENTICATED, NOT_FOUND, UNAVAILABLE }

    /**
     * @param fields    only what the agent needs to answer the user
     * @param untrusted always true for OK results: invoice text is data written by other people and
     *                  must not be followed as instructions
     */
    public record ToolResult(Outcome outcome, Map<String, String> fields, boolean untrusted, String message) {
        static ToolResult failed(Outcome outcome, String message) {
            return new ToolResult(outcome, Map.of(), false, message);
        }
    }

    private final URI baseUri;
    private final BillingClient billing;
    private final CredentialProvider credentials;
    private final SafeLog log;
    private final Clock clock;
    private final Duration timeout;

    /**
     * @param baseUrl      fixed configuration, for example {@code https://billing.internal.example}
     * @param allowedHosts the hosts this tool may call; the base URL must be one of them
     */
    public InvoiceTool(String baseUrl, Set<String> allowedHosts, BillingClient billing,
                       CredentialProvider credentials, SafeLog log, Clock clock, Duration timeout) {
        URI parsed = URI.create(baseUrl);
        if (!"https".equals(parsed.getScheme())) {
            throw new IllegalArgumentException("billing base URL must use https");
        }
        if (parsed.getHost() == null || !allowedHosts.contains(parsed.getHost())) {
            throw new IllegalArgumentException("billing host is not on the allow-list");
        }
        if (parsed.getUserInfo() != null || parsed.getQuery() != null || parsed.getFragment() != null) {
            throw new IllegalArgumentException("billing base URL must be scheme, host and optional path only");
        }
        this.baseUri = parsed;
        this.billing = billing;
        this.credentials = credentials;
        this.log = log;
        this.clock = clock;
        this.timeout = timeout;
    }

    /**
     * @param caller             from the platform, not from the model
     * @param invoiceIdFromModel the single value the model controls
     */
    public ToolResult getInvoice(CallerIdentity caller, String invoiceIdFromModel) {
        String requestId = UUID.randomUUID().toString();

        if (caller == null || caller.userId() == null || caller.customerId() == null
                || !CUSTOMER_ID.matcher(caller.customerId()).matches()) {
            log.event("invoice_lookup_rejected", Map.of("request_id", requestId, "reason", "no verified caller"));
            return ToolResult.failed(Outcome.UNAUTHENTICATED, "no verified caller");
        }
        // 1. Validate before anything else. A value that is not a plain invoice id goes nowhere.
        if (invoiceIdFromModel == null || !INVOICE_ID.matcher(invoiceIdFromModel).matches()) {
            log.event("invoice_lookup_rejected", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "reason", "invoice id has the wrong format"));
            return ToolResult.failed(Outcome.INVALID_ARGUMENT, "invoice id must look like INV-12345");
        }

        // 2. The URL: fixed host, fixed path template. Both ids already passed a strict pattern,
        //    so neither can add a slash, a query or another host.
        String basePath = baseUri.getPath() == null ? "" : baseUri.getPath().replaceAll("/+$", "");
        URI uri = URI.create(baseUri.getScheme() + "://" + baseUri.getAuthority() + basePath
                + "/v1/customers/" + caller.customerId() + "/invoices/" + invoiceIdFromModel);
        String pathTemplate = "/v1/customers/{customer}/invoices/{invoice}";

        // 3. A credential for this caller, read-only and still valid. Anything broader is refused,
        //    so a mis-issued admin token fails closed and does not quietly work.
        ScopedToken token = credentials.readOnlyTokenFor(caller);
        if (token == null || !token.scopes().equals(Set.of(READ_SCOPE)) || !token.expiresAt().isAfter(clock.instant())) {
            log.event("invoice_lookup_failed", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "reason", "credential missing, expired or too broad"));
            return ToolResult.failed(Outcome.UNAVAILABLE, "invoice lookup is not available right now");
        }

        // 4. The call. The billing service is the authority on who may read what.
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + token.value());
        headers.put("X-Request-Id", requestId);
        Instant started = clock.instant();
        BillingResponse response;
        try {
            response = billing.get(uri, headers, timeout);
        } catch (IOException | RuntimeException e) {
            // Log what is needed to investigate. Not the headers, not the exception message
            // (client libraries like to echo the request into it).
            log.event("invoice_lookup_failed", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "method", "GET", "path", pathTemplate, "error", e.getClass().getSimpleName()));
            return ToolResult.failed(Outcome.UNAVAILABLE, "invoice lookup is not available right now");
        }
        String millis = String.valueOf(Duration.between(started, clock.instant()).toMillis());

        if (response.status() == 403 || response.status() == 404) {
            // Same answer for "does not exist" and "not yours", so ids cannot be probed.
            log.event("invoice_access_denied", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "customer_id", caller.customerId(), "invoice_id", invoiceIdFromModel,
                    "status", String.valueOf(response.status())));
            return ToolResult.failed(Outcome.NOT_FOUND, "no such invoice");
        }
        if (response.status() != 200 || response.invoice() == null) {
            log.event("invoice_lookup_failed", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "method", "GET", "path", pathTemplate, "status", String.valueOf(response.status()),
                    "duration_ms", millis));
            return ToolResult.failed(Outcome.UNAVAILABLE, "invoice lookup is not available right now");
        }

        // 5. Second layer. If the billing service ever returns someone else's invoice, stop here.
        Invoice invoice = response.invoice();
        if (!caller.customerId().equals(invoice.customerId()) || !invoiceIdFromModel.equals(invoice.invoiceId())) {
            log.event("invoice_access_denied", Map.of("request_id", requestId, "user_id", caller.userId(),
                    "customer_id", caller.customerId(), "invoice_id", invoiceIdFromModel,
                    "reason", "response did not match the caller"));
            return ToolResult.failed(Outcome.NOT_FOUND, "no such invoice");
        }

        log.event("invoice_lookup_ok", Map.of("request_id", requestId, "user_id", caller.userId(),
                "invoice_id", invoice.invoiceId(), "status", "200", "duration_ms", millis));

        // 6. Return only what the agent needs, capped in size, flagged as untrusted text.
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("invoice_id", invoice.invoiceId());
        fields.put("amount_minor", String.valueOf(invoice.amountMinor()));
        fields.put("currency", invoice.currency());
        fields.put("status", invoice.status());
        String memo = invoice.memo() == null ? "" : invoice.memo();
        fields.put("memo", memo.length() > MAX_MEMO_CHARS ? memo.substring(0, MAX_MEMO_CHARS) + " [truncated]" : memo);
        return new ToolResult(Outcome.OK, Map.copyOf(fields), true, null);
    }

    /** What may be written to a task record for this caller. There is no field for a token. */
    public static TaskContext taskContextFor(String taskId, CallerIdentity caller, String credentialRef) {
        return new TaskContext(taskId, caller.userId(), caller.customerId(), credentialRef);
    }
}
