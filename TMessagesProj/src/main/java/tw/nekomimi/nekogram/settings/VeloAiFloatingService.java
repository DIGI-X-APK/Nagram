package tw.nekomimi.nekogram.settings;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;

/**
 * Foreground service that shows the Velo-AI floating bubble over the app.
 * The bubble is draggable, snaps to the nearest screen edge, and opens the
 * real Velo-AI Telegram chat on tap. While the agent works it shows a pulsing dot.
 * If "Draw over other apps" is not allowed, it explains why and stops
 * instead of crashing.
 */
public class VeloAiFloatingService extends Service implements VeloAiController.Listener {

    private static final int NOTIFICATION_ID = 7102;

    private WindowManager windowManager;
    private View bubbleView;
    private View dotView;
    private WindowManager.LayoutParams params;
    private ObjectAnimator pulseAnimator;

    @Override
    public void onCreate() {
        super.onCreate();
        VeloAiController.getInstance().addListener(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable e) {
            // Foreground service could not start (e.g. background FGS
            // restriction): log and stop instead of continuing half-alive.
            FileLog.e(e);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!canDrawOverlays()) {
            AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                    "Allow \"Draw over other apps\" for VeloGram to show the Velo-AI bubble (Settings > Apps > VeloGram)",
                    Toast.LENGTH_LONG).show());
            stopSelf();
            return START_NOT_STICKY;
        }
        showBubble();
        updateWorkingDot();
        return START_STICKY;
    }

    private boolean canDrawOverlays() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(this);
        } catch (Throwable ignored) {
            return ApplicationLoader.canDrawOverlays;
        }
    }

    private void showBubble() {
        if (bubbleView != null) {
            return;
        }
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windowManager == null) {
            stopSelf();
            return;
        }
        int size = AndroidUtilities.dp(56);
        FrameLayout root = new FrameLayout(this);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_velo_ai);
        root.addView(icon, new FrameLayout.LayoutParams(size, size));
        dotView = new View(this);
        int dotSize = AndroidUtilities.dp(12);
        android.graphics.drawable.GradientDrawable dotBackground = new android.graphics.drawable.GradientDrawable();
        dotBackground.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dotBackground.setColor(0xff7dd3fc);
        dotView.setBackground(dotBackground);
        FrameLayout.LayoutParams dotParams = new FrameLayout.LayoutParams(dotSize, dotSize);
        dotParams.gravity = Gravity.BOTTOM | Gravity.END;
        root.addView(dotView, dotParams);
        dotView.setVisibility(View.GONE);
        bubbleView = root;

        int type;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        } else {
            type = WindowManager.LayoutParams.TYPE_PHONE;
        }
        params = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = AndroidUtilities.displaySize.x - size - AndroidUtilities.dp(16);
        params.y = AndroidUtilities.displaySize.y / 2;
        try {
            windowManager.addView(bubbleView, params);
        } catch (Throwable e) {
            FileLog.e(e);
            bubbleView = null;
            stopSelf();
            return;
        }
        bubbleView.setOnTouchListener(new View.OnTouchListener() {
            private int startX;
            private int startY;
            private float touchX;
            private float touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = params.x;
                        startY = params.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (event.getRawX() - touchX);
                        int dy = (int) (event.getRawY() - touchY);
                        if (Math.abs(dx) + Math.abs(dy) > AndroidUtilities.dp(8)) {
                            moved = true;
                        }
                        params.x = startX + dx;
                        params.y = startY + dy;
                        try {
                            windowManager.updateViewLayout(bubbleView, params);
                        } catch (Throwable ignored) {
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            openPopup();
                        } else {
                            snapToEdge();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void snapToEdge() {
        if (windowManager == null || bubbleView == null) {
            return;
        }
        int screenWidth = AndroidUtilities.displaySize.x;
        int size = AndroidUtilities.dp(56);
        int margin = AndroidUtilities.dp(8);
        params.x = params.x + size / 2 < screenWidth / 2 ? margin : screenWidth - size - margin;
        try {
            windowManager.updateViewLayout(bubbleView, params);
        } catch (Throwable ignored) {
        }
    }

    private void openPopup() {
        // [VELO-AI] No custom popup anymore: open the real Telegram chat.
        // Before the Velo-AI chat covers the screen, remember which chat the
        // user was in ("this chat" for the agent) and capture the screen, so
        // take_screenshot can send what the user was looking at.
        // LaunchActivity handles the "velo_ai_open" extra (onCreate + onNewIntent).
        try {
            VeloAiController.getInstance().captureCurrentChat();
            java.io.File shot = VeloAiController.captureCurrentScreen();
            if (shot != null) {
                VeloAiController.getInstance().setPendingScreenshot(shot);
            }
            Intent intent = new Intent(this, org.telegram.ui.LaunchActivity.class);
            intent.putExtra("velo_ai_open", true);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private void updateWorkingDot() {
        AndroidUtilities.runOnUIThread(() -> {
            if (dotView == null) {
                return;
            }
            boolean working = VeloAiController.getInstance().isWorking();
            if (working) {
                dotView.setVisibility(View.VISIBLE);
                if (pulseAnimator == null) {
                    pulseAnimator = ObjectAnimator.ofFloat(dotView, View.ALPHA, 1f, 0.25f, 1f);
                    pulseAnimator.setDuration(1200);
                    pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
                    pulseAnimator.start();
                }
            } else {
                dotView.setVisibility(View.GONE);
                if (pulseAnimator != null) {
                    pulseAnimator.cancel();
                    pulseAnimator = null;
                }
            }
        });
    }

    @Override
    public void onVeloAiChanged() {
        updateWorkingDot();
    }

    private Notification buildNotification() {
        NotificationsController.checkOtherNotificationsChannel();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(
                ApplicationLoader.applicationContext, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL);
        builder.setSmallIcon(R.drawable.notification);
        builder.setContentTitle("Velo-AI bubble");
        builder.setContentText("Tap the bubble to chat with Velo-AI anywhere.");
        builder.setOngoing(true);
        builder.setOnlyAlertOnce(true);
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            builder.setContentIntent(PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        return builder.build();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        // With foregroundServiceType="specialUse" there is no dataSync 6h
        // limit anymore; this only fires if the system still times us out.
        FileLog.d("VeloAiFloatingService timeout, type = " + fgsType);
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        VeloAiController.getInstance().removeListener(this);
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator = null;
        }
        if (windowManager != null && bubbleView != null) {
            try {
                windowManager.removeView(bubbleView);
            } catch (Throwable ignored) {
            }
            bubbleView = null;
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(NOTIFICATION_ID);
        super.onDestroy();
    }
}
