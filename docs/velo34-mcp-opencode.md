# VeloGram MCP server — OpenCode setup (velo34)

The phone is the server; OpenCode on the laptop is the client. The server
is **off by default**: enable it in the web panel (`http://<phone-ip>:9010/`,
MCP page) or the in-app Web panel row, and copy the token from there. The
token is generated on the phone and stored only in app-private preferences.

Protocol: legacy MCP (initialize handshake, up to 2025-11-25) over HTTP
POST, `Authorization: Bearer <token>`. No OAuth — set `"oauth": false` so
OpenCode does not try a sign-in flow on a 401.

## OpenCode config (opencode.json)

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "velogram": {
      "type": "remote",
      "url": "http://<phone-ip>:9010/mcp",
      "enabled": true,
      "oauth": false,
      "timeout": 120000,
      "headers": {
        "Authorization": "Bearer {env:VELOGRAM_MCP_TOKEN}"
      }
    }
  }
}
```

Export the token first (never commit it): `export VELOGRAM_MCP_TOKEN=<token from the panel>`.
`timeout` is the client-side cap in milliseconds; keep it above the
server's per-tool timeouts (max ~105 s for a long media download).
Newer OpenCode (v2 config) puts servers under `mcp.servers.<name>`, uses
`"disabled": false` instead of `"enabled": true`, and accepts
`"protocol": "legacy"` — use that shape if your OpenCode expects it; the
url/headers/oauth fields are the same.

## Rules the agent can rely on

- Start with `velo_status`, then `list_accounts`.
- `account` is stateless per call and never switches the phone's selected
  account (only `switch_account` and the UI-control tools touch the phone).
- Dialog ids are phone-side: user/bot `+id`, basic group `-chat_id`,
  channel/supergroup `-channel_id`. Bot-API `-100...` and telegram-tt
  `-(10^12+id)` inputs are normalized.
- Sends always need an explicit chat target; destructive tools need
  `confirm=true`; there are no logout/delete-account tools.
- Media and screenshots return only to the MCP caller, never to a chat.
- Watch for new messages with `wait_changes` (seq cursor) instead of
  polling. History pagination: `read_history` with
  `offset_id = next_offset_id` until `has_more=false`.
- Errors: `{ok:false, error:"<verbatim Telegram text>", code:"..."}`.
- Base64 uploads (`send_media`/`send_photo`/`send_file`) cap at 32 MiB
  decoded; larger files go by `path` of a file already on the phone.
  Returned media caps at `max_bytes` (default 8 MiB, max 32 MiB).

## Tools (69)

`list_accounts`, `current_account`, `switch_account`, `list_chats`, `get_current_chat`, `chat_info`, `get_members`, `read_messages`, `send_message`, `edit_message`, `delete_messages`, `delete_chat_history`, `leave_chat`, `set_dialog_pin`, `set_dialog_mute`, `set_dialog_archive`, `block_user`, `unblock_user`, `mark_read`, `react`, `press_button`, `forward_messages`, `send_photo`, `send_file`, `list_recent_stickers`, `list_saved_gifs`, `search_gifs`, `send_sticker`, `send_gif`, `take_screenshot`, `start_bot`, `join_chat`, `search_messages`, `search_chats`, `global_search`, `open_chat`, `set_profile`, `manage_folders`, `velo_status`, `get_me`, `get_dialogs_page`, `read_history`, `get_message`, `get_messages_by_id`, `get_peer`, `search_peers`, `search_messages_page`, `pin_message`, `vote_poll`, `send_typing`, `get_draft`, `set_draft`, `set_dialog_flags`, `list_folders`, `edit_folder`, `delete_folder`, `reorder_folders`, `search_stickers`, `send_media`, `get_message_media`, `get_peer_avatar`, `wait_changes`, `dump_screen`, `tap`, `long_press`, `swipe`, `press_back`, `type_text`, `wait_screen`
