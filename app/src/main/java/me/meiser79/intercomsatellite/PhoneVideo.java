package me.meiser79.intercomsatellite;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Connection;
import android.telecom.VideoProfile;
import android.view.Display;
import android.view.Surface;

/**
 * The call's video as Android's phone app sees it. The phone app hands over its own surfaces for
 * the kiosk's picture and the self view, turns the camera on and off with session modify requests
 * and picks a camera; the picture comes from the same {@link VideoPipe} as in the app.
 */
final class PhoneVideo extends Connection.VideoProvider {
    private final Engine engine;
    private final DisplayManager displays;
    private int peerWidth, peerHeight, selfWidth, selfHeight;

    /**
     * The phone app tells the device's orientation only when the video starts, not when the phone
     * is turned during the call; the picture the kiosk gets follows the screen from here.
     */
    private final DisplayManager.DisplayListener turned =
            new DisplayManager.DisplayListener() {
                public void onDisplayChanged(int id) {
                    if (id == Display.DEFAULT_DISPLAY) followDisplay();
                }

                public void onDisplayAdded(int id) {}

                public void onDisplayRemoved(int id) {}
            };

    PhoneVideo(Context context, Engine engine) {
        this.engine = engine;
        displays = context.getSystemService(DisplayManager.class);
        displays.registerDisplayListener(turned, new Handler(Looper.getMainLooper()));
        followDisplay();
    }

    private void followDisplay() {
        Display d = displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (d != null) engine.video.rotation(d.getRotation() * 90);
    }

    /** The call's video state as Telecom names it. */
    static int state(Engine e) {
        return (e.cameraOn ? VideoProfile.STATE_TX_ENABLED : 0)
                | (e.farCamera ? VideoProfile.STATE_RX_ENABLED : 0);
    }

    @Override
    public void onSetCamera(String cameraId) {
        // Null means the phone app let go of the camera, as when it pauses video.
        if (cameraId == null) engine.camera(false);
        else engine.useCamera(cameraId);
    }

    @Override
    public void onSetPreviewSurface(Surface surface) {
        engine.video.selfSurface(VideoPipe.PHONE, surface);
    }

    @Override
    public void onSetDisplaySurface(Surface surface) {
        engine.video.farSurface(VideoPipe.PHONE, surface);
        // Sizes told before the phone app listened are lost, and without one it stretches the
        // picture over the whole screen; tell it again for each new surface.
        if (surface != null) resend(true);
    }

    @Override
    public void onSetDeviceOrientation(int rotation) {}

    @Override
    public void onSetZoom(float value) {}

    @Override
    public void onSendSessionModifyRequest(VideoProfile from, VideoProfile to) {
        boolean send = VideoProfile.isTransmissionEnabled(to.getVideoState());
        // Turning the camera on here is a tap in the phone app, like Turn camera on in the app.
        boolean ok = (!send || engine.video.cameraAllowed()) && engine.camera(send);
        receiveSessionModifyResponse(
                ok
                        ? Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS
                        : Connection.VideoProvider.SESSION_MODIFY_REQUEST_FAIL,
                to,
                new VideoProfile(state(engine)));
    }

    @Override
    public void onSendSessionModifyResponse(VideoProfile response) {}

    @Override
    public void onRequestCameraCapabilities() {
        resend(false);
    }

    /** Forgets the size last told, so {@link #update()} tells it again. */
    private synchronized void resend(boolean peer) {
        if (peer) peerWidth = peerHeight = 0;
        else selfWidth = selfHeight = 0;
        update();
    }

    @Override
    public void onRequestConnectionDataUsage() {
        setCallDataUsage(0);
    }

    @Override
    public void onSetPauseImage(Uri uri) {}

    /** Tells the phone app the pictures' sizes when they change. */
    synchronized void update() {
        VideoPipe v = engine.video;
        int farWidth = v.farWidth, farHeight = v.farHeight;
        if (farWidth > 0 && (farWidth != peerWidth || farHeight != peerHeight)) {
            peerWidth = farWidth;
            peerHeight = farHeight;
            changePeerDimensions(farWidth, farHeight);
        }
        int width = v.selfWidth, height = v.selfHeight;
        if (width > 0 && (width != selfWidth || height != selfHeight)) {
            selfWidth = width;
            selfHeight = height;
            // The phone app takes the camera's size as the sensor gives it, the long side first,
            // and turns it for the screen itself; a portrait size would give a squeezed,
            // landscape self view.
            changeCameraCapabilities(
                    new VideoProfile.CameraCapabilities(
                            Math.max(width, height), Math.min(width, height)));
        }
    }

    /** The phone app's surfaces are gone with the call. */
    void release() {
        displays.unregisterDisplayListener(turned);
        engine.video.selfSurface(VideoPipe.PHONE, null);
        engine.video.farSurface(VideoPipe.PHONE, null);
    }
}
