package com.limelight.binding.input.touch;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.utils.PanZoomHandler;

/**
 * Touch input modelled after Chrome Remote Desktop.
 *
 * Nothing is sent to the host when a finger lands. We wait until the gesture is recognized, so
 * pinching or scrolling with two fingers can never click or drag on the host.
 *
 * Touch mode:    tap = left click under the finger, one finger drag = nothing,
 *                two finger drag = pan the stream if it is zoomed in, otherwise scroll
 * Trackpad mode: tap = left click at the cursor, one finger drag = move the cursor,
 *                two finger drag = scroll
 * Both modes:    two finger tap = right click, pinch = zoom,
 *                long press then drag = left button drag, long press then release = right click
 */
public class RemoteDesktopTouchHandler {
    private static final int LONG_PRESS_TIME = 600;
    private static final int TWO_FINGER_TAP_TIME = 400;
    private static final int DOUBLE_TAP_TIME = 300;
    private static final int DOUBLE_TAP_SLOP_DP = 32;
    // Fingers roll and slide a little while tapping, which must not swallow the click
    private static final int TAP_SLOP_DP = 20;
    // Below this the stream counts as not zoomed in
    private static final float MIN_PAN_SCALE = 1.01f;
    // Hold clicks briefly for the sake of applications that poll the mouse buttons
    private static final int CLICK_HOLD_TIME = 40;
    private static final float SCROLL_SPEED_FACTOR = 3;
    // In trackpad mode, keep the cursor this far (as a fraction of the screen) from the edges
    private static final float CURSOR_MARGIN = 0.2f;

    private enum State {
        IDLE,        // No fingers, or ignoring the remaining fingers until they are lifted
        ONE_PENDING, // One finger down, not recognized yet
        ONE_MOVE,    // One finger moving the cursor (trackpad mode)
        LONG_PRESS,  // Long press recognized, waiting for a drag or a release
        DRAG,        // Dragging with the left button held down
        TWO_PENDING, // Two fingers down, not recognized yet
        SCROLL,
        PAN,         // Two fingers panning the zoomed stream (touch mode)
        PINCH
    }

    private final NvConnection conn;
    private final View streamView;
    private final PanZoomHandler panZoomHandler;
    private final boolean trackpad;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int touchSlop;
    private final float doubleTapSlop;
    private final float tapSlop;

    private State state = State.IDLE;
    private int primaryPointerId;
    private long downTime;
    private float downX, downY;
    private float lastX, lastY;

    private boolean twoFingerTapPossible;
    private float startFocusX, startFocusY, startSpan;
    private float lastFocusX, lastFocusY;
    private float pendingScrollX, pendingScrollY;

    private long lastTapTime = -DOUBLE_TAP_TIME;
    private float lastTapX, lastTapY;

    // Cursor position, normalized to the size of the stream
    private float cursorX = 0.5f, cursorY = 0.5f;

    // Mouse button currently held down on the host, or 0
    private byte heldButton = 0;

    private final Runnable longPressRunnable = this::onLongPress;
    private final Runnable releaseRunnable = this::releaseButton;

    public RemoteDesktopTouchHandler(Context context, NvConnection conn, View streamView,
                                     PanZoomHandler panZoomHandler, boolean trackpad) {
        this.conn = conn;
        this.streamView = streamView;
        this.panZoomHandler = panZoomHandler;
        this.trackpad = trackpad;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        float density = context.getResources().getDisplayMetrics().density;
        this.doubleTapSlop = DOUBLE_TAP_SLOP_DP * density;
        // In trackpad mode the cursor has to start moving early
        this.tapSlop = trackpad ? touchSlop : TAP_SLOP_DP * density;
    }

    // Event coordinates must be relative to the parent of the stream view
    public void handleTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancel();
                state = State.ONE_PENDING;
                primaryPointerId = event.getPointerId(0);
                downTime = event.getEventTime();
                downX = lastX = event.getX();
                downY = lastY = event.getY();
                twoFingerTapPossible = true;
                handler.postDelayed(longPressRunnable, LONG_PRESS_TIME);
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                onExtraFingerDown(event);
                break;

            case MotionEvent.ACTION_MOVE:
                onMove(event);
                break;

            case MotionEvent.ACTION_POINTER_UP:
                if (isCanceled(event)) {
                    cancel();
                } else {
                    onExtraFingerUp(event);
                }
                break;

            case MotionEvent.ACTION_UP:
                if (isCanceled(event)) {
                    cancel();
                } else {
                    onLastFingerUp(event);
                }
                break;

            case MotionEvent.ACTION_CANCEL:
                cancel();
                break;
        }
    }

    // Abandons the current gesture and releases anything held down on the host
    public void cancel() {
        handler.removeCallbacks(longPressRunnable);
        if (state == State.PINCH) {
            panZoomHandler.endPinch();
        }
        state = State.IDLE;
        releaseButton();
    }

    private static boolean isCanceled(MotionEvent event) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (event.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
    }

    private void onLongPress() {
        if (state != State.ONE_PENDING) {
            return;
        }
        state = State.LONG_PRESS;
        streamView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (!trackpad) {
            moveCursorToTouch(downX, downY);
        }
    }

    private void onExtraFingerDown(MotionEvent event) {
        if (state == State.DRAG) {
            // Keep dragging with the original finger
            return;
        }

        handler.removeCallbacks(longPressRunnable);

        if (event.getPointerCount() != 2) {
            // Gestures with more fingers aren't handled here
            if (state == State.PINCH) {
                panZoomHandler.endPinch();
            }
            state = State.IDLE;
            return;
        }

        // A second finger only makes a tap if the first one has done nothing so far
        twoFingerTapPossible &= state == State.ONE_PENDING;
        state = State.TWO_PENDING;
        startFocusX = lastFocusX = focusX(event);
        startFocusY = lastFocusY = focusY(event);
        startSpan = span(event);
    }

    private void onMove(MotionEvent event) {
        switch (state) {
            case ONE_PENDING:
            case LONG_PRESS:
            case ONE_MOVE:
            case DRAG: {
                int index = event.findPointerIndex(primaryPointerId);
                if (index < 0) {
                    return;
                }
                onPrimaryFingerMove(event.getX(index), event.getY(index));
                break;
            }

            case TWO_PENDING:
            case SCROLL:
            case PAN:
            case PINCH:
                if (event.getPointerCount() >= 2) {
                    onTwoFingerMove(focusX(event), focusY(event), span(event));
                }
                break;

            default:
                break;
        }
    }

    private void onPrimaryFingerMove(float x, float y) {
        if (state == State.ONE_PENDING || state == State.LONG_PRESS) {
            float slop = state == State.ONE_PENDING ? tapSlop : touchSlop;
            if (Math.hypot(x - downX, y - downY) <= slop) {
                return;
            }
            handler.removeCallbacks(longPressRunnable);

            if (state == State.LONG_PRESS) {
                // The cursor is still where the long press happened, so the drag starts there
                state = State.DRAG;
                pressButton(MouseButtonPacket.BUTTON_LEFT);
            } else if (!trackpad) {
                // Not a tap, and dragging one finger does nothing. A second finger may still land.
                state = State.IDLE;
                return;
            } else {
                state = State.ONE_MOVE;
                // Don't jump by the distance it took to recognize the gesture
                lastX = x;
                lastY = y;
                return;
            }
        }

        if (trackpad) {
            moveCursorBy(x - lastX, y - lastY);
        } else {
            moveCursorToTouch(x, y);
        }
        lastX = x;
        lastY = y;
    }

    private void onTwoFingerMove(float focusX, float focusY, float span) {
        if (state == State.TWO_PENDING) {
            double focusDistance = Math.hypot(focusX - startFocusX, focusY - startFocusY);
            double spanDistance = Math.abs(span - startSpan);
            if (Math.max(focusDistance, spanDistance) <= touchSlop) {
                return;
            }

            // The gesture stays what it was recognized as until the fingers are lifted
            if (spanDistance > focusDistance) {
                state = State.PINCH;
                panZoomHandler.beginPinch(pinchX(focusX), pinchY(focusY), span);
            } else if (!trackpad && streamView.getScaleX() > MIN_PAN_SCALE) {
                state = State.PAN;
            } else {
                state = State.SCROLL;
                pendingScrollX = pendingScrollY = 0;
                if (!trackpad) {
                    // The host scrolls whatever is under the cursor
                    moveCursorToTouch(startFocusX, startFocusY);
                }
            }
        } else if (state == State.PINCH) {
            panZoomHandler.updatePinch(pinchX(focusX), pinchY(focusY), span);
        } else if (state == State.PAN) {
            panZoomHandler.panBy(focusX - lastFocusX, focusY - lastFocusY);
        } else {
            // Content follows the fingers. They cover less of the video when it is zoomed in.
            float factor = SCROLL_SPEED_FACTOR / streamView.getScaleX();
            pendingScrollX -= (focusX - lastFocusX) * factor;
            pendingScrollY += (focusY - lastFocusY) * factor;

            short scrollX = (short) pendingScrollX;
            short scrollY = (short) pendingScrollY;
            if (scrollX != 0) {
                conn.sendMouseHighResHScroll(scrollX);
                pendingScrollX -= scrollX;
            }
            if (scrollY != 0) {
                conn.sendMouseHighResScroll(scrollY);
                pendingScrollY -= scrollY;
            }
        }
        lastFocusX = focusX;
        lastFocusY = focusY;
    }

    private void onExtraFingerUp(MotionEvent event) {
        switch (state) {
            case TWO_PENDING:
                if (twoFingerTapPossible && event.getEventTime() - downTime <= TWO_FINGER_TAP_TIME) {
                    if (!trackpad) {
                        moveCursorToTouch(downX, downY);
                    }
                    click(MouseButtonPacket.BUTTON_RIGHT);
                }
                state = State.IDLE;
                break;

            case PINCH:
                panZoomHandler.endPinch();
                state = State.IDLE;
                break;

            case SCROLL:
            case PAN:
                state = State.IDLE;
                break;

            case DRAG:
                if (event.getPointerId(event.getActionIndex()) == primaryPointerId) {
                    releaseButton();
                    state = State.IDLE;
                }
                break;

            default:
                break;
        }
        // Whatever remains is ignored, unless another finger lands to start a new gesture
        twoFingerTapPossible = false;
    }

    private void onLastFingerUp(MotionEvent event) {
        handler.removeCallbacks(longPressRunnable);

        switch (state) {
            case ONE_PENDING:
                if (!trackpad) {
                    // Don't move between the taps of a double click, or the host may not see it as one
                    boolean doubleTap = downTime - lastTapTime <= DOUBLE_TAP_TIME &&
                            Math.hypot(downX - lastTapX, downY - lastTapY) <= doubleTapSlop;
                    if (!doubleTap) {
                        moveCursorToTouch(downX, downY);
                        lastTapX = downX;
                        lastTapY = downY;
                    }
                    lastTapTime = event.getEventTime();
                }
                click(MouseButtonPacket.BUTTON_LEFT);
                break;

            case LONG_PRESS:
                click(MouseButtonPacket.BUTTON_RIGHT);
                break;

            case DRAG:
                releaseButton();
                break;

            default:
                break;
        }
        state = State.IDLE;
    }

    private void click(byte button) {
        pressButton(button);
        handler.postDelayed(releaseRunnable, CLICK_HOLD_TIME);
    }

    private void pressButton(byte button) {
        releaseButton();
        heldButton = button;
        conn.sendMouseButtonDown(button);
    }

    private void releaseButton() {
        handler.removeCallbacks(releaseRunnable);
        if (heldButton != 0) {
            conn.sendMouseButtonUp(heldButton);
            heldButton = 0;
        }
    }

    private void moveCursorToTouch(float x, float y) {
        float width = streamView.getWidth() * streamView.getScaleX();
        float height = streamView.getHeight() * streamView.getScaleY();
        if (width <= 0 || height <= 0) {
            return;
        }
        setCursor((x - streamView.getX()) / width, (y - streamView.getY()) / height);
    }

    private void moveCursorBy(float deltaX, float deltaY) {
        float width = streamView.getWidth() * streamView.getScaleX();
        float height = streamView.getHeight() * streamView.getScaleY();
        if (width <= 0 || height <= 0) {
            return;
        }
        setCursor(cursorX + deltaX / width, cursorY + deltaY / height);
        panZoomHandler.ensureVisible(cursorX * streamView.getWidth(), cursorY * streamView.getHeight(), CURSOR_MARGIN);
    }

    private void setCursor(float x, float y) {
        cursorX = Math.max(0, Math.min(x, 1));
        cursorY = Math.max(0, Math.min(y, 1));

        int width = streamView.getWidth();
        int height = streamView.getHeight();
        conn.sendMousePosition((short) Math.round(cursorX * width), (short) Math.round(cursorY * height), (short) width, (short) height);
    }

    // In trackpad mode the stream zooms around the cursor instead of the fingers, so it stays visible
    private float pinchX(float focusX) {
        return trackpad ? streamView.getX() + cursorX * streamView.getWidth() * streamView.getScaleX() : focusX;
    }

    private float pinchY(float focusY) {
        return trackpad ? streamView.getY() + cursorY * streamView.getHeight() * streamView.getScaleY() : focusY;
    }

    private static float focusX(MotionEvent event) {
        return (event.getX(0) + event.getX(1)) / 2;
    }

    private static float focusY(MotionEvent event) {
        return (event.getY(0) + event.getY(1)) / 2;
    }

    private static float span(MotionEvent event) {
        return (float) Math.hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1));
    }
}
