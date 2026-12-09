package takehome.e5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import takehome.e5.ApprovalService.DecisionResult;
import takehome.e5.ApprovalService.Person;
import takehome.e5.ApprovalService.Proposal;
import takehome.e5.ApprovalService.ProposalKind;
import takehome.e5.ApprovalService.ToolCall;
import takehome.e5.PendingAction.Status;

class ApprovalServiceTest {

    /** Fake payment provider: remembers idempotency keys, so a repeated call does not pay again. */
    static final class FakeRefundGateway implements ApprovalService.ToolExecutor {
        final Map<String, String> resultByKey = new ConcurrentHashMap<>();
        final List<Map<String, Object>> paid = java.util.Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger failNext = new AtomicInteger();

        @Override
        public String execute(String tool, Map<String, Object> args, String idempotencyKey) {
            if (failNext.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("payment provider timed out");
            }
            return resultByKey.computeIfAbsent(idempotencyKey, key -> {
                paid.add(args);
                return "refund-" + paid.size();
            });
        }
    }

    /** A clock the test can move. */
    static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static final Person AGENT_USER = new Person("support-1", Set.of());
    private static final Person APPROVER = new Person("lead-7", Set.of(ApprovalService.APPROVER_ROLE));

    private FakeRefundGateway gateway;
    private PendingActionStore.InMemory store;
    private TestClock clock;
    private ApprovalService service;

    @BeforeEach
    void setUp() {
        gateway = new FakeRefundGateway();
        store = new PendingActionStore.InMemory();
        clock = new TestClock();
        // Up to 500.00 goes through, up to 50,000.00 needs a person, above that is refused.
        var policy = new RiskPolicy.RefundPolicy(50_000, 5_000_000, Set.of("get_invoice"));
        service = new ApprovalService(policy, store, gateway, clock, Duration.ofMinutes(30));
    }

    private static ToolCall refund(long amountMinor) {
        Map<String, Object> args = new HashMap<>();
        args.put("payment_id", "pay_123");
        args.put("amount_minor", amountMinor);
        args.put("currency", "INR");
        return new ToolCall("refund_payment", args);
    }

    private Proposal proposeLargeRefund() {
        return service.propose(AGENT_USER.id(), "session-1", refund(1_200_000));
    }

    // ------------------------------------------------------------------ policy outcomes

    @Test
    void smallRefundRunsWithoutApproval() {
        Proposal p = service.propose(AGENT_USER.id(), "session-1", refund(20_000));

        assertEquals(ProposalKind.EXECUTED, p.kind());
        assertEquals(1, gateway.paid.size());
    }

    @Test
    void largeRefundIsStoredAndNotExecuted() {
        Proposal p = proposeLargeRefund();

        assertEquals(ProposalKind.PENDING_APPROVAL, p.kind());
        assertEquals(0, gateway.paid.size(), "nothing may be paid before a person approves");
        assertTrue(p.preview().contains("\"amount_minor\":1200000"), "the approver must see the amount");
        assertTrue(p.preview().contains("\"payment_id\":\"pay_123\""));
    }

    @Test
    void refundAboveTheHardLimitAndUnknownToolsAreDenied() {
        assertEquals(ProposalKind.DENIED, service.propose(AGENT_USER.id(), "s", refund(9_000_000)).kind());
        assertEquals(ProposalKind.DENIED,
                service.propose(AGENT_USER.id(), "s", new ToolCall("delete_customer", Map.of())).kind());
        assertEquals(0, gateway.paid.size());
    }

    @Test
    void amountAsADecimalIsDeniedInsteadOfGuessed() {
        Map<String, Object> args = new HashMap<>(refund(1).args());
        args.put("amount_minor", 199.99);

        assertEquals(ProposalKind.DENIED,
                service.propose(AGENT_USER.id(), "s", new ToolCall("refund_payment", args)).kind());
    }

    // ------------------------------------------------------------------ approval is tied to the exact change

    @Test
    void approvalExecutesExactlyTheStoredArguments() {
        Proposal p = proposeLargeRefund();

        assertEquals(DecisionResult.EXECUTED, service.approve(p.actionId(), APPROVER, p.argsSha256()));

        assertEquals(1, gateway.paid.size());
        assertEquals(1_200_000L, gateway.paid.get(0).get("amount_minor"));
        assertEquals(Status.EXECUTED, store.get(p.actionId()).orElseThrow().status());
    }

    @Test
    void changingTheCallersMapAfterProposingDoesNotChangeWhatRuns() {
        ToolCall call = refund(1_200_000);
        Proposal p = service.propose(AGENT_USER.id(), "session-1", call);

        call.args().put("amount_minor", 4_900_000L); // the agent's copy is edited after the fact
        service.approve(p.actionId(), APPROVER, p.argsSha256());

        assertEquals(1_200_000L, gateway.paid.get(0).get("amount_minor"));
    }

    @Test
    void approvalForOneAmountDoesNotCoverADifferentAmount() {
        Proposal first = proposeLargeRefund();
        Proposal second = service.propose(AGENT_USER.id(), "session-1", refund(4_900_000));

        assertNotEquals(first.argsSha256(), second.argsSha256());
        assertEquals(DecisionResult.HASH_MISMATCH,
                service.approve(second.actionId(), APPROVER, first.argsSha256()),
                "the hash the approver saw belongs to another action");
        assertEquals(0, gateway.paid.size());
    }

    @Test
    void argumentsChangedInStorageAfterProposalAreRefused() {
        Proposal p = proposeLargeRefund();
        PendingAction original = store.get(p.actionId()).orElseThrow();
        Map<String, Object> tampered = new HashMap<>(original.args());
        tampered.put("amount_minor", 4_900_000L);
        store.overwriteForTest(new PendingAction(original.id(), original.requesterId(), original.sessionId(),
                original.tool(), tampered, original.argsSha256(), original.status(), original.createdAt(),
                original.expiresAt(), null, null, null, null));

        DecisionResult result = service.approve(p.actionId(), APPROVER, p.argsSha256());

        assertEquals(DecisionResult.REFUSED_ARGS_CHANGED, result);
        assertEquals(0, gateway.paid.size());
        assertEquals(Status.REFUSED, store.get(p.actionId()).orElseThrow().status());
    }

    @Test
    void sameArgumentsInADifferentKeyOrderHaveTheSameHash() {
        Map<String, Object> a = new java.util.LinkedHashMap<>();
        a.put("payment_id", "pay_123");
        a.put("amount_minor", 1_200_000L);
        Map<String, Object> b = new java.util.LinkedHashMap<>();
        b.put("amount_minor", 1_200_000);
        b.put("payment_id", "pay_123");

        assertEquals(CanonicalJson.sha256(a), CanonicalJson.sha256(b));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.sha256(Map.of("amount", 1.5)));
    }

    // ------------------------------------------------------------------ who may approve

    @Test
    void requesterCannotApproveTheirOwnRefundEvenWithTheRole() {
        Person requesterWithRole = new Person(AGENT_USER.id(), Set.of(ApprovalService.APPROVER_ROLE));
        Proposal p = proposeLargeRefund();

        assertEquals(DecisionResult.FORBIDDEN_SELF_APPROVAL,
                service.approve(p.actionId(), requesterWithRole, p.argsSha256()));
        assertEquals(0, gateway.paid.size());
    }

    @Test
    void personWithoutTheRoleCannotApproveOrDeny() {
        Person outsider = new Person("intern-3", Set.of());
        Proposal p = proposeLargeRefund();

        assertEquals(DecisionResult.FORBIDDEN_ROLE, service.approve(p.actionId(), outsider, p.argsSha256()));
        assertEquals(DecisionResult.FORBIDDEN_ROLE, service.deny(p.actionId(), outsider, "no"));
        assertEquals(Status.PENDING, store.get(p.actionId()).orElseThrow().status());
    }

    @Test
    void unknownActionIdIsNotFound() {
        assertEquals(DecisionResult.NOT_FOUND, service.approve("no-such-id", APPROVER, "x"));
    }

    // ------------------------------------------------------------------ deny, timeout, what the agent sees

    @Test
    void denialIsRecordedWithItsReasonAndNothingIsPaid() {
        Proposal p = proposeLargeRefund();

        assertEquals(DecisionResult.DENIED, service.deny(p.actionId(), APPROVER, "order was already replaced"));

        PendingAction seenByAgent = service.outcomeForAgent(p.actionId(), AGENT_USER.id()).orElseThrow();
        assertEquals(Status.DENIED, seenByAgent.status());
        assertEquals("order was already replaced", seenByAgent.decisionReason());
        assertEquals(0, gateway.paid.size());
        assertEquals(DecisionResult.ALREADY_DECIDED, service.approve(p.actionId(), APPROVER, p.argsSha256()));
    }

    @Test
    void noAnswerBeforeTheDeadlineMeansNo() {
        Proposal p = proposeLargeRefund();
        clock.now = clock.now.plus(Duration.ofMinutes(31));

        assertEquals(DecisionResult.EXPIRED, service.approve(p.actionId(), APPROVER, p.argsSha256()));
        assertEquals(Status.EXPIRED, store.get(p.actionId()).orElseThrow().status());
        assertEquals(0, gateway.paid.size());
    }

    @Test
    void expirySweepClosesOverdueActions() {
        proposeLargeRefund();
        service.propose(AGENT_USER.id(), "session-2", refund(2_000_000));
        clock.now = clock.now.plus(Duration.ofHours(1));

        assertEquals(2, service.expireDue());
        assertEquals(0, service.expireDue());
    }

    @Test
    void anotherUserCannotReadTheOutcome() {
        Proposal p = proposeLargeRefund();

        assertTrue(service.outcomeForAgent(p.actionId(), "someone-else").isEmpty());
    }

    // ------------------------------------------------------------------ exactly once

    @Test
    void twoApproversAtOncePayOnce() throws Exception {
        Proposal p = proposeLargeRefund();
        int approvers = 16;
        ExecutorService pool = Executors.newFixedThreadPool(approvers);
        CountDownLatch start = new CountDownLatch(1);
        List<DecisionResult> results = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(approvers);
        for (int i = 0; i < approvers; i++) {
            Person person = new Person("lead-" + i, Set.of(ApprovalService.APPROVER_ROLE));
            pool.submit(() -> {
                try {
                    start.await();
                    results.add(service.approve(p.actionId(), person, p.argsSha256()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertEquals(1, gateway.paid.size());
        assertEquals(1, results.stream().filter(r -> r == DecisionResult.EXECUTED).count());
        assertEquals(approvers - 1, results.stream().filter(r -> r == DecisionResult.ALREADY_DECIDED).count());
    }

    @Test
    void providerTimeoutAfterApprovalIsRetriedWithoutPayingTwice() {
        Proposal p = proposeLargeRefund();
        gateway.failNext.set(1);

        assertEquals(DecisionResult.EXECUTION_FAILED, service.approve(p.actionId(), APPROVER, p.argsSha256()));
        assertEquals(Status.APPROVED, store.get(p.actionId()).orElseThrow().status());

        assertEquals(1, service.retryApproved());
        assertEquals(0, service.retryApproved());

        assertEquals(1, gateway.paid.size());
        assertEquals(Status.EXECUTED, store.get(p.actionId()).orElseThrow().status());
    }

    @Test
    void everyDecisionLeavesAnAuditEntry() {
        Proposal p = proposeLargeRefund();
        service.approve(p.actionId(), new Person("intern-3", Set.of()), p.argsSha256());
        service.approve(p.actionId(), APPROVER, p.argsSha256());

        List<String> events = service.audit().stream().map(ApprovalService.AuditEntry::event).toList();
        assertEquals(List.of("approval_requested", "approve_rejected", "approved", "executed"), events);
        assertTrue(service.audit().get(0).detail().contains("refund_payment"), "the request is logged with its preview");
        assertNull(service.audit().get(1).actionId() == null ? "missing id" : null);
    }
}
