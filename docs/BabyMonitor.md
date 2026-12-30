# Baby monitor – design

The phone listens to a kiosk in a child's room for as long as needed, usually all night. It stays quiet while the room is quiet and plays the room, vibrating, once there is sound. The kiosk keeps its screensaver, Now Playing and its music at full volume, and its intercom stays free for normal calls.

German UI name: *Babyphone*.

## Why a plugin and not an intercom call

A first version placed an ordinary intercom call that the kiosk answered by itself. It worked, but on the kiosk an intercom call is a foreground call: its screen draws over the screensaver, so Now Playing and the Music Assistant player are gone all night, and Sendspin music is ducked to at most 10% (`sendspin.duck_percent`), so a lullaby or white noise nearly stops.

Kiosk Satellite will not change that. Asked for a listen-only call kind and for calls placed by plugins, its author answered that both are outside the scope of the built-in intercom, which is meant strictly for foreground calls, and pointed to a plugin instead ([kiosk-satellite#1427](https://github.com/jxlarrea/kiosk-satellite/issues/1427)):

- A plugin with the `microphone` capability taps the same 16 kHz mono PCM16 stream as the intercom, after the kiosk's echo cancellation, noise suppression and gain. No call starts, so Sendspin keeps its volume and the screensaver and Now Playing stay on screen.
- An `overlay` on `LAYER_TOP` draws a small, non-touchable indicator over the screensaver and Now Playing without waking or dismissing them.
- Plugins run in the app's process with standard Java networking, so the plugin serves the audio over its own socket, gated by a secret, and may announce itself with Android's `NsdManager`.
- On a receiving kiosk, a plugin writes the audio to an `AudioTrack` on a background thread, which plays with the screen dark and does not replace Sendspin as the active player.

So the baby monitor has three parts: the plugin on the kiosk, the app as the receiver, and the gateway for listening away from home.

## Goals and limits

**Goals**

- One tap in the app to start listening to a kiosk, and it keeps listening through the night with the phone's screen off.
- Silent until the room makes a sound above a threshold (voice-operated switch, VOX), then audio and vibration.
- A loud alarm when the room can no longer be heard: the connection is lost and does not come back, or the kiosk's microphone is muted. For a baby monitor this matters more than anything else.
- Talking back only while a button is held.
- The kiosk shows that someone is listening, the whole time.
- Music from the kiosk itself keeps playing at its volume and does not count as a sound to wake anyone for.

**Limits, on purpose**

- No video. The kiosks' cameras have no infrared, so in a dark room the picture stays black. A normal video call from the app still shows the room by daylight.
- The plugin is needed on every kiosk that is listened to. Kiosks without it do not offer the baby monitor.

## Plugin

A plugin of its own, *Intercom Baby Monitor*, in its own repository built from the [plugin template](https://github.com/jxlarrea/kiosk-satellite-plugins), released by GitHub Actions and submitted to the Community Plugins. Java rather than Kotlin, so no Kotlin runtime counts against the 4 MB package limit. `minAppVersion` `2026.12.28`, the first release with the `microphone` capability.

**Capabilities:** `microphone`, `overlay`, `entities`, `host.read` (Voice Satellite's mute).

**Settings**

| Setting | Type | Default |
| --- | --- | --- |
| Allow listening | switch | off |
| Intercom key | `secret` | empty |
| Port | number | 2360 |
| Room gain | number, 0 to 24 dB | 12 |
| Talk-back volume | number, % of the kiosk's volume | 50 |

**Intercom key:** Kiosk Satellite gives plugins neither its intercom key nor its settings (a plugin's `applicationContext()` keeps its own shared preferences), so the key is pasted into the plugin once, as a `secret` setting. The app then needs no pairing of its own. After the intercom key changes, it is pasted again.

While *Allow listening* is off or the key is empty, the plugin opens no socket.

**Microphone:** `openMicrophone` with `passive: false` while at least one receiver is connected, so Kiosk Satellite holds the shared capture open even where Voice Satellite is off. Closed again when the last receiver leaves. When delivery pauses (the kiosk's microphone muted, a web page holding the microphone, Battery Saver on battery with the screen off), the plugin tells every receiver at once.

**Server:** a WebSocket server on the port, on its own threads; the plugin's callbacks stay well within their three seconds. Announced over mDNS with `NsdManager` as `_intercom-bm._tcp`, TXT `version`, for the gateway.

| Path | What |
| --- | --- |
| `GET /babymonitor/identity` | `{version, key, listeners}`. `key` is the first eight hex digits of the key's SHA-256, as in the intercom's identity, so the app sees a wrong key before it connects. Public, one probe a second per client |
| `/babymonitor/listen?token=` | WebSocket. The token as for the intercom: signed with the intercom key, for this one connection, good for a minute and once |

**On the socket**, from the plugin:

- `{"type": "hello", "version", "codec", "aboveFloorDb"}`: `pcm16`, or `g722` when the client asks for the subprotocol `intercom-g722`, as the intercom's audio socket does; the plugin carries a port of the app's `G722.kt`, tested against the gateway's vectors. The client's voice then comes as G.722 too.
- `{"type": "level", "db", "floor", "threshold", "open"}`: twice a second while the client wants levels, for the meter.
- `{"type": "gate", "open": true}` when the gate opens or closes.
- Binary frames: 80 ms of audio, only while the gate is open for this client, starting with the second before it opened, so the first cry is not cut off.
- `{"type": "paused", "reason"}` and `{"type": "resumed"}`. The microphone API does not say why frames stop, so the plugin notices it after 2 s without a frame: `muted` while Voice Satellite's mute is on (`wakeword.state`), else `paused`; or the reason the microphone closed with, such as `permission`, after which the plugin tries again every 10 s.
- WebSocket pings every 15 seconds; a client silent for 45 s is dropped.

From the app:

- `{"type": "gate", "aboveFloorDb": 12, "always": false}`: this client's threshold, and whether the room plays continuously.
- `{"type": "levels", "on": true}`: levels only while the monitor screen is open, so a phone with its screen off gets no traffic while the room is quiet.
- `{"type": "talk", "on": true}` and binary frames: talking back. The plugin plays them through an `AudioTrack` on the media stream, at the talk-back volume on a squared taper (the kiosk's master volume, not its intercom or media fader, would otherwise apply in full), and does not send the room while it does, as with push to talk, since it cannot know whether the kiosk's echo canceller also removes its own playback.

**The gate runs in the plugin,** one per client with its threshold, the `VoxGate` of the first version ported to Java: the level in dBFS with a fast attack and slow release, open after 240 ms above the threshold, held 5 s after it drops 3 dB below, and the threshold set above a sliding floor (a slow percentile of the last 60 s), +12 dB by default. In the plugin rather than in the app so that a quiet room costs almost nothing: no audio over the Wi-Fi or the relay, and the phone's radio and CPU can sleep, which matters over a whole night on battery.

**The plugin raises what listeners hear:** the microphone after the echo canceller is quiet and a baby is far from it. A peak envelope that rises at once and halves in 3 s sets a gain up to the setting *Room gain* (0 to 24 dB, 12 by default, as microphones differ), so recent peaks reach about -9 dBFS; a loud sound turns it down within its own frame, so nothing clips. One gain for all listeners; the gate and the levels see the room as it is, so the kiosk's microphone gain stays where the wake word wants it.

**Overlay:** while at least one receiver is connected, a small indicator on `LAYER_TOP`, non-touchable, in a corner over whatever shows: the pacifier and *Baby monitor*. It keeps to the corner, so the screensaver and Now Playing stay readable. Intercom call cards and announcements cover it, as they cover every overlay.

**Entities** in Home Assistant, through the kiosk's ESPHome device: a binary sensor *Sound* (any client's gate open, device class `sound`), a sensor *Listeners*, and a select *Listen to* for the receiving kiosk below.

**A receiving kiosk:** the same plugin listens to another kiosk's plugin as a client, one room at a time, as the app does.
- *Finding rooms:* the plugin announces `_intercom-bm._tcp` with the kiosk's name from `getDeviceInfo`, as the service name and in the TXT record `name`, and browses for the others with `NsdManager`, one resolve at a time, leaving out its own name. Android up to 13 resolves one service at a time per client and refuses more as busy; the plugin therefore takes an `NsdManager` of its own, from a context of its own, so Kiosk Satellite's resolves do not hold it up, and asks again a second after a refusal, never at once.
- *Choosing:* the setting *Listen to*, a string with `"choices": "plugin"`, lists *Off* and the kiosks found; the select *Listen to* in Home Assistant lists the same and writes the setting with `updateSettings`, so the choice survives a restart. The kiosk listened to stays listed while it is not found. The command *Listen* (`listen`) listens to the room a dashboard link names, `ks://plugin/intercom-babymonitor/listen/<name>`, or without one opens a card in the middle listing the kiosks; from the drawer, a gesture or an ESPHome button it comes without one. *Stop* (`stop`) stops listening. The titles are short, so they fit Quick Controls. `ks://intercom` is Kiosk Satellite's own call sheet, which plugins cannot add to.
- *Listening:* a WebSocket to the room's `/babymonitor/listen` with a token signed with the intercom key, `from` = `kiosk:<name>`, PCM. What arrives plays through an `AudioTrack` for speech on the media stream at the setting *Room volume* on a squared taper, written without blocking.
- *The link:* comes back every 5 seconds, at the address mDNS knows now. The alarm sounds when the room's plugin closes the link, when it sends `paused`, or when a link that was up stays lost for 20 seconds: a tone on the alarm stream every two seconds, until someone touches the indicator.
- *Indicator:* in the top right on `LAYER_TOP`, below *Baby monitor* while the kiosk is listened to as well, touchable: the pacifier, the room and *Connecting…*, *Quiet* or *Sound*, filled in the primary colour while the room makes a sound; with the alarm a warning sign and the reason in the error colour. A touch on the room stops the alarm, or else stops listening.
- *Talking back:* while the link is up the indicator has a *Talk* button to hold. It shows pressed at once, sends `talk` and this kiosk's microphone frames into the room, made louder like the room a kiosk sends (its microphone after the echo canceller is quiet, and a phone played the voice so softly that only clicks were heard), which plays them and sends no room meanwhile; the plugin opens the microphone for it, or shares it with its own listeners.

## App

**Finding the plugin:** the app looks for `_intercom-bm._tcp` as the kiosks do and gives a kiosk in its list the port of the announcement with its name. With two announcements of a name, the one at the kiosk's address counts, else the latest. A port found asks the kiosk at once. At each regular check at home, the app also asks a kiosk for `GET /babymonitor/identity` on that port, 2360 without an announcement, for up to 3 s; a kiosk without the plugin refuses at once. Where the plugin answers, the kiosk's menu shows *Baby monitor* as its first entry; it starts listening and opens the baby monitor's screen. With another key, or another TLS setting, the entry says so instead; both settings are asked at once, as a handshake the other side does not speak may hang until the timeout. The kiosk being listened to keeps its entry. Through the relay, the gateway's kiosk list names the plugin's port as `babymonitor`; only then is the plugin asked, through the tunnel, at that port, so the key is checked there too. A port from the list is also used at home.

**`BabyMonitor` (new):** the WebSocket to the plugin with OkHttp, a token as for a call naming `babymonitor`, PCM16 at home and `intercom-g722` through the relay, over the tunnel's sockets. It reconnects on its own when the link drops, every 5 seconds and at once when the network changes, directly at home and through the relay away, as calls do. Unlike an intercom call, a new connection makes no sound on the kiosk, so there is no reason to wait between tries. When the phone's own network changes, a link that is up goes at once: it still runs over the old network and, with mobile data kept up next to the Wi-Fi, may hang there until its pings miss. The time until the room has a new way, such as the relay over mobile data, does not count toward the alarm; its 20 seconds start then, and after 60 seconds without one it sounds anyway. On mobile data alone a kiosk at home is not tried directly, only through the relay.

**Not an intercom call.** The monitor runs beside the intercom: kiosks can still call the phone during the monitor, and a call pauses the monitor's sound until it ends, with the link and the alarm kept. Nothing goes through Telecom.

**Audio:** listening plays through an `AudioTrack` for speech (`USAGE_MEDIA`, `CONTENT_TYPE_SPEECH`) on the loudspeaker or a headset, without the communication mode, so other audio on the phone keeps playing and Bluetooth headphones work. *Hold to talk* records the plain microphone (`MIC`, with automatic gain where the phone has it) for as long as it is held, without the communication mode: switching to it takes a phone about a second and swallowed the start of what was said. The kiosk sends no room meanwhile, so there is no echo to cancel. The plugin lets what arrived play out when the button is let go.

**Foreground service:** `IntercomService`, type `connectedDevice`; `microphone` is added while *Hold to talk* is held, which only happens with the app on screen.

**Screens and notifications,** mostly from the first version:

- The monitor screen, a screen of its own beside the call screen, so a call and the monitor can both run: the kiosk's name and room icon, *Quiet since 22:14* / *Sound in the room* / *Not connected* / *Microphone muted*, how long it runs, the level meter with the threshold dragged on it (sent to the plugin and kept per kiosk), *Always play the room*, *Hold to talk*, the alarm's *Stop the alarm*, and *Stop baby monitor*. It shows over the lock screen.
- The ongoing notification, under its own number and on its own channel *Baby monitor*, of default importance without sound, so it shows even with the intercom's turned off, its icon shows in the status bar and stopping removes it, with the pacifier: the kiosk's name, its state as on the screen (*Quiet since 22:14*, *Sound in the room*, …), and while the room plays and the phone's screen is on, the room's level as a bar, measured from the arriving audio and redrawn at most twice a second in steps of 5 %. Buttons *Always play the room* / *Only on a sound* and *Stop baby monitor*; it opens the monitor screen. A call's notification comes first while a call runs.
- A home-screen widget for one kiosk: its name and, while the monitor listens to it, its state in a filled button; otherwise *Start baby monitor*. A tap starts the monitor once the kiosk's plugin answered, or opens the monitor screen.
- When the gate opens after at least 30 s of quiet, as the app counts it from the plugin's `gate` messages: vibration and a heads-up notification while the screen is off.
- The alarm, on the alarm stream with vibration and a full-screen notification over the lock screen, until tapped: the link has been gone for 20 s, the plugin reports `paused`, or the plugin closed the socket (switched off, updated, the kiosk restarted). The app keeps reconnecting meanwhile and stops the alarm by itself only for a short gap that healed before it sounded.
- History: one entry, *Baby monitor · Kids' Room · 07:12:00*.

A receiver listens to one room at a time; there are no several rooms at once, in the app or on a kiosk.

**The phone as the sender** (step 5): a phone left in a room is the baby monitor, for other phones and kiosks at home.
- *Switching:* *Send as baby monitor* on the main screen, above *Do not disturb*, while the intercom runs. Android opens the microphone only for an app on screen, so the switch asks for it and the service takes the type `microphone`, which it keeps while the phone sends, with the screen off too. Stopping the intercom stops sending; it does not come back by itself after a restart.
- *Protocol:* the plugin's, on port 2360, with TLS as the app is set for calls (see *Encryption*): `GET /babymonitor/identity` and the WebSocket `/babymonitor/listen` in `MonitorServer` on NanoWSD, with the plugin's gate (`VoxGate`) ported but not its gain: the phone's microphone has no echo canceller in front of it and hears far more than a kiosk's, and even 12 dB more brought a whisper up to a shout and the listener two metres away back as feedback; a gate per listener with a second of pre-roll, levels on request, talking back, pings every 15 s. The token is the app's own (`Wire.verify` with `babymonitor`). PCM at home; G.722 for a listener that asks for it, through the relay away from home.
- *Finding it:* other phones find it as a peer already, by its intercom announcement, and its port by the announcement `_intercom-bm._tcp` with its name, so its menu offers the baby monitor. Kiosks find it by the announcement `_intercom-bm._tcp` with the phone's name.
- *Microphone:* `MIC` at 16 kHz, opened once on the switch to see that it can be, then only from the first listener to the last: Android lets the service open it with the screen off as long as it keeps the type `microphone`. If it cannot, the listeners get `paused`, as for a muted kiosk, and sound their alarm. A listener's voice plays on the media stream through the loudspeaker, and the room is not sent meanwhile.
- *Notification:* on the baby monitor's channel, *Send as baby monitor*, *Nobody listens yet.* or how many listen, with *Sound in the room* while a gate is open, and *Stop baby monitor*. Listening to a room comes first when the phone does both.
- *Away from home:* while the relay's tunnel is up, the app tells the gateway with the control message `monitor` (`on`, `tls`, `version`) when it starts and stops sending, and again with each new tunnel. The gateway opens a port M for it on the home network and announces it as `_intercom-bm._tcp` with the phone's name, `tls` and `relay=1`, at the gateway's address; it lists M as the phone's `babymonitor` to the other intercoms in the tunnel. A stream from port M opens with `<address> babymonitor`, and the app connects it to its baby monitor server rather than to its intercom server. Phones at home find M by that announcement too, as the gateway stands in for the phone at the same address. Listeners through the relay, and kiosks that see `relay=1`, ask for G.722, a quarter of the mobile upload. A listener follows the room at once when it is reached another way: a kiosk when the room's announcement points elsewhere, a phone when the room's entry in its list does. The old link, to an address the phone has left, would otherwise stay silent until its pings miss, up to 45 seconds, with neither the room nor talking back getting through.

**Battery:** with the gate in the plugin and no levels while the screen is off, a quiet night costs the socket's pings and the relay's keepalive. To be measured.

## Gateway

Away from home, the relay carries the monitor like a call, with one change. The gateway opens streams to a kiosk only on its admin port and its call port ("Limited targets", `docs/Relay.md` in the gateway). It also has to allow the plugin's port:

- The gateway browses `_intercom-bm._tcp` next to the kiosks and takes the port from the record of a kiosk it already knows, by address. Only that port, only for that kiosk.
- The kiosk list in `welcome` and `kiosks` carries it as `babymonitor: <port>`, so the app knows through the relay that a kiosk has the plugin without probing.
- Nothing else changes: the stream is raw TCP, and the token is checked by the plugin.
- A phone sending away from home gets a port of its own on the gateway, see *The app as the sender*.

## Privacy

The baby monitor keeps a room's microphone open for hours. Therefore:

- The plugin is off until *Allow listening* is switched on, on the kiosk itself or in its settings.
- Every connection needs a token signed with the intercom key.
- *Encryption:* the plugin's setting *Encrypt*, off by default like Kiosk Satellite's *Encrypt communications*, makes its port take only TLS, with a self-signed certificate of the kiosk's own in Android Keystore; it says so in its mDNS TXT record `tls` and in its identity. The app follows its own TLS setting, as for calls: it listens with TLS and sends with its own certificate while it is on. Certificates are taken without a check, as kiosks take each other's and as the app now takes kiosks' for calls: TLS keeps the room from being overheard, the token decides who may listen. A kiosk set the other way answers only the other way; the app tells so when it is chosen. Through the relay the stream stays end to end: the gateway passes TCP on.
- The kiosk shows the indicator for as long as anyone listens, and Home Assistant sees the number of listeners.
- The setup guide says all of this.

## Where it goes

| Where | Change |
| --- | --- |
| New repository `intercom-babymonitor`, the plugin | everything under *Plugin* |
| `BabyMonitor.kt` (new) | the client: probe, token, socket, reconnect, gate, alerts, `paused`, the alarm's reasons, history |
| `MonitorAudio.kt` (new) | playback without the communication mode; *Hold to talk* records the microphone while held |
| `Engine.kt` | owns the monitor, stops it with the intercom, reconnects it when the network changes; a call pauses its sound |
| `MonitorActivity.kt`, `activity_monitor.xml` (new), `LevelMeter.kt` | the monitor screen |
| `IntercomService.kt` | notification with the level, alert and alarm |
| `MonitorWidget.kt`, `monitor_widget.xml` (new), `WidgetSetupActivity.kt`, `MainActivity.kt` | the widget and its tap |
| `MonitorSender.kt`, `MonitorServer.kt`, `VoxGate.kt` (new), `Engine.kt`, `MainActivity.kt`, `content_home.xml`, `IntercomService.kt` | the phone as the sender: its switch, server, microphone, announcement and notification |
| `Engine.kt`, `Peer.kt` | the identity probe at each check at home, kept on the kiosk |
| `KioskDialogs.kt`, `MainActivity.kt` | the first entry of a kiosk's menu |
| `Config.kt` | the threshold per kiosk |
| `CallHistory.kt`, `HistoryActivity.kt` | the session entry |
| `res/values*/strings.xml` | English and German |
| `docs/Setup.md`, `README.md` | installing the plugin, its settings, privacy |
| Gateway | `_intercom-bm._tcp`, the allowed port, `babymonitor` in the kiosk list; `docs/Relay.md` |

## Tests

- Plugin: the gate (the tests of the first version's `VoxGateTest`, ported), the gain (`LoudnessTest`), G.722 against the gateway's vectors (`G722Test`), G.722 on the socket, tokens, identity, a fake microphone feeding the server, `paused` on mute; the receiving kiosk against a real server on loopback (`ReceiverTest`): a wrong key, the gate and the second before it, talking back, `paused`, the plugin stopping, coming back at a new port, and a link cut without a goodbye.
- App: `MonitorSenderTest`, the app's own monitor listening to a phone that sends on loopback: the probe and a wrong key, the gate and the second before it, talking back, and the alarm when the phone stops.
- App: `BabyMonitorTest`, `BabyMonitor` against a fake plugin with OkHttp's `MockWebServer`: the token, levels only on screen, no sound during a call, alerts only after a quiet, a dropped link reconnects without alarm and alarms when it stays broken, the plugin stopping and `paused` alarm at once, talking back, the threshold, the history entry, the probe telling a wrong key, and the room as G.722 through the relay's sockets at the port from the gateway's list.
- Gateway: the plugin's answer over mDNS, its port in the kiosk list, allowed only for its kiosk, other ports stay closed.
- By hand on a real kiosk: how much of the kiosk's own music the echo canceller leaves at a high volume, the indicator over the screensaver and Now Playing, a night on battery, leaving home with the relay, a kiosk call during the monitor.

## Steps

1. The plugin as the sender, and the app as the receiver on the home network: listening, the gate, alerts, the alarm, the indicator. (done)
2. The gateway's port, and listening away from home. (done)
3. The entities. (done)
4. A kiosk as the receiver, one room at a time. (done)
5. The app as the sender: a phone left in the room as the baby monitor, at home and away through the gateway. (done)
6. The desktop app, Intercom Satellite Desktop, as the receiver and as the sender, like the phone.
7. TLS for the baby monitor, on the plugin's port and on a phone that sends, by the plugin's *Encrypt* and the app's TLS setting, certificates taken unchecked as kiosks do. (done)
