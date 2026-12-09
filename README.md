# Physarum take-home: standalone implementations

Code for the take-home on agent platforms and background coding agents. These are standalone
implementations of my answers, written as a separate repo and not as patches to the two provided
repos.

- ABCA was read at commit `681770d5`.
- The agentic platform was read at the pinned commit `d94cc2f`.

## Run it

Needs JDK 21 or newer and Maven. There are no dependencies other than JUnit.

```
mvn test
```

99 tests, all in memory, a few seconds.

## What is here

| Question | Package | Start reading at |
|---|---|---|
| E1. Task dependencies | `takehome.e1` | `GraphService.java`, then `GraphServiceTest.java` |
| E5. Ask a person before a risky action | `takehome.e5` | `ApprovalService.java`, then `ApprovalServiceTest.java` |
| P2. Trace one request, replay it safely | `takehome.p2` | `ChatPipeline.java`, `ReplayHarness.java`, then `TracingAndReplayTest.java` |
| J1. The three tests for the AI answer to E1 | `takehome.j1` (test sources) | `J1ThreeTests.java`, then `J1NaiveSchedulerTest.java` |
| J2. Secure rewrite of the invoice tool | `takehome.j2` | `InvoiceTool.java`, then `InvoiceToolTest.java` |

Everything is plain Java with in-memory stores. Each store has the one property that matters in
the real system, a conditional write, so the concurrency behaviour is the same as it would be on
DynamoDB or on a SQL row with a version column. There is no HTTP layer: every public method on a
service is what a thin handler would call.

## E1. Task dependencies (`takehome.e1`)

"Task B must start from task A's branch."

ABCA already has a dependency executor for Linear and Jira sub-issues
(`cdk/src/handlers/shared/orchestration-*.ts`). What it lacks is a way in for a plain API or CLI
user. This package is that feature in a small form, following the same design.

| Class | Job | ABCA counterpart |
|---|---|---|
| `DagValidator` | Reject cycles, unknown ids, duplicates, before anything is stored | `orchestration-dag.ts` |
| `OrchestrationStore` | One row per node, conditional writes, index from task to node | `orchestration-store.ts` |
| `ReconcilePlanner` | Pure function: which nodes to release, which to skip | `orchestration-reconcile.ts` |
| `BaseBranchSelector` | 0 parents: default branch. 1: stack on it. N: default plus merges | `orchestration-base-branch.ts` |
| `GraphService` | Submit, status, completion events, sweep, recovery | `orchestration-release.ts`, `orchestration-reconciler.ts` |

Decisions worth knowing:

- **Where the dependency lives.** In its own table, one row per node. The task row is also written
  by the agent, so gating state is kept apart from it.
- **What "A is finished" means.** `COMPLETED` only means a PR was opened. Success here is
  `COMPLETED` and the build did not fail. A graph can ask for the stricter `MERGED` gate; B then
  waits for the merge and starts from the default branch.
- **Starting B once.** A conditional claim (`READY/BLOCKED -> RELEASING`) comes first, and the task
  is created with an idempotency key built from graph id and node id. The claim is needed because
  an idempotency lookup alone is a read followed by a write. The test makes the lookup deliberately
  weak to prove the claim is what holds.
- **Crash during release.** The claim is a lease. The sweep leaves a fresh claim alone and takes
  over an expired one with another conditional write, then retries with the same key.
- **Failure.** A failed node skips everything downstream. Fixing it later un-skips them.
- **Deleted branch.** ABCA falls back to the default branch when a predecessor's branch is gone.
  Here that fails the dependent with a reason, because silently building without A's code is worse.
- **Status endpoint.** An API graph has no ticket to comment on, so `status()` is the only place a
  user can see why B was skipped. It hides other users' graphs.

## E5. Human approval (`takehome.e5`)

ABCA's coding agent blocks a tool call in a hook and resumes in the same process after approval.
A chat agent cannot hold a call open, because the turn ends. So the wait is moved into storage.

Flow for a refund chat agent:

1. `propose()` runs the policy. Three outcomes, as in ABCA's Cedar policy: allow, ask a person,
   deny. Unknown tools are denied.
2. A risky call is stored with its exact arguments and their SHA-256, and the turn ends.
3. `approve()` is called by a second person with the hash shown on their screen. The service then
   executes the stored arguments itself. The model is not asked again.
4. `outcomeForAgent()` lets the next turn tell the user what happened.

What ties the approval to the exact change:

- The approver sends back the hash they saw. A different hash is rejected.
- The stored arguments are hashed again right before execution. ABCA does not re-check the hash on
  resume, and does not need to, since its hook is still holding the same in-memory call. Once the
  arguments sit in storage while someone decides, the re-check is required.
- Arguments are canonicalised (sorted keys, no floats) so the same refund always has the same hash.

Other rules, each with a test: the requester cannot approve their own action, the approver needs a
role, approval is single use, no answer by the deadline means no, and the action id is the
idempotency key for the payment so a retry after a timeout cannot pay twice.

## P2. Trace and replay (`takehome.p2`)

"A user says the answer at 3:10 pm yesterday was wrong. Find out why."

- `Tracer` gives one trace id to a request and records every hop under it: server, memory read,
  retrieval, model call, tool call, memory write. Each record holds the input, the output, timing,
  and any error. The header holds the deployed versions (model, prompt, image).
- `TraceStore.find(user, from, to)` is the lookup support needs.
- `Diagnosis` runs cheap first checks. One of them is the case I found in the agentic platform's
  chat agent: the user refers to an earlier conversation, and no history reached the model.
- `ReplayHarness` re-runs a trace. Inputs come from the recording, versions are frozen to the
  recorded ones, tools never run again (recorded results are returned), history is not written,
  and the replay gets its own trace that is linked to the original and hidden from normal search.
  It has two modes: the recorded model, to reproduce, and a live model, to test a fix.
- `Redactor` removes emails and long numbers before anything is stored. The cost is that a replay
  runs on redacted text.

`ChatPipeline` can be built with no memory gateway. That is the chat agent as the platform ships
it today, and the tests use it to show the diagnosis and the "replay with history added" check.

## J1. The three tests (`takehome.j1`, test sources only)

The AI answer was: add a `depends_on` list to each task, and run a scheduled function every minute
that scans all tasks and starts any whose dependencies are COMPLETED.

`NaiveScheduler.java` is that answer written out literally. Where the answer is silent, it does the
simplest thing. The same three tests then run against both implementations:

| Test | Against the AI answer (`J1NaiveSchedulerTest`) | Against E1 (`J1ThreeTests`) |
|---|---|---|
| 1. Start exactly once | Four overlapping scans start B more than once | 32 overlapping sweeps create one task B. A crash between claim and create still ends with one |
| 2. What "finished" means | COMPLETED with a failed build starts B. A failed A leaves B waiting forever. B starts from `main` | Failed build or failed A skips B with a reason. B starts from A's branch. Under the MERGED gate an open PR is not enough |
| 3. Validation and scale | A cycle is accepted and nothing ever starts. One pass reads all 20,011 rows | Cycle and unknown id are rejected at submit. A sweep over 20,000 finished graphs reads at most 50 rows |

The tests on the AI answer pass by asserting the defect, so the build stays green and the evidence
stays in the repo. Each such assertion is marked `DEFECT`.

## J2. Secure invoice tool (`takehome.j2`)

The AI-written tool built the URL from a model value, used a shared admin key from a `.env` in the
repo, stored the user's token in the task record and logged request headers on failure.
`VulnerableInvoiceTool.java` (test sources) is that tool, and `VulnerableInvoiceToolTest` shows each
problem happening. `InvoiceTool.java` is the rewrite:

- The model supplies one value, the invoice id, and it must match `INV-[0-9]{1,12}`. Anything else
  is rejected before a network call.
- Scheme, host and path template are configuration. The base URL must be https and on an allow-list.
- The customer comes from the platform's verified identity and is part of the request path, so the
  billing service does the authorising. The tool checks the answer again as a second layer.
- "Not yours" and "does not exist" give the same answer, and the attempt is logged.
- The credential is fetched per caller at call time. It must be read-only and unexpired. A broader
  one is refused and never sent.
- `SafeLog` writes only an allow-list of fields and redacts values. Headers cannot be logged.
- `TaskContext` holds ids and a credential reference. It has no field for a token.
- `SecretScanner` fails the build on a committed `.env` or a key-like assignment, and this repo is
  scanned by its own test.

## What is not here

- No HTTP handlers, authentication or real database. The services are the logic behind them.
- No real model or payment provider. Tests use small fakes with fixed behaviour.
- J2 has no real HTTP client. `BillingClient` is the port, and its contract (GET only, no redirects,
  timeout, size limit) is stated on the interface and not enforced by this code.
- E1 does not rebuild started dependents when a predecessor's branch changes (ABCA's restack).
