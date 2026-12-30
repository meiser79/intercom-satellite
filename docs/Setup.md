# Intercom Satellite – Setup

1. Install a signed APK on your phone. The build from this repository is unsigned and must be signed before installation; sign every update with the same key so settings are kept.

2. On each kiosk, enable **Remote Administration**, **Find other kiosks** and **Intercom** in Kiosk Satellite, and copy the intercom key. In the app, open **Settings** (top bar) and enter exactly the same key.

3. The phone and the kiosks need a direct connection on the same network, over Wi-Fi or Ethernet. Guest networks with client isolation block calls. If a kiosk is not found automatically, choose **Add kiosk** and enter its address, for example `192.168.1.50` or `kitchen.local`. The default port is 2324; add a different port after a colon. For an encrypted connection, start with `https://`.

4. Choose **Call** on a kiosk card. Hold the talk button to speak (push-to-talk), or tap the push-to-talk button in the row below to talk hands-free. The same row turns the camera on and off, switches cameras and turns the loudspeaker on and off. **Settings** picks whether calls start with push-to-talk and on the loudspeaker. Calls ring in the app and are Android calls too, so a Bluetooth headset, the car or a watch shows them and can answer, mute and end them. They stay out of the phone app's call log; the app keeps its own.

5. **Start announcement** offers all available kiosks, a one-time selection, or a saved room group. Create groups of 1–32 previously connected kiosks under **Room groups** in the top bar of the home screen. The announcement shows each room's status: connected, unreachable or declined. Unreachable group members are skipped, and an empty selection never calls everyone. The microphone starts muted. A declined or failed kiosk does not end the other connections.

6. For a home-screen widget, first connect a kiosk in the app. Then add the **Kiosk widget** and pick its kiosk. **Call** or **Video** opens the app, rechecks the kiosk and calls it; the video button shows only for kiosks that support video. A badge on the room icon shows whether the kiosk is online, on Do not disturb or offline, in the app's kiosk list as well; kiosks are checked every 20 seconds, so a change can take that long to show. The **Announcement** widget starts an announcement to all kiosks or a room group.

7. Optional settings: reception after restart, quiet hours with weekdays and exceptions (during quiet hours the excepted kiosks show the phone as ready, the others as Do not disturb), following Android's Do not disturb, a ringtone, light/dark/system theme. The app follows the wallpaper-based Material You colors of your device. Open the call history from the top bar of the home screen. Change a kiosk's name, symbol, ringtone and favorite status through the options button on its card (**Edit**).

8. In **Settings**, switch **Receive announcements** off to refuse announcements. Individual calls can still ring; quiet hours and **Do not disturb** apply in addition.

9. **Do not disturb for …** on the home screen offers 30 minutes, two hours, until 07:00 tomorrow, or no end. The end time survives a restart. Turning it off ends the timer immediately. When it expires, your scheduled quiet hours stay active; the status notification follows while reception is running, with the screen off when it turns on.

## Calls away from home

Away from home, over mobile data or another Wi-Fi, the app reaches the kiosks through Home Assistant. This needs the [Intercom Gateway for Kiosk Satellite](https://github.com/meiser79/intercom-gateway) app in Home Assistant, set up with the same intercom key, and Home Assistant reachable from outside over `https://`, through Nabu Casa or your own reverse proxy.

1. In Home Assistant, sign in as the user the phone should use (it need not be an administrator) and create a token under **Profile → Security → Long-lived access tokens**.
2. In the app, under **Settings → Calls away from home**, turn it on and enter the **Home Assistant address** you use from outside, for example `https://ha.example.org`, and the **token**.
3. Connect the phone to the home Wi-Fi once. The gateway announces itself there, and the app fills in the **App slug** by itself. Away from home, copy the slug from the gateway's settings page in Home Assistant instead.

The status below the fields shows what the connection is doing:

| Status | Meaning |
| --- | --- |
| Connected: N kiosks, reachable at port P. | Kiosks can be called and can call this phone, with video too. The home screen shows *Via Home Assistant* in place of the phone's address. |
| At home: the kiosks are reached directly. | The phone is on the home network; the connection waits until you leave. |
| Connecting… | The app is connecting, or trying again after an error. |
| Home Assistant rejected the token. | Create a new token and paste it. |
| The gateway app is not known yet. | Connect to the home Wi-Fi once, or enter the slug. |
| The gateway app was not found. | Check the slug, and that the gateway is installed and started. |
| The gateway refused the phone: the intercom key differs. | Use the same key in the app and the gateway. |
| Home Assistant cannot be reached. / answered with HTTP … | Check the address and the phone's internet connection. |
| The secure connection to Home Assistant failed. | The certificate of Home Assistant's address is not trusted by the phone. |

Away from home the app keeps the connection open in the background, which needs **Background reception**. If the connection drops every minute, the reverse proxy in front of Home Assistant closes quiet connections; how to raise its timeouts is described in the gateway's [Reverse proxy: idle timeouts](https://github.com/meiser79/intercom-gateway/blob/main/docs/Relay.md#reverse-proxy-idle-timeouts). The token is stored encrypted on the phone; a settings export carries it in plain text, as the intercom key.

## Android Auto

With the phone connected to the car, Android Auto lists Intercom Satellite among the calling apps. It shows the kiosks, favorites first, to call with a tap, a switch for **Do not disturb**, and the call list to call back. Calls appear in Android Auto's own call screen. The microphone permission must already be granted on the phone.

### Installing for the car

In a car, Android Auto only shows apps of this kind that Android installed from Google Play. It checks two entries Android keeps for every app: who asked for the installation and which store installed it. **Unknown sources** in Android Auto's developer settings does not help, as it covers media apps only; Google's Desktop Head Unit for developers is the only screen that skips the check, which is why the app can show there and not in the car. [KingInstaller](https://github.com/fcaronte/KingInstaller) installs the APK through Android's own package installer with Google Play as the store, which Android Auto accepts.

1. If the app is already installed and a reinstall below does not give the right entries, keep the settings first: **Settings**, **Export settings**, which saves them to a file with the intercom key. Then uninstall the app, so the next installation starts a new record.
2. Install KingInstaller from its [releases](https://github.com/fcaronte/KingInstaller/releases).
3. Open the Intercom Satellite APK in KingInstaller and install it the classic way, with none of its switches turned on.
4. Check the record. KingInstaller's app check should show **Requested by: Package Installer** and **Installed by: Play Store**. With adb:

   ```
   adb shell dumpsys package me.meiser79.intercomsatellite | grep -E "installerPackageName|initiatingPackageName"
   ```

   It should print:

   ```
   installerPackageName=com.android.vending
   initiatingPackageName=com.google.android.packageinstaller
   ```

5. If the record differs, the classic way does not work on this phone; use Shizuku-Next:
   1. Install and start [Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next) as its guide describes; it can start without Wi-Fi.
   2. In KingInstaller turn on **Shizuku Trick** and allow KingInstaller to use Shizuku-Next.
   3. Install the APK again and check the record as in step 4.
6. If you uninstalled the app in step 1, open it, use **Import settings** with the exported file and grant its permissions again.
7. In Android Auto's settings on the phone, open **Customize launcher** and make sure Intercom Satellite is ticked. No car is needed for this.

Install every update the same way. An update through `adb install`, a file manager or a browser replaces the record, and the app is missing in the car again until it is installed through KingInstaller once more.

If the app still does not show in the car:

- Force-stop Android Auto in the phone's app settings, then open **Customize launcher** again; Android Auto keeps its verdict on an app until the app changes or Android Auto's data is cleared.
- Check the reason Android Auto gives, with the phone connected to the car: `adb logcat | grep CAR.VALIDATOR`. `Package DENIED; failed all other checks [me.meiser79.intercomsatellite]` means the record is still not accepted.

## Reception while the phone is locked

When the intercom first runs, the app asks to allow unrestricted battery use, and, while calls ring in the app, to show them full screen on the lock screen. Whatever you skip or later take back shows up in **Settings** as **Background reception** or **Calls on the lock screen**. Some manufacturers still limit background activity. Active reception uses more battery. **Turn off availability** stops it; the app then does not start automatically after a restart.

During an incoming call, the app is shown above the lock screen. At all other times it stays behind the lock screen.

## Security

TLS must be set the same way on the phone and the kiosk. Kiosk certificates are self-signed; like the kiosks among themselves, the app takes them without a confirmation, so TLS keeps calls from being overheard and the intercom key decides who may call. The app never falls back to an unencrypted connection.

Calls away from home go through your own Home Assistant, signed in with your token; the gateway takes only phones with the intercom key and lets them reach only the kiosks.

Calls are not recorded and no cloud is used. Minimum supported version: Android 10.
