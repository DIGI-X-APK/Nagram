package tw.nekomimi.nekogram.settings;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;

import java.util.ArrayList;

/**
 * Foreground service keeping the MCP server alive while it is enabled
 * (velo26). Modelled on ProfileSetupService: dataSync foreground type,
 * persistent notification on the "other notifications" channel, clean
 * stop when toggled off in settings. START_STICKY: if the system kills
 * and recreates the service while the setting is still on, the server
 * comes back on the same port instead of dying silently. Note Android
 * 15+ caps dataSync foreground services at ~6 h/day; onTimeout stops
 * cleanly instead of crashing.
 */
public class VeloMcpService extends Service {

    private static final int NOTIFICATION_ID = 7102;

    // velo31: with the screen locked the CPU and Wi-Fi sleep and the server
    // crawled. A partial wake lock keeps the CPU awake and a high-perf
    // Wi-Fi lock keeps the radio responsive while the server is enabled;
    // both are released the moment the server is stopped or the service
    // dies, so the battery cost exists only while the user keeps it on.
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static void start(Context context) {
        ContextCompat.startForegroundService(context,
                new Intent(context, VeloMcpService.class));
    }

    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, VeloMcpService.class));
        } catch (Throwable e) {
            FileLog.e(e);
        }
        // Belt and suspenders: also stop the server object directly.
        VeloMcpServer.stopServer();
    }

    @Override
    public void onCreate() {
        super.onCreate();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String error = null;
        try {
            if (!VeloMcpServer.isRunning()) {
                VeloMcpServer.startServer();
            }
        } catch (Throwable e) {
            error = e.getMessage();
            FileLog.e(e);
        }
        try {
            // specialUse (manifest-declared): unlike dataSync it is not
            // capped at ~6 h/day on Android 15+, which matters for a
            // LAN bridge the owner leaves on with the phone locked.
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, buildNotification(error),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification(error));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (error != null && !VeloMcpServer.isRunning()) {
            // Port already in use etc.: keep the notification visible with
            // the error (settings shows it too) but nothing to serve.
            return START_STICKY;
        }
        acquireLocks();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        // dataSync time limit exhausted; stop cleanly, never crash.
        FileLog.d("VeloMcpService timeout, type = " + fgsType);
        VeloMcpServer.stopServer();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @SuppressWarnings("deprecation")
    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(
                        Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "VeloGram:server");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) ApplicationLoader
                        .applicationContext.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(
                            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                            "VeloGram:server");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        wakeLock = null;
        wifiLock = null;
    }

    @Override
    public void onDestroy() {
        releaseLocks();
        VeloMcpServer.stopServer();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        try {
            NotificationManagerCompat.from(ApplicationLoader.applicationContext)
                    .cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private Notification buildNotification(String startError) {
        NotificationsController.checkOtherNotificationsChannel();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(
                ApplicationLoader.applicationContext,
                NotificationsController.OTHER_NOTIFICATIONS_CHANNEL);
        builder.setSmallIcon(R.drawable.notification);
        builder.setContentTitle("VeloGram MCP server");
        if (!VeloMcpServer.isRunning()) {
            builder.setContentText(startError == null
                    ? "Stopped (port " + VeloAiConfig.MCP_PORT + " unavailable)"
                    : "Error: " + startError);
        } else {
            ArrayList<String> ips = VeloMcpServer.getLocalIpAddresses();
            StringBuilder sb = new StringBuilder("0.0.0.0:")
                    .append(VeloAiConfig.MCP_PORT);
            if (!ips.isEmpty()) {
                sb.append(" · ").append(ips.get(0)).append(":")
                        .append(VeloAiConfig.MCP_PORT).append("/mcp");
            }
            builder.setContentText(sb.toString());
        }
        builder.setOngoing(true);
        builder.setOnlyAlertOnce(true);
        Intent launch = getPackageManager()
                .getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            builder.setContentIntent(PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE));
        }
        return builder.build();
    }
}
