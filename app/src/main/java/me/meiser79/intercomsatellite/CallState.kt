package me.meiser79.intercomsatellite

/** Where the intercom is with a call or announcement; one at a time. */
enum class CallState {
    /** No call. */
    IDLE,

    /** An outgoing call waits for the kiosk to take it. */
    CALLING,

    /** A call from a kiosk rings here. */
    RINGING,

    /** A call was taken; its voice link opens. */
    CONNECTING,

    /** An announcement from a kiosk plays here. */
    LISTENING,

    /** A call with a kiosk is underway. */
    IN_CALL,

    /** This phone makes an announcement to kiosks. */
    BROADCASTING,
}
