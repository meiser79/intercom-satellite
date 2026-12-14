# Intercom Satellite – Call audio

Where a call plays, and how muting is shared with a watch, the car or a headset.

## Who decides

Calls with a single kiosk are Android calls: the app hands them to Android's Telecom through Core-Telecom. Telecom then owns the audio route, and the app only *asks* it for an output. Announcements do not go through Telecom; for them, and for a call Telecom did not take, the app picks the output itself.

## Loudspeaker or not

The app first decides whether a call belongs on the loudspeaker:

| Situation | Loudspeaker |
|---|---|
| The speaker button on the call screen | Always wins, also while the kiosk still rings, until it is tapped again |
| Outgoing call, **Loudspeaker by default** on, no headset | From the start, ringback included; a choice made while it rings stays after the kiosk answers |
| Incoming call answered in the app, **Loudspeaker by default** on, no headset | When the call connects |
| Own camera turned on, or the video opened in full screen | Yes, unless a headset is in |
| Announcement received from a kiosk | Yes, unless a headset is in |
| Call answered on a watch, in the car or on a headset | No; it stays where Android put it, whatever the default says |
| Call moved to a watch, the car or a headset during the call | Off; the speaker button goes off too, so the call stays there |
| Announcement made from the phone | No, at first |

## Otherwise: the first available device

| Priority | Output |
|---|---|
| 1 | Bluetooth headset (classic, SCO) |
| 2 | Bluetooth LE headset |
| 3 | Hearing aid |
| 4 | USB headset |
| 5 | Wired headset with microphone |
| 6 | Wired headphones |
| 7 | Earpiece |

A headset connected during a call takes it over; one removed hands it down this list.

## What the app asks Telecom for

- **Loudspeaker wanted:** Telecom's speaker endpoint.
- **Headset seen:** Telecom's Bluetooth endpoint, then a wired headset.
- **Neither:** nothing, as long as the call is not on the loudspeaker. The call stays wherever Telecom plays it, such as on a Wear OS watch, which the app does not see as a headset. Only off the loudspeaker does it ask for the earpiece.

For an outgoing call the request goes out while it dials, so the ringback already plays there. Telecom can report the previous call's endpoint at first; the app asks once in any case and again if Telecom moves the call while it dials.

## Muting

The app's microphone state and Telecom's mute state follow each other:

- **Muted on a watch, in the car or on a headset:** Telecom tells the app, which closes the microphone; with hands-free on, the call screen shows it muted. Unmuted there, the microphone opens hands-free.
- **Call moved to a watch, the car or a headset during the call:** push-to-talk turns hands-free, as none of them can hold the talk button; a mute set there stays.
- **Microphone closed in the app**, by letting go of the talk button or turning hands-free off: the app sets the phone's microphone mute, which is how Telecom mutes calls itself, so Telecom passes it on to the watch, the car or the headset. With push-to-talk they show the call muted whenever the button is not held.
- Telecom reports a change only, plus the unmuted state at the start; the app takes every report that differs from what it knows. A report within 1.5 seconds of the app's own change counts as Telecom's echo of it, so quick push-to-talk does not mute itself.
- The phone's microphone is never left muted after a call.
- A Galaxy Watch4 was seen muting its own microphone without telling Telecom; such a mute stays on the watch.

## Outside this logic

- **Ringback:** plays on the call stream, so it goes wherever the call is routed.
- **A headset's play button:** for a call Android holds, Android answers and ends it with it; the app then keeps no media session of its own, which a watch would show as media controls.
- **Ringtone of an incoming call:** played like any phone ringtone; the phone's ringer settings apply.
