package takehome.j2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Shows each J2 problem happening on the AI-written tool. Every test passes by observing the
 * defect. {@link InvoiceToolTest} runs the same attacks against the rewrite.
 */
class VulnerableInvoiceToolTest {

    // Built at runtime so that no key-shaped literal sits in the repository.
    private static final String FAKE_ADMIN_KEY = String.join("-", "admin", "0000", "1111", "2222", "3333");

    private FakeBilling billing;
    private List<String> logLines;
    private Map<String, String> taskRecord;
    private VulnerableInvoiceTool tool;

    @BeforeEach
    void setUp() {
        billing = new FakeBilling();
        logLines = new ArrayList<>();
        taskRecord = new HashMap<>();
        tool = new VulnerableInvoiceTool("https://billing.internal.example", FAKE_ADMIN_KEY, billing, logLines, taskRecord);
    }

    @Test
    void modelValueWalksOutOfTheInvoicesPathCarryingTheAdminKey() {
        tool.getInvoice("users-login-token", "../admin/users");

        FakeBilling.Call call = billing.calls.get(0);
        // DEFECT: the request resolves to /admin/users and carries the admin key.
        assertEquals("/admin/users", call.uri().normalize().getPath());
        assertTrue(call.headers().get("Authorization").contains(FAKE_ADMIN_KEY));
    }

    @Test
    void modelValueCanAddQueryParameters() {
        tool.getInvoice("users-login-token", "INV-1?include=card_numbers");

        // DEFECT: the model chose a query string for a privileged call.
        assertEquals("include=card_numbers", billing.calls.get(0).uri().getQuery());
    }

    @Test
    void everyUserLooksTheSameToTheBillingService() {
        tool.getInvoice("token-of-user-a", "INV-1");
        tool.getInvoice("token-of-user-b", "INV-2");

        // DEFECT: both calls carry the same shared key, so billing cannot scope or audit by user.
        assertEquals(billing.calls.get(0).headers().get("Authorization"),
                billing.calls.get(1).headers().get("Authorization"));
    }

    @Test
    void aFailedCallWritesTheAdminKeyToTheLog() {
        billing.timeOut = true;

        tool.getInvoice("users-login-token", "INV-1");

        // DEFECT: anyone who can read logs, or force a failure, gets the key.
        assertTrue(logLines.get(0).contains(FAKE_ADMIN_KEY));
    }

    @Test
    void theUsersTokenEndsUpInTheTaskRecord() {
        tool.getInvoice("users-login-token", "INV-1");

        // DEFECT: a credential is now stored in a widely read row.
        assertEquals("users-login-token", taskRecord.get("user_token"));
    }
}
