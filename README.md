# Intercom Satellite

An Android intercom for [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite). Call your kiosks from your phone, take their calls on a headset or in the car, see who is at the door on video, and make announcements to several rooms at once.

Intercom Satellite is an independent companion and not affiliated with Kiosk Satellite.

Calls stay on your local network: no cloud and no account, and nothing is recorded. Away from home, calls can go through your own Home Assistant with the [Intercom Gateway for Kiosk Satellite](https://github.com/meiser79/intercom-gateway). Android 10 or later.

## Screenshots

| Kiosks | Incoming call | In a call |
|---|---|---|
| <img src="docs/screenshots/kiosks.png" width="250" alt="The kiosk list with four kiosks, one in Do not disturb"> | <img src="docs/screenshots/incoming-call.png" width="250" alt="An incoming call from the Hallway kiosk"> | <img src="docs/screenshots/call.png" width="250" alt="A call with the Hold to talk button"> |
| **Incoming video call** | **Video call** | **Dark theme** |
| <img src="docs/screenshots/incoming-video-call.png" width="250" alt="An incoming video call from the Kitchen kiosk, showing its picture"> | <img src="docs/screenshots/video-call.png" width="250" alt="A video call with the kitchen's picture and the phone's own camera in the corner"> | <img src="docs/screenshots/kiosks-dark.png" width="250" alt="The kiosk list in the dark theme"> |

The kiosks in the screenshots are simulated, and the pictures are drawings.

## Features

**Calls**
- Call any kiosk on the network and take its calls, two-way, with push-to-talk or hands-free. While a called kiosk rings, you hear the ringback tone.
- Incoming calls ring in the app, also when the phone is locked, and are Android calls too: a Bluetooth headset, the car or a watch shows them and can answer, mute and end them.
- Call audio goes to a connected Bluetooth or wired headset by itself, and the headset's button answers and ends calls.
- Kiosk calls stay out of the phone app's call log; the app keeps its own.
- Android Auto lists the reachable kiosks and the call list, to call or call back with a tap, and shows calls in its own call screen. Installed from outside Google Play, it shows in a car only when installed through KingInstaller, as [Installing for the car](docs/Setup.md#installing-for-the-car) explains.
- The phone vibrates while a call rings (not in silent mode), and the screen turns off while you hold the phone to your ear.

**Video**
- Video calls with kiosks that support them: see the kiosk's camera and, once you tap, send your own.
- Switch between the front and back camera during the call.
- Full screen: once a video call is answered, the kiosk's camera fills the screen, with the call's controls; a button in the call screen opens it again.
- Leave the app and the kiosk's picture stays on screen in a picture-in-picture window.
- Three quality levels, from 640 × 480 at 15 fps to 1280 × 720 at 30 fps.

**Announcements**
- Speak to all kiosks, a one-time choice, or a saved room group, and see each room's status.
- One kiosk that fails or declines does not end the others.
- A home-screen widget starts an announcement to all kiosks or a room group with one tap.
- Incoming announcements can be turned off while calls still ring.

**Your kiosks**
- Kiosks are found on the network by themselves; others can be added by address.
- Tiles show every kiosk at a glance, two or three to a row, with Call and Video buttons.
- Names, room icons and favorites per kiosk.
- A ringtone for the app and one per kiosk.
- A home-screen widget per kiosk with Call and Video buttons and the kiosk's status: online, Do not disturb or offline. Kiosks are checked every 20 seconds, so a change can take that long to show.
- Long-press the app icon to call your favorite kiosks straight away.

**Away from home**
- Call your kiosks and take their calls, video included, over mobile data or another Wi-Fi, through the Intercom Gateway for Kiosk Satellite app in your Home Assistant.
- Signs in with a long-lived access token; no open port, no VPN, and the Home Assistant user need not be an administrator.
- Finds the gateway on the home Wi-Fi by itself, and pauses at home, where the kiosks are reached directly.
- A call carries on when the phone leaves the Wi-Fi: it shows *Reconnecting …* for a moment and comes back through Home Assistant. This needs Kiosk Satellite 2026.12.5 or later on the kiosk.
- The home screen shows *Via Home Assistant* in place of the phone's address, and Settings shows the connection's status.

**Baby monitor**
- Listen to a kiosk's room with the [Intercom Baby Monitor](https://github.com/meiser79/intercom-babymonitor) plugin, without an intercom call: the first entry of the kiosk's menu, the room plays only when it makes a sound, talk back while held, an alarm when the room can no longer be heard, at home and through the relay.
- A notification with the room's level, and a home-screen widget for one kiosk.
- *Send as baby monitor* on the main screen leaves this phone in a room as the baby monitor at home: other phones with the app and kiosks with the plugin listen to it.

**Quiet times**
- Do not disturb, open-ended or for 30 minutes, two hours or until tomorrow morning.
- Weekly quiet hours, also across midnight, with kiosks that may still ring.
- A Quick Settings tile turns Do not disturb on and off.
- Optionally follows Android's own Do not disturb, so kiosk calls stay quiet with the rest of the phone.

**And**
- Call history with callback, and a notification for missed calls with a Call back button.
- Material You design that follows your wallpaper's colors, in light, dark or the system's mode, with a themed app icon.
- Settings move to a new phone with Android's backup: names, room icons, favorites, room groups and quiet hours. The shared key is entered again.
- Settings export to a file and import from one, shared key and the relay's token included, for a second phone or a fresh install.
- English and German.
- Optional TLS, like the kiosks among themselves; the intercom key is kept in Android Keystore.

## Setup

1. Install the signed APK.
2. On each kiosk, turn on **Remote Administration**, **Find other kiosks** and **Intercom** in Kiosk Satellite, and copy its intercom key.
3. In the app, open **Settings** and enter the same key.
4. Once the intercom runs, the app asks for background reception and to show calls on the lock screen. Anything you skip stays in Settings.

The full guide is in [docs/Setup.md](docs/Setup.md), calls away from home included. Where calls play, on the loudspeaker, a headset or a watch, and how muting is shared, is in [docs/Audio.md](docs/Audio.md).

## Building

Requires JDK 17 and Android SDK 36; the Gradle wrapper fetches Gradle itself.

```
./gradlew testDebugUnitTest assembleRelease
```

The release APK is unsigned; sign it with your own key, and sign every update with the same key.

## Releases

Pushing a tag that matches the app's version, such as `v1.0.0`, makes GitHub Actions build, test and lint the app and publish a GitHub release with the APK. It is signed when the repository has these secrets, and unsigned otherwise:

- `KEYSTORE_BASE64`: the keystore, as `base64 -w0 release.jks`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS` and `KEY_PASSWORD`, only when the keystore holds several keys or the key has its own password

## Protocol

Intercom Satellite speaks the [Kiosk Satellite intercom protocol](https://kiosksatellite.com/docs/intercom/): discovery over mDNS (`_kiosk-satellite._tcp`), HMAC-SHA256 tokens, PCM16 16 kHz audio over WebSockets, and H.264 video over a separate per-call WebSocket with per-frame acknowledgements.

Away from home, the app carries these connections in one WebSocket tunnel to the gateway, through Home Assistant ingress, and reaches the kiosks through a local SOCKS proxy that takes only the app itself, by a secret made at each start; the gateway announces the phone on the home network in its place. The design is in the gateway's [docs/Relay.md](https://github.com/meiser79/intercom-gateway/blob/main/docs/Relay.md).

## Credits

- [Intercom Pocket](https://github.com/Eibelucas/intercom-pocket) by Eibelucas, the app this project grew out of. Its protocol implementation, phone-app integration, announcements, room groups and quiet hours are the foundation Intercom Satellite builds on. Thank you!
- [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) by Xavier Larrea, the kiosk app and intercom protocol this app talks to.
- [Material Design Icons](https://pictogrammers.com/library/mdi/) by Pictogrammers for the room icons, [Material Icons](https://fonts.google.com/icons) by Google for the other icons, and the GitHub mark from [Octicons](https://primer.style/octicons/) by GitHub.
- [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd), [OkHttp](https://square.github.io/okhttp/) and [Material Components for Android](https://github.com/material-components/material-components-android).

Licenses of the bundled libraries: [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt).

## License

[Apache License 2.0](LICENSE); see [NOTICE](NOTICE) for attribution. The bundled libraries and icons keep their own licenses, listed in [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt).
