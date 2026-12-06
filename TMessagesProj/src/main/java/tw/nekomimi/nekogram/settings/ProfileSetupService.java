package tw.nekomimi.nekogram.settings;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;

/**
 * Thin foreground service that keeps the Profile Generator run alive while the
 * app is minimized. All work and state live in {@link ProfileSetupController};
 * this service only mirrors its progress into a notification, modelled on
 * ImportingService.
 */
public class ProfileSetupService extends Service implements ProfileSetupController.Listener {

    private static final int NOTIFICATION_ID = 7101;
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        ProfileSetupController.getInstance().addListener(this);
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VeloGram:ProfileGenerator");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(60 * 60 * 1000L);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService() requires startForeground() within a few
        // seconds, even if the run already finished in the meantime.
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!ProfileSetupController.getInstance().isRunning()) {
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onProfileSetupChanged() {
        ProfileSetupController controller = ProfileSetupController.getInstance();
        if (controller.isRunning()) {
            try {
                NotificationManagerCompat.from(ApplicationLoader.applicationContext)
                        .notify(NOTIFICATION_ID, buildNotification());
            } catch (Throwable ignored) {
            }
        } else {
            try {
                stopForeground(true);
            } catch (Throwable ignored) {
            }
            NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(NOTIFICATION_ID);
            stopSelf();
        }
    }

    private Notification buildNotification() {
        ProfileSetupController controller = ProfileSetupController.getInstance();
        NotificationsController.checkOtherNotificationsChannel();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(
                ApplicationLoader.applicationContext, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL);
        builder.setSmallIcon(R.drawable.notification);
        builder.setContentTitle("Profile Generator");
        String status = controller.getStatus();
        builder.setContentText(status == null || status.isEmpty() ? "Working..." : status);
        builder.setOngoing(true);
        builder.setOnlyAlertOnce(true);
        int total = controller.getTotal();
        if (total > 0) {
            builder.setProgress(total, controller.getFinishedCount(), false);
        } else {
            builder.setProgress(0, 0, true);
        }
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
        // dataSync time limit exhausted; the service must stop now. The run
        // itself continues in-process as long as the app process lives.
        FileLog.d("ProfileSetupService timeout, type = " + fgsType);
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
            }
        }
        ProfileSetupController.getInstance().removeListener(this);
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(NOTIFICATION_ID);
        super.onDestroy();
    }
}
