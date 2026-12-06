# Agent tool authorization

This is the authorization layer of [message generation](message-generation.md), not a new Run
or security sandbox. It applies to Agora-owned chat, regeneration, queued guidance, Task, Loop and
Subagent model tools. It is not a control for user-initiated operations, external Remote agents,
provider-internal undeclared activities, or MCP background connection and resource subscriptions.

- `AgentToolPermissions` stores separate parent and Subagent profiles. Omitted overrides inherit the
  mode. Full preserves existing feature toggles, per-session switches, provider checks and legacy Shell
  and Phone Use gates. Confirm Changes requires fresh one-use approval for tools outside the explicit
  read allowlist. Read Only rejects all tools outside that list before dispatch, even with an Allow
  override. Unknown tools are not read-only. Shell execution, shell jobs and `file_grep` (which can
  open an SSH exec channel) are excluded. Allowed structured file reads/listing/image reads use file
  APIs, not command fallback. The read allowlist is not a confidentiality boundary: reads can expose
  data and web fetch/search sends requests externally. Shell approval is not filesystem confinement
  and approved commands can use other programs, files, networks and credentials available to that host.
- An explicit Deny is sticky across canonical aliases, scopes and parent/child intersections. An
  explicit Ask needs the same one-shot controller for interactive, background and delegated runs;
  shell toggles and session trust cannot answer it. Arguments over 8,192 characters are refused
  when the tool requires approval, rather than presenting an incomplete approval. No response, stale
  answers, unavailable settings,
  cancelled waits and a missing approval handler cannot admit a mutation. Hosted tools requiring Ask
  are omitted because Agora cannot pause a provider-hosted invocation to obtain approval.
- Definitions use the frozen admission snapshot. The execution boundary intersects it with current
  settings; newly denied tools may still be visible in an in-flight request, but cannot execute.
  Hosted tool declaration is also narrowed before a provider pass. Revocation does not undo already
  dispatched work. Queue batches intersect their captured restrictions rather than use only the last
  input's authority. Compact uses the ordinary gate and retains its existing tool-execution rules.
- Child MCP scope starts empty. A grant selects one exact server ID, or exact server ID and original
  remote tool name (case-sensitive); a server-wide grant includes future tools on that server. Child
  scope intersects the parent's admitted restrictions and the current global profiles and MCP feature,
  server and tool switches. The Registry filters directory/search against the intersection, resolves an
  unambiguous exact descriptor, uses the descriptor's identity for approval, and rechecks that same
  target/runtime before sending. Neither the public routing ID nor `readOnlyHint` authorizes a tool.
  An Allow on `mcp_call_tool` alone does not waive confirmation for an unclassified nested tool.
- The versioned device-local preference has a compatibility default of Full for both profiles, with no
  child MCP grants. Invalid persisted data does not decode as Full. Agent permissions are excluded
  from portable Settings. A child's captured ceiling is stored through the existing transactional
  settings transfer; conversation export/import does not grant that authority. Legacy/imported
  children have no durable MCP grant. No database migration or rewriting of stored tool history.

Verification covers allowlist and aliases; conflicting mode, scope and overrides; omitted and corrupt
preferences; one-shot trust/cancellation/revocation; approved pass versus live denial; nested routing
before wire dispatch; and parity between ordinary, automated and queued generation.
