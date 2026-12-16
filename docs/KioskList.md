# Intercom Satellite – The kiosk list

How the app knows which kiosks there are, and how it reaches each of them. 
## Why a rebuild

The list is one map, `Engine.peers`, keyed by address, that about ten places change on their own terms: mDNS adds and turns relayed kiosks direct, the check removes the phone itself, duplicates and kiosks silent for two minutes, the relay adds and removes on tunnel events, the direct check and a resumed call flip `viaRelay`. A failed check *deletes* an entry, and only another event from the right source brings it back. Each fix so far supplied such an event for one path (mDNS resolving again, the relay list matched on every tick); the next path that misses one drops kiosks again.

Two questions are mixed up there:

1. **Which kiosks are there?** Only the sources know: kiosks added by hand, mDNS on the network, the gateway's list through the relay.
2. **How is each one reached right now?** Only the check knows: directly, through the relay, or not at all.

## The model

### Sources

Each source keeps its own view and nothing else.

| Source | Holds | An entry leaves when |
|---|---|---|
| **Manual** | Addresses added by hand (host, port, TLS), saved | It is removed by hand |
| **Network** | Kiosks mDNS resolved: id, name, address, admin port, TLS | Android reports the service lost, or it has not answered at that address for two minutes while the phone is on a local network |
| **Relay** | The gateway's last list: id, name, home address, port, TLS | A new list leaves it out, or the relay is switched off |

The relay's list stays while the tunnel is down or paused at home: the gateway is the one that knows the kiosks at home, and a tunnel that reconnects should not make the list flicker. Off the relay, those kiosks show as unreachable, not gone.

### The list

The list is computed from the sources in one place, `reconcile()`, keyed by kiosk id:

- A kiosk named by any source is in the list, once, under its id.
- An address added by hand whose kiosk has not answered yet has no id; it is listed under its address until it does.
- The phone itself never is.
- A kiosk leaves the list only when no source names it any more. A check never removes anything.

`reconcile()` runs whenever a source changes and with every regular check, and is cheap: it compares and keeps the existing entries, so a call or the UI that holds a `Peer` keeps the same object.

### Paths

Each kiosk has the addresses its sources give:

- **Direct**: the address from mDNS or added by hand, and, on a local network, also the home address the relay names.
- **Relay**: the home address through the tunnel, while it is up.

The check tries the path the kiosk is on first, then the other: an address at home that stays silent elsewhere holds a kiosk on the relay up only until the connection times out. The first that answers sets the kiosk's *path* and status; none answering makes it unreachable, with the path kept for the next try. Calls, announcements, resume and the widgets use the kiosk's path and never pick an entry by `viaRelay` themselves.

The rules that stay:

- Without a local network (mobile data alone) direct addresses are not tried.
- Kiosks reached through the relay are checked only while the app is on screen, apart from once per new tunnel or list.
- On a local network, direct addresses of kiosks reached through the relay are tried every minute (today's `checkDirect`).
- A 429 keeps the kiosk as it was and asks again shortly.
- The relay pauses while any kiosk's path is direct and ready; during a call that waits for its end. The regular check resumes it once none is, also when the list is empty: started at home, the relay paused before the gateway named any kiosk, and leaving the Wi-Fi takes the kiosks mDNS found out of the list.

### Who changes what

| Event | Changes |
|---|---|
| mDNS resolved or lost a service | Network source, then `reconcile()` |
| Kiosk added or removed by hand | Manual source, then `reconcile()` |
| Gateway sent a list; relay switched off | Relay source, then `reconcile()` |
| Tunnel up or down, network changed | Nothing in the list; the next check picks the paths |
| A check answered or failed | Only that kiosk's path and status |

## What goes away

- `found()`'s merge into a relayed entry, `syncRelayPeers()`, removing duplicates by id, dropping found kiosks after two minutes, `checkDirect()` flipping `viaRelay`, and `pathTo()`'s search for the right entry.
- `Peers.ready()` choosing between a direct and a relayed entry for the same id.

## Tests

`reconcile()` takes no network and is tested as a plain function:

- A kiosk in the relay's list stays when it stops answering directly; its path turns to the relay.
- A kiosk found by mDNS and named by the relay is listed once.
- The relay's tunnel going down keeps its kiosks, unreachable; the relay switched off removes them.
- A kiosk that moved to a new address is listed once, at the new one.
- An address added by hand stays when it does not answer.
- The phone's own id is never listed.

They are in `KioskListTest`; `PeerCleanupTest`, `RelayHomeTest` and `RegularCheckTest` test the check on the new model.
