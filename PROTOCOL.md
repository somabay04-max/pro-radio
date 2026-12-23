# PRO لاسلكي — Wire Protocol (trial v1)

Transport: **UDP** datagrams to the relay server (phones dial out; no P2P, no
TURN). Chosen for weakest networks: TCP/WebSocket head-of-line blocking makes
voice arrive late in bursts on lossy links. Control messages add ack+retry
reliability over UDP; audio is unreliable newest-wins. The server core is
transport-agnostic, so a WSS adapter can be added later if a carrier blocks
UDP, and an iOS client can implement this same protocol.

## Datagram types (byte 0)
| Byte | Meaning |
|---|---|
| 1 | Control JSON (client→server requests, server acks + events) |
| 2 | Audio frame |
| 3 | Ping JSON (every 3s; NAT keepalive + loss/RTT report) |
| 4 | Pong JSON (state snapshot: channel, label, count, speaker, tier) |

## Audio packet
`[2][clientId u16 BE][seq u16 BE][flags u8][curLen u8][Opus cur][Opus prev?]`
- Opus mono 16kHz, 20ms frames, adaptive 6/8/12/16 kbps (server suggests tier
  from worst receiver loss/RTT: good=16k clean, weak=8k+redundancy,
  weakest=6k+redundancy; on-wire ≈30kbps in all tiers).
- flags bit0: previous frame piggybacked (redundancy/FEC layer). Receiver:
  jitter buffer ~200ms adaptive, redundancy recovery, PLC repeat-fade.
- Server relays only from the current floor holder to his channel members.
  Nothing is recorded or stored. Live only.

## Control messages (JSON, `cid` echoed in ack; client retries 400ms × ~8s)
Client→server: `request_code{phone}`, `auth{phone,code}` / `auth{token}`,
`my_channels`, `people`, `join{channel}`, `ptt_start`, `ptt_stop`,
`open_dm{phone}`, `create_team{label,members[]}` (admin),
`update_team{channel,members[],label?}` (admin),
`delete_team{channel}` (admin).
Server ack: `{t:"ack",cid,ok,result,...}` — results: `code_sent`, `auth_ok`
(name, role, phone, token, channels[]), `channels`, `people[]`
(phone,name,role,online), `joined` (label,kind,count,speaker),
`join_denied`, `ptt_granted{tier}`, `busy{speaker}`, `dm_opened`
(channel,label,online), `team_created/updated/deleted`.
Server events: `speaker`/`presence` (snapshot), `dm_invite{channel,from}`
(alert only, recipient not auto-moved), `channels_changed`, `kicked`.

## Channels & permissions (server-enforced, never UI-only)
- `general`, `project`: all roles. `supervisors`: supervisor+admin only;
  workers never receive it in their channel list.
- `team:<n>`: private team, created/edited/deleted ONLY by admin, members
  chosen by admin. Non-members: not listed, join rejected, audio inaudible.
  Removing a member kicks him live.
- `dm:<phoneA>|<phoneB>`: private 1-to-1. Policy `open` (Ahmed's decision:
  anyone to anyone, any role; configurable in server core). Offline target:
  `online:false` so caller LCD shows «غير متصل».
- One speaker at a time per channel (floor lock, 60s max, auto-release on
  disconnect/timeout). Speaker name broadcast to channel.

## Auth (trial)
Phone must be in `server/workers.json` allowlist; code = test code
(`TEST_CODE` env). Server issues a session token; phone stores it and
reconnects/rejoins (incl. private channel) with no user input. Production:
real SMS OTP plugs into `requestCode()/checkCode()` in `radio-core.js`;
protocol unchanged. Trial packets are NOT encrypted — DTLS or WSS required
before production use with real workers.
