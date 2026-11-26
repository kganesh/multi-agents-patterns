# multi-agents-patterns

Runnable Java 21 examples of four multi-agent orchestration patterns: **Routing**, **Handoff**, **Supervisor**, and **Orchestration** (orchestrator-workers).

No framework, no dependencies. Every LLM call is a lambda stub, so all you see is the control flow. To make it real, back the `Llm` interface with Spring AI, LangChain4j, or the AWS Bedrock SDK.

## Run

```bash
java MultiAgentPatterns.java   # Java 21+, single-file source launch
```

## The patterns at a glance

| Pattern | Who decides the next step | Loop? | Familiar analogue |
|---|---|---|---|
| **Routing** | One classifier call, then done | No | API gateway / DispatcherServlet |
| **Handoff** | The current agent hands control to a peer, and the peer stays in charge | Across user turns | Transferring a support call |
| **Supervisor** | A central agent reads each result and picks the next worker | Yes, sequential | A workflow engine whose transitions are chosen at runtime |
| **Orchestration** | The plan is made once, workers run in parallel, then results are merged | No, fan-out/fan-in | Scatter-gather / map-reduce |

### 1. Routing
A classifier picks **one** specialist and dispatches. The router has no state and never sees the answer. There is a fallback agent for labels it doesn't recognize.

### 2. Handoff
The active agent can transfer **control** of the conversation to a peer by returning `Handoff(to, note)`. In a real LLM this is a `transfer_to_X` tool call. The new agent answers the user directly and **stays active** for later turns, so there is no re-triage. That stickiness is what separates handoff from routing. A hop limit stops agents passing control back and forth forever.

### 3. Supervisor
A central agent runs a loop: pick a worker, delegate, read the result, decide again, until it returns `FINISH`. In the demo the reviewer rejects v1, so the supervisor sends the work back to the coder. Nothing hard-coded that path. `maxSteps` acts as a cost circuit breaker.

### 4. Orchestration (orchestrator-workers)
Plan **once**, fan out independent subtasks **in parallel** on virtual threads, then synthesize. The demo is an SRE incident investigation: logs (Splunk), metrics (Prometheus), traces (OpenTelemetry), and deploys run at the same time. Four 300 ms workers finish in about 300 ms. Each worker has its own timeout and `exceptionally`, so one failure still leaves you with partial results.

## Sample output

```
=== 1. ROUTING ===
router: 'billing' -> BillingAgent
=> Refund issued.

=== 2. HANDOFF ===
handoff: Triage -> Billing (customer reports a double charge)
=> Billing: I see the double charge. Refunding the duplicate now.
=> Billing: Refunds land in 3-5 business days.

=== 3. SUPERVISOR ===
supervisor step 1: -> coder
supervisor step 2: -> reviewer
supervisor step 3: -> coder
supervisor step 4: -> reviewer
supervisor step 5: -> FINISH
=> Shipped after 4 worker calls

=== 4. ORCHESTRATION ===
orchestrator plan: [logs, metrics, traces, deploys]
=> RCA for 'payment-svc latency alert': ... => likely cause: v1.8 deploy; recommend rollback
(4 x 300ms workers finished in ~318ms: parallel)
```

## Going to production

- **Structured decisions:** the classifier, supervisor, and planner should return JSON or tool calls that you validate before dispatching. Don't string-match free text.
- **Context management:** supervisor transcripts grow with every step, so summarize or trim them before each decision.
- **Observability:** emit one OpenTelemetry span per agent call, with the agent name and decision as attributes.
- **Composition:** the patterns combine. A common setup is a router in front, with a supervisor behind one route that uses orchestration for parallel investigation.
