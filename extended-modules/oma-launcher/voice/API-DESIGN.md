# OWL Voice API contract (design)

This is a design contract, not an implemented API. Keep the upstream submodule
unmodified; implement the adapter as a maintained patch/extension and compile
it against the pinned OWL version.

## What upstream already exposes

- `android.speech` is dictation only. `Dictation` owns a Speech recognizer
  per widget owner and exposes `available`, `listening`, `text`, `final`,
  and `error`. Its actions are `speech("start"|"toggle"|"stop"|"cancel")`.
- The native Voice app is a separate Compose screen
  (`VoiceActivity` / `VoiceScreen`) backed by `Runtime.voice`
  (`VoiceSession`). It includes agent selection, transcript, attachments,
  text/talk modes, speech playback, pending approvals/questions, and agent
  installation.
- OWL's `Services` interface already has owner-scoped speech hooks, but those
  hooks do not expose `VoiceSession` or its agent conversation.

Therefore, a widget can already listen and react to dictated text, but cannot
reproduce the native Voice conversation by using the existing speech API alone.

## Proposed versioned adapter

Expose a separate `android.voice` source and `voice(...)` action. Do not
change the meaning or fields of `android.speech`.

Read-only `android.voice` snapshot, with matching `androidUpdates("voice")`:

- `available`, `agent`, `agents`, `phase`, `busy`, `typing`
- `reply`, `transcript[]`, `steps[]`, `notice`
- `approvals[]` including `id`, `label`, `detail`, `choices`
- `version` for adapter compatibility

Version 1 actions:

- `voice("ask", text)`
- `voice("stop")`, `voice("hush")`
- `voice("typing", true|false)`
- `voice("switch", agentId)`
- `voice("approve", approvalId, true|false)`
- `voice("approveAlways", approvalId)`
- `voice("answer", approvalId, text)`
- `voice("attachText", text)`

The adapter must call the existing public `VoiceSession` methods rather than
reimplement agent protocol, approvals, persistence, or speech playback.
Mutating actions are user-triggered only; do not permit background OWL
triggers to send prompts or approve agent actions. Image attachments and
agent installation need explicit user-initiated pick/install flows.

## Lifecycle and safety requirements

- Keep the native Voice app working unchanged.
- Do not start a second `VoiceSession`; widgets and VoiceActivity must share
  `Runtime.voice`.
- Hold/release the session's screen lifecycle only while a Voice widget is
  actually visible. Do not tie it to a hidden panel's composition lifetime.
- Preserve the existing approval UI semantics: never auto-approve because a
  widget is refreshed or a source is polled.
- Gate microphone and file-picker actions through the existing Android
  permission/activity-result flows.
- Add unit tests for snapshot serialization, action validation, approval
  identity, and session lifecycle.
