package com.limelight.binding.input.touch;

import android.os.Handler;
import android.os.Looper;

import com.limelight.LimeLog;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.KeyboardPacket;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;

public class TrackpadContext implements TouchContext {
    private double pendingDeltaX = 0;
    private double pendingDeltaY = 0;
    private int lastTouchX = 0;
    private int lastTouchY = 0;
    private int originalTouchX = 0;
    private int originalTouchY = 0;
    private long originalTouchTime = 0;
    private boolean cancelled;
    private boolean confirmedMove;
    private boolean confirmedDrag;
    private boolean confirmedScroll;
    private double distanceMoved;
    private int pointerCount;
    private boolean clickedMiddle = false;
    private int maxPointerCountInGesture;
    private boolean isClickPending;
    private boolean isDblClickPending;
    private boolean isFlicking;
    private double velocityX = 0.0;
    private double velocityY = 0.0;
    private long lastMoveTime;
    private boolean isScrollTransitioning = false;

    private final NvConnection conn;
    private final int actionIndex;
    private final Handler handler;

    private boolean swapAxis = false;
    private float sensitivityX = 1;
    private float sensitivityY = 1;

    private PinchState pinchState;

    private static final float PINCH_SCALE_FACTOR = 3.0f;
    private static final float PINCH_MIN_DELTA = 5.0f;

    private static final int TAP_MOVEMENT_THRESHOLD = 30;
    private static final int TAP_TIME_THRESHOLD = 230;
    private static final int CLICK_RELEASE_DELAY = TAP_TIME_THRESHOLD;
    private static final int SCROLL_SPEED_FACTOR_X = 2;
    private static final int SCROLL_SPEED_FACTOR_Y = 3;
    private static final double ACCELERATION_THRESHOLD = 8.0;
    private static final double FLICK_FRICTION = 0.93;
    // Unit: pixels/ms.
    private static final double FLICK_THRESHOLD = 0.8;
    private static final int MOMENTUM_FRAME_INTERVAL_MS = 10;
    private static final int FLICK_VELOCITY_DECAY_TIMEOUT_MS = 50;
    private static final int SCROLL_TRANSITION_TIMEOUT_MS = 200;

    public TrackpadContext(NvConnection conn, int actionIndex) {
        this.conn = conn;
        this.actionIndex = actionIndex;
        this.handler = new Handler(Looper.getMainLooper());
    }

    public TrackpadContext(NvConnection conn, int actionIndex, boolean swapAxis, int sensitivityX, int sensitivityY) {
        this(conn, actionIndex);
        this.swapAxis = swapAxis;
        this.sensitivityX = (float) sensitivityX / 100;
        this.sensitivityY = (float) sensitivityY / 100;
    }

    public void setPinchState(PinchState state) {
        this.pinchState = state;
    }

    private final Runnable scrollTransitionRunnable = new Runnable() {
        @Override
        public void run() {
            isScrollTransitioning = false;
        }
    };

    private final Runnable momentumRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isFlicking) {
                return;
            }

            pendingDeltaX += velocityX * MOMENTUM_FRAME_INTERVAL_MS;
            pendingDeltaY += velocityY * MOMENTUM_FRAME_INTERVAL_MS;

            short intDeltaX = (short) pendingDeltaX;
            short intDeltaY = (short) pendingDeltaY;

            if (intDeltaX != 0 || intDeltaY != 0) {
                conn.sendMouseMove(intDeltaX, intDeltaY);
                pendingDeltaX -= intDeltaX;
                pendingDeltaY -= intDeltaY;
            }

            velocityX *= FLICK_FRICTION;
            velocityY *= FLICK_FRICTION;

            if (Math.sqrt(velocityX * velocityX + velocityY * velocityY) * MOMENTUM_FRAME_INTERVAL_MS < 0.5) {
                isFlicking = false;
                if (confirmedDrag) {
                    conn.sendMouseButtonUp(getMouseButtonIndex());
                    confirmedDrag = false;
                }
            }

            if (isFlicking) {
                handler.postDelayed(this, MOMENTUM_FRAME_INTERVAL_MS);
            }
        }
    };

    private final Runnable scrollMomentumRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isFlicking) {
                return;
            }

            double frameVelocityX = velocityX * MOMENTUM_FRAME_INTERVAL_MS;
            double frameVelocityY = velocityY * MOMENTUM_FRAME_INTERVAL_MS;

            if (Math.abs(frameVelocityX) > Math.abs(frameVelocityY)) {
                conn.sendMouseHighResHScroll((short)(-frameVelocityX * SCROLL_SPEED_FACTOR_X));
                if (Math.abs(frameVelocityY) * 1.05 > Math.abs(frameVelocityX)) {
                    conn.sendMouseHighResScroll((short)(frameVelocityY * SCROLL_SPEED_FACTOR_Y));
                }
            } else {
                conn.sendMouseHighResScroll((short)(frameVelocityY * SCROLL_SPEED_FACTOR_Y));
                if (Math.abs(frameVelocityX) * 1.05 >= Math.abs(frameVelocityY)) {
                    conn.sendMouseHighResHScroll((short)(-frameVelocityX * SCROLL_SPEED_FACTOR_X));
                }
            }

            velocityX *= FLICK_FRICTION;
            velocityY *= FLICK_FRICTION;

            if (Math.sqrt(velocityX * velocityX + velocityY * velocityY) * MOMENTUM_FRAME_INTERVAL_MS < 0.5) {
                isFlicking = false;
            }

            if (isFlicking) {
                handler.postDelayed(this, MOMENTUM_FRAME_INTERVAL_MS);
            }
        }
    };

    @Override
    public int getActionIndex() {
        return actionIndex;
    }

    private boolean isWithinTapBounds(int touchX, int touchY) {
        int xDelta = Math.abs(touchX - originalTouchX);
        int yDelta = Math.abs(touchY - originalTouchY);
        return xDelta <= TAP_MOVEMENT_THRESHOLD && yDelta <= TAP_MOVEMENT_THRESHOLD;
    }

    private boolean isTap(long eventTime) {
        if (confirmedDrag || confirmedMove || confirmedScroll) {
            return false;
        }

        if (actionIndex + 1 != maxPointerCountInGesture) {
            return false;
        }

        long timeDelta = eventTime - originalTouchTime;
        return isWithinTapBounds(lastTouchX, lastTouchY) && timeDelta <= TAP_TIME_THRESHOLD;
    }

    private byte getMouseButtonIndex() {
        if (pointerCount == 2) {
            return MouseButtonPacket.BUTTON_RIGHT;
        } else if (pointerCount == 3) {
            clickedMiddle = true;
            return MouseButtonPacket.BUTTON_MIDDLE;
        } else {
            return MouseButtonPacket.BUTTON_LEFT;
        }
    }

    @Override
    public boolean touchDownEvent(int eventX, int eventY, long eventTime, boolean isNewFinger) {
        if (isFlicking) {
            isFlicking = false;
            handler.removeCallbacksAndMessages(null);
        }

        originalTouchX = lastTouchX = eventX;
        originalTouchY = lastTouchY = eventY;

        if (pinchState != null) {
            pinchState.setFinger(actionIndex, eventX, eventY);
            if (pointerCount == 2 && pinchState.areBothSet()) {
                pinchState.saveFrame();
            }
        }

        pendingDeltaX = pendingDeltaY = 0;

        if (isNewFinger) {
            // A completely new gesture has started.
            // Cancel any pending scroll->move transition.
            clickedMiddle = false;
            handler.removeCallbacks(scrollTransitionRunnable);
            isScrollTransitioning = false;
            maxPointerCountInGesture = pointerCount;
            originalTouchTime = eventTime;
            cancelled = confirmedMove = confirmedScroll = false;
            distanceMoved = 0;
            velocityX = 0;
            velocityY = 0;
            lastMoveTime = eventTime;
            if (isClickPending) {
                isClickPending = false;
                isDblClickPending = true;
                confirmedDrag = true;
            }
        } else {
            if (pointerCount == 2 && !confirmedMove) {
                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_MIDDLE);
                conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_MIDDLE);
                isClickPending = false;
                isDblClickPending = false;
                confirmedDrag = false;
                clickedMiddle = true;
            // Second finger released, should trigger right click immediately
            } else if (pointerCount == 1 && !confirmedMove && !clickedMiddle) {
                conn.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
                conn.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
                isClickPending = false;
                isDblClickPending = false;
                confirmedDrag = false;
            }
        }

        originalTouchX = lastTouchX = eventX;
        originalTouchY = lastTouchY = eventY;

        pendingDeltaX = pendingDeltaY = 0;

        return true;
    }

    @Override
    public void touchUpEvent(int eventX, int eventY, long eventTime) {
        if (cancelled) {
            return;
        }

        // End any active touch pinch when a finger is lifted
        if (pinchState != null && pinchState.isTouchPinching()) {
            pinchState.endTouchPinch(conn);
        }

        // Decay velocity based on time since last move event to avoid
        // flicks when the user pauses before lifting their finger.
        long timeSinceLastMove = eventTime - lastMoveTime;
        if (timeSinceLastMove > 0) {
            double decay = Math.max(0.0, 1.0 - (double)timeSinceLastMove / FLICK_VELOCITY_DECAY_TIMEOUT_MS);
            velocityX *= decay;
            velocityY *= decay;
        }

        byte buttonIndex = getMouseButtonIndex();

        if (isDblClickPending) {
            handler.removeCallbacksAndMessages(null);
            conn.sendMouseButtonUp(buttonIndex);
            conn.sendMouseButtonDown(buttonIndex);
            conn.sendMouseButtonUp(buttonIndex);
            isClickPending = false;
            confirmedDrag = false;
        }
        else if (confirmedDrag) {
            handler.removeCallbacksAndMessages(null);

            double speed = Math.sqrt(velocityX * velocityX + velocityY * velocityY);
            if (speed > FLICK_THRESHOLD) {
                isFlicking = true;
                handler.post(momentumRunnable);
            } else {
                conn.sendMouseButtonUp(buttonIndex);
                confirmedDrag = false;
            }
        }
        else if (isTap(eventTime)) {
            conn.sendMouseButtonDown(buttonIndex);
            isClickPending = true;

            handler.removeCallbacksAndMessages(null);
            handler.postDelayed(() -> {
                if (isClickPending) {
                    conn.sendMouseButtonUp(buttonIndex);
                    isClickPending = false;
                }
                isDblClickPending = false;
            }, CLICK_RELEASE_DELAY);
        }
        else if (confirmedMove) {
            // This was a move/scroll that wasn't a drag or tap. Let's see if we should flick.
            double speed = Math.sqrt(velocityX * velocityX + velocityY * velocityY);
            if (speed > FLICK_THRESHOLD) {
                isFlicking = true;
                if (confirmedScroll) {
                    handler.post(scrollMomentumRunnable);
                } else {
                    // A 1-finger move can flick. A >1 finger move that wasn't a scroll shouldn't cause a mouse move flick.
                    if (maxPointerCountInGesture == 1) {
                        handler.post(momentumRunnable);
                    }
                }
            }
        }
    }

    @Override
    public boolean touchMoveEvent(int eventX, int eventY, long eventTime) {
        if (cancelled) {
            return true;
        }

        if (pinchState != null) {
            pinchState.setFinger(actionIndex, eventX, eventY);
        }

        if (eventX != lastTouchX || eventY != lastTouchY) {
            long deltaTime = eventTime - lastMoveTime;

            checkForConfirmedMove(eventX, eventY);

            if (isDblClickPending) {
                isDblClickPending = false;
                confirmedDrag = true;
            }

            int rawDeltaX = eventX - lastTouchX;
            int rawDeltaY = eventY - lastTouchY;
            int absDeltaX, absDeltaY;

            double magnitude = Math.sqrt(rawDeltaX * rawDeltaX + rawDeltaY * rawDeltaY);
            double precisionMultiplier = Math.cbrt(magnitude / ACCELERATION_THRESHOLD);

            float deltaX, deltaY;
            if (swapAxis) {
                deltaY = rawDeltaX;
                deltaX = rawDeltaY;

                absDeltaX = Math.abs(rawDeltaY);
                absDeltaY = Math.abs(rawDeltaX);
            } else {
                deltaX = rawDeltaX;
                deltaY = rawDeltaY;

                absDeltaX = Math.abs(rawDeltaX);
                absDeltaY = Math.abs(rawDeltaY);
            }

            deltaX *= precisionMultiplier;
            deltaY *= precisionMultiplier;

            deltaX *= sensitivityX;
            deltaY *= sensitivityY;

            // Update velocity for flicking
            if (deltaTime > 0 && (confirmedMove || confirmedDrag)) {
                double currentVelocityX = deltaX / deltaTime;
                double currentVelocityY = deltaY / deltaTime;

                if (velocityX == 0 && velocityY == 0) {
                    // First measurement
                    velocityX = currentVelocityX;
                    velocityY = currentVelocityY;
                } else {
                    // Simple EMA for smoothing
                    velocityX = velocityX * 0.8 + currentVelocityX * 0.2;
                    velocityY = velocityY * 0.8 + currentVelocityY * 0.2;
                }
            }

            lastMoveTime = eventTime;

            pendingDeltaX += deltaX;
            pendingDeltaY += deltaY;

            lastTouchX = eventX;
            lastTouchY = eventY;

            short sendDeltaX = (short)pendingDeltaX;
            short sendDeltaY = (short)pendingDeltaY;

            if (pointerCount == 1) {
                // Don't move the mouse immediately after a scroll
                if (!isScrollTransitioning) {
                    if (sendDeltaX != 0 || sendDeltaY != 0) {
                        conn.sendMouseMove(sendDeltaX, sendDeltaY);
                    }
                }
            } else {
                if (actionIndex == 1) {
                    if (confirmedDrag) {
                        if (sendDeltaX != 0 || sendDeltaY != 0) {
                            conn.sendMouseMove(sendDeltaX, sendDeltaY);
                        }
                    } else if (pointerCount == 2) {
                        // Pinch zoom check: independent of confirmedScroll
                        boolean isPinchZoom = false;
                        if (pinchState != null && pinchState.areBothSet()) {
                            float pinchDelta = pinchState.getDeltaDistance();
                            if (Math.abs(pinchDelta) > PINCH_MIN_DELTA) {
                                isPinchZoom = true;
                                // Force Ctrl+scroll behavior to zoom from the mouse cursor
                                pinchState.pressCtrl(conn);
                                int scrollAmount = (int)(pinchDelta * PINCH_SCALE_FACTOR);
                                conn.sendMouseHighResScroll((short)scrollAmount);
                            } else if (pinchState.isTouchPinching()) {
                                // Touch pinch still active - force update to end it if we transitioned to Ctrl+scroll
                                pinchState.endTouchPinch(conn);
                                isPinchZoom = true;
                            }
                            pinchState.saveFrame();
                        }

                        // Perform scroll only if NOT pinch zooming and scroll is confirmed
                        if (!isPinchZoom) {
                            checkForConfirmedScroll();
                            if (confirmedScroll) {
                                if (absDeltaX > absDeltaY) {
                                    conn.sendMouseHighResHScroll((short)(-sendDeltaX * SCROLL_SPEED_FACTOR_X));
                                    if (absDeltaY * 1.05 > absDeltaX) {
                                        conn.sendMouseHighResScroll((short)(sendDeltaY * SCROLL_SPEED_FACTOR_Y));
                                    }
                                } else {
                                    conn.sendMouseHighResScroll((short)(sendDeltaY * SCROLL_SPEED_FACTOR_Y));
                                    if (absDeltaX * 1.05 >= absDeltaY) {
                                        conn.sendMouseHighResHScroll((short)(-sendDeltaX * SCROLL_SPEED_FACTOR_X));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            pendingDeltaX -= sendDeltaX;
            pendingDeltaY -= sendDeltaY;
        }

        return true;
    }

    @Override
    public void cancelTouch() {
        cancelled = true;

        if (pinchState != null) {
            pinchState.cancelTouchPinch(conn);
            pinchState.releaseCtrl(conn);
            pinchState.reset();
        }

        if (isFlicking) {
            isFlicking = false;
            handler.removeCallbacksAndMessages(null);
        }

        if (confirmedDrag) {
            conn.sendMouseButtonUp(getMouseButtonIndex());
        }
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setPointerCount(int pointerCount) {
        if (this.pointerCount == 2 && pointerCount == 1) {
            // We just finished a 2-finger scroll.
            // Block mouse movement for a short period to avoid stray movement
            // from the remaining finger before it's lifted.
            isScrollTransitioning = true;
            handler.postDelayed(scrollTransitionRunnable, SCROLL_TRANSITION_TIMEOUT_MS);
        } else if (this.pointerCount == 1 && pointerCount == 2) {
            // User put a second finger down. If we were in a scroll transition, cancel it.
            handler.removeCallbacks(scrollTransitionRunnable);
            isScrollTransitioning = false;
        }

        if (pointerCount < this.pointerCount && confirmedDrag && !isFlicking) {
            conn.sendMouseButtonUp(getMouseButtonIndex());
            confirmedDrag = false;
            confirmedMove = false;
            confirmedScroll = false;
            isClickPending = false;
            isDblClickPending = false;
        }

        if (pinchState != null && pointerCount < 2) {
            if (pinchState.isTouchPinching()) {
                pinchState.endTouchPinch(conn);
            }
            pinchState.releaseCtrl(conn);
            if (pointerCount == 0) {
                pinchState.reset();
            }
        }

        this.pointerCount = pointerCount;

        if (pointerCount > maxPointerCountInGesture) {
            maxPointerCountInGesture = pointerCount;
        }
    }

    private void checkForConfirmedMove(int eventX, int eventY) {
        // If we've already confirmed something, get out now
        if (confirmedMove || confirmedDrag) {
            return;
        }

        // If it leaves the tap bounds before the drag time expires, it's a move.
        if (!isWithinTapBounds(eventX, eventY)) {
            confirmedMove = true;
            return;
        }

        // Check if we've exceeded the maximum distance moved
        distanceMoved += Math.sqrt(Math.pow(eventX - lastTouchX, 2) + Math.pow(eventY - lastTouchY, 2));
        if (distanceMoved >= TAP_MOVEMENT_THRESHOLD) {
            confirmedMove = true;
        }
    }

    private void checkForConfirmedScroll() {
        confirmedScroll = (actionIndex == 1 && pointerCount == 2 && confirmedMove);
    }

    public static class PinchState {
        int curFinger0X, curFinger0Y, curFinger1X, curFinger1Y;
        int prevFinger0X, prevFinger0Y, prevFinger1X, prevFinger1Y;
        boolean hasFinger0, hasFinger1;
        boolean hasPrev;
        boolean ctrlHeld;

        static final short CTRL_HID_CODE = (short)0x80A2;

        // Touch pinch state
        private boolean touchPinchActive;
        private boolean touchPinchSupported = true;
        private int viewWidth;
        private int viewHeight;

        private static final int PINCH_POINTER_ID_0 = 1000;
        private static final int PINCH_POINTER_ID_1 = 1001;
        private static final float PINCH_PRESSURE = 0.5f;
        private static final float PINCH_CONTACT_AREA = 0.1f;
        // Fallback dimensions when the view hasn't been laid out yet
        private static final int DEFAULT_VIEW_WIDTH = 1280;
        private static final int DEFAULT_VIEW_HEIGHT = 720;

        public void setViewSize(int width, int height) {
            this.viewWidth = width;
            this.viewHeight = height;
        }

        boolean isTouchPinching() {
            return touchPinchActive;
        }

        boolean isTouchPinchSupported() {
            return touchPinchSupported;
        }

        private float normalizeX(int x) {
            return (float)x / (viewWidth > 0 ? viewWidth : DEFAULT_VIEW_WIDTH);
        }

        private float normalizeY(int y) {
            return (float)y / (viewHeight > 0 ? viewHeight : DEFAULT_VIEW_HEIGHT);
        }

        boolean tryBeginOrUpdateTouchPinch(NvConnection conn) {
            if (!touchPinchSupported) return false;

            if (!touchPinchActive) {
                return tryBeginTouchPinch(conn);
            } else {
                updateTouchPinch(conn);
                return true;
            }
        }

        private boolean tryBeginTouchPinch(NvConnection conn) {
            float nx0 = normalizeX(curFinger0X);
            float ny0 = normalizeY(curFinger0Y);
            float nx1 = normalizeX(curFinger1X);
            float ny1 = normalizeY(curFinger1Y);

            int ret = conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_DOWN, PINCH_POINTER_ID_0,
                    nx0, ny0, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);
            if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                touchPinchSupported = false;
                return false;
            }

            ret = conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_DOWN, PINCH_POINTER_ID_1,
                    nx1, ny1, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);
            if (ret == MoonBridge.LI_ERR_UNSUPPORTED) {
                touchPinchSupported = false;
                conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_UP, PINCH_POINTER_ID_0,
                        nx0, ny0, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                        MoonBridge.LI_ROT_UNKNOWN);
                return false;
            }

            touchPinchActive = true;
            return true;
        }

        private void updateTouchPinch(NvConnection conn) {
            float nx0 = normalizeX(curFinger0X);
            float ny0 = normalizeY(curFinger0Y);
            float nx1 = normalizeX(curFinger1X);
            float ny1 = normalizeY(curFinger1Y);

            conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_MOVE, PINCH_POINTER_ID_0,
                    nx0, ny0, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);
            conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_MOVE, PINCH_POINTER_ID_1,
                    nx1, ny1, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);
        }

        void endTouchPinch(NvConnection conn) {
            if (!touchPinchActive) return;

            float nx0 = normalizeX(curFinger0X);
            float ny0 = normalizeY(curFinger0Y);
            float nx1 = normalizeX(curFinger1X);
            float ny1 = normalizeY(curFinger1Y);

            conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_UP, PINCH_POINTER_ID_0,
                    nx0, ny0, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);
            conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_UP, PINCH_POINTER_ID_1,
                    nx1, ny1, PINCH_PRESSURE, PINCH_CONTACT_AREA, PINCH_CONTACT_AREA,
                    MoonBridge.LI_ROT_UNKNOWN);

            touchPinchActive = false;
        }

        void cancelTouchPinch(NvConnection conn) {
            if (!touchPinchActive) return;

            conn.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL, 0,
                    0, 0, 0, 0, 0, MoonBridge.LI_ROT_UNKNOWN);
            touchPinchActive = false;
        }

        void setFinger(int actionIndex, int x, int y) {
            if (actionIndex == 0) {
                curFinger0X = x;
                curFinger0Y = y;
                hasFinger0 = true;
            } else {
                curFinger1X = x;
                curFinger1Y = y;
                hasFinger1 = true;
            }
        }

        void saveFrame() {
            if (hasFinger0 && hasFinger1) {
                prevFinger0X = curFinger0X;
                prevFinger0Y = curFinger0Y;
                prevFinger1X = curFinger1X;
                prevFinger1Y = curFinger1Y;
                hasPrev = true;
            }
        }

        boolean areBothSet() {
            return hasFinger0 && hasFinger1;
        }

        float getDeltaDistance() {
            if (!hasPrev) return 0f;

            float prevDx = prevFinger1X - prevFinger0X;
            float prevDy = prevFinger1Y - prevFinger0Y;
            float curDx = curFinger1X - curFinger0X;
            float curDy = curFinger1Y - curFinger0Y;

            float prevDist = (float)Math.sqrt(prevDx * prevDx + prevDy * prevDy);
            float curDist = (float)Math.sqrt(curDx * curDx + curDy * curDy);

            return curDist - prevDist;
        }

        void pressCtrl(NvConnection conn) {
            if (!ctrlHeld) {
                conn.sendKeyboardInput(CTRL_HID_CODE, KeyboardPacket.KEY_DOWN, (byte)0, (byte)0);
                ctrlHeld = true;
            }
        }

        void releaseCtrl(NvConnection conn) {
            if (ctrlHeld) {
                conn.sendKeyboardInput(CTRL_HID_CODE, KeyboardPacket.KEY_UP, (byte)0, (byte)0);
                ctrlHeld = false;
            }
        }

        void reset() {
            hasFinger0 = hasFinger1 = false;
            hasPrev = false;
            touchPinchActive = false;
        }
    }
}
