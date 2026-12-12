# MSC For Me Onboard Chat — Protocol Research

- **Target:** `com.msccruises.mscforme` (MSC for Me), versionCode `50600120` (about 5.6.x). Facts below hold for that build only.
- **Method:** static analysis only (assets plus jadx of `base.apk`). No ship traffic was captured, so every item in "Unknowns" still needs onboard checking.
- **Verdict:** a custom UI can reuse the free ship-Wi-Fi chat. The chat is plain XMPP (MUC groups plus 1:1) on a ship-LAN server, plus a JSON-RPC 2.0 HTTP API on the same server for accounts and groups. Nothing ties it to the official app:
  - The ship server mints XMPP credentials (`chat-login`) as a Base64 blob. No app signing or cert pinning guards them.
  - The client disables TLS on the XMPP socket (`SecurityMode.disabled`), so any XMPP library can connect.
  - Groups are standard XEP-0045 rooms, created by one HTTP call that returns the room JID.

## 1. App makeup

- App code is `com.accenture.msc.*` (Accenture) plus about 12k R8-obfuscated classes in `defpackage`.
- Chat is a lightly forked **ChatSDK** (`co.chatsdk`, Apache-2.0, sdk.chat) on **Smack**. Read the open-source ChatSDK on GitHub beside the obfuscated fork; it names what the fork hides.
- HTTP is OkHttp plus Gson. Chat cache is GreenDAO (threads) and Room (`VCardLight`, `ChatUserStatus`).

## 2. Ashore vs onboard endpoints

`assets/environments/urls.properties` holds the full catalog. Every service has two forms:

```
onboard_xxx=${onboardFinalBaseUrl}/api/jsonws/<service>/<method>   (ship LAN)
ashore_xxx=${ashoreFinalBaseUrl}/api/jsonws/<service>/<method>     (internet)
```

- Ashore base: `https://msc4me-api.msccruises.com` (test: `preprod-*.mscsmartship.com`).
- Onboard base: per ship. `meraviglia.properties` sets `shipBaseUrl=https://api.mscsmartship.com`; ship DNS points that name at the onboard server. A lab config uses `http://172.16.80.75:8080`. The front is a Liferay JSON web service.
- The ship cert is self-signed. The app bundles ship certs and also has an `AllTrustManager` fallback.
- Bootstrap returns the ship SSID (`wifiHotspotName`) and `captivePortalUrl`, so a client can detect "onboard" with no internet.

| Key | Onboard URL | Purpose |
|---|---|---|
| `onboard_chat` | `…/api/jsonws/msc.chat` | JSON-RPC chat service |
| `onboard_login_chat` | `…/api/jsonws/msc.messaging/login` | legacy; the app really posts to `msc.chat` |
| `onboard_get_chat_find_me` | `…/api/jsonws/msc.chat/get-find-me` | "find me" privacy flag |
| `onboard_inbox_list` | `…/api/jsonws/msc.messaging/get-inbox` | system inbox, not chat |
| `onboard_bootstrap` | `…/api/jsonws/msc.bootstrap/get-bootstrap` | per-ship config, incl. chat server |
| `onboard_authentication_request` | `…/api/jsonws/msc.auth` | guest auth (Bearer token source) |

## 3. Bootstrap `chat` object

The app reads `msc.bootstrap/get-bootstrap` on (re)connect. Only `server`, `port` and `domain` feed the XMPP connection (`u11.j()` into ChatSDK `Configuration`); the rest are UI limits and feature flags.

```json
"chat": {
  "server": "<host or IP>", "port": <int, e.g. 5222>, "domain": "<JID realm>",
  "maxTextLength": <int>,
  "enableFileSharing": <bool>, "enableAudioRecording": <bool>,
  "enableGroups": <bool>, "allowMuteGroups": <bool>,
  "allowDeleteGroups": <bool>, "allowRemoveUserFromGroup": <bool>,
  "showProfilePicture": <bool>, "allowBlockContacts": <bool>,
  "maxUploadFileSize": <long>, "maxUploadVideoSize": <long>,
  "maxUploadAudioSize": <long>, "maxUploadProfilePhoto": <long>,
  "enableStickers": <bool>, "bannerDuration": <int>, "userColors": ["#…"]
}
```

## 4. HTTP chat API (JSON-RPC 2.0 on `msc.chat`)

`POST ${shipBaseUrl}/api/jsonws/msc.chat` with `Authorization: Bearer <msc.auth guest token>`. Body:

```json
{ "method": "<kebab-case-method>", "jsonrpc": "2.0", "params": { … } }
```

| Method | Params | Response `data` |
|---|---|---|
| `chat-login` | `{}` | see below |
| `chat-register` | `{}` | same as login |
| `find-me` | `{"enabled": <bool>}` | — |
| `chatbot-login` | `{}` | concierge bot token |
| `set-room-affiliation` | `{roomName, service, userJid, affiliation:"none"}` | removes a user from a group |
| `create-group` | `{groupName, membersList:[User], photoBase64}` | `{groupId}` = room JID |
| `set-room-image` | `{groupId, photoBase64}` | — |
| `get-disembarked-users` | `{usersList:[…]}` | per user `{passengerChatId, passengerId, isDisembarked}` |

`chat-login` response:

```json
{ "data": {
    "accessToken": "<base64 of username@<domain>:<password>>",
    "status": "exists | notexists | locked | notallowed",
    "terms": "<HTML>", "qrCodeUrl": "<SVG URL; app swaps ext to png>",
    "minAgeForFullFeatures": <int>, "canAddPassengers": <bool>, "findMe": <bool>
} }
```

- Decode `accessToken`: Base64, then split `user@domain:password` on `:` and drop `@domain`. Those are the live XMPP credentials.
- The app calls `chat-login` first and `chat-register` only when status is not `exists`. `locked` = blocked; `notallowed` = feature denied; `minAgeForFullFeatures` gates minors.

## 5. XMPP layer

| Setting | Value |
|---|---|
| Host / port / domain | bootstrap `chat.server` / `chat.port` / `chat.domain` |
| Override | a `user@host:port` string in the account overrides host/port |
| TLS / compression | both disabled; plaintext on the ship LAN |
| SASL | plain, with `chat-login` credentials |
| Resource | `Build.MODEL + ".Android" + SDK_INT` (e.g. `Pixel7.Android34`) |
| Keepalive | `<presence type=available>` every 30 s |
| Reconnect | Smack `ReconnectionManager`, fixed 5 s delay |

XEPs in use: 0045 MUC, 0184 receipts, 0280 carbons (after auth, if supported), 0085 chat states, 0333 chat markers, 0191 blocking, 0202 entity time. Names and avatars come from a vCard-lite.

**Sending a message:**

1. `stanzaId` = app-local message UUID.
2. `body` = text, or the literal `"Photo"` / `"Video"` for media.
3. Add `<extras xmlns="co:chatsdk:message">` with `<message-type>` and every message metadata key/value.
4. Media also gets `<x xmlns="p1:s3filetransfer" name="<file>" fileid="<id>"/>`.
5. Always add `<x xmlns="p1:push:custom" key="aps.alert.title" value="<thread name>"/>`. The server uses it to push to offline recipients; without it they get no push.
6. 1:1 goes through Smack chat2 `chatWith(bareJid)`; groups through `MultiUserChat.sendMessage`.

```xml
<message id="<uuid>" to="<peer-bare-jid>" type="chat">
  <body>hello</body>
  <extras xmlns="co:chatsdk:message"><message-type>Text</message-type></extras>
  <x xmlns="p1:push:custom" key="aps.alert.title" value="John"/>
</message>
```

**Groups:** `create-group` returns the room JID; members join it as a normal MUC. Nickname = display name. History = last 20 stanzas, or `since` the last-seen time corrected by server time (XEP-0202). Invites are standard MUC mediated invites. Remove a member with `set-room-affiliation` `affiliation:"none"`.

**Contacts and presence:**

- Adding a contact = roster subscribe/accept, after checking the XEP-0191 blocklist.
- Each user's QR (URL from `chat-login`) encodes their chat identity; scanning it adds the contact.
- After auth the app sends `<presence type="available" status="…" priority="1"/>`.
- `find-me` controls whether other guests can discover you.
- `get-disembarked-users` is polled to gray out guests who left the ship.

## 6. File transfer

1. Compress the media, then take its MD5.
2. IQ get `<query xmlns="p1:s3filetransfer" md5="<md5>"/>`. The result embeds JSON with `upload` (URL) and `fileid`.
3. HTTP PUT the file to `upload` with header `Content-MD5: <md5>`.
4. Send the chat message with the `p1:s3filetransfer` element (body `"Photo"`/`"Video"`).
5. Receivers resolve `fileid` to a `download` URL and fetch it over HTTP.

Size limits come from the bootstrap.

## 7. Not needed for chat

`msc.messaging/get-inbox` and `get-message/{id}` are the ship's system notification inbox. Offline push uses FCM plus Pushy (MQTT; endpoint in bootstrap `PushyConfig.apiEndpoint`).

## 8. Recipe for a custom client (onboard, ship Wi-Fi)

1. **Base URL:** ship DNS resolves `api.mscsmartship.com` onboard. Safer: capture it once from the official app on day one and store it per ship. Read `chat.{server,port,domain}` from the bootstrap.
2. **Auth:** log in through `msc.auth` with the guest's cruise credentials to get the Bearer token. The payload is not traced yet.
3. **Chat account:** `chat-login`, then decode `accessToken`.
4. **Connect:** Smack fits, since every extension above is stock Smack. No TLS, resource `<model>.Android<sdk>`, presence every 30 s.
5. **Travel-party group:** one member calls `create-group`; everyone joins the returned room (history 20). `set-room-affiliation` removes people.
6. **Extras:** mirror `co:chatsdk:message` (at least `<message-type>`) only if the official app must render your messages. Keep `p1:push:custom` or offline members get no push.
7. Contacts, QR, typing and receipts are optional; a group-only client can skip the roster.

Shortcuts:

- An off-the-shelf XMPP client (e.g. Conversations) will likely work with steps 1–4 and can join the room. Use it as a sanity test before building anything.
- With TLS off, a LAN capture of the official app shows every stanza in clear. That is the fastest way to close the unknowns below.

## 9. Unknowns to verify onboard

1. Real `chat.server` (host vs IP) and port per ship.
2. `msc.auth` request shape and token exchange.
3. XMPP server software. `p1:` namespaces suggest a vendor module (ejabberd-style).
4. QR content format (JID, deep link or booking ref).
5. Whether accounts are pre-provisioned at check-in or `chat-register` is ever needed.
6. Whether the server requires the `extras` / `p1:push:custom` elements for delivery, and how push differs for non-app users.
7. Rate limits, max group size, and whether rooms last the whole cruise.

## 10. Reproducing

```bash
unzip mscforme.apk -d apks/
unzip apks/base.apk 'classes*.dex' 'assets/*' -d extracted/
# This host OOMs with jadx defaults: cap threads and heap.
JAVA_OPTS=-Xmx3g jadx --no-debug-info --no-res --threads-count 4 -d jadx-out apks/base.apk
```

Where to look (under the jadx output):

| Finding | File |
|---|---|
| XMPP config, TLS off, keepalive | `sources/co/chatsdk/xmpp/XMPPManager.java` |
| Bootstrap to ChatSDK wiring | `sources/defpackage/u11.java` (~line 355) |
| JSON-RPC body | `sources/com/accenture/base/connectivity/parse/BaseWizardSerializer.java` |
| Method names | `sources/com/accenture/msc/connectivity/parse/ChatLoginRequestSerializer.java` and siblings |
| Credential decode | `sources/com/accenture/msc/model/instantMessaging/LoginChatResponse.java` |
| Bootstrap `chat` keys | `sources/com/accenture/msc/connectivity/parse/BootstrapConfigDeserializer.java` (~line 240) |
| Message send and extensions | `sources/defpackage/h01.java` |
| File upload IQ and PUT | `sources/defpackage/l01.java`, `sources/defpackage/yz6.java`, `sources/defpackage/k01.java` |
| MUC join and history | `sources/defpackage/e19.java` |
| Bearer header | `sources/defpackage/cl3.java` |
| Endpoint catalog | `extracted/assets/environments/urls.properties` |
| Ship base-URL chain | `extracted/assets/environments/` (`state`, `ship`, `env` properties) |

## 11. Responsible use

- Personal interoperability use by paying guests only. MSC's terms likely bar unofficial clients: use at your own risk and do not hammer the ship server.
- Never bypass `find-me` or blocking for other guests. Keep blocking if the client grows past a private group tool; it and the age gate exist for passenger safety.
- The XMPP stream is unencrypted on ship Wi-Fi. Ship IT, and maybe other guests, can read it. Do not use it for sensitive messages.
