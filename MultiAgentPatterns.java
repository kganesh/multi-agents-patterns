import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Four multi-agent orchestration patterns in plain Java 21.
 * Run:  java MultiAgentPatterns.java
 *
 * Every "LLM call" here is a lambda stub, so the control flow is what you see.
 * In real code, back Llm with Spring AI ChatClient, LangChain4j, or the Bedrock SDK.
 */
public class MultiAgentPatterns {

    // ---------------------------------------------------------------------------------
    // Shared building blocks
    // ---------------------------------------------------------------------------------

    /** Stand-in for a model call: system prompt + input -> text. */
    interface Llm { String chat(String systemPrompt, String input); }

    /** An agent is a system prompt bound to a model (plus tools, in real life). */
    record Agent(String name, String systemPrompt, Llm llm) {
        String run(String input) {
            log("  [" + name + "] <- " + input);
            return llm.chat(systemPrompt, input);
        }
    }

    static void log(String s) { System.out.println(s); }

    // =================================================================================
    // 1. ROUTING
    //    One classification call picks ONE specialist. The router never sees the
    //    answer and keeps no state: a single dispatch with no loop.
    //    Similar to an API gateway or a Spring DispatcherServlet whose route
    //    table is chosen by a model instead of a URL pattern.
    // =================================================================================
    static final class Router {
        private final Llm classifier;
        private final Map<String, Agent> routes;
        private final Agent fallback;

        Router(Llm classifier, Map<String, Agent> routes, Agent fallback) {
            this.classifier = classifier; this.routes = routes; this.fallback = fallback;
        }

        String handle(String request) {
            String label = classifier.chat(
                    "Classify the request as one of " + routes.keySet() + ". Reply with the label only.",
                    request).trim().toLowerCase();
            Agent target = routes.getOrDefault(label, fallback);   // always have a fallback
            log("router: '" + label + "' -> " + target.name());
            return target.run(request);
        }
    }

    // =================================================================================
    // 2. HANDOFF
    //    The active agent can transfer CONTROL of the conversation to a peer.
    //    No central coordinator: the new agent answers the user directly and
    //    stays active for the following user turns. Like transferring a support call.
    // =================================================================================
    sealed interface Turn permits Reply, Handoff {}
    record Reply(String text) implements Turn {}
    record Handoff(String to, String note) implements Turn {}   // in an LLM: a "transfer_to_X" tool call

    interface HandoffAgent { String name(); Turn respond(String userMsg, List<String> history); }

    static final class Conversation {
        private final Map<String, HandoffAgent> agents;
        private final List<String> history = new ArrayList<>();
        private HandoffAgent active;                             // <- the state that defines handoff

        Conversation(Map<String, HandoffAgent> agents, String entry) {
            this.agents = agents; this.active = agents.get(entry);
        }

        String send(String userMsg) {
            history.add("user: " + userMsg);
            for (int hops = 0; hops < 3; hops++) {               // guard against ping-pong
                switch (active.respond(userMsg, history)) {
                    case Reply r -> {
                        history.add(active.name() + ": " + r.text());
                        return active.name() + ": " + r.text();
                    }
                    case Handoff h -> {
                        log("handoff: " + active.name() + " -> " + h.to() + " (" + h.note() + ")");
                        history.add("[handoff note] " + h.note());  // context travels with control
                        active = agents.get(h.to());
                    }
                }
            }
            throw new IllegalStateException("too many handoffs");
        }
    }

    // =================================================================================
    // 3. SUPERVISOR
    //    A central agent runs a LOOP: pick a worker, delegate, read the result, decide
    //    again, until it says FINISH. Workers always report back to the supervisor
    //    and never talk to each other. The path is decided at runtime from results.
    // =================================================================================
    record Decision(String next, String instruction) {}          // next == "FINISH" ends the loop

    interface SupervisorBrain { Decision decide(String task, List<String> transcript); }

    static String supervise(String task, SupervisorBrain brain, Map<String, Agent> workers, int maxSteps) {
        List<String> transcript = new ArrayList<>();
        for (int step = 1; step <= maxSteps; step++) {
            Decision d = brain.decide(task, transcript);
            log("supervisor step " + step + ": -> " + d.next());
            if (d.next().equals("FINISH")) return d.instruction();
            String out = workers.get(d.next()).run(d.instruction());
            transcript.add(d.next() + ": " + out);
        }
        return "Stopped at max steps. Partial: " + transcript;   // budget = circuit breaker
    }

    // =================================================================================
    // 4. ORCHESTRATION (orchestrator-workers / scatter-gather)
    //    Plan ONCE up front, fan out independent subtasks IN PARALLEL, then
    //    synthesize. It is a map-reduce or a saga coordinator: the plan is
    //    fixed before execution starts, unlike the supervisor's loop.
    // =================================================================================
    record Subtask(String worker, String input) {}

    static String orchestrate(String goal,
                              Function<String, List<Subtask>> planner,
                              Map<String, Agent> workers,
                              BiFunction<String, List<String>, String> synthesizer) {
        List<Subtask> plan = planner.apply(goal);
        log("orchestrator plan: " + plan.stream().map(Subtask::worker).toList());

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<String>> futures = plan.stream()
                    .map(st -> CompletableFuture
                            .supplyAsync(() -> workers.get(st.worker()).run(st.input()), exec)
                            .orTimeout(30, TimeUnit.SECONDS)
                            .exceptionally(e -> st.worker() + " FAILED: " + e.getMessage()))  // partial results OK
                    .toList();
            List<String> results = futures.stream().map(CompletableFuture::join).toList();
            return synthesizer.apply(goal, results);
        }
    }

    // =================================================================================
    // Demo
    // =================================================================================
    public static void main(String[] args) {

        // ---- 1. Routing ---------------------------------------------------------
        log("\n=== 1. ROUTING ===");
        Llm classifier = (sys, in) ->
                in.contains("refund") ? "billing" : in.contains("error") ? "tech" : "unknown";
        var router = new Router(classifier,
                Map.of("billing", new Agent("BillingAgent", "You handle billing.", (s, in) -> "Refund issued."),
                       "tech",    new Agent("TechAgent",    "You debug issues.",   (s, in) -> "Clear your cache.")),
                new Agent("GeneralAgent", "General help.", (s, in) -> "Let me help with that."));
        log("=> " + router.handle("I want a refund for order 42"));
        log("=> " + router.handle("I get error 500 on login"));

        // ---- 2. Handoff ---------------------------------------------------------
        log("\n=== 2. HANDOFF ===");
        HandoffAgent triage = new HandoffAgent() {
            public String name() { return "Triage"; }
            public Turn respond(String msg, List<String> h) {
                return msg.contains("charged")
                        ? new Handoff("Billing", "customer reports a double charge")
                        : new Reply("How can I help?");
            }
        };
        HandoffAgent billing = new HandoffAgent() {
            public String name() { return "Billing"; }
            public Turn respond(String msg, List<String> h) {
                if (msg.contains("password")) return new Handoff("Triage", "not a billing issue");
                return new Reply(msg.contains("charged")              // first turn after handoff
                        ? "I see the " + (h.stream().anyMatch(x -> x.contains("double charge"))
                                ? "double charge" : "charge") + ". Refunding the duplicate now."
                        : "Refunds land in 3-5 business days.");
            }
        };
        var convo = new Conversation(Map.of("Triage", triage, "Billing", billing), "Triage");
        log("=> " + convo.send("I was charged twice"));
        log("=> " + convo.send("Thanks, how long will it take?"));   // goes straight to Billing: no re-triage

        // ---- 3. Supervisor ------------------------------------------------------
        log("\n=== 3. SUPERVISOR ===");
        Map<String, Agent> team = Map.of(
                "coder", new Agent("Coder", "Write code.", (s, in) ->
                        in.contains("null check") ? "v2: added null check" : "v1: parse(input)"),
                "reviewer", new Agent("Reviewer", "Review code.", (s, in) ->
                        in.contains("v2") ? "APPROVE" : "REJECT: missing null check"));
        SupervisorBrain brain = (task, t) -> {                  // an LLM call in real life
            if (t.isEmpty()) return new Decision("coder", task);
            String last = t.get(t.size() - 1);
            if (last.startsWith("coder")) return new Decision("reviewer", last);
            if (last.contains("REJECT")) return new Decision("coder", task + "; fix: null check");
            return new Decision("FINISH", "Shipped after " + t.size() + " worker calls");
        };
        log("=> " + supervise("Implement parseConfig()", brain, team, 6));

        // ---- 4. Orchestration ---------------------------------------------------
        log("\n=== 4. ORCHESTRATION ===");
        Map<String, Agent> sre = Map.of(
                "logs",    new Agent("LogsAgent",    "Query Splunk.",     (s, in) -> sleepThen("logs: NPE spike in payment-svc at 10:02")),
                "metrics", new Agent("MetricsAgent", "Query Prometheus.", (s, in) -> sleepThen("metrics: p99 latency 4x since 10:01")),
                "traces",  new Agent("TracesAgent",  "Query OTel traces.", (s, in) -> sleepThen("traces: slow span in db.pool.acquire")),
                "deploys", new Agent("DeployAgent",  "Check deploys.",    (s, in) -> sleepThen("deploys: payment-svc v1.8 rolled out 10:00")));
        Function<String, List<Subtask>> planner = goal -> List.of(   // an LLM call in real life
                new Subtask("logs", goal), new Subtask("metrics", goal),
                new Subtask("traces", goal), new Subtask("deploys", goal));
        BiFunction<String, List<String>, String> synthesizer = (goal, results) ->
                "RCA for '" + goal + "':\n   " + String.join("\n   ", results)
                        + "\n   => likely cause: v1.8 deploy; recommend rollback";
        long t0 = System.currentTimeMillis();
        log("=> " + orchestrate("payment-svc latency alert", planner, sre, synthesizer));
        log("(4 x 300ms workers finished in ~" + (System.currentTimeMillis() - t0) + "ms: parallel)");
    }

    static String sleepThen(String s) {
        try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return s;
    }
}
