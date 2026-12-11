package me.meiser79.intercomsatellite;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import okhttp3.mockwebserver.*;

import org.junit.*;

import java.util.concurrent.TimeUnit;

/** A call taken on a headset, car or watch, through Telecom; hardware audio is replaced. */
public class TelecomAnswerTest {
    Engine engine;
    AudioPipe audio;
    MockWebServer kiosk;
    Wire remote = new Wire("shared");

    @Before
    public void setup() throws Exception {
        kiosk = new MockWebServer();
        kiosk.setDispatcher(
                new Dispatcher() {
                    public MockResponse dispatch(RecordedRequest r) {
                        return new MockResponse().setBody("{\"ok\":true}");
                    }
                });
        kiosk.start();
        Config config = mock(Config.class);
        when(config.key()).thenReturn("shared");
        when(config.id()).thenReturn("phone");
        when(config.speakerDefault()).thenReturn(true);
        audio = mock(AudioPipe.class);
        audio.microphoneAvailable = true;
        engine = new Engine(null, new TestMessages(), config, () -> {}, audio);
        engine.running = true;
        assertEquals(
                "ringing",
                engine.incoming(
                                Wire.obj(
                                        "call",
                                        "first",
                                        "from",
                                        Wire.obj(
                                                "id",
                                                "kiosk",
                                                "name",
                                                "Kitchen",
                                                "port",
                                                kiosk.getPort(),
                                                "tls",
                                                false)),
                                remote.token("first", "kiosk"),
                                "127.0.0.1")
                        .optString("status"));
    }

    @After
    public void cleanup() throws Exception {
        engine.stop();
        engine.io.awaitTermination(5, TimeUnit.SECONDS);
        kiosk.shutdown();
    }

    @Test
    public void takenRemotelyTheMicrophoneOpensAndTheRouteStays() throws Exception {
        engine.answerRemotely();
        assertEquals("connecting", engine.state);
        verify(audio).start(true);
        engine.attach("first", mock(IntercomServer.Link.class));
        assertTrue(engine.handsFree);
        assertTrue(engine.sending);
        // The loudspeaker default is for calls taken on the phone, not in the car.
        assertFalse(engine.speaker);
    }

    @Test
    public void telecomMuteClosesAndOpensTheMicrophone() throws Exception {
        engine.answerRemotely();
        engine.attach("first", mock(IntercomServer.Link.class));
        engine.telecomMute(true);
        assertFalse(engine.sending);
        assertFalse(engine.handsFree);
        engine.telecomMute(false);
        assertTrue(engine.sending);
        assertTrue(engine.handsFree);
    }

    @Test
    public void muteBeforeTheVoiceLinkIsKept() throws Exception {
        engine.telecomMute(true);
        engine.answerRemotely();
        engine.attach("first", mock(IntercomServer.Link.class));
        assertTrue(engine.handsFree);
        assertFalse(engine.sending);
    }

    @Test
    public void answeredInTheAppPushToTalkStays() throws Exception {
        engine.answer();
        engine.attach("first", mock(IntercomServer.Link.class));
        assertFalse(engine.handsFree);
        assertFalse(engine.sending);
        assertFalse(engine.answeredRemotely);
    }

    @Test
    public void theEndForgetsTheRemoteAnswer() throws Exception {
        engine.telecomMute(true);
        engine.answerRemotely();
        engine.finish("Call ended", true);
        assertFalse(engine.answeredRemotely);
        assertFalse(engine.telecomMuted);
    }
}
