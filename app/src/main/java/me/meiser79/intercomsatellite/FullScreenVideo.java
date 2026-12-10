package me.meiser79.intercomsatellite;

import android.app.Activity;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.button.MaterialButton;

/**
 * A video call over the whole screen, without the system bars: the other side's picture as large
 * as it fits, this phone's camera in a corner, and the call's controls, which a tap on the
 * picture hides and shows. Like the camera, it turns the loudspeaker on unless a headset is in.
 * Back or its button returns to the call screen; it closes by itself when the call ends or no
 * picture is left. Its views take over the pictures from the call screen while it shows
 * (VideoPipe.FULL).
 */
final class FullScreenVideo {
    final MaterialButton mic, speaker, camera, switchCamera, end;

    private final View frame, selfCard, controls, exit;
    private final TextureView farView, selfView;
    private final TextView note;
    private final CallPanel.Host host;
    private final Window window;
    private final OnBackPressedCallback leaveOnBack =
            new OnBackPressedCallback(false) {
                @Override
                public void handleOnBackPressed() {
                    leave();
                }
            };
    private Surface farSurface;
    private SurfaceTexture selfTexture;
    private boolean shown, controlsShown = true, lightBars;
    private int shownFarWidth = -1, shownFarHeight = -1, shownSelfWidth = -1, shownSelfHeight = -1,
            shownRoomWidth = -1, shownRoomHeight = -1;

    FullScreenVideo(View frame, CallPanel.Host host) {
        this.frame = frame;
        this.host = host;
        Activity activity = (Activity) frame.getContext();
        window = activity.getWindow();
        farView = frame.findViewById(R.id.full_far);
        selfView = frame.findViewById(R.id.full_self);
        selfCard = frame.findViewById(R.id.full_self_card);
        note = frame.findViewById(R.id.full_note);
        controls = frame.findViewById(R.id.full_controls);
        exit = frame.findViewById(R.id.full_exit);
        mic = frame.findViewById(R.id.full_mic);
        speaker = frame.findViewById(R.id.full_speaker);
        camera = frame.findViewById(R.id.full_camera);
        switchCamera = frame.findViewById(R.id.full_switch_camera);
        end = frame.findViewById(R.id.full_end);

        exit.setOnClickListener(v -> leave());
        frame.setOnClickListener(v -> showControls(!controlsShown));
        if (activity instanceof ComponentActivity)
            ((ComponentActivity) activity)
                    .getOnBackPressedDispatcher()
                    .addCallback((ComponentActivity) activity, leaveOnBack);
        // Clear of a camera cutout, and of the system bars while they are swiped in; the same on
        // both sides, so the picture and the controls stay in the middle of the screen also when
        // a turned phone has its cutout on one side.
        ViewCompat.setOnApplyWindowInsetsListener(
                frame,
                (v, insets) -> {
                    Insets safe =
                            insets.getInsets(
                                    WindowInsetsCompat.Type.systemBars()
                                            | WindowInsetsCompat.Type.displayCutout());
                    int side = Math.max(safe.left, safe.right);
                    v.setPadding(side, safe.top, side, safe.bottom);
                    return insets;
                });
        frame.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    Engine e = host.engine();
                    if (shown && e != null) layout(e);
                });
        setUpViews();
    }

    boolean shown() {
        return shown;
    }

    /** Whether the call has a picture to show in full screen. */
    static boolean possible(Engine e) {
        return e != null && e.active() && !e.phoneManaged && (e.cameraOn || e.farCamera);
    }

    void enter() {
        Engine e = host.engine();
        if (shown || !possible(e)) return;
        shown = true;
        leaveOnBack.setEnabled(true);
        e.speakerForPicture();
        frame.setVisibility(View.VISIBLE);
        showControls(true);
        WindowInsetsControllerCompat bars =
                WindowCompat.getInsetsController(window, window.getDecorView());
        lightBars = bars.isAppearanceLightStatusBars();
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);
        bars.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        bars.hide(WindowInsetsCompat.Type.systemBars());
        shownFarWidth = shownFarHeight = shownSelfWidth = shownSelfHeight = -1;
        render(e);
    }

    void leave() {
        if (!shown) return;
        shown = false;
        leaveOnBack.setEnabled(false);
        frame.setVisibility(View.GONE);
        WindowInsetsControllerCompat bars =
                WindowCompat.getInsetsController(window, window.getDecorView());
        bars.show(WindowInsetsCompat.Type.systemBars());
        bars.setAppearanceLightStatusBars(lightBars);
        bars.setAppearanceLightNavigationBars(lightBars);
        // A hidden TextureView keeps its surface, which would keep the pictures from the call
        // screen.
        Engine e = host.engine();
        if (e != null) {
            e.video.farSurface(VideoPipe.FULL, null);
            e.video.selfSurface(VideoPipe.FULL, null);
        }
    }

    /** What changed in the call: closes when there is no picture left, else shows what there is. */
    void render(Engine e) {
        if (!shown) return;
        if (!possible(e)) {
            leave();
            return;
        }
        farView.setVisibility(e.farCamera ? View.VISIBLE : View.INVISIBLE);
        selfCard.setVisibility(e.cameraOn ? View.VISIBLE : View.GONE);
        if (farSurface != null) e.video.farSurface(VideoPipe.FULL, farSurface);
        e.video.selfSurface(VideoPipe.FULL, e.cameraOn ? selfTexture : null);
        layout(e);
    }

    /** Where the kiosk's picture is on screen, or null when it is not shown here. */
    Rect farBounds() {
        Rect r = new Rect();
        return shown && farView.isShown() && farView.getGlobalVisibleRect(r) ? r : null;
    }

    /** Where this phone's camera is on screen, or null when it is not shown here. */
    Rect selfBounds() {
        Rect r = new Rect();
        return shown && selfView.isShown() && selfView.getGlobalVisibleRect(r) ? r : null;
    }

    void showNote(int text) {
        note.setVisibility(text == 0 ? View.GONE : View.VISIBLE);
        if (text != 0) note.setText(text);
    }

    private void showControls(boolean show) {
        controlsShown = show;
        int v = show ? View.VISIBLE : View.GONE;
        controls.setVisibility(v);
        exit.setVisibility(v);
    }

    /** The kiosk's picture as large as it fits, uncut; this phone's camera at its shape. */
    void layout(Engine e) {
        VideoPipe v = e.video;
        int roomWidth = frame.getWidth() - frame.getPaddingLeft() - frame.getPaddingRight();
        int roomHeight = frame.getHeight() - frame.getPaddingTop() - frame.getPaddingBottom();
        if (roomWidth <= 0 || roomHeight <= 0) return;
        int farWidth = v.farWidth, farHeight = v.farHeight;
        int selfWidth = v.selfWidth, selfHeight = v.selfHeight;
        if (farWidth == shownFarWidth
                && farHeight == shownFarHeight
                && selfWidth == shownSelfWidth
                && selfHeight == shownSelfHeight
                && roomWidth == shownRoomWidth
                && roomHeight == shownRoomHeight) return;
        if (farWidth > 0 && farHeight > 0) {
            float scale = Math.min((float) roomWidth / farWidth, (float) roomHeight / farHeight);
            setSize(farView, Math.round(farWidth * scale), Math.round(farHeight * scale));
        } else {
            int all = ViewGroup.LayoutParams.MATCH_PARENT;
            setSize(farView, all, all);
        }
        float density = frame.getResources().getDisplayMetrics().density;
        // A little larger than on the call screen, but never more than a third of the screen.
        int selfLong = Math.min(Math.round(160 * density), Math.min(roomWidth, roomHeight) / 3);
        if (selfWidth > 0 && selfHeight > 0) {
            if (selfHeight >= selfWidth)
                setSize(selfCard, selfLong * selfWidth / selfHeight, selfLong);
            else setSize(selfCard, selfLong, selfLong * selfHeight / selfWidth);
        }
        shownFarWidth = farWidth;
        shownFarHeight = farHeight;
        shownSelfWidth = selfWidth;
        shownSelfHeight = selfHeight;
        shownRoomWidth = roomWidth;
        shownRoomHeight = roomHeight;
    }

    private static void setSize(View view, int width, int height) {
        ViewGroup.LayoutParams p = view.getLayoutParams();
        if (p.width == width && p.height == height) return;
        p.width = width;
        p.height = height;
        view.setLayoutParams(p);
    }

    /** Hands the picture surfaces to the call's video while full screen shows. */
    private void setUpViews() {
        farView.setSurfaceTextureListener(
                new TextureView.SurfaceTextureListener() {
                    public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
                        farSurface = new Surface(t);
                        Engine e = host.engine();
                        if (e != null && shown) e.video.farSurface(VideoPipe.FULL, farSurface);
                    }

                    public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {}

                    public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
                        Engine e = host.engine();
                        if (e != null) e.video.farSurface(VideoPipe.FULL, null);
                        if (farSurface != null) farSurface.release();
                        farSurface = null;
                        return true;
                    }

                    public void onSurfaceTextureUpdated(SurfaceTexture t) {}
                });
        selfView.setSurfaceTextureListener(
                new TextureView.SurfaceTextureListener() {
                    public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
                        selfTexture = t;
                        Engine e = host.engine();
                        if (e != null && shown && e.cameraOn)
                            e.video.selfSurface(VideoPipe.FULL, t);
                    }

                    public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {}

                    public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
                        Engine e = host.engine();
                        if (e != null) e.video.selfSurface(VideoPipe.FULL, null);
                        selfTexture = null;
                        return true;
                    }

                    public void onSurfaceTextureUpdated(SurfaceTexture t) {}
                });
    }
}
