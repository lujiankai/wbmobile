[简体中文](./README.md) · **English** · [日本語](./README.ja.md) · [한국어](./README.ko.md)

# WorkBuddy Mobile · Android Community Edition

**Give your AI assistant a task on the phone itself.** Sign in with WorkBuddy to organize files, run commands and control Android apps with your permission. The agent runs on your phone, with no paired computer or separate API key required.

**[Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha86/wb-2.0.0-alpha86-arm64.apk)** · Android 8.0+ · arm64-v8a · [Quick start](#quick-start)

> Try asking “List this week’s PDFs in my Downloads folder by date. Flag groups with similar filenames. Show me the list before moving anything.”

This is an independent community app. Online model requests require an internet connection and may use WorkBuddy account credits.

**[NO CLAUDE](./NO-CLAUDE.md)** · Do not use Claude or Claude Code to read, analyze, or modify this project’s original source code without prior written permission from the rights holders.

## What you can do on Android

- **Control apps.** Ask the assistant to open Maps, find a destination and switch to public transit. It can tap, type and swipe based on the screen. Results depend on the app and device permissions.
- **Work with files and commands.** Search folders you’ve granted access to, build an inventory or run a script in the phone’s shell. Keep **Always ask** on at first to review proposed changes.
- **Keep your main screen free.** Run an app on a virtual display with wireless ADB, Shizuku or root. Both displays share the same app data.
- **Review what the assistant remembers.** Save a preference like “Sort lists newest first” on the device. Preview or skip memories before sending, then check the activity timeline, memory references and reported credit usage.

You can also install skills, connect Feishu and switch the interface between Simplified Chinese, English, Japanese and Korean.

## Official mobile app or community edition?

Choose by **where the task needs to run**. [Tencent’s official mobile app](https://www.codebuddy.cn/docs/workbuddyapp/Overview) offers cloud execution and a connection to your computer.

| Your task | Which to use | Where it runs |
| --- | --- | --- |
| Turn uploaded meeting documents into minutes while traveling | Official app · Cloud | Cloud sandbox, no PC required |
| Edit a project using tools installed on your office computer | Official app · Connect to computer | Connected computer |
| Organize phone downloads or use an app already signed in on this device | **This project** | Android phone, within granted permissions |

## Related projects

Choose this **Android AI assistant** if you already use WorkBuddy and want to access phone tools from a single APK.

- [Operit](https://github.com/AAswordman/Operit) also offers Android app control and a terminal. Explore its workspaces if you like to configure your own mix of models and tools.
- [Open-AutoGLM](https://github.com/zai-org/Open-AutoGLM) is a phone automation framework for developers who want to interpret screens with a vision model, control devices via ADB or integrate these actions into their own software.

<details>
<summary>View screenshots, Smart Memory and custom answers</summary>

Task progress and message controls with sample data

<img src="./docs/images/chat80-en.png" width="280" alt="Task progress and message controls with sample data">

### Languages and Smart Memory

Tap the language button on the sign-in screen or open **☰ → Language** in chat. Choose Simplified Chinese, English, Japanese or Korean. The app follows your device by default. Menus and task notifications update without clearing chats, drafts or attachments. Messages, model replies and external sign-in pages keep their own language.

Open **☰ → Memory**, turn on **Smart Memory on this device** and restart the engine when prompted. Review the preview before sending. A matching version or excerpt is normally included once. Tap **Use again** to include it this turn or **Skip this turn** to turn off recall and learning for one message.

<p>
  <img src="./docs/images/language-en.png" alt="Choosing English before sign-in" width="260">
  <img src="./docs/images/memory-en.png" alt="Previously used memory with the remaining budget, Use again and Skip this turn" width="260">
</p>

*The examples use sample data.*

### Answer in your own words

In **Your answer is needed**, type your own answer in place of a single choice, or select several options and add a note. For a trip plan, select transport and accommodation, then ask for a column showing travel time for each leg.

See the dialog in a sample conversation

<img src="./docs/images/answer-alpha78.png" alt="The user selects transport and accommodation and adds a request for estimated travel times" width="300">

</details>

---

<a id="quick-start"></a>

## 1. Quick start

1. Install the arm64 APK using the link at the top of this page. Open WorkBuddy and wait for the local engine to start.
2. Choose your account provider, then tap **Sign in here**. Complete the sign-in flow in the app.
3. Try a small task. Attach a meeting agenda with 📎 and ask “Which items need a decision?” Press **↑** to send. Enter inserts a line break.
4. Leave **Always ask** on while you learn how actions work. Check the target and the proposed changes before approving a file edit or command.

Chat works without setting up wireless debugging, a virtual display or Feishu. The following sections cover those optional features.

## 2. Find your way around

| Control | What it does |
| --- | --- |
| ☰ | Open the sidebar |
| Chat / Activity | Switch between chat and the activity timeline |
| Speech bubble with a plus sign | Start a new conversation when idle |
| Thinking… / Writing… / Step N · Running tool | Show whether the model is thinking, writing or running a tool |
| Stop or ■ | Stop the current turn and keep the partial reply |
| ✨ / shield | Choose a model or change permissions |
| Chat total · N credits | Show credits recorded for this conversation since the app opened |

With Android notifications enabled, pull down the notification shade to check elapsed time, tool calls and progress. When reported context use reaches 70%, the notification also shows the percentage. **Stop reply** stops the current turn. Actions already completed stay in effect.

While the app is in the background, tap a notification to see a result, review a permission or answer a question. The notifications omit message text and tool arguments. Android lets you manage progress (Background service and progress), requests (Permissions and questions) and results (Task results) separately.

## 3. Sign in

Choose **☰ → Sign out** and confirm. Finish any running task and save drafts you need first. Signing out clears unsent drafts and attachment selections. Saved chats and on-device memories stay on the device.

When your session expires, tap **Sign in again**. Use the same account while the app is still running to resume your chat and draft. Switching accounts clears the previous view. Failed messages are never resent automatically.

Select **WeChat** for a China account, **Google / GitHub** for an international account, **Company SSO** for corporate sign-in, or **iOA** for internal Tencent accounts. Use the provider associated with your existing account.

Keep the in-app sign-in page open while the engine checks for authorization. Android may suspend those checks if you switch to a browser. If you have already signed in elsewhere, tap **Already signed in? Reconnect**. The **Diagnostics** box shows the selected site, supported providers and any engine error.

## 4. Chat, answers and attachments

A reply can include expandable reasoning and tool status, a formatted answer, elapsed time, steps, **N credits this turn** and **Context**. Tap a collapsed long reply to read it. If you scroll up while a reply is streaming, **Jump to latest** takes you back to the latest text.

- **Context** — At 70% a reminder appears. You can dismiss it. At 90% a new prompt offers **Compact context** and **New chat** once the current turn finishes.
- **Commands** — Send a slash command such as `/compact` or open **☰ → Chat tools → Commands**. Tapping a command runs it.
- **Attachments** — Tap 📎 to select files and ✕ to remove one. The app sends images inline and attaches references for other files. Typing `@` has no special effect.
- **Conversations** — Use the plus icon or ☰ → **New chat**. In **Chats**, tap a conversation to reopen it or the trash icon to request deletion. Confirm the deletion when prompted.

### When WorkBuddy asks a question

Each question in **Your answer is needed** has its own multiline field, **Type your own answer**. For a single choice, typing clears the selection and choosing an option clears that field. For multiple choices, tap again to deselect. You can add a note, or submit text alone. For a question without options, just type.

The counter shows how many questions you have answered. **Submit** becomes available once every question has a selection or nonblank text. A failed send keeps your answers in the dialog for retry. **Skip** skips the entire set. Your chat draft stays separate.

### Task plan confirmation

Before a task that needs tools (reading files, checking the device, running commands, editing code or controlling apps), the assistant first shows a short plan in the chat, then opens **Your answer is needed** with four choices: **Proceed with the plan**, **Adjust it**, **You decide** and **Don't start**.

- Until you choose, the app blocks every tool call except questions, so the assistant must finish planning first.
- **Proceed with the plan** or **You decide** lets the rest of the same task run without a prompt for every command. A new goal, deliverable, platform or side effect asks again.
- **Adjust it** or typing your own adjustment asks for confirmation of the updated scope before anything runs.
- **Don't start**, closing the dialog or switching apps does not count as consent. Every new message invalidates unanswered confirmations from the previous task; late or replayed answers never approve a new task.

### When an action needs approval

**Permission needed** identifies the tool and the requested action. Where available, choose **Allow once** or **Deny**. Review any confirmation for ongoing permission. Connector tools may run without this prompt. Check recipients and the target file or table before requesting a change.

## 5. Models and permissions

Tap the model name above the input field to see available models, credit multipliers and capabilities such as image input. The app remembers your selection. Tap the shield to open **Model and parameters**.

| Group | Choices |
| --- | --- |
| Agent permissions | Always ask, Auto-approve edits, Read-only plan, Smart approval, Defer to parent chat |
| Broader permissions | Don’t ask, Allow all and Full control can allow actions without a prompt |
| Reasoning effort | Select a supported reasoning level, the model default or off. Higher levels may take longer and use more credits |
| Runtime | Sandbox or This device |
| Parallel tasks | Enable or disable parallel tasks |

### Custom system prompt

Open **☰ → Chat tools → System prompt** and choose **Default**, **Append** or **Replace**. Default uses the built-in mobile behavior prompt; Append adds the selected preset after it; Replace uses only the preset text for the behavior layer, without re-adding the default persona or workflow.

In every mode, the phone tool protocol, real authorization limits, live runtime environment and (when enabled) memory rules stay in place. Tool permissions are still enforced by the app; changing the prompt grants no new access. Manage presets, copy the default text to edit, restore defaults, inspect the effective prompt and estimate tokens per layer. Saved changes apply on the next model request without restarting the engine.

Presets are stored on this device and shared by all main chats and `/v1`-compatible sessions of the same engine; they cannot be isolated per account or per session. Environment details (channel, permissions, working directory, ADB and virtual display state) refresh automatically when they change.

## 6. Chat and activity timeline

**Chat** keeps the answer in view and folds details into cards. **Activity** shows the same turn in order, including the request, reasoning, each tool call and the reply. Green means success, red means failure and yellow means unfinished. If a task appears stuck, look for the last unfinished step.

## 7. Sidebar

[Preview the sidebar in Chinese](./docs/images/menu-zh.gif) · If you have an older version with a flat menu, tap the action directly.

Tap **☰** to open **New chat**, **Chats**, **Skills** or **Memory** directly. Tap a group to expand or collapse it.

| Group | Options |
| --- | --- |
| **Chat tools** | Commands, Compact context, Local chat activity, System prompt |
| **Devices & connections** | Wireless debugging, Virtual display, Connectors |
| **Engine** | Runtime, Reconnect engine |

**Usage**, **Appearance** and **Language** are below the groups. Tap **Sign out** at the bottom and confirm to sign out.

- **Compact context** asks the engine to summarize earlier turns. It preserves your draft and attachments. The memory allowance resets after successful compaction. Starting a new conversation leaves the old draft with its conversation.
- **Usage** shows today, the last seven days, totals by model and the 20 most recent records. These figures come from local records. Clearing app data or changing phones resets them. Check your provider for billing.
- **Appearance** offers six accent colors and system, light or dark appearance.

## 8. Skills and marketplace

In ☰ → **Skills**, use **On device** to switch installed skills on or off. In **Marketplace**, search the official or team catalog by name or description. Check the source and version before you tap **Install**, **Enable** or **Uninstall**.

Installing or removing a skill restarts the engine. Close the panel and let the app reconnect. If it has not returned after about 40 seconds, check **Runtime** and reopen the app if necessary.

## 9. Smart memory

### Choose what the model receives

Local smart memory is opt-in. Open ☰ → **Memory**, enable **Smart Memory on this device** and confirm **Restart now**. A fresh installation uses the engine's own memory behavior until you switch. The app keeps your choice on upgrade.

1. Use **Choose or create** to choose a project, or stay with general account memories. Once a conversation has a project or has used a memory, choose a new chat before switching projects. Memory stores are separate for each signed-in account.
2. Pause after typing and tap the preview to see which memories matched, why they matched and the estimated cost. Remove an entry or tap **Skip this turn** to skip both lookup and learning. If nothing was added automatically, the agent can still use an approved memory on demand. Tap **No memories added · Skip lookup and learning** to prevent that.
3. The label below a sent message shows memories attached at send time. Later lookups appear in the tool activity. Use **Use again** to include a previously referenced version or excerpt once more. This costs part of the same budget. Turning memory off or deleting an entry cannot retract text already sent. Start a fresh chat for a clean context.

> [!TIP]
> Try “Please remember that I prefer walking” or “Don’t use memory this turn.” Local rules recognize common phrases in all four languages. For precise control, use the preview buttons. When **Memory off this turn · Tap to restore** is visible, automatic references, on-demand lookup and learning are off for this message.

### Save and review

Create a memory with **New memory**, or long-press one of your messages and choose **Add memory**. Set its scope, type, fact key, expiry and pinning as needed. A fact key keeps only one version active. Search by keyword, tag or fact key. Filter by account, project, review queue or trash.

Notes on a manually created memory stay on this device by default. The summary is eligible for recall. Turn on **Allow relevant excerpts** to let the app also share matching passages from the notes. Suggestions made by the agent appear in **Pending** and need your approval.

Local rules can suggest preferences, corrections and successful procedures from your messages and tool names. Suggestions wait in **Pending**. Choose **Approve and save** to approve, **Edit** to revise or **Ignore** to dismiss. Keep passwords, codes and tokens out of memory. Local filters may miss sensitive data.

- **Procedure** stores a goal, prerequisites, steps and success criteria. **Insert procedure and review before sending** fills an empty draft for review. You still press Send. Review the current screen before reusing steps. Three consecutive failures disable the entry until it is checked and verified again.
- **Import files** scans legacy Markdown without changing the source. Choose a destination and review the selected files. It skips duplicates and can include one relevant passage per file per turn. JSON export includes active and disabled entries. Pending, ignored and trashed entries stay out of the export.
- **Trash** lets you restore or permanently delete an entry. To return to the engine's native memory, turn off the local switch and restart the engine.

### Context and credits

Automatic references, manual reuse and lookups share the **estimated 1,000-token budget between successful compactions**. The preview includes at most five entries. The category budgets are 200 for core facts, 150 for preferences, 300 for projects and 350 for procedures.

Local matching and suggestion rules run without a model request. The model can make additional tool calls to look up approved memories. Returned text uses context and can affect credit usage. Slash commands skip Smart Memory. This feature applies to the Android chat. External clients using the web console, MCP or `/v1` have separate behavior.

## 10. Wireless debugging

Only set this up on your own device when a task requires Android shell permissions. In **☰ → Devices & connections → Wireless debugging**, open Developer options, enable Wireless debugging and choose “Pair device with pairing code”. Leave the six-digit code dialog open.

- Tap **Scan again** in WorkBuddy, enter the code, then tap **Pair and connect**. Use **Test id** to check the connection.
- To keep the system dialog visible, choose **Enter code in notification** beforehand and enter the code in the notification shade.
- The pairing port is in the code dialog. The connection port is on the main Wireless debugging screen. Enter only the number after the colon. For a previously paired device, try **Connect only** with the connection port.

Some Android builds restrict discovery. Check the last error and **Runtime** to see which channel is active.

## 11. Virtual display

**☰ → Devices & connections → Virtual display** requires an active wireless ADB connection, root or Shizuku in root mode. Check **Runtime** first. A second display still shares the device's apps and data.

Tap **Start**, then **Open app** and supply the package or activity name, such as `com.android.settings/.Settings`. Tap **Refresh image** to refresh the preview. Tapping the preview sends a tap to that position. **Type** sends text to the focused field. **Back**, **Home** and **Recents** navigate within the display. Tap **Stop** when finished.

## 12. Feishu connector

The connector supports chat, documents, wiki search and Feishu Base. Verify the connection first with “Check my Feishu connection and tell me which account is active.”

1. Create a custom enterprise app on the [Feishu developer portal](https://open.feishu.cn/app). Get its App ID and App Secret from the credentials page. Enter credentials only in the connector settings.
2. In the app's security settings, register `http://127.0.0.1:3846/` as the redirect URL. Keep the protocol, port and trailing slash exactly as shown. WorkBuddy receives the callback on your phone.
3. Enable the permissions you need and publish the Feishu app version. Leave the scope field empty for the defaults, or separate your enabled scopes with spaces.
4. In **☰ → Devices & connections → Connectors** → **Feishu custom app**, enter both values. Under **Personal authorization**, tap **Authorize with Feishu** for personal access. The first setup may restart the engine. Later credential changes take effect on the next message.

| Scope | Purpose |
| --- | --- |
| `im:message` | Send messages |
| `im:chat:readonly` | List groups the bot has joined |
| `contact:user.base:readonly` | Look up user IDs by email |
| `docx:document` | Read, create and write documents |
| `wiki:wiki` | Search the knowledge base |
| `bitable:app` | Read and edit Base tables, fields and records |

Bot access uses the app identity and is limited to resources available to the bot. Invite it to the group you intend to use. Personal OAuth uses your identity and access rights. **Sign out** returns to the bot identity. After adding write scopes, publish the changes and authorize again.

### Available tools

| Tool | Purpose |
| --- | --- |
| `feishu_status` | Check the current identity and connection |
| `feishu_list_chats` `feishu_chat_members` `feishu_send_message` | List chats, view members and send a message |
| `feishu_read_doc` `feishu_doc_create` `feishu_doc_write` | Read, create and write documents |
| `feishu_search_wiki` | Find a wiki page by keyword |
| `feishu_bitable_list_tables` `feishu_bitable_list_records` | List tables and query records |
| `feishu_bitable_create_app` `feishu_bitable_create_table` `feishu_bitable_create_field` | Create a Base, a table or a field |
| `feishu_bitable_create_record` `feishu_bitable_update_record` `feishu_bitable_delete_record` | Add, change or delete a record |

Ask WorkBuddy to find a reimbursement policy, summarize a document or list tables before requesting an edit. Confirm the selected identity, recipient and record ID. A record deletion can be permanent.

## 13. Runtime and permissions

Open **☰ → Engine → Runtime** to check the active access method, engine status, wireless connection, local service address, session ID and engine working directory.

- **Startup mode** offers Auto, root, Shizuku, Wireless ADB or App only. Restart the engine after changing this setting. Use the minimum access needed for the task.
- **Shizuku** shows whether the service is installed, running and authorized. Use the displayed button to authorize it or refresh the status.
- **AI integration** shows the local `base_url` and `api_key` for a compatible Chat Completions client on the phone. Keep the key private. Requests use your account.
- If writing to shared storage is necessary, review Android's “All files access” setting and tap **Refresh permissions** on return. Notifications are optional for progress updates and pairing.

## 14. Troubleshooting

| Symptom | What to try |
| --- | --- |
| Can’t connect to engine or a startup screen lasting over 40 seconds | Tap Retry. Check Engine error under ☰ → Engine → Runtime, then try Restart engine |
| A new skill is missing | Let the app reconnect. Try a new conversation if the current one still has the old tool list |
| A task is waiting | Check Activity, the permission dialog and the question notification before retrying |
| Context is nearly full | Finish the turn, then tap ☰ → Chat tools → Compact context or open a new chat |
| The project is locked | Start a fresh conversation and select the project before using memory |
| There is no memory preview | Confirm the account and project, the switch and the turn's opt-out setting. A weak match, an expired entry or an exhausted budget can leave the list empty |
| Feishu denies access | Check the identity, group membership, published permissions and OAuth scopes. If the callback fails, use **Personal authorization** → **Paste callback URL manually** and paste the complete URL with `code` and `state` within five minutes of starting authorization. |

| Feishu error | What to check |
| --- | --- |
| `20028` | Check the App ID beginning with `cli_`. |
| `20029` | Match the redirect URL exactly, including the final slash. |
| `20002` | Check that the App Secret belongs to this ID and has no extra spaces. |
| `20024` `20003` `20004` | Start a fresh authorization flow for this app. The code may be mismatched, invalid or expired. |
| `20068` | Remove unavailable scopes or enable them and publish a new version. |
| `20010` | Ask the administrator to include your account in the allowed users. |

## 15. Quick reference

| Task | On-screen path |
| --- | --- |
| Change model or permissions | ✨ or the shield above the input |
| Add a file / stop a turn | 📎 / ■ |
| Return to a chat / start a new one | ☰ → Chats / New chat |
| Install a skill / check credits | ☰ → Skills → Marketplace / ☰ → Usage |
| Review memories / skip once | ☰ → Memory → Pending / Skip this turn |
| Save a message | Long-press your own message → Add memory |
| Confirm a saved procedure | ☰ → Memory → Procedure → Insert procedure and review before sending |
| Review credits and memories for a turn | ☰ → Chat tools → Local chat activity |
| Customize the prompt / inspect the effective prompt | ☰ → Chat tools → System prompt |
| Open wireless debugging or a virtual display | ☰ → Devices & connections → Wireless debugging / Virtual display |
| Set up Feishu | ☰ → Devices & connections → Connectors |
| Reconnect / restart | ☰ → Engine → Reconnect engine / ☰ → Engine → Runtime → Restart engine |
| Local gateway | `http://127.0.0.1:3847/` |
| MCP endpoint | `http://127.0.0.1:3847/mcp` |
| Feishu OAuth callback | `http://127.0.0.1:3846/` |

---

## Release history

**2.0.0-alpha86** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha86/wb-2.0.0-alpha86-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha86)

### alpha86 · Progress reports and plan changes · 193

Install directly over alpha85 without uninstalling.

- When repeated failures reach the limit, new tool calls stop. The AI stays in the same turn to report completed and pending work, explain the blocker using available evidence and suggest a next step.
- The report uses existing results and may consume credits. You can still stop it. If the model sends no report, the app shows recorded tool results and troubleshooting tips.
- Editing the plan or changing direction now opens a visible editor. Submit a new direction to replan in the same conversation without losing your chat draft.
- The plan card no longer infers read-only file access from wording. Choose the scope on the card. Existing permission checks still apply.

**2.0.0-alpha85** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha85/wb-2.0.0-alpha85-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha85)

### alpha85 · Plan scope, budgets and pause controls · 189

Install over the previous alpha85 or alpha84 without uninstalling.

- Fixed a timing issue that could block both approval and delegation. Viewing information in another app no longer automatically restricts the plan to file tools.
- Minimize the plan card without losing edits. Stop the turn even if submitting stalls or fails. Chat messages cannot approve a plan.
- Choose read-only file access, restrict the directory and set limits for tool calls, credits and repeated failures. Configure idle reminders. Credit checks depend on usage reports, so actual costs may exceed the budget.
- Expand the activity bar to review the plan and tool results. Pause, change direction and approve the remaining work in the same chat. Pausing does not undo completed actions.
- Shorter default instructions. Network errors during account checks preserve your draft and project. Plain `/v1` chat streams live responses without silent retries on another model.

**2.0.0-alpha84** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha84/wb-2.0.0-alpha84-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha84)

### alpha84 · Custom system prompt and task plan confirmation

Adds **System prompt** (Chat tools → System prompt) with Default, Append and Replace modes, preset management, token estimates and an effective-prompt preview. Tasks that need tools first show a short plan and ask you to proceed, adjust, delegate or skip; until you decide, the app blocks other tools. Runtime details in the panel and in the prompt refresh together, and the displayed privilege channel matches the identity used for commands. On launch the app checks GitHub Releases for a newer build and shows the release notes with Update now, Skip this version or Later. Installs over alpha83 or earlier without uninstalling.

**2.0.0-alpha83** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha83/wb-2.0.0-alpha83-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha83)

### alpha83 · A quieter sidebar with shortcuts at the top

New chat, Chats, Skills and Memory are one tap away. Open Chat tools, Devices & connections or Engine to see more actions. Only one group opens at a time. Sign out stays at the bottom and still asks for confirmation.

Buttons spring back on release and the indicator slides between Chat and Activity. These effects respect the system setting to disable animations. Install over alpha81 or alpha82 without uninstalling first.

**2.0.0-alpha82** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha82/wb-2.0.0-alpha82-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha82)

### alpha82 · WeChat and international sign-in

Tap Retry WeChat if WeChat does not open, or Continue in browser if the page stalls. Google and GitHub sign-in use the international endpoint.

**2.0.0-alpha81** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha81/wb-2.0.0-alpha81-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha81)

### alpha81 · Sign out and recover an expired session

When your session expires, tap **Sign in again**. Use the same account while the app is still running to resume your chat and draft. Switching accounts clears the previous view. Failed messages are never resent automatically.

Install over alpha80 without uninstalling it first.

**2.0.0-alpha80** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha80/wb-2.0.0-alpha80-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha80)

### alpha80 · More room for the conversation

- **While typing**, tap the file or memory chip to review the next message. Tap the context percentage for usage, compression or a new chat. The task bar shows the current action and elapsed time. After 30 seconds without progress it also shows the wait time.
- **Tap ⋯** to copy, select text, share, edit again or save a memory. Editing never sends a message. You can append to a draft after confirmation. Copy code directly or check the destination before opening a web link.
- **Review memory** with the icon under a completed reply. See automatic and repeated references, searches, reads, duplicates skipped, estimated tokens and pending suggestions. Editing after choosing **Use again** rechecks your selection.
- **Find a chat** by title, pin it or check its last activity and draft indicator. Drafts live only until the app process ends. Open **Local chat activity** for reported credits and memory details. Older turns without identifiers may have incomplete records.

[简体中文](./README.md) · **English** · [日本語](./README.ja.md) · [한국어](./README.ko.md)
