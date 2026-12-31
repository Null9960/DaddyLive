# DaddyLive — CloudStream extension

Live TV provider for DaddyLive (dlstreams mirror family): live sports schedule (events by category) and the 24/7 channel list, with automatic mirror/domain discovery through https://daddylive.pk.

## Add to CloudStream

Paste this repo URL in CloudStream → Settings → Extensions → Add repository:

```
https://raw.githubusercontent.com/Null9960/DaddyLive/refs/heads/main/repo.json
```

## How it works

- Domain discovery: reads the mirror cards on https://daddylive.pk and asks `check_status.php?url=...` for each; the first `online` mirror's `final_url` becomes the base domain (cached 30 min).
- Home: "24/7 Channels" (from `/24-7-channels.php`) + one section per schedule category (`/` → `.schedule__category` → events → channel links `/watch.php?id=N`).
- Playback: `loadLinks` reads the 7 `button.player-btn[data-url]` wrappers of the watch page and resolves:
  - chaosdie (`/cast/`) — `window._econfig` decoded (base64 → 4 quarters → drop 4th char → order [2,0,3,1] → base64 → JSON) → direct HLS url.
  - wideiptv family (`/player/`, `/casting/`) — `streamUrl`/`currentToken` from the player page (probed before being offered).
  - dembed (`/stream/`, `/watch/`, `/hub/`) — edge playlist emitted only if it answers.
  - anything else — follow iframes and sniff `.m3u8`.

## Build

GitHub Actions builds every push to `main` and publishes plugins to the `builds` branch (`plugins.json`, `*.cs3`).
