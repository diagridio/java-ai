# diagrid-spring-ai-starter

Spring Boot starter that makes any Spring AI 2.0 `ChatClient.call()` durable by running it as a
Dapr Workflow — put it on the classpath, no other code required.

For *how* the durable advisor attaches (and the "must build from the Spring-managed
`ChatClient.Builder`" rule) and the durability model, see the
[project README](../../README.md) (especially the **Wiring** section) and
[Execution identity](#execution-identity) below. This doc is the short cookbook for defining an
agent correctly, followed by the starter's reference: [Execution identity](#execution-identity),
[Agent registry](#agent-registry) and [Usage analytics](#usage-analytics).

## Defining a durable agent

An "agent" is a `ChatClient`. How you declare it decides (a) whether it's durable and (b) its
workflow name.

**Always build from the injected `ChatClient.Builder`.** `ChatClient.builder(chatModel)` is a static
factory that bypasses Spring AI's customizers, so a client built that way and kept as a field is
**not durable** (silently). A `ChatClient` **bean** is the exception: the starter's bean
post-processor attaches a per-agent durable advisor to every `ChatClient` bean whatever builder
produced it. So "build from the managed builder" and "expose it as a bean" are two independent
ways to be durable — the case that silently is not is a statically built client that is neither.

### Two shapes

**`@Component` wrapping a client** — durable, runs under the generic workflow name:

```java
@Component
class BookingAgent {
  private final ChatClient chat;
  BookingAgent(ChatClient.Builder builder, BookingTools tools) {   // inject the Builder bean
    this.chat = builder.defaultSystem("You book trips.").defaultTools(tools).build();
  }
}
```

**`@Bean ChatClient`** — durable *and* named per agent, `spring-ai.<beanName>.workflow` (the
`.workflow` convention the Diagrid dashboard correlates by):

```java
@Bean
ChatClient bookingAgent(ChatClient.Builder builder, BookingTools tools) {
  return builder.defaultSystem("You book trips.").defaultTools(tools).build();
}
```

**Hybrid** — idiomatic service *and* per-agent naming: declare the `@Bean ChatClient`, then inject
it into a thin service:

```java
@Service
class BookingService {
  private final ChatClient agent;
  BookingService(@Qualifier("bookingAgent") ChatClient agent) { this.agent = agent; }
}
```

### Tools: prefer `@Tool` Spring beans

`@Tool` methods on beans are discovered at startup and re-registered on every boot, so an in-flight
tool call survives a cold worker restart. Tools attached per-client with `.defaultTools(new Foo())`
work on the live path but are **not** re-registered after a crash — a workflow interrupted mid-tool
can't recover that step.

Nuance: a `@Tool` bean is global (offered to every agent); per-agent scoping is done by attaching
tools to a client via `.defaultTools(...)`. The advertised surface is the global `@Tool` beans plus
the client's own tools (client tools win on name collision). So "agent-scoped" and "crash-safe"
partly trade off today.

### Wait-budget timeout and retry

By default each call runs under a fresh random workflow instance id (no dedup,
no content hashing). A call blocks only for `diagrid.spring-ai.completion-timeout`; if that elapses the
workflow keeps running and the call throws `DurableCallTimeoutException` carrying the instance id —
the timeout is a wait budget, not a failure. The id (and workflow name) are echoed on every
successful response — in `ChatClientResponse.context()` and `ChatResponse.getMetadata()` under
`diagrid.spring-ai.instance-id` / `diagrid.spring-ai.workflow-name`, for correlation.

**To recover a timed-out (or crashed) call, schedule under an id you own and repeat the same call**
with that id: a repeat attaches to the existing instance — running → waits, completed → returns the
recorded answer, failed → surfaces the recorded failure. Loop until it returns:

```java
String myId = "checkout-" + orderId;          // an id you own; guard it like a primary key
String answer = null;
while (answer == null) {
  try {
    answer = chat.prompt().user(message)
        .advisors(a -> a.param(DurableAdvisor.INSTANCE_ID_KEY, myId))
        .call().content();                     // first call creates it; repeats attach to it
  } catch (DurableCallTimeoutException e) {
    log.warn("still running as {} — retrying (attaches, doesn't restart)", e.instanceId());
  }
}
```

Because the successful repeat runs the full advisor chain, chat memory records the answer as usual.
(Best-effort: the memory advisor also re-records the user message on the retry, so a failed-then-
retried turn shows the question twice — harmless. The memory save is not yet part of the workflow:
it runs in your app after the workflow returns, so a crash between the two loses the turn from memory.) To re-run a spent id, purge it first via the
injectable `DaprWorkflowClient`: `daprWorkflowClient.purgeWorkflow(myId)`. With a generated id (none
supplied) there's no attach handle — inspect the still-running run via the Diagrid dashboard or
`dapr workflow` CLI using the id from the exception.

> `ChatMemory.CONVERSATION_ID` is unrelated to durability — it is purely Spring AI's chat-memory
> grouping key (see the `diagrid-spring-ai-memory` starter). It does not affect the workflow instance id.

### Registering an inline (non-bean) agent

Auto-registration — like the durable advisor — only sees `ChatClient` **beans**. A client built with
the static `ChatClient.builder(chatModel)`, or held as a field inside a `@Component`, is invisible to
the registry's bean post-processor. Register it exactly the way you'd attach the durable advisor
manually: inject the registry's two beans (`AgentRegistrar`, `AgentRecordFactory`) and add an
`AgentRegisteringAdvisor` carrying the name you want:

```java
@Component
class BookingAgent {
  private final ChatClient chat;

  BookingAgent(ChatModel model, AgentRegistrar registrar, AgentRecordFactory factory) {
    this.chat = ChatClient.builder(model)   // static build → not seen by the registry BPP
        .defaultAdvisors(new AgentRegisteringAdvisor("bookingAgent", registrar, factory))
        .build();
  }
}
```

On first call the agent registers itself, enriched with its live system prompt and advertised tools,
and typed `DurableAgent` when the durability advisor is in its chain (plain `Agent` otherwise).

The manually attached advisor registers on **first call**, not at startup — the eager thin record is
written only for `ChatClient` beans. To make the agent appear before its first call, register a thin
record yourself at startup (pass `durable` explicitly, since there's no call chain to infer it from):

```java
registrar.registerPreservingAuthored(factory.buildThin("bookingAgent", true));
```

Use `registerPreservingAuthored` rather than `register` for a startup write: the thin record has no
system prompt, and `register` overwrites unconditionally, so on a restart it would erase the prompt
the previous run's first call recorded.

The `AgentRegistrar` and `AgentRecordFactory` beans are part of the starter — no separate dependency needed.

## Gotchas

- **`ChatClient.builder(chatModel)` → not durable.** Inject `ChatClient.Builder`, or add the
  `DurableAdvisor` bean manually (`.defaultAdvisors(durableAdvisor)`).
- **Non-bean tools aren't crash-recoverable.** Back tools with `@Tool` beans where mid-call recovery
  matters.
- **Per-agent workflow names + registry need a `ChatClient` bean.** A client built as a field is
  durable but uses the generic workflow name and isn't auto-registered — attach
  `AgentRegisteringAdvisor` manually (see **Registering an inline (non-bean) agent** above).
- **The durable advisor is terminal.** It short-circuits the chain (runs just before the terminal
  `ChatModelCallAdvisor`), so any advisor ordered *after* it never runs — order yours *before* it.
  The library WARNs once about stranded advisors. See the root README's **Wiring** section.

## Execution identity

Every `ChatClient.call()` on the durable path schedules a **new** workflow
instance under a fresh `UUID.randomUUID()`. There is **no** dedup, no content
hashing, and no reattach-by-content: a retried or duplicated call is a new
execution.

**What durability still guarantees**

- **Crash resume.** An in-flight workflow resumes from its history after a worker
  restart; completed activities (finished LLM turns, completed tool calls) are
  never re-executed. This is the core guarantee and is unchanged.

**What it deliberately does not do**

- **Reissue dedup.** If a client retries a call (a double-clicked submit, a
  network retry), it starts a *second* workflow — both run. Idempotency of
  retried side effects is the **tool author's** concern, and the library adds
  **no** dedup of its own: a tool receives only its arguments, so make it
  idempotent on a **business key in those arguments** (e.g. a booking reference,
  or a caller-supplied idempotency token).

**On a wait-budget timeout.** A call blocks only for
`diagrid.spring-ai.completion-timeout`. If that elapses the workflow keeps running
and the call throws a `DurableCallTimeoutException` carrying the instance id — the
timeout is a *wait budget*, not a failure. To collect the result, schedule under
an id **you own** and **repeat the same call** with that id: it re-attaches to the
running instance and returns once ready (see *Choosing your own instance id*
below). With a generated id there is no attach handle, so the run is recovered
out-of-band — inspected (and its output read) via the **Diagrid dashboard** or the
`dapr workflow` CLI using that id. The instance id and workflow name are also
echoed on every **successful** response, in `ChatClientResponse.context()` and
`ChatResponse.getMetadata()` under the keys `diagrid.spring-ai.instance-id` /
`diagrid.spring-ai.workflow-name`, for correlation:

```java
String answer = null;
while (answer == null) {
  try {
    answer = chatClient.prompt().user(msg)
        .advisors(a -> a.param(DurableAdvisor.INSTANCE_ID_KEY, myId))  // an id you own
        .call().content();
  } catch (DurableCallTimeoutException e) {
    log.warn("still running as {} — re-attaching", e.instanceId());    // loop: repeat with myId
  }
}
```

**Choosing your own instance id → retry / recovery (optional).** Omit the id and
each call runs under a fresh random UUID (no dedup). Supply an
id you own and it becomes an **attach handle**: a repeated call with the same id
attaches to the existing instance instead of colliding with it. Set it as an
advisor param; it is echoed back on the response under the same key:

```java
chatClient.prompt().user(msg)
    .advisors(a -> a.param(DurableAdvisor.INSTANCE_ID_KEY, myId))
    .call().content();
```

What a repeated call with the same id does — **same key, same run** (database
semantics):

| The instance is… | The repeated call… |
|------------------|--------------------|
| **running** | waits for it and returns its result |
| **completed** | returns the recorded answer — no re-run |
| **failed / terminated** | surfaces the recorded failure — no re-run (purge the id or use a new one to re-attempt) |
| **absent** (never created, or purged / retention-expired) | runs fresh |

This is how you recover a call that timed out or whose JVM restarted: keep the id,
repeat the same `ChatClient` call, loop until it returns. Because the repeat is a
normal successful call, the **whole advisor chain applies** — chat memory records
the answer, etc. (Best-effort caveat: the memory advisor's request half also runs
on the retry, so the user message appears twice around a failure — question,
question, answer. Harmless to the model; app-level idempotency is the app's
concern. The memory save runs in your app after the workflow returns, not inside
it, so a crash between the two loses that turn from memory — see
[Chat memory](../../README.md#chat-memory).)

Supplied ids are **bearer handles**: anyone who presents the id attaches to the run
(and reads its result). A caller-supplied id may be guessable, unlike a random
UUID — so an app that exposes a retry endpoint should guard the id like a primary
key. To re-run a spent id, purge it first via the injectable `DaprWorkflowClient`:

```java
daprWorkflowClient.purgeWorkflow(myId);  // then a fresh call with myId runs anew
```

> **On the contract.** The default (generated id) is a fresh id per run with no
> reissue dedup. The caller-supplied-id attach is a small, deliberate superset for
> recovery — and an interim one: these semantics are expected to move into the Dapr
> runtime, so the library adds **no** new contract for them (no metadata keys, flags,
> or policies — just a repeated client call).

### Configuration

Core durability properties (the `registry` sub-namespace has its own table under
[Agent registry](#agent-registry); `retry` and `memory` are in the
[project README](../../README.md)):

| Property | Default | Meaning |
|----------|---------|---------|
| `diagrid.spring-ai.enabled` | `true` | make `ChatClient` calls durable at all |
| `diagrid.spring-ai.completion-timeout` | `5m` | how long a call blocks on its workflow; if it elapses the call throws `DurableCallTimeoutException` while the workflow keeps running — inspect/recover it via Dapr tooling using the instance id (see above) |
| `diagrid.spring-ai.max-iterations` | `20` | hard cap on LLM turns per call; the workflow fails if the model still requests tools past it (guards against a runaway tool loop — stock Spring AI's loop is unbounded) |

By default each call runs under its own fresh instance id, so there is nothing to
configure about dedup — there is none. A retry under a
generated id is a new execution; make tool side effects idempotent on a business
key (see the *Reissue dedup* note above). A retry under an id **you** supply attaches to the
existing run instead — the recovery contract in *Choosing your own instance id*
above.

## Agent registry

The starter publishes each agent to a Dapr state store so tooling like the
Diagrid dashboard and other Dapr Agents can discover it. This is built into
`diagrid-spring-ai-starter` (no separate dependency) and on by default — it works
with no code changes; set `diagrid.spring-ai.registry.enabled=false` to turn it off.

Each `ChatClient` **bean** is registered in two steps: a **thin record**
(name, app id, model) is written **at startup** so the agent shows up
immediately, and on its **first call** the record is **enriched** with the live
system prompt and the tools actually advertised. Capturing the prompt/tools from
a real call (rather than guessing at startup) keeps the record accurate without
reflecting into Spring AI internals. A restart re-runs the thin write, but it
carries the authored fields (`system_prompt`, `instructions`, `role`, `goal`)
over from the stored record, so a prompt an earlier call recorded is not erased;
everything else — timestamp, model, tools, workflow name — is refreshed from the
new record. The record uses the canonical `dapr-agents`
format — a per-agent key `agents:{team}:{name}` plus a team index
`agents:{team}:_index`. The `type` is `DurableAgent` when the agent runs under
the durability layer (the durable ChatClient advisor is on its chain), otherwise
`Agent` — so a Dapr-backed agent shows up as such in the registry. A durable
agent's record also carries `agent.metadata.workflow_name` (e.g.
`spring-ai.weatherAssistant.workflow`), the explicit key tooling uses to
correlate the agent with its workflows.

Configure under `diagrid.spring-ai.registry`:

| Property | Default | Meaning |
|---|---|---|
| `diagrid.spring-ai.registry.enabled` | `true` | register agents at all |
| `diagrid.spring-ai.registry.statestore` | `agent-registry` | state store holding the registry — provided by a Diagrid project |
| `diagrid.spring-ai.registry.team` | `default` | namespaces the registry keys |
| `diagrid.spring-ai.registry.app-id` | `spring.application.name`, else `spring-ai-app` | app id recorded on each agent — **set it explicitly** (see note) |

> **`app-id` must match your workload's ID** (in Diagrid, the ID the workload runs under, which
> the CLI sets with `-a/--id` — `--app-id` is deprecated; on self-hosted Dapr, the sidecar's
> `--app-id`), because tooling
> correlates an agent to its app and workflows by it. There is no reliable way to read the app
> id from inside the app, so it defaults to `spring.application.name` purely as a convenience for
> apps that name the two the same — if yours differ, set `diagrid.spring-ai.registry.app-id` explicitly.

> **The registry state store must use `keyPrefix: none`.** Otherwise Dapr's default
> (`keyPrefix: appid`) prepends `<appId>||` to every key, siloing the registry per app so other
> Dapr Agents can't discover it under the shared `agents:{team}:*` namespace. Diagrid's built-in
> `agent-registry` component (the default) is already configured this way; on self-hosted Dapr,
> create a dedicated component for it — do **not** reuse your durability/workflow store (that one is
> app-scoped with `actorStateStore: true`):
>
> ```yaml
> apiVersion: dapr.io/v1alpha1
> kind: Component
> metadata:
>   name: agent-registry
> spec:
>   type: state.redis
>   version: v1
>   metadata:
>     - name: redisHost
>       value: localhost:6379
>     - name: keyPrefix
>       value: none
> ```

### Identity and limitations

An agent's name is the **`ChatClient` bean name**. This is deliberate (no
annotations, no stack inspection), and it has limits worth knowing:

- **Only ChatClients that are Spring beans are registered.** A `ChatClient`
  built inline inside a service (not exposed as a bean) is invisible to the
  registry — expose it as a `@Bean` to give it an identity.
- **The name is the bean name**, so name your beans meaningfully
  (`weatherAssistant`, `itineraryFormatter`).
- **A single shared `ChatClient` bean is one agent**, even if used for several
  logical roles.
- **The system prompt and request-scoped tools are filled on first call**, not at
  startup — an agent is present from boot but its prompt and per-agent
  (`.defaultTools(...)`) tools appear only after it is used. A durable agent's
  global `@Tool` beans, which it advertises to every call, are listed from startup
  (they're known then); a request-scoped tool wins over a same-named global.
- **An edited system prompt stays stale until the agent's next call.** Because the
  startup write preserves the stored prompt rather than re-reading it, changing
  `defaultSystem(...)` and restarting keeps showing the previous prompt. The next
  call overwrites it. This is the trade for not reading `ChatClient` internals at
  startup: a restart cannot lose the prompt, but it cannot refresh it either.
- **A resumed workflow does not re-register.** Recovery after a crash runs on the
  workflow worker, with no `ChatClient` call, so nothing enriches the record from
  there.
- **Only `.call()` is covered**, not `.stream()`.
- A registry write never breaks a call: failures are logged and swallowed.

## Usage analytics

The starter reports anonymous usage events to two services, [Scarf](https://scarf.sh) and
[Reo](https://www.reo.dev). Maven Central publishes aggregate download counts only, so these events
show which package versions run on which platforms. Both services derive coarse company and
location information from the request IP. How they handle that data is described in
[Scarf's privacy policy](https://about.scarf.sh/privacy-policy) and
[Reo's privacy policy](https://www.reo.dev/privacy-policy).

The starter sends one event to each service when the durable `ChatClient` auto-configuration
activates, once per package per process. Because it is one event per process, a Kubernetes
deployment produces one event per replica per restart: the numbers count process starts, not
deployments or users.

**What is sent:** the package name and version, the operating system, architecture and JVM
version, the agent framework and the installed version of its library, and `kind=agent`. Nothing
else: no application data, configuration, app IDs, prompts, hostnames or file paths.

| | Scarf | Reo |
|---|---|---|
| Fields | `package`, `version`, `os`, `arch`, `java_version`, `target`, `ci`, `kind`, `framework`, `framework_version` | `activity_type=maven_runtime`, `product`, `version`, `jvm`, `platform`, `arch`, `kind`, `framework`, `framework_version` |
| `target` and `ci` | sent | not sent |

`target` says whether the process points at Diagrid or at a plain Dapr sidecar. `ci` says whether
a CI variable is set.

**When Reo is skipped:** Reo is not contacted from Kubernetes, from CI, or when the application
points at Diagrid. Scarf is still contacted in those cases, so the two services report different
totals. Reo is skipped when any of these is true:

- you opt out (see below)
- `KUBERNETES_SERVICE_HOST` is set
- the Dapr gRPC or HTTP endpoint is a host under `diagrid.io`, or a Dapr API token is set. The
  starter reads these from the `DAPR_GRPC_ENDPOINT`, `DAPR_HTTP_ENDPOINT` and `DAPR_API_TOKEN`
  environment variables and from Spring configuration, including the Dapr Spring Boot starter's
  `dapr.client.grpc-endpoint`, `dapr.client.http-endpoint` and `dapr.client.api-token` properties
- a Dapr endpoint is set but can't be parsed
- a CI variable is set, such as `CI`, `GITHUB_ACTIONS` or `GITLAB_CI`

**It never gets in the way:** each request is dispatched asynchronously on a background daemon
thread with a one second timeout, every failure is swallowed, and the calling thread never waits.
Blocked egress and air-gapped clusters behave normally. Nothing is written to your application's
output; a `DEBUG` line on the `io.diagrid.springai.durable.boot.UsageAnalytics` logger records
whether each event was sent, skipped, or failed, for operators who want to confirm an opt-out.

To opt out of both services, set the Spring property, which removes the reporting bean and works
per profile:

```yaml
diagrid:
  spring-ai:
    analytics:
      enabled: false
```

Or set any of these environment variables to `1`, `true`, `yes`, or `on` (case-insensitive) before
starting your application:

```bash
export DO_NOT_TRACK=1
# or
export SCARF_NO_ANALYTICS=1
# or
export DIAGRID_NO_ANALYTICS=1
```

Either switch alone is enough. A value of `0`, `false`, or an empty string does not opt out. The
endpoints are fixed at build time and are not configurable.
