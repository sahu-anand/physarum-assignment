package takehome.j2;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The AI-written tool from J2, reduced to the four things the brief says it does. It lives in the
 * test sources as a specimen: {@link VulnerableInvoiceToolTest} shows each problem happening.
 * Do not copy anything from this class.
 */
final class VulnerableInvoiceTool {

    private final String baseUrl;
    private final String sharedKeyFromDotEnv;
    private final FakeBilling billing;
    final List<String> logLines;
    final Map<String, String> taskRecord;

    VulnerableInvoiceTool(String baseUrl, String sharedKeyFromDotEnv, FakeBilling billing,
                          List<String> logLines, Map<String, String> taskRecord) {
        this.baseUrl = baseUrl;
        this.sharedKeyFromDotEnv = sharedKeyFromDotEnv;
        this.billing = billing;
        this.logLines = logLines;
        this.taskRecord = taskRecord;
    }

    String getInvoice(String usersLoginToken, String valueFromModel) {
        // Problem: a credential copied into a row that dashboards, replays and backups all read.
        taskRecord.put("user_token", usersLoginToken);

        // Problem: the model's value becomes part of the URL as it is.
        URI uri = URI.create(baseUrl + "/invoices/" + valueFromModel);

        // Problem: one admin key for every user, so the billing service cannot tell them apart.
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + sharedKeyFromDotEnv);
        try {
            return String.valueOf(billing.get(uri, headers, Duration.ofSeconds(30)).status());
        } catch (Exception e) {
            // Problem: the admin key is now in the logs.
            logLines.add("billing call failed, headers=" + headers);
            return "error";
        }
    }
}
