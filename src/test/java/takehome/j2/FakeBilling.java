package takehome.j2;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import takehome.j2.InvoiceTool.BillingResponse;
import takehome.j2.InvoiceTool.Invoice;

/**
 * Test double for the billing service. It authorises the way a real one should: an invoice is
 * returned only on the path of the customer that owns it.
 */
final class FakeBilling implements InvoiceTool.BillingClient {

    record Call(URI uri, Map<String, String> headers) { }

    private static final Pattern SCOPED = Pattern.compile("/v1/customers/([^/]+)/invoices/([^/]+)");

    final Map<String, Invoice> invoices = new HashMap<>();
    final List<Call> calls = new ArrayList<>();
    int forcedStatus;
    boolean timeOut;
    Invoice wrongInvoiceToReturn;

    @Override
    public BillingResponse get(URI uri, Map<String, String> headers, Duration timeout) throws IOException {
        calls.add(new Call(uri, Map.copyOf(headers)));
        if (timeOut) {
            // Real client libraries often put the request, headers included, into the exception text.
            throw new IOException("timeout calling " + uri + " with headers " + headers);
        }
        if (forcedStatus != 0) {
            return new BillingResponse(forcedStatus, null);
        }
        if (wrongInvoiceToReturn != null) {
            return new BillingResponse(200, wrongInvoiceToReturn);
        }
        Matcher m = SCOPED.matcher(uri.getPath());
        if (!m.matches()) {
            return new BillingResponse(404, null);
        }
        Invoice invoice = invoices.get(m.group(2));
        if (invoice == null || !invoice.customerId().equals(m.group(1))) {
            return new BillingResponse(404, null);
        }
        return new BillingResponse(200, invoice);
    }
}
