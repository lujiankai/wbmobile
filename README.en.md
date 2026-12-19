[简体中文](./README.md) · **English** · [日本語](./README.ja.md) · [한국어](./README.ko.md)

# WorkBuddy Mobile for Android

Sign in with your WorkBuddy account to chat, work with files and operate apps on your phone. The agent runs on Android. Model requests use the network and can consume account credits.

**2.0.0-alpha78** · Android 8.0+ · arm64-v8a · [Download APK](https://github.com/lujiankai/wbmobile/releases/download/v2.0.0-alpha78/wb-2.0.0-alpha78-arm64.apk) · [Release notes](https://github.com/lujiankai/wbmobile/releases/tag/v2.0.0-alpha78)

> [!NOTE]
> **App language**  The alpha78 interface is in Simplified Chinese. This guide includes the Chinese labels you will see on screen.
>
> **Planned for the next release**  We plan to support Simplified Chinese, English, Japanese and Korean in the app, starting with sign-in, chat, settings and task notifications.

## New in alpha78 · Answer in your own words

In **需要你回答** (Answer a question), type your own answer in place of a single choice, or select several options and add a note. For a trip plan, select transport and accommodation, then ask for a column showing travel time for each leg.

<details>
<summary>See the dialog in a sample conversation</summary>

<img src="./docs/images/answer-alpha78.png" alt="The user selects transport and accommodation and adds a request for estimated travel times" width="300">

</details>

## 1. Quick start

1. Install the arm64 APK from the release above. Open WorkBuddy and wait for the local engine to start.
2. Choose your account provider, then tap **在本应用内登录** (Sign in here). Complete the sign-in flow in the app.
3. Try a small task. Attach a meeting agenda with 📎 and ask “Which items need a decision?” Press **↑** to send. Enter inserts a line break.
4. Leave **每次询问** (Ask each time) on while you learn how actions work. Check the target and the proposed changes before approving a file edit or command.

Chat works without setting up wireless debugging, a virtual display or Feishu. The following sections cover those optional features.

## 2. Find your way around

| Control | What it does |
| --- | --- |
| ☰ | Open the sidebar |
| 对话 / 轨迹 | Switch between chat and the activity timeline |
| Speech bubble with a plus sign | Start a new conversation when idle |
| 思考中… / 正在输出… / 第 N 步 | Show whether the model is thinking, writing or running a tool |
| 停止 or ■ | Stop the current turn and keep the partial reply |
| ✨ / shield | Choose a model or change permissions |
| 会话累计 | Show credits recorded for this conversation since the app opened |

With Android notifications enabled, pull down the notification shade to check elapsed time, tool calls and progress. When reported context use reaches 70%, the notification also shows the percentage. **停止本轮** stops the current turn. Actions already completed stay in effect.

While the app is in the background, tap a notification to see a result, review a permission or answer a question. The notifications omit message text and tool arguments. Android lets you manage progress (后台运行和任务进度), requests (授权和提问) and results (任务结果) separately.

## 3. Sign in

Select **微信登录** for a China account, **Google / GitHub** for an international account, **公司统一认证** for corporate sign-in, or **iOA** for internal Tencent accounts. Use the provider associated with your existing account.

Keep the in-app sign-in page open while the engine checks for authorization. Android may suspend those checks if you switch to a browser. If you have already signed in elsewhere, tap **我已登录，重新连接**. The **诊断** box shows the selected site, supported providers and any engine error.

## 4. Chat, answers and attachments

A reply can include expandable reasoning and tool status, a formatted answer, elapsed time, steps, **本轮** (credits for this turn) and **上下文** (reported context use). Tap a collapsed long reply to read it. If you scroll up while a reply is streaming, **回到最新** takes you back to the latest text.

- **Context** — At 70% a reminder appears. You can dismiss it. At 90% a new prompt offers **压缩上下文** (Compact context) and **新建对话** (New chat) once the current turn finishes.
- **Commands** — Send a slash command such as `/compact` or select one under ☰ → **可用命令**. Tapping a command runs it.
- **Attachments** — Tap 📎 to select files and ✕ to remove one. The app sends images inline and attaches references for other files. Typing `@` has no special effect.
- **Conversations** — Use the plus icon or ☰ → **新建对话**. In **会话**, tap a conversation to reopen it or the trash icon to request deletion. Confirm the deletion when prompted.

### When WorkBuddy asks a question

Each question in **需要你回答** has its own multiline field, **输入自定义回答**. For a single choice, typing clears the selection and choosing an option clears that field. For multiple choices, tap again to deselect. You can add a note, or submit text alone. For a question without options, just type.

The counter shows how many questions you have answered. **提交** (Submit) becomes available once every question has a selection or nonblank text. A failed send keeps your answers in the dialog for retry. **跳过** (Skip) skips the entire set. Your chat draft stays separate.

### When an action needs approval

**需要授权** identifies the tool and the requested action. Where available, choose **允许一次** (Allow once) or **拒绝** (Deny). Review any confirmation for ongoing permission. Connector tools may run without this prompt. Check recipients and the target file or table before requesting a change.

## 5. Models and permissions

Tap the model name above the input field to see available models, credit multipliers and capabilities such as image input. The app remembers your selection. Tap the shield to open **模型与参数**.

| Group | Choices |
| --- | --- |
| 操作权限 | 每次询问 (ask), 自动接受改文件 (accept edits), 只读规划 (read-only planning), 智能判断 (automatic decision), 交给上级会话 (inherit) |
| Broader permissions | 不再询问, 全部放行 and 完全控制 can allow actions without a prompt |
| 思考深度 | Select a supported reasoning level, the model default or off. Higher levels may take longer and use more credits |
| 运行环境 | 沙箱环境 (sandbox) or 本机环境 (on the phone) |
| 并行任务 | Enable or disable parallel tasks |

## 6. Chat and activity timeline

**对话** keeps the answer in view and folds details into cards. **轨迹** shows the same turn in order, including the request, reasoning, each tool call and the reply. Green means success, red means failure and yellow means unfinished. If a task appears stuck, look for the last unfinished step.

## 7. Sidebar

Use ☰ to open **会话** (conversations), **技能** (skills), **记忆** (memory), **无线调试** (wireless debugging), **连接器** (connectors), **虚拟屏** (virtual display) or **可用命令** (commands). Use **重连引擎** to reconnect. **运行环境** shows how the engine is running.

- **压缩上下文** asks the engine to summarize earlier turns. It preserves your draft and attachments. The memory allowance resets after successful compaction. Starting a new conversation leaves the old draft with its conversation.
- **用量统计** shows today, the last seven days, totals by model and the 20 most recent records. These figures come from local records. Clearing app data or changing phones resets them. Check your provider for billing.
- **外观** offers six accent colors and system, light or dark appearance.

## 8. Skills and marketplace

In ☰ → **技能**, use **本机技能** to switch installed skills on or off. In **市场**, search the official or team catalog by name or description. Check the source and version before you tap **安装** (Install), **启用** (Enable) or **卸载** (Uninstall).

Installing or removing a skill restarts the engine. Close the panel and let the app reconnect. If it has not returned after about 40 seconds, check **运行环境** and reopen the app if necessary.

## 9. Smart memory

### Choose what the model receives

Local smart memory is opt-in. Open ☰ → **记忆**, enable **智能记忆（本机）** and confirm **立即重启**. A fresh installation uses the engine's own memory behavior until you switch. The app keeps your choice on upgrade.

1. Use **选择/新建** to choose a project, or stay with general account memories. Once a conversation has a project or has used a memory, choose a new chat before switching projects. Memory stores are separate for each signed-in account.
2. Pause after typing. Tap **将引用 N 条** to review the selected entries, their estimated tokens and why they matched. Remove individual entries or use **本次不追加、不学习** to skip both recall and learning for this turn. When there is no match, **未引用记忆 · 点此跳过学习** lets you skip learning.
3. After sending, tap **引用记忆 N 条** below your message to see what went to the model. Selected text becomes part of the conversation. Turning memory off or deleting an entry cannot withdraw text already sent. Start a fresh chat for a clean context.

> [!TIP]
> In English, Japanese and Korean, the app may miss phrases such as “remember this” or “don’t save this.” Use **记住一条** to save manually or the preview controls to skip memory. Before sending, check for **本轮不追加、不学习 · 点此恢复** to confirm that recall and learning are off for this turn.

### Save and review

Create a memory with **新建记忆**, or long-press one of your messages and choose **记住一条**. Set its scope, type, fact key, expiry and pinning as needed. A fact key keeps only one version active. Search by keyword, tag or fact key. Filter by account, project, review queue or trash.

Local rules can suggest preferences, corrections and successful procedures from your messages and tool names. Suggestions wait in **待确认**. Choose **确认保存** to approve, **编辑** to revise or **忽略** to dismiss. Keep passwords, codes and tokens out of memory. Local filters may miss sensitive data.

- **经验** stores a goal, prerequisites, steps and success criteria. **填入经验，确认后发送** fills an empty draft for review. You still press Send. Review the current screen before reusing steps. Three consecutive failures disable the entry until it is checked and verified again.
- **导入旧文件** scans legacy Markdown without changing the source. Choose a destination and review the selected files. It skips duplicates and can include one relevant passage per file per turn. JSON export includes active and disabled entries. Pending, ignored and trashed entries stay out of the export.
- **回收站** lets you restore or permanently delete an entry. To return to the engine's native memory, turn off the local switch and restart the engine.

### Context and credits

The app appends at most five entries per turn, with a shared estimate of **1,000 tokens between compactions**, including formatting. The category budgets are 200 for core facts, 150 for preferences, 300 for projects and 350 for procedures. A version already used is normally skipped. A match is optional.

Local search and candidate creation make no model call. Text attached to a message uses context and can affect credits. Slash commands skip recall and learning. These selection rules apply to the Flutter chat screen. The web console, MCP and `/v1` use separate paths.

## 10. Wireless debugging

Only set this up on your own device when a task requires Android shell permissions. In ☰ → **无线调试**, open Developer options, enable Wireless debugging and choose “Pair device with pairing code”. Leave the six-digit code dialog open.

- Tap **重新发现** (Rediscover) in WorkBuddy, enter the code, then tap **配对并连接** (Pair and connect). Use **测一条 id** to check the connection.
- To keep the system dialog visible, choose **在通知栏输入配对码** beforehand and enter the code in the notification shade.
- The pairing port is in the code dialog. The connection port is on the main Wireless debugging screen. Enter only the number after the colon. For a previously paired device, try **仅连接** with the connection port.

Some Android builds restrict discovery. Check the last error and **运行环境** to see which channel is active.

## 11. Virtual display

**虚拟屏** needs an active wireless ADB connection, root or Shizuku in root mode. Check **运行环境** first. A second display still shares the device's apps and data.

Tap **启动**, then **启动应用** and supply the package or activity name, such as `com.android.settings/.Settings`. Tap **刷新截图** to refresh the preview. Tapping the preview sends a tap to that position. **输入** sends text to the focused field. **返回**, **主页** and **任务** navigate within the display. Tap **停止** when finished.

## 12. Feishu connector

The connector supports chat, documents, wiki search and Feishu Base. Verify the connection first with “Check my Feishu connection and tell me which account is active.”

1. Create a custom enterprise app on the [Feishu developer portal](https://open.feishu.cn/app). Get its App ID and App Secret from the credentials page. Enter credentials only in the connector settings.
2. In the app's security settings, register `http://127.0.0.1:3846/` as the redirect URL. Keep the protocol, port and trailing slash exactly as shown. WorkBuddy receives the callback on your phone.
3. Enable the permissions you need and publish the Feishu app version. Leave the scope field empty for the defaults, or separate your enabled scopes with spaces.
4. In ☰ → **连接器** → **飞书自建应用**, enter both values. Under **本人授权**, tap **用飞书账号授权** for personal access. The first setup may restart the engine. Later credential changes take effect on the next message.

| Scope | Purpose |
| --- | --- |
| `im:message` | Send messages |
| `im:chat:readonly` | List groups the bot has joined |
| `contact:user.base:readonly` | Look up user IDs by email |
| `docx:document` | Read, create and write documents |
| `wiki:wiki` | Search the knowledge base |
| `bitable:app` | Read and edit Base tables, fields and records |

Bot access uses the app identity and is limited to resources available to the bot. Invite it to the group you intend to use. Personal OAuth uses your identity and access rights. **退出授权** returns to the bot identity. After adding write scopes, publish the changes and authorize again.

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

Open **运行环境** to check the active access method, engine status, wireless connection, local service address, session ID and engine working directory.

- **启动方式** offers 自动 (automatic), root, Shizuku, 无线ADB or 应用自身 (app permissions). Restart the engine after changing this setting. Use the minimum access needed for the task.
- **Shizuku** shows whether the service is installed, running and authorized. Use the displayed button to authorize it or refresh the status.
- **AI 大脑接入** shows the local `base_url` and `api_key` for a compatible Chat Completions client on the phone. Keep the key private. Requests use your account.
- If writing to shared storage is necessary, review Android's “All files access” setting and tap **刷新权限** on return. Notifications are optional for progress updates and pairing.

## 14. Troubleshooting

| Symptom | What to try |
| --- | --- |
| 连不上引擎 or a startup screen lasting over 40 seconds | Tap 重试. Check 引擎错误 in 运行环境, then try 重启引擎 |
| A new skill is missing | Let the app reconnect. Try a new conversation if the current one still has the old tool list |
| A task is waiting | Check 轨迹, the permission dialog and the question notification before retrying |
| Context is nearly full | Finish the turn, then compact or open a new conversation |
| The project is locked | Start a fresh conversation and select the project before using memory |
| There is no memory preview | Confirm the account and project, the switch and the turn's opt-out setting. A weak match, an expired entry or an exhausted budget can leave the list empty |
| Feishu denies access | Verify the identity, group membership, published permissions and OAuth scopes. If the callback fails, 本人授权 → 手动粘贴授权码 accepts the current authorization code in the app |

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
| Return to a chat / start a new one | ☰ → 会话 / 新建对话 |
| Install a skill / check credits | ☰ → 技能 → 市场 / ☰ → 用量统计 |
| Review memories / skip once | ☰ → 记忆 → 待确认 / 本次不追加、不学习 |
| Save a message | Long-press your own message → 记住一条 |
| Confirm a saved procedure | ☰ → 记忆 → 经验 → 填入经验，确认后发送 |
| Reconnect / restart | ☰ → 重连引擎 / ☰ → 运行环境 → 重启引擎 |
| Local gateway | `http://127.0.0.1:3847/` |
| MCP endpoint | `http://127.0.0.1:3847/mcp` |
| Feishu OAuth callback | `http://127.0.0.1:3846/` |

[简体中文](./README.md) · **English** · [日本語](./README.ja.md) · [한국어](./README.ko.md)
