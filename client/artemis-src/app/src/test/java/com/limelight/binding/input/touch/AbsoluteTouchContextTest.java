package com.limelight.binding.input.touch;

import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.MouseButtonPacket;
import java.time.Duration;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.mockito.Mockito.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, manifest=Config.NONE, application=android.app.Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class AbsoluteTouchContextTest {
    private NvConnection connection;
    private View view;
    private AbsoluteTouchContext touch;

    @Before public void prepare() {
        connection = mock(NvConnection.class);
        view = new View(RuntimeEnvironment.getApplication());
        view.layout(0, 0, 1920, 1080);
        touch = new AbsoluteTouchContext(connection, 0, view, false, true);
    }

    @Test public void nearbyWindowButtonsUseTheirOwnCoordinates() {
        touch.touchDownEvent(1800, 20, 1000, true);
        touch.touchUpEvent(1800, 20, 1020);
        touch.touchDownEvent(1846, 20, 1100, true);
        touch.touchUpEvent(1846, 20, 1120);
        InOrder order = inOrder(connection);
        order.verify(connection).sendMousePosition((short)1800, (short)20, (short)1920, (short)1080);
        order.verify(connection).sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
        order.verify(connection).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        order.verify(connection).sendMousePosition((short)1846, (short)20, (short)1920, (short)1080);
        order.verify(connection).sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
    }

    @Test public void heldTapIgnoresJitterButStillAllowsDeliberateDrag() {
        touch.touchDownEvent(900, 1040, 1000, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120));
        clearInvocations(connection);
        touch.touchMoveEvent(903, 1037, 1140);
        verifyNoInteractions(connection);
        touch.touchMoveEvent(900, 940, 1200);
        touch.touchMoveEvent(901, 939, 1210);
        verify(connection).sendMousePosition((short)900, (short)940, (short)1920, (short)1080);
        verify(connection).sendMousePosition((short)901, (short)939, (short)1920, (short)1080);
        touch.touchUpEvent(901, 939, 1300);
        verify(connection).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
    }

    @Test public void oldDelayedReleaseCannotLiftTheNextPress() {
        touch.touchDownEvent(100, 100, 1000, true);
        touch.touchUpEvent(100, 100, 1010);
        touch.touchDownEvent(200, 200, 1020, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(110));
        verify(connection, times(1)).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        verify(connection, times(2)).sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
        touch.cancelTouch();
        verify(connection, times(2)).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        clearInvocations(connection);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        verifyNoInteractions(connection);
    }

    @Test public void cancelledTapReleasesOnceAndRemovesEveryTimer() {
        touch.touchDownEvent(100, 100, 1000, true);
        touch.touchUpEvent(100, 100, 1010);
        touch.cancelTouch();
        verify(connection, times(1)).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        clearInvocations(connection);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        verifyNoInteractions(connection);
    }

    @Test public void longPressStillProducesRightClick() {
        touch.touchDownEvent(100, 100, 1000, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700));
        verify(connection).sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
        touch.touchUpEvent(100, 100, 1700);
        verify(connection).sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
    }

    @Test public void secondFingerStillScrollsWithoutDraggingPrimary() {
        AbsoluteTouchContext second = new AbsoluteTouchContext(connection, 1, view, false, true);
        touch.touchDownEvent(500, 500, 1000, true);
        touch.setPointerCount(2);
        second.touchDownEvent(550, 500, 1020, true);
        second.touchMoveEvent(550, 470, 1100);
        verify(connection).sendMouseHighResScroll((short)-90);
        verify(connection, never()).sendMouseButtonDown(anyByte());
    }

    @Test public void managedWheelTargetsCenterAndConsumesEitherLiftOrder() {
        for (int lifted : new int[] { 0, 1 }) {
            clearInvocations(connection);
            touch.touchDownEvent(500, 500, 1000, true);
            assertTrue(touch.handleCompatibilityScroll(MotionEvent.ACTION_POINTER_DOWN, 2, 600, 500));
            assertTrue(touch.handleCompatibilityScroll(MotionEvent.ACTION_MOVE, 2, 605, 480));
            InOrder order = inOrder(connection);
            order.verify(connection).sendMousePosition((short) 605, (short) 480, (short) 1920, (short) 1080);
            order.verify(connection).sendMouseHighResScroll((short) -120);
            assertTrue(touch.handleCompatibilityScroll(MotionEvent.ACTION_POINTER_UP, 2, lifted, 480));
            assertTrue(touch.handleCompatibilityScroll(MotionEvent.ACTION_MOVE, 1, 0, 430));
            assertTrue(touch.handleCompatibilityScroll(MotionEvent.ACTION_UP, 1, 0, 430));
            assertFalse(touch.handleCompatibilityScroll(MotionEvent.ACTION_DOWN, 1, 0, 430));
            verify(connection, never()).sendMouseButtonDown(anyByte());
            verify(connection, times(1)).sendMouseHighResScroll(anyShort());
        }
    }

    @Test public void highResolutionWheelAccumulatesAndResetsFractionalInput() {
        var wheel = new HighResolutionWheel();
        assertEquals(0, wheel.advance(.4f));
        assertEquals(0, wheel.advance(.4f));
        assertEquals(1, wheel.advance(.4f));
        wheel.reset();
        assertEquals(0, wheel.advance(-.8f));
        assertEquals(-1, wheel.advance(-.3f));
    }
}
