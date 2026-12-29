package com.limelight.utils;

import static android.view.MotionEvent.*;
import static com.limelight.nvstream.input.MouseButtonPacket.BUTTON_LEFT;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.util.ReflectionHelpers.callInstanceMethod;
import static org.robolectric.util.ReflectionHelpers.getField;
import static org.robolectric.util.ReflectionHelpers.setField;

import android.app.Application;
import android.content.Intent;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.RadioGroup;
import com.limelight.Game;
import com.limelight.binding.input.capture.InputCaptureProvider;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.streamhub.HubDesktopInput;
import com.limelight.streamhub.HubGamePanelBridge;
import com.limelight.streamhub.HubStreamWarnings;
import com.limelight.streamhub.RtInputToolbar;
import com.limelight.ui.StreamView;
import java.util.ArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, application = Application.class, qualifiers = "mdpi")
public class HubTouchGestureTest {
    private static final int SECOND_DOWN = ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT);
    private static final int SECOND_UP = ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT);
    private final NvConnection conn = mock(NvConnection.class);
    private Game game;
    private StreamView stream;
    private View background;
    private PanZoomHandler viewport;
    private RtInputToolbar toolbar;
    private long now = 1000, down;

    @Before public void setUp() {
        game = spy(Robolectric.buildActivity(Game.class, new Intent().putExtra("HubManaged", true)).get());
        doNothing().when(game).updatePipAutoEnter();
        doNothing().when(game).toggleKeyboard();
        FrameLayout parent = new FrameLayout(game);
        background = new View(game);
        stream = new StreamView(game);
        parent.addView(background);
        parent.addView(stream);
        parent.layout(0, 0, 1000, 600);
        background.layout(0, 0, 1000, 600);
        background.setOnTouchListener(game);
        stream.layout(0, 0, 1000, 600);
        PreferenceConfiguration prefs = new PreferenceConfiguration();
        prefs.ignoreSynthEvents = false;
        when(conn.isInputEnabled()).thenReturn(true);
        setField(game, "connected", true);
        setField(game, "conn", conn);
        setField(game, "streamHubMode", "remote");
        setField(game, "streamView", stream);
        setField(game, "prefConfig", prefs);
        viewport = new PanZoomHandler(game, game, stream, prefs);
        setField(game, "panZoomHandler", viewport);
        viewport.handleSurfaceChange();
        game.getSharedPreferences("streamhub_controls", 0).edit().putInt("input_mode", 3).apply();
        callInstanceMethod(game, "initMouseMode");
    }

    private RtInputToolbar.Callbacks controls() {
        setField(game, "rootView", background.getParent());
        setField(game, "inputCaptureProvider", mock(InputCaptureProvider.class));
        setField(game, "hubWarnings", new HubStreamWarnings(game));
        toolbar = callInstanceMethod(game, "createHubInputToolbar");
        setField(game, "streamHubInputToolbar", toolbar);
        return getField(toolbar, "callbacks");
    }

    @After public void tearDown() {
        if (toolbar != null) toolbar.dispose();
    }

    @Test public void gestureOptInPreservesEarlierPreferencesAndSkipsTabletAndExternalDisplay() {
        RtInputToolbar.Callbacks callbacks = controls();
        var stored = game.getSharedPreferences("streamhub_controls", 0);
        PreferenceConfiguration prefs = getField(game, "prefConfig");
        assertTrue(callbacks.gestureAvailable());
        stored.edit().remove("input_mode").apply();
        callInstanceMethod(game, "initMouseMode");
        assertTrue(prefs.enableMultiTouchScreen);
        assertFalse(stored.contains("input_mode"));
        for (int mode : new int[] {0, 1, 2}) {
            stored.edit().putInt("input_mode", mode).putBoolean("touch_compatibility", mode == 0).apply();
            callInstanceMethod(game, "initMouseMode");
            assertEquals(mode, HubGamePanelBridge.inputMode(game));
            assertEquals(mode == 1, prefs.enableMultiTouchScreen);
            assertEquals(mode == 2, callbacks.trackpadMode());
            assertFalse(callbacks.gestureMode());
        }
        callbacks.setGestureMode();
        assertEquals(3, HubGamePanelBridge.inputMode(game));
        callInstanceMethod(game, "initMouseMode");
        assertTrue(callbacks.gestureMode());
        assertFalse(callbacks.trackpadMode());
        setField(game, "streamHubMode", "tablet");
        assertFalse(callbacks.gestureAvailable());
        callInstanceMethod(game, "initMouseMode");
        callbacks.setGestureMode();
        assertFalse(callbacks.gestureMode());
        assertTrue(prefs.enableMultiTouchScreen);
        assertEquals(3, HubGamePanelBridge.inputMode(game));
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_UP, 300, 200);
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_UP), eq(3), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        setField(game, "streamHubMode", "remote");
        setField(game, "onExternelDisplay", true);
        assertFalse(callbacks.gestureAvailable());
        callInstanceMethod(game, "initMouseMode");
        assertFalse(callbacks.gestureMode());
        setField(game, "onExternelDisplay", false);
        game.getIntent().putExtra("HubManaged", false);
        callbacks.setTrackpadMode(true);
        callbacks.setGestureMode();
        assertFalse(callbacks.gestureMode());
        assertEquals(2, HubGamePanelBridge.inputMode(game));
    }

    @Test public void gestureExitsThroughBothQuickButtonsAndEveryOpenMoreChoice() {
        RtInputToolbar.Callbacks callbacks = controls();
        RadioGroup group = (RadioGroup) callbacks.mouseModes(() -> {});
        assertEquals(-1, group.getCheckedRadioButtonId());
        assertTrue(callbacks.gestureMode());
        assertEquals(3, HubGamePanelBridge.inputMode(game));
        callbacks.setTrackpadMode(false);
        assertEquals(1, HubGamePanelBridge.inputMode(game));
        assertFalse(callbacks.gestureMode());
        assertEquals(group.getChildAt(1).getId(), group.getCheckedRadioButtonId());
        for (int mode : new int[] {1, 1, 0, 2}) {
            callbacks.setGestureMode();
            assertEquals(-1, group.getCheckedRadioButtonId());
            assertTrue(callbacks.gestureMode());
            assertEquals(3, HubGamePanelBridge.inputMode(game));
            group.getChildAt(mode).performClick();
            assertEquals(group.getChildAt(mode).getId(), group.getCheckedRadioButtonId());
            assertFalse(callbacks.gestureMode());
            assertEquals(mode, HubGamePanelBridge.inputMode(game));
            assertEquals(mode == 2, callbacks.trackpadMode());
            assertEquals(mode == 0, HubGamePanelBridge.compatibleTouch(game));
        }
        group.getChildAt(0).performClick();
        assertTrue(HubGamePanelBridge.compatibleTouch(game));
        callbacks.setGestureMode();
        assertTrue(HubGamePanelBridge.compatibleTouch(game));
        callbacks.setTrackpadMode(true);
        assertTrue(HubGamePanelBridge.compatibleTouch(game));
        assertFalse(callbacks.gestureMode());
        assertTrue(callbacks.trackpadMode());
        assertEquals(2, HubGamePanelBridge.inputMode(game));
        assertEquals(group.getChildAt(2).getId(), group.getCheckedRadioButtonId());
        callbacks.setGestureMode();
        callbacks.setTrackpadMode(false);
        assertFalse(callbacks.gestureMode());
        assertFalse(callbacks.trackpadMode());
        assertEquals(0, HubGamePanelBridge.inputMode(game));
        assertEquals(group.getChildAt(0).getId(), group.getCheckedRadioButtonId());
    }

    @Test public void toolbarButtonsAndMoreModesReflectTheActualGestureSelection() {
        RtInputToolbar.Callbacks callbacks = controls();
        toolbar.show();
        View direct = control("屏幕触控"), gesture = control("手势触控"), pad = control("触控板");
        View more = control("更多模式");
        assertTrue(gesture.isSelected());
        assertFalse(direct.isSelected());
        assertFalse(pad.isSelected());
        for (View button : new View[]{direct, pad}) {
            button.performClick();
            assertFalse(callbacks.gestureMode());
            assertTrue(button.isSelected());
            assertEquals(button == pad, callbacks.trackpadMode());
            gesture.performClick();
            assertTrue(callbacks.gestureMode());
            assertFalse(button.isSelected());
            more.performClick();
            RadioGroup group = getField(toolbar, "expandedInline");
            assertEquals(View.NO_ID, group.getCheckedRadioButtonId());
            assertEquals(3, HubGamePanelBridge.inputMode(game));
            group.getChildAt(0).performClick();
            assertTrue(direct.isSelected());
            assertFalse(gesture.isSelected());
            assertEquals(0, HubGamePanelBridge.inputMode(game));
            gesture.performClick();
        }
    }

    private View control(String label) {
        View[] sections = getField(toolbar, "sections");
        ArrayList<View> found = new ArrayList<>();
        sections[0].findViewsWithText(found, label, View.FIND_VIEWS_WITH_TEXT);
        assertEquals(label, 1, found.size());
        return found.get(0);
    }

    @Test public void focusLossModeChangeAndViewportResetDiscardPendingTap() {
        RtInputToolbar.Callbacks callbacks = controls();
        touch(ACTION_DOWN, 300, 200);
        game.onWindowFocusChanged(false);
        touch(ACTION_UP, 300, 200);
        game.onWindowFocusChanged(true);
        touch(ACTION_DOWN, 300, 200);
        callbacks.resetZoom();
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        callbacks.setTrackpadMode(true);
        touch(ACTION_UP, 300, 200);
        noPackets();
    }

    private void touch(int action, float... xy) {
        send(background, action, 0, 3, xy);
    }

    private void send(View source, int action, int flags, int firstId, float... xy) {
        now += 12;
        if (action == ACTION_DOWN) down = now;
        int count = xy.length / 2;
        PointerProperties[] ids = new PointerProperties[count];
        PointerCoords[] coords = new PointerCoords[count];
        for (int i = 0; i < count; i++) {
            ids[i] = new PointerProperties();
            ids[i].id = firstId + i;
            ids[i].toolType = TOOL_TYPE_FINGER;
            coords[i] = new PointerCoords();
            coords[i].x = xy[i*2];
            coords[i].y = xy[i*2+1];
            coords[i].pressure = 1;
        }
        MotionEvent event = MotionEvent.obtain(down, now, action, count, ids, coords,
                0, 0, 1, 1, 1, 0, InputDevice.SOURCE_TOUCHSCREEN, flags);
        try {
            assertTrue(game.handleMotionEvent(source, event));
        } finally {
            event.recycle();
        }
    }

    private void noPackets() {
        verify(conn, atLeastOnce()).isInputEnabled();
        verifyNoMoreInteractions(conn);
    }

    @Test public void zoomedSurfaceUsesParentPixelsForPanAndCurrentContentForTap() {
        viewport.setInitialZoomAndPan(2, -200, -100);
        send(stream, ACTION_DOWN, 0, 3, 250, 150);
        send(stream, ACTION_MOVE, 0, 3, 300, 175);
        send(stream, ACTION_UP, 0, 3, 250, 150);
        assertEquals(-100, stream.getX(), .01f);
        assertEquals(-50, stream.getY(), .01f);
        noPackets();
        send(stream, ACTION_DOWN, 0, 3, 250, 150);
        send(stream, ACTION_UP, 0, 3, 252, 151);
        touch(ACTION_DOWN, 404, 252);
        touch(ACTION_UP, 404, 252);
        InOrder order = inOrder(conn);
        for (int i = 0; i < 2; i++) {
            order.verify(conn).sendMousePosition((short)252, (short)151, (short)1000, (short)600);
            order.verify(conn).sendMouseButtonDown(BUTTON_LEFT);
            order.verify(conn).sendMouseButtonUp(BUTTON_LEFT);
        }
        noPackets();
    }

    @Test public void unzoomedSwipeReturningToOriginHoldCancelAndFarLiftNeverClick() {
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_MOVE, 390, 220);
        touch(ACTION_MOVE, 300, 200);
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        now += 500;
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_CANCEL, 300, 200);
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        send(background, ACTION_UP, FLAG_CANCELED, 3, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_UP, 400, 200);
        assertEquals(1, viewport.getScaleFactor(), 0);
        assertEquals(0, stream.getX(), 0);
        noPackets();
    }

    @Test public void letterboxNeverClicksOrScrollsAtTheNearestVideoEdge() {
        stream.layout(0, 0, 1000, 400);
        viewport.handleSurfaceChange();
        touch(ACTION_DOWN, 300, 20);
        touch(ACTION_UP, 300, 20);
        touch(ACTION_DOWN, 300, 20);
        touch(SECOND_DOWN, 300, 20, 500, 20);
        touch(ACTION_MOVE, 300, 60, 500, 60);
        touch(SECOND_UP, 300, 60, 500, 60);
        touch(ACTION_UP, 300, 60);
        noPackets();
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_UP, 300, 200);
        verify(conn).sendMousePosition((short)300, (short)100, (short)1000, (short)400);
        verify(conn).sendMouseButtonDown(BUTTON_LEFT);
        verify(conn).sendMouseButtonUp(BUTTON_LEFT);
        noPackets();
    }

    @Test public void pinchActsOnFirstSpreadAndCannotTurnIntoWheelOrSingleFingerPan() {
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_MOVE, 200, 200, 600, 200);
        assertEquals(2, viewport.getScaleFactor(), .01f);
        assertEquals(-400, stream.getX(), .01f);
        assertEquals(-200, stream.getY(), .01f);
        touch(ACTION_MOVE, 200, 250, 600, 250);
        touch(ACTION_POINTER_UP, 200, 250, 600, 250);
        float y = stream.getY();
        send(background, ACTION_MOVE, 0, 4, 700, 350);
        send(background, ACTION_UP, 0, 4, 700, 350);
        assertEquals(-400, stream.getX(), .01f);
        assertEquals(y, stream.getY(), .01f);
        verify(game).updatePipAutoEnter();
        touch(ACTION_DOWN, 200, 250);
        touch(SECOND_DOWN, 200, 250, 600, 250);
        touch(ACTION_MOVE, 375, 250, 425, 250);
        touch(SECOND_UP, 375, 250, 425, 250);
        touch(ACTION_UP, 375, 250);
        assertEquals(1, viewport.getScaleFactor(), 0);
        noPackets();
    }

    @Test public void verticalWheelUsesLiveCenterAndPhysicalTravelAtZoomInEitherLiftOrder() {
        viewport.setInitialZoomAndPan(2, -200, -100);
        for (boolean first : new boolean[]{true, false}) {
            touch(ACTION_DOWN, 300, 200);
            touch(SECOND_DOWN, 300, 200, 500, 200);
            touch(ACTION_MOVE, 302, 240, 502, 240);
            touch(ACTION_MOVE, 302, 220, 502, 220);
            touch(ACTION_MOVE, 202, 220, 602, 220);
            touch(first ? ACTION_POINTER_UP : SECOND_UP, 202, 220, 602, 220);
            send(background, ACTION_MOVE, 0, first ? 4 : 3, 300, 300);
            send(background, ACTION_UP, 0, first ? 4 : 3, 300, 300);
            assertEquals(2, viewport.getScaleFactor(), 0);
            assertEquals(-200, stream.getX(), 0);
            assertEquals(-100, stream.getY(), 0);
            InOrder order = inOrder(conn);
            order.verify(conn).sendMousePosition((short)301, (short)170, (short)1000, (short)600);
            order.verify(conn).sendMouseHighResScroll((short)240);
            order.verify(conn).sendMousePosition((short)301, (short)160, (short)1000, (short)600);
            order.verify(conn).sendMouseHighResScroll((short)-120);
            noPackets();
            clearInvocations(conn);
        }
    }

    @Test public void horizontalTravelJitterAndTwoFingerTapStayLocal() {
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_MOVE, 302, 202, 499, 201);
        touch(ACTION_MOVE, 402, 224, 599, 225);
        touch(SECOND_UP, 402, 224, 599, 225);
        touch(ACTION_UP, 402, 224);
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(SECOND_UP, 300, 200, 500, 200);
        touch(ACTION_UP, 300, 200);
        assertEquals(1, viewport.getScaleFactor(), 0);
        noPackets();
    }

    @Test public void wheelTracksPointerIdsAccumulatesFractionsAndResetsOnCancel() {
        for (int i = 0; i < 2; i++) {
            touch(ACTION_DOWN, 500, 200);
            send(background, ACTION_POINTER_DOWN, 0, 2, 300, 200, 500, 200);
            send(background, ACTION_MOVE, 0, 2, 300, 220.125f, 500, 220.125f);
            send(background, ACTION_MOVE, 0, 2, 300, 220.25f, 500, 220.125f);
            send(background, ACTION_MOVE, 0, 2, 300, 220.25f, 500, 220.25f);
            send(background, ACTION_CANCEL, 0, 2, 300, 220.25f, 500, 220.25f);
            send(background, ACTION_MOVE, 0, 2, 300, 270, 500, 270);
            touch(ACTION_UP, 500, 270);
            InOrder order = inOrder(conn);
            order.verify(conn).sendMousePosition((short)400, (short)220, (short)1000, (short)600);
            order.verify(conn).sendMouseHighResScroll((short)120);
            order.verify(conn).sendMousePosition((short)400, (short)220, (short)1000, (short)600);
            order.verify(conn).sendMouseHighResScroll((short)1);
            noPackets();
            clearInvocations(conn);
        }
    }

    @Test public void cancelledThirdPointerDoesNotTriggerKeyboardOrPromoteOtherFingers() {
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_POINTER_DOWN | (2 << ACTION_POINTER_INDEX_SHIFT), 300, 200, 500, 200, 400, 300);
        send(background, ACTION_POINTER_UP | (2 << ACTION_POINTER_INDEX_SHIFT), FLAG_CANCELED, 3,
                300, 200, 500, 200, 400, 300);
        touch(ACTION_MOVE, 300, 280, 500, 280);
        touch(SECOND_UP, 300, 280, 500, 280);
        touch(ACTION_UP, 300, 280);
        verify(game, never()).toggleKeyboard();
        noPackets();
    }

    @Test public void thirdFingerKeepsKeyboardShortcutAndSuppressesTheRemainingPair() {
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_POINTER_DOWN | (2 << ACTION_POINTER_INDEX_SHIFT), 300, 200, 500, 200, 400, 300);
        touch(ACTION_POINTER_UP | (2 << ACTION_POINTER_INDEX_SHIFT), 300, 200, 500, 200, 400, 300);
        touch(ACTION_MOVE, 300, 280, 500, 280);
        touch(SECOND_UP, 300, 280, 500, 280);
        touch(ACTION_UP, 300, 280);
        verify(game).toggleKeyboard();
        noPackets();
    }

    @Test public void viewOnlyAllowsLocalZoomButNoWheelAndCannotPromoteAnOldTouch() {
        when(conn.isInputEnabled()).thenReturn(false);
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_MOVE, 300, 240, 500, 240);
        touch(ACTION_CANCEL, 300, 240, 500, 240);
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_MOVE, 200, 200, 600, 200);
        touch(ACTION_CANCEL, 200, 200, 600, 200);
        assertEquals(2, viewport.getScaleFactor(), .01f);
        touch(ACTION_DOWN, 300, 200);
        when(conn.isInputEnabled()).thenReturn(true);
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        when(conn.isInputEnabled()).thenReturn(false);
        touch(ACTION_UP, 300, 200);
        when(conn.isInputEnabled()).thenReturn(true);
        setField(game, "connected", false);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_UP, 300, 200);
        noPackets();
    }

    @Test public void screenTapAndPinchHandOffOriginalDownOnlyOnce() {
        controls().setTrackpadMode(false);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        touch(SECOND_DOWN, 300, 200, 500, 200);
        touch(ACTION_MOVE, 200, 200, 600, 200);
        touch(SECOND_UP, 200, 200, 600, 200);
        touch(ACTION_UP, 200, 200);
        InOrder order = inOrder(conn);
        int[] ids = {3, 3, 3, 4, 3, 4, 4, 3};
        byte[] types = {MoonBridge.LI_TOUCH_EVENT_DOWN, MoonBridge.LI_TOUCH_EVENT_UP,
                MoonBridge.LI_TOUCH_EVENT_DOWN, MoonBridge.LI_TOUCH_EVENT_DOWN,
                MoonBridge.LI_TOUCH_EVENT_MOVE, MoonBridge.LI_TOUCH_EVENT_MOVE,
                MoonBridge.LI_TOUCH_EVENT_UP, MoonBridge.LI_TOUCH_EVENT_UP};
        for (int i = 0; i < ids.length; i++) {
            order.verify(conn).sendTouchEvent(eq(types[i]), eq(ids[i]), anyFloat(), anyFloat(),
                    anyFloat(), anyFloat(), anyFloat(), anyShort());
        }
        noPackets();
    }

    @Test public void screenSwipeUsesPhysicalTravelAndKeepsItsTargetAcrossZoomAndSecondFinger() {
        controls().setTrackpadMode(false);
        viewport.setInitialZoomAndPan(2, -200, -100);
        send(stream, ACTION_DOWN, 0, 3, 250, 150);
        send(stream, ACTION_MOVE, 0, 3, 250, 130);
        send(stream, SECOND_DOWN, 0, 3, 250, 130, 400, 130);
        send(stream, SECOND_UP, 0, 3, 250, 130, 400, 130);
        send(stream, ACTION_MOVE, 0, 3, 250, 90);
        send(stream, ACTION_UP, 0, 3, 250, 90);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_MOVE, 300, 160);
        touch(ACTION_UP, 300, 160);
        verify(conn, times(2)).sendMousePosition((short)250, (short)150, (short)1000, (short)600);
        verify(conn, times(2)).sendMouseHighResScroll((short)-240);
        noPackets();
    }

    @Test public void screenSwipeNeverReplaysCancelledViewOnlyOrUnfocusedContacts() {
        controls().setTrackpadMode(false);
        touch(ACTION_DOWN, 300, 200);
        touch(ACTION_CANCEL, 300, 200);
        touch(ACTION_UP, 300, 200);
        touch(ACTION_DOWN, 300, 200);
        send(background, ACTION_UP, FLAG_CANCELED, 3, 300, 200);
        when(conn.isInputEnabled()).thenReturn(false);
        touch(ACTION_DOWN, 300, 200);
        when(conn.isInputEnabled()).thenReturn(true);
        touch(ACTION_MOVE, 300, 260);
        touch(ACTION_UP, 300, 260);
        touch(ACTION_DOWN, 300, 200);
        game.onWindowFocusChanged(false);
        game.onWindowFocusChanged(true);
        touch(ACTION_MOVE, 300, 260);
        touch(ACTION_UP, 300, 260);
        noPackets();
    }

    @Test public void screenLockBypassesWheelClassification() {
        controls().setTrackpadMode(false);
        HubDesktopInput desktop = mock(HubDesktopInput.class);
        setField(game, "hubDesktopInput", desktop);
        when(desktop.locked()).thenReturn(true);
        touch(ACTION_DOWN, 300, 200);
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_DOWN), eq(3), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        touch(ACTION_MOVE, 300, 100);
        touch(ACTION_UP, 300, 100);
        verify(desktop).touchedLoginField();
        verify(conn, never()).sendMouseHighResScroll(anyShort());
        verify(conn, never()).sendMouseButtonDown(anyByte());
    }

    @Test public void lockedDesktopStaysOnNativeRouteUntilLift() {
        HubDesktopInput desktop = mock(HubDesktopInput.class);
        setField(game, "hubDesktopInput", desktop);
        when(desktop.locked()).thenReturn(true);
        touch(ACTION_DOWN, 300, 200);
        when(desktop.locked()).thenReturn(false);
        touch(ACTION_UP, 300, 200);
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_DOWN), eq(3), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_UP), eq(3), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        verify(desktop).touchedLoginField();
        noPackets();
    }

    @Test public void lockedViewOnlyOrCancelledTouchCannotTriggerLogin() {
        HubDesktopInput desktop = mock(HubDesktopInput.class);
        setField(game, "hubDesktopInput", desktop);
        when(desktop.locked()).thenReturn(true);
        when(conn.isInputEnabled()).thenReturn(false);
        touch(ACTION_DOWN, 300, 200);
        when(conn.isInputEnabled()).thenReturn(true);
        touch(ACTION_UP, 300, 200);
        noPackets();
        touch(ACTION_DOWN, 300, 200);
        send(background, ACTION_UP, FLAG_CANCELED, 3, 300, 200);
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_DOWN), eq(3), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        verify(conn).sendTouchEvent(eq(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL), eq(0), anyFloat(), anyFloat(),
                anyFloat(), anyFloat(), anyFloat(), anyShort());
        verify(desktop, never()).touchedLoginField();
        noPackets();
    }
}
