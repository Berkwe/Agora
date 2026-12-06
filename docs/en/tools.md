# Agentic Tools

Agora can let a model call tools across multiple generation passes.

## Available capabilities

Depending on settings, build, and provider support, tools include:

- web search
- image generation
- active and saved memory
- past-conversation search
- MCP servers
- Tasks and Loops automation
- remote Conch/SSH commands, durable job management, file operations, and `file_view_image`
- the F-Droid Alpine sandbox

## Phone Use

In Settings → Tools → Phone Use, **Max Screenshots** defaults to 5. The slider offers 1 to 16 images, with **Unlimited** to the right of 16. A numeric limit sends only the most recent images from built-in phone tools; Unlimited removes that count limit. Changes apply to new generations. Neither option deletes screenshots from the conversation or affects user attachments, generated images, or images from other tools.

## Ask User

Interaction settings control whether the model can ask you a question. Blocking questions wait for your answer for five minutes by default. The Timeout slider has seven presets: 1, 2, 5, 10, 15, 30, and 60 minutes, and saves when you release it. A question set shares one timeout. When it expires, submitted answers are kept and the other questions return unanswered. Non-blocking questions remain available while the model continues working. Changes apply to new generations.

## Permissions and defaults

Web search, active memory, saved memory, past-conversation access, and the global shell permission are enabled by default. Shell calls still require a configured device, and its confirmation policy remains authoritative. Automation tools are disabled by default. MCP availability is controlled per server and per tool.

Tool calls and results become part of the conversation protocol and can be sent to the selected model on subsequent passes. External tools receive the arguments needed for their call. Review each server and permission before enabling it.

Image-generation and embedding credentials come from their selected providers; they are not separate universal tool secrets. See [MCP](mcp.md), [Automation](automation.md), [Shell](shell.md), and [Privacy & Security](privacy.md).

## Agent Permissions

Open **Settings → Tools → Agent Permissions** to set separate main-agent and subagent profiles:

- **Read Only** allows known read operations. It blocks general shell commands, writes and remote MCP calls; a remote tool cannot make itself safe by claiming to be read-only.
- **Confirm Changes** requires a one-time user decision for a change unless an applicable explicit exception allows it. No answer means the tool does not run. Provider-hosted tools that cannot stop for a local approval are unavailable unless the decision is Allow.
- **Full Access** keeps the app's existing feature switches, operating-system permissions and any tool-specific approval. It is not unrestricted device access.

Subagents start with no MCP grants. Grant an entire server or a named tool explicitly and use tool overrides to narrow the profile. A child cannot loosen its parent's restrictions. The displayed profile decision is the settings baseline; the current conversation, its captured permissions and the server may impose additional restrictions. A running call is not rolled back by a settings change. If shell is available, it can connect to services outside Agora's MCP tool layer; these settings do not provide network, process or credential isolation.
