package takehome.e5;

import java.util.Map;
import java.util.Set;

/**
 * Decides what happens to a tool call before it runs. Three outcomes, the same three that ABCA's
 * Cedar policy has for the coding agent ({@code agent/src/policy.py}): allow, ask a person, deny.
 */
public interface RiskPolicy {

    enum Outcome { ALLOW, REQUIRE_APPROVAL, DENY }

    record Decision(Outcome outcome, String reason) { }

    Decision decide(String tool, Map<String, Object> args);

    /**
     * Policy for a customer-support chat agent that can issue refunds.
     * Small refunds go through, larger ones need a person, and anything above the hard limit or
     * anything the policy does not know is refused. Unknown means deny, not allow.
     */
    final class RefundPolicy implements RiskPolicy {

        public static final String REFUND_TOOL = "refund_payment";

        private final long autoLimitMinor;
        private final long hardLimitMinor;
        private final Set<String> readOnlyTools;

        public RefundPolicy(long autoLimitMinor, long hardLimitMinor, Set<String> readOnlyTools) {
            if (autoLimitMinor < 0 || hardLimitMinor < autoLimitMinor) {
                throw new IllegalArgumentException("limits must satisfy 0 <= auto <= hard");
            }
            this.autoLimitMinor = autoLimitMinor;
            this.hardLimitMinor = hardLimitMinor;
            this.readOnlyTools = Set.copyOf(readOnlyTools);
        }

        @Override
        public Decision decide(String tool, Map<String, Object> args) {
            if (readOnlyTools.contains(tool)) {
                return new Decision(Outcome.ALLOW, "read-only tool");
            }
            if (!REFUND_TOOL.equals(tool)) {
                return new Decision(Outcome.DENY, "tool is not on the allow-list");
            }
            Object raw = args.get("amount_minor");
            long amount;
            if (raw instanceof Long l) {
                amount = l;
            } else if (raw instanceof Integer i) {
                amount = i;
            } else {
                return new Decision(Outcome.DENY, "amount_minor must be a whole number of minor units");
            }
            if (amount <= 0) {
                return new Decision(Outcome.DENY, "amount must be positive");
            }
            if (!(args.get("payment_id") instanceof String p) || p.isBlank()) {
                return new Decision(Outcome.DENY, "payment_id is required");
            }
            if (amount > hardLimitMinor) {
                return new Decision(Outcome.DENY, "amount is above the hard limit");
            }
            if (amount > autoLimitMinor) {
                return new Decision(Outcome.REQUIRE_APPROVAL, "amount is above the auto-approve limit");
            }
            return new Decision(Outcome.ALLOW, "within the auto-approve limit");
        }
    }
}
