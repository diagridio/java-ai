# java-ai

[![build](https://github.com/diagridio/java-ai/actions/workflows/build.yml/badge.svg)](https://github.com/diagridio/java-ai/actions/workflows/build.yml)

Durable AI integrations for Java, built for [Diagrid Catalyst](https://docs.diagrid.io).

> **Status:** Early development. APIs and module layout are not yet stable.

## What's here

The first integration is **Spring AI durability**: making Spring AI
`ChatClient` calls durable across JVM restarts by running them on the Catalyst
runtime, which executes them as
[Dapr Workflows](https://docs.dapr.io/developing-applications/building-blocks/workflow/).

An LLM call (and any tool calls it triggers) becomes a workflow whose progress
is persisted step by step. If the process crashes mid-conversation, the runtime
detects the failure and the workflow resumes from the last completed step
instead of replaying the whole interaction or losing it.

Catalyst is the runtime this is built for, and nothing runs alongside your app.
The library also works against a self-hosted Dapr sidecar with the workflow
building block enabled, which is called out wherever setup differs.

## Getting started

Two things make an existing Spring AI app durable, and neither one is a change to
your agent's logic.

**1. Add the Spring Boot starter.** It makes every Spring-managed
`ChatClient.call()` durable with no application-code changes:

```xml
<dependency>
  <groupId>io.diagrid</groupId>
  <artifactId>diagrid-spring-ai-starter</artifactId>
  <version>0.2.0</version>
</dependency>
```

**2. Point the app at a Catalyst project.** Catalyst keeps the execution record,
watches the run, and recovers it, so there is nothing to install next to your
app. See the
[Spring AI integration docs](https://docs.diagrid.io/develop/agents/spring-ai/)
for project setup and connection details, or the
[Spring AI quickstart](https://docs.diagrid.io/getting-started/quickstarts/ai-agents/?agentframework=spring-ai)
to run a working agent end to end first.

The other modules are optional and independent — add whichever you need (same
`io.diagrid` group and version):

| Artifact | What it adds |
|---|---|
| `diagrid-spring-ai-starter` | durable `ChatClient` (every call run as a workflow) plus agent-registry auto-publishing — the one you usually want |
| `diagrid-spring-ai-memory` | chat memory stored durably in a state store (the save after a turn is not yet part of the workflow — see [Chat memory](#chat-memory)) |
| `diagrid-spring-ai-conversation` | a `ChatModel` that calls LLMs through the Dapr Conversation API |

All are on Maven Central under the `io.diagrid` group, at the latest release **0.2.0** (`main`
develops an unpublished `-SNAPSHOT`, so don't take the version from
[`diagrid-spring-ai/pom.xml`](diagrid-spring-ai/pom.xml)). On Catalyst, check that the state
stores the registry and memory modules expect actually exist in your project
(`diagrid component list`) — the `agent-*` components are provisioned for some projects and not
others, and you can point the modules at any store that does exist. On self-hosted Dapr you run a
sidecar with the workflow building block enabled and create those components yourself — see
[Requirements](#requirements) for JDK and runtime notes.

## Wiring: build from the Spring-managed `ChatClient.Builder`

Durability is applied by a Spring AI `CallAdvisor` that the starter attaches via a
`ChatClientCustomizer`, and Spring AI runs customizers **only on the
auto-configured `ChatClient.Builder` bean**. So *how* you build a `ChatClient`
decides whether it's durable:

- ✅ **Inject `ChatClient.Builder`** (the Spring-managed one) and build from it —
  the durable advisor is already on it:
  ```java
  @Component
  class WeatherAgent {
    private final ChatClient client;
    WeatherAgent(ChatClient.Builder builder) {          // managed → customized
      this.client = builder.defaultSystem("...").build();
    }
  }
  ```
- ❌ **`ChatClient.builder(chatModel)` held as a field inside a component** builds a
  *fresh, unmanaged* builder — the customizer never runs, so that client is
  **silently not durable**. Same for any client you build straight from an injected
  `ChatModel` and keep to yourself.
  (Exception worth knowing: if you expose the result as a `ChatClient` **bean**, the
  starter's bean post-processor attaches a per-agent durable advisor to it regardless of
  which builder produced it — see the per-agent note below. It is the *non-bean*
  statically built client that loses durability.)

**Multiple clients in one component** (e.g. a reflection agent with generate +
critique clients): inject the managed builder and `clone()` it per client — each
clone keeps the advisor:

```java
ReflectionAgent(ChatClient.Builder builder) {
  this.generate = builder.clone().defaultSystem("...generate...").build();
  this.critique = builder.clone().defaultSystem("...critique...").build();
}
```

**Or attach the advisor manually** — the `DurableAdvisor` is an injectable bean, so
if you must use `ChatClient.builder(chatModel)`, add it yourself:

```java
ReflectionAgent(ChatModel model, DurableAdvisor durable) {
  this.generate = ChatClient.builder(model).defaultAdvisors(durable).build();
}
```

> **Per-agent workflow names and agent-registry registration need a `ChatClient`
> _bean_.** The steps above make a client *durable*, but per-agent workflow names
> (`spring-ai.<name>.workflow`) and registry entries come from bean
> post-processors that only see `ChatClient` **beans**. A client built as a field
> inside a component is durable but uses the **generic** workflow name and isn't
> registered. To get per-agent naming + registration, expose each `ChatClient` as
> its own `@Bean` (the bean name becomes the agent name).

**The durable advisor is terminal.** It replaces the model call, so it does *not*
call the rest of the advisor chain — it runs at `LOWEST_PRECEDENCE - 1` (just
before Spring AI's terminal `ChatModelCallAdvisor`) and short-circuits there. Your
own advisors that need to run must be ordered *before* it (a lower order / higher
precedence); an advisor ordered *after* it will never run. The library logs a
one-time WARN naming any stranded advisors it finds. Request-observing advisors
(memory, RAG, logging) already sit earlier by default and are unaffected.

See **[`diagrid-spring-ai-starter/README.md`](diagrid-spring-ai/diagrid-spring-ai-starter/README.md)** for a
short cookbook on defining agents — the two shapes (`@Component` vs `@Bean`), the hybrid pattern,
tool crash-safety, and the wait-budget timeout behaviour.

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
[Chat memory](#chat-memory).)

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

Core durability properties (the `retry`, `registry`, and `memory` sub-namespaces
have their own tables in the sections below):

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

## Workflow names: per agent, one orchestrator

A single generic orchestrator runs every call, but it is registered under
**multiple names**, all sharing the shape `spring-ai.….workflow`:
**for each `ChatClient` bean, a per-agent name** `spring-ai.<bean>.workflow`
(so a bean named `weatherAssistant` runs under
`spring-ai.weatherAssistant.workflow`), **plus a generic fallback**
`spring-ai.workflow` for `ChatClient`s built inline (not beans). The
`.workflow` suffix is what lets tooling like the Diagrid dashboard correlate an
agent to its workflows.

This stays zero-code: the names come from your bean names, discovered at startup
(durabletask requires every workflow name to be registered before it can be
scheduled, which the auto-configuration does from the ChatClient bean
definitions). The workflow name is a readable grouping label only — **each call
still runs under its own fresh random instance id** (no dedup by id or content),
so the name never affects execution identity.

## Tools and crash recovery

Tools are dispatched as workflow activities, so a completed tool call is never
re-executed on replay. How a tool is registered determines whether an
**in-flight** tool call survives a cold restart:

- **`@Tool` methods on Spring beans** — discovered at startup, so they are
  re-registered every time the app boots. A workflow interrupted mid-tool
  resumes and runs the tool normally after a restart. **Use these for tools
  whose in-flight calls must be crash-recoverable.**
- **Request-scoped tools** attached per-`ChatClient` via
  `.defaultTools(new MyTools())` / `.tools(...)` — advertised per-agent and
  executed correctly on the live path, but the callback is registered in memory at
  call time, not at startup. (Per-agent is the *advertised* surface only —
  execution resolves by bare name in a process-wide registry; see below.) If the
  JVM crashes *after* the model requests such a tool but *before* that tool
  activity completes, the resumed workflow cannot find the callback and that
  instance fails; the registry repopulates on the next call to the agent, so
  new calls keep working. For full mid-workflow recovery, back the tool with a
  `@Tool` bean.

This is a property of executable code not being serializable — Dapr persists
workflow state, not the tool's implementation. Note that retries (below) don't
rescue this case: a request-scoped tool whose callback is gone after a cold
restart will exhaust its attempts and then fail the workflow.

**Tool names share one namespace.** Execution resolves a tool by *bare name* in a
process-wide registry, last-write-wins — so tools must be **stateless** and
**app-uniquely named**. That last-write-wins re-registration is a feature, not a
bug: a request-scoped tool works across replicas precisely because every replica
that serves the agent re-registers the same stateless callback, so wherever Dapr
dispatches the activity a correct copy is present. The flip side is that if two
*different* tools are registered under one name, the later silently shadows the
earlier for everyone — so the registry now logs a **one-time WARN per name** when a
name is registered with a different definition (description/schema), pointing at
the fix (unique names, e.g. a per-agent prefix). Behavior is unchanged
(last-write-wins); it's just no longer silent. What can't be detected — and so
stays unsupported — is a tool that captures **per-request state** in its closure:
two such registrations look identical to a safe stateless one, and under
concurrency a workflow may run the wrong closure. (For what's *advertised* to the
model, a request-scoped tool correctly overrides a same-named global one for that
call.)

## Observability

A caller's trace shows the durable call, and the LLM/tool activity spans nest
under the **originating request's** trace — even though the activities execute on
worker threads (possibly another replica). The trace context is propagated
through the workflow input and restored activity-side, done here with Micrometer.
Three layers join up:

1. **Caller side** — the advisor wraps the blocking schedule+wait in a Micrometer
   `Observation` named `diagrid.springai.durable.call` (tags: `workflow_name`,
   `outcome` = `completed | timeout | failed`, and the `instance_id`), and it
   echoes the instance id + workflow name onto the response
   (`ChatClientResponse.context()` and `ChatResponse.getMetadata()`, keys
   `diagrid.spring-ai.instance-id` / `diagrid.spring-ai.workflow-name`).
2. **Activity side** — the W3C trace context captured inside that observation is
   carried in the workflow input and restored around each activity, which runs
   under a child span (`diagrid.springai.llm.invoke` / `diagrid.springai.tool.invoke`).
   With the context restored, **Spring AI's own ChatModel `gen_ai` spans/metrics
   parent correctly for free** — that's the main payoff; we don't duplicate what
   Spring AI already records about the model call. (Spans are created only on the
   caller thread and inside activities — never in the orchestrator, whose replays
   would otherwise re-emit them.)
3. **Sidecar workflow tracing** — when an `ObservationRegistry` is present, the
   starter auto-configures Dapr's observed workflow client
   (`ObservationDaprWorkflowClient`, from `dapr-spring-boot-observation`), which
   propagates the caller's trace context to the sidecar at schedule time. The
   sidecar's `durabletask` workflow spans then join the caller's trace rather than
   forming a separate one (requires dapr-sdk-workflows ≥ 1.18 and a sidecar that
   honors the propagated context; otherwise they still correlate by instance id).
4. **Log correlation** — each activity puts the instance id (and, for a tool, the
   tool name) into SLF4J **MDC** for the duration of the call, so logs line up by
   run regardless of any tracing backend.

**No tracing backend configured ⇒ everything no-ops** — zero overhead beyond a
null check (the core defines a tiny `DurableTracing` SPI with a no-op default;
the Micrometer implementation ships in the starter as an *optional* dependency,
activated only when a tracing bridge is present; the observed workflow client
records nothing until a tracing handler is on the `ObservationRegistry`). **MDC
correlation works regardless.** There are no configuration properties: presence
of the `ObservationRegistry` / `Tracer` beans is the switch.

## Retries

The model call and each tool call run as workflow activities, and a transient
failure (a provider rate limit, a network blip) is retried by the Dapr runtime
instead of failing the whole workflow. Retries are **on by default** with
exponential backoff; configure or disable them under `diagrid.spring-ai.retry`:

| Property | Default | Meaning |
|---|---|---|
| `diagrid.spring-ai.retry.enabled` | `true` | retry activities at all |
| `diagrid.spring-ai.retry.max-attempts` | `3` | total attempts, including the first |
| `diagrid.spring-ai.retry.first-interval` | `1s` | delay before the first retry |
| `diagrid.spring-ai.retry.backoff-coefficient` | `2.0` | interval multiplier per attempt |
| `diagrid.spring-ai.retry.max-interval` | `30s` | cap on the growing retry interval |

The policy applies equally to the LLM and tool activities and is fixed at
startup, so it stays constant across workflow replays. Retries are bounded by
`max-attempts`, so a genuinely failing call still fails — just after a few tries.

## Model options

Across the durable boundary, chat options are reconstructed from the model's
default options plus the **portable** `ChatOptions` fields captured from the
call: `model`, `temperature`, `maxTokens`, `topP`, `topK`, `stopSequences`,
`frequencyPenalty`, `presencePenalty`. Provider-specific options (e.g. Ollama's
`numCtx`) are only preserved when set as **model defaults** (e.g. in
`application.yml`), not when passed per call — so set provider-specific tuning as
a default rather than on an individual request.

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
| `diagrid.spring-ai.registry.statestore` | `agent-registry` | state store holding the registry — provided by a Catalyst project |
| `diagrid.spring-ai.registry.team` | `default` | namespaces the registry keys |
| `diagrid.spring-ai.registry.app-id` | `spring.application.name`, else `spring-ai-app` | app id recorded on each agent — **set it explicitly** (see note) |

> **`app-id` must match your workload's ID** (in Catalyst, the ID the workload runs under, which
> the CLI sets with `-a/--id` — `--app-id` is deprecated; on self-hosted Dapr, the sidecar's
> `--app-id`), because tooling
> correlates an agent to its app and workflows by it. There is no reliable way to read the app
> id from inside the app, so it defaults to `spring.application.name` purely as a convenience for
> apps that name the two the same — if yours differ, set `diagrid.spring-ai.registry.app-id` explicitly.

> **The registry state store must use `keyPrefix: none`.** Otherwise Dapr's default
> (`keyPrefix: appid`) prepends `<appId>||` to every key, siloing the registry per app so other
> Dapr Agents can't discover it under the shared `agents:{team}:*` namespace. Catalyst's built-in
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

## Chat memory

The `diagrid-spring-ai-memory` module (separate dependency) backs Spring AI's chat
memory with a Dapr state store, so stored conversation history survives restarts
and is shared across replicas.

> **What is durable, and what is not yet.** History that has been saved is durable.
> The save after a turn is **not yet part of the workflow**: Spring AI's memory
> advisor writes the turn from the calling app, after the durable workflow has
> returned. A crash after the workflow finishes and before that save loses the
> turn from memory, and retrying the turn stores the user message twice. Moving
> the save into the workflow is planned.

It provides a `ChatMemoryRepository` (registered *before* Spring AI's default)
that persists each conversation's messages to a Dapr state store keyed by
conversation id; Spring AI's `MessageWindowChatMemory` uses it transparently.
Configure under `diagrid.spring-ai.memory`:

| Property | Default | Meaning |
|---|---|---|
| `diagrid.spring-ai.memory.enabled` | `true` | persist chat memory in a state store |
| `diagrid.spring-ai.memory.statestore` | `agent-memory` | state store holding the history — provided by a Catalyst project; create it yourself on self-hosted Dapr |
| `diagrid.spring-ai.memory.agent-name` | `default` | key namespace (see below) |

Notes:

- You still opt into chat memory the usual Spring AI way (a memory advisor on
  your `ChatClient`); this module only makes its storage durable — no code change
  beyond that. The advisor still does the save, in your app, outside the workflow.
- Keys use the Dapr Agents format **`{agent-name}:_memory_{conversationId}`**
  (agent-name spaces → dashes, whole key lowercased), so records interoperate with
  Dapr Agents' memory layout. Set `agent-name` to a specific agent if you want to
  match it; our `ChatMemoryRepository` is shared across agents, so it's an
  app-level namespace (default `default`).
- Only conversational turns (user/assistant/system) are persisted, as
  `{type, text}`; tool messages are not.
- A user-supplied `ChatMemoryRepository` bean takes precedence.
- **One writer per conversation id.** `MessageWindowChatMemory` does
  read-modify-write, so two concurrent turns on the same conversation id would
  otherwise silently drop one. The save uses optimistic concurrency (etag): a
  conflicting write is **rejected** with a `ConcurrentConversationModificationException`
  rather than merged — merging two windows generated without seeing each other
  would fabricate a false history, so a conflict is treated as a usage error
  (double-submit, missing sticky routing, two agents sharing an id). This is
  deliberately fail-loud, unlike the registry's best-effort log-and-swallow —
  memory is user data. The caller handles a rejected save by retrying the turn
  (a fresh durable execution — there is no reissue dedup), which re-reads the
  now-current etag. The etag guards every turn after the first; a first write has
  no etag yet, so two *simultaneous first turns* on a brand-new conversation id can
  still race (store-dependent).

## Conversation API

The `diagrid-spring-ai-conversation` module (separate dependency, independent of
durability) provides a Spring AI `ChatModel` whose LLM calls go through the
Dapr sidecar's [Conversation API](https://docs.dapr.io/developing-applications/building-blocks/conversation/)
instead of a provider SDK — swap providers by component configuration, keep
provider SDKs and API keys out of the app, and get sidecar features like PII
scrubbing for free. Tool calling is supported (definitions advertised, tool
calls returned — never executed in-model, so it composes with the durable
path); the API is text-only and non-streaming. Configure under
`diagrid.spring-ai.conversation`:

| Property | Default | Meaning |
|---|---|---|
| `diagrid.spring-ai.conversation.component` | — (**required**) | Dapr conversation component routing LLM traffic |
| `diagrid.spring-ai.conversation.context-id` | — | conversation session id handed to the sidecar |
| `diagrid.spring-ai.conversation.scrub-pii` | `false` | sidecar obfuscates PII in inputs and outputs |
| `diagrid.spring-ai.conversation.temperature` | — | default sampling temperature |

Model selection follows Spring AI's provider-starter convention: the model
registers unless `spring.ai.model.chat` selects another provider (set it to
`dapr` to pick this one explicitly, `none` to disable all chat models).
Capabilities, caveats, and component YAML examples:
[module README](diagrid-spring-ai/diagrid-spring-ai-conversation/README.md).

## Inbound identity

Catalyst forwards the end user's identity to your agent as a signed JWT in the
`X-Diagrid-User-Token` header. Two modules turn that into a verified caller your
handlers can trust, and into on-behalf-of propagation on the calls your agent
makes next:

- **`diagrid-ai-identity`** — verification, discovery and outbound propagation,
  with **no Spring on its classpath**. Its only dependency is
  `com.nimbusds:nimbus-jose-jwt`, so a Quarkus, Micronaut, Helidon or bare-servlet
  app can use it as-is.
- **`diagrid-spring-ai-identity`** — a servlet `Filter` over that module, plus one
  `ClientHttpRequestInterceptor` for a `RestClient` an app already owns. No
  verification logic lives here.

Install the filter. Spring Boot registers any `Filter` bean automatically:

```java
@Bean
OAuthFilter diagridOAuthFilter() {
  return new OAuthFilter(new OAuthConfig(Set.of("agent.invoke")));
}
```

Handlers read the verified caller with `OAuthFilter.verifiedUser(request)`. Its
`scopes` iterate ordinally sorted — the order every Diagrid SDK uses, so a
handler that echoes them into a response body produces the same body in every
language. Outbound calls carry the caller's identity without any plumbing of
their own: an app constructs the SDK's HTTP client and then makes ordinary calls
with it:

```java
private final HttpClient http =
    IdentityHttpClient.from(HttpClient.newBuilder(), HttpClient.Redirect.NORMAL);

@PostMapping("/invoke")
ResponseEntity<String> invoke(HttpServletRequest request) throws Exception {
  VerifiedUser user = OAuthFilter.verifiedUser(request).orElseThrow();

  HttpResponse<String> mcp =
      http.send(HttpRequest.newBuilder(mcpUri).build(), BodyHandlers.ofString());

  return ResponseEntity.ok(user.subject());
}
```

`verifiedUser` is empty when no caller was verified — a route the policy admits
unauthenticated, or a request the filter never ran on — so there is no cast out
of the servlet's attribute bag. The raw key stays public as
`OAuthFilter.USER_ATTRIBUTE` (`diagrid.user`) for code that wants it. A handler
checking one scope per route can ask the caller directly:
`user.hasScope("admin.write")`.

### Outbound identity

`IdentityHttpClient` hands back a plain `java.net.http.HttpClient`, not a subclass
and not a new type, so it goes wherever one is expected — an MCP client, a
generated API client, a Spring `JdkClientHttpRequestFactory`. It takes every
option `HttpClient.Builder` takes; the one option it owns is redirect following,
stated as the second argument, because it follows redirects itself in order to
decide the identity header per hop.

Four properties are worth knowing, because they are what an app would otherwise
have to get right by hand:

- **The caller is read when you send, not when you build.** That is what makes
  one long-lived, shared client safe: concurrent requests each carry their own
  caller. A credential captured at construction would send whichever user
  happened to be current when the client was built.
- **The header is cleared first.** A request never carries an identity the
  current context does not hold, whatever set it.
- **The origin is pinned.** The caller's credential goes only to the origin the
  app addressed; a redirect to another origin is followed with the header
  dropped, since otherwise a redirect from the callee would hand the caller's
  on-behalf-of credential to whatever host the redirect names. The one exception
  is a same-host upgrade from `http` on port 80 to `https` on port 443.
- **No inbound caller is not an error.** A cron trigger or a pub/sub delivery has
  no caller, so the call goes out with no identity header at all rather than an
  empty one — a downstream service can tell "no user" from "a user with a blank
  credential" — and the omission is logged at debug.

For a client an app already owns and cannot replace, install the behaviour
instead of the client: `IdentityHttpClient.wrap(existing)` for a JDK
`HttpClient`, or `new IdentityClientHttpRequestInterceptor()` on a `RestClient` or
`RestTemplate` — registered last, so identity wins over an app interceptor that
set the same header. Neither path can enforce the origin
guard on its own: the JDK and Spring both follow redirects below the point either
one intercepts at. `wrap` warns when the client it is given follows redirects,
and the interceptor's Javadoc says how to get the guard back (a request factory
built over `IdentityHttpClient`).

The token is held in a `ThreadLocal`, so it is visible on the thread serving the
request and on the async dispatch that resumes it. It is **not** visible on a
thread your handler hands work to itself — an executor, a reactive scheduler, the
threads a `ChatClient.stream()` `Flux` runs on. Carry it across explicitly there:
read `IdentityContext.currentUserToken()` while still on the request thread and
call `setCurrentToken` on the other side. A missed hand-off is silent — the
outbound call simply goes out with no identity header.

Verification itself sits behind the `TokenVerifier` interface, which
`JwksVerifier` implements against a JWKS endpoint. The filter builds one with
`JwksVerifier.build(config)`; pass your own to
`new OAuthFilter(config, verifier)` when key material arrives some other way.

### What the filter enforces

The issuer, audience and JWKS endpoint are discovered at first use, so the same
image runs in any project or region unconfigured. There are four sources, in this
order:

1. explicit `OAuthConfig` values — `issuer`, `audience`, `jwksUri`;
2. a **local** sidecar's `/v1.0/metadata`, reached on `CATALYST_DAPR_HTTP_PORT`
   or `DAPR_HTTP_PORT`;
3. a **remote** sidecar's `/v1.0/metadata`, reached at `DAPR_HTTP_ENDPOINT` and
   authenticated with `DAPR_API_TOKEN` when it is set;
4. the environment — `DIAGRID_DP_SENTRY_ISSUER` / `DIAGRID_DP_SENTRY_AUDIENCE`.

Local precedes remote deliberately: an app deployed beside a sidecar keeps
answering from loopback rather than paying for a network round trip on every
start. The JWKS endpoint follows the same shape — an explicit `jwksUri`, else the
one a source advertised *for the issuer that was resolved*, else
`issuer + /jwks.json`. A source advertising a different issuer than the one the
app pinned is ignored, so a pinned issuer is never verified against a foreign
issuer's key set.

Signatures are checked against the issuer's published keys, cached for 300
seconds; only `RS256` and `ES256` are accepted, and `exp`, `iss` and `sub` are
required, with 120 seconds of clock skew allowed. Claims are checked in one fixed
order — required claims, then lifetime, then `iss`, then `aud` — so a token with
two defects at once reports the same code in every SDK. A key set the issuer
rotates is picked up on the first token that needs it, not when the cache next
expires.

The JWKS endpoint must be `https`. Those keys are the whole root of trust, so
anyone who can rewrite that response can mint tokens the filter accepts; a
resolved `jwksUri` on any other scheme is refused with
`oauth.not_configured` rather than fetched, and refused while the verifier is
being built rather than on the first request that needs a key. Plain `http` needs no opt-in for
loopback hosts, where there is nothing on the wire to intercept; anywhere else it
takes `allowInsecureJwks`, and that opt-in covers plaintext `http` only, never a
scheme outside `http`/`https`.

Discovery runs on the request thread, so a failure is remembered for 30 seconds
and answered from that memory rather than re-attempted on every request: a
sidecar that is reachable but hung would otherwise hold a servlet thread for the
5-second metadata timeout on each call.

| `OAuthConfig` | Default | Meaning |
|---|---|---|
| `scopes` | empty | scopes every caller must carry; empty admits any verified caller |
| `issuer` | discovered | expected `iss` claim |
| `audience` | discovered | expected `aud` claim; empty means the audience is not checked |
| `jwksUri` | discovered | endpoint publishing the issuer's signing keys |
| `requireAuth` | `true` | reject requests with **no** user token; set `false` to let health routes share the app. It governs only the tokenless case: a token that *is* present is always verified either way, and an invalid one always refused |
| `allowInsecureJwks` | `false` | allow a plaintext `http` JWKS endpoint on a host that is not loopback |

Verification is fail-closed: anything that is not a positively verified token is
rejected. Rejections carry `Cache-Control: no-store` and a `{"error":"..."}`
body whose code is the same string every Diagrid SDK reports, so a client can
branch on it whatever language served the request.

| Status | Code | When |
|---|---|---|
| 401 | `oauth.missing_token` | no `X-Diagrid-User-Token` header |
| 401 | `oauth.decode_error` | not a well-formed signed JWT |
| 401 | `oauth.invalid_token` | algorithm outside the allowlist, or a required claim missing |
| 401 | `oauth.invalid_signature` | signature does not verify |
| 401 | `oauth.expired` | past `exp`, beyond the clock skew |
| 401 | `oauth.invalid_issuer` | `iss` is not the expected issuer |
| 401 | `oauth.invalid_audience` | `aud` does not contain the configured audience |
| 403 | `oauth.missing_scope` | verified, but missing a required scope |
| 503 | `oauth.not_configured` | no issuer could be discovered |
| 503 | `oauth.verifier_unavailable` | key material unreachable — the credential may be fine |

There is no auto-configuration and no `spring.factories` entry: the filter is
declared as a bean, as above. Spring Security is deliberately not used — the
status codes and error bodies are a cross-SDK contract, and a security filter
chain would reshape both.

A runnable version of all of the above — the one-bean install, the typed
accessor and one propagated outbound call, and nothing else — is
[`examples/identity`](diagrid-spring-ai/examples/identity).

## Roadmap

- [x] `diagrid-spring-ai` — durable `ChatClient` over Dapr Workflows
- [x] Dapr [Conversation API](https://docs.dapr.io/developing-applications/building-blocks/conversation/) integration — Spring AI `ChatModel` backed by Dapr's Conversation building block
- [x] Chat memory backed by a Dapr state store — stored conversation history is durable, via Spring AI's `ChatMemory`
- [ ] Chat memory save as part of the workflow — today the save after a turn runs in the calling app, outside the workflow
- [x] Agent registry backed by a Dapr state store
- [x] Inbound identity — verified end-user callers and on-behalf-of propagation, with a Spring-free core
- [x] Spring Boot auto-configuration / starter
- [ ] Durable streaming (`ChatClient.stream()`) — today only `.call()` is durable
- [ ] Workflow versioning — safely evolve the orchestrator with in-flight instances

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

`target` says whether the process points at Catalyst or at a plain Dapr sidecar. `ci` says whether
a CI variable is set.

**When Reo is skipped:** Reo is not contacted from Kubernetes, from CI, or when the application
points at Catalyst. Scarf is still contacted in those cases, so the two services report different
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

## Requirements

- **Java 17+** — the floor set by Spring AI 2.0 (via Spring Framework 7 / Spring Boot 4). The
  library is compiled for Java 17, so it works on any Spring Boot 4 app.
- **Java 21 recommended for the app runtime.** A durable `ChatClient.call()` blocks the caller until
  its workflow completes (the call is synchronous by contract). On Java 21 with
  `spring.threads.virtual.enabled=true`, that wait parks a *virtual* thread — nearly free — so the
  blocking model scales. Pair it with a generous `diagrid.spring-ai.completion-timeout` for slow calls;
  the timeout is only a wait budget — the workflow keeps running past it, and the call throws
  `DurableCallTimeoutException` carrying the instance id so the result can be collected later by id,
  so no work is lost. (Java 25 runs fine too, but build the library on 17/21 — some
  static-analysis tooling misbehaves on 25.)
- Maven
- **A Catalyst project** with managed workflows enabled (`diagrid project create
  … --enable-managed-workflow`). It supplies the
  workflow runtime, and nothing runs alongside your app. The optional modules also need
  state stores: verify with `diagrid component list --project <p>` which ones your project
  actually has — the `agent-*` components are not provisioned uniformly — and set
  `diagrid.spring-ai.registry.statestore` / `diagrid.spring-ai.memory.statestore` to stores
  that exist. Self-hosted Dapr is also supported: a sidecar with the
  workflow building block enabled, plus your own components for the registry and
  memory state stores.

## License

[Business Source License 1.1](LICENSE.md) (Diagrid-modified — same terms as the other
Diagrid AI SDKs): free for non-production use and for production use by organizations
under the size thresholds in the Additional Use Grant; converts to Apache License 2.0
on the Change Date. See [LICENSE.md](LICENSE.md) for the exact terms.

## Trademarks

Spring is a trademark of Broadcom Inc. and/or its subsidiaries.
