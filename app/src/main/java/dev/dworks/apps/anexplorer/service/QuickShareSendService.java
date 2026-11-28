package dev.dworks.apps.anexplorer.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.dworks.apps.anexplorer.QuickShareSendActivity;
import dev.dworks.apps.anexplorer.R;
import dev.dworks.apps.anexplorer.quickshare.QuickShareSender;

/**
 * Holds the one Quick Share send there is, so it carries on when its screen is left, and keeps
 * the app running in the foreground from the moment a device is picked until the send ends.
 * The send screen and the Quick Share tab both watch it; everything runs on the main thread.
 */
public class QuickShareSendService extends Service {

    private static final String CHANNEL_ID = "quickshare_receive";
    private static final int NOTIFICATION_ID = 918;

    private static QuickShareSender sSender;
    private static String sSummary;
    private static long sSize;
    private static int sProgress;
    private static final List<QuickShareSender.Listener> sListeners = new ArrayList<>();
    private static QuickShareSendService sService;
    private static Context sContext;
    private static long sNotifiedAt;

    /** The send under way or just finished, or null */
    public static QuickShareSender get() {
        return sSender;
    }

    /** The file's name, or how many files there are */
    public static String getSummary() {
        return sSummary;
    }

    /** How many bytes the files hold, as far as is known */
    public static long getSize() {
        return sSize;
    }

    /** The percentage sent so far, while sending */
    public static int getProgress() {
        return sProgress;
    }

    /** Whether a device was picked and the send hasn't ended yet */
    public static boolean isBusy() {
        return sSender != null && sSender.getTarget() != null && !isFinished(sSender.getStatus());
    }

    public static boolean isFinished(QuickShareSender.Status status) {
        return status == QuickShareSender.Status.SENT || status == QuickShareSender.Status.DECLINED
                || status == QuickShareSender.Status.FAILED;
    }

    /** Starts looking for devices to send these files to, in place of any send not under way */
    public static QuickShareSender create(Context context, List<QuickShareSender.SendFile> files, String summary) {
        if (sSender != null) {
            sSender.cancel();
        }
        sContext = context.getApplicationContext();
        sSummary = summary;
        sSize = 0;
        for (QuickShareSender.SendFile file : files) {
            sSize += Math.max(file.size, 0);
        }
        sProgress = 0;
        sSender = new QuickShareSender(context, files, dispatcher);
        return sSender;
    }

    public static void addListener(QuickShareSender.Listener listener) {
        if (!sListeners.contains(listener)) {
            sListeners.add(listener);
        }
    }

    public static void removeListener(QuickShareSender.Listener listener) {
        sListeners.remove(listener);
    }

    /** Offers the files to the device; from here the send goes on without its screen */
    public static void send(Context context, QuickShareSender.Device device) {
        if (sSender == null) {
            return;
        }
        Intent intent = new Intent(context, QuickShareSendService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
        sSender.send(device);
    }

    /** Stops the send, telling the receiver if it was under way, and forgets it */
    public static void cancel() {
        final boolean picked = sSender != null && sSender.getTarget() != null;
        if (sSender != null) {
            sSender.cancel();
            sSender = null;
        }
        sProgress = 0;
        stopService();
        if (picked) {
            // The sender says nothing once cancelled; whoever watches learns it's gone
            for (QuickShareSender.Listener listener : new ArrayList<>(sListeners)) {
                listener.onStatusChanged(QuickShareSender.Status.FAILED, 0);
            }
        }
    }

    /** Forgets a send that ended, once its result has been seen */
    public static void clear() {
        if (sSender != null && isFinished(sSender.getStatus())) {
            cancel();
            if (sContext != null) {
                ((NotificationManager) sContext.getSystemService(Context.NOTIFICATION_SERVICE))
                        .cancel(NOTIFICATION_ID);
            }
        }
    }

    /** Passes the sender's news on to whoever watches, and keeps the notification in step */
    private static final QuickShareSender.Listener dispatcher = new QuickShareSender.Listener() {
        @Override
        public void onDevicesChanged(List<QuickShareSender.Device> devices) {
            for (QuickShareSender.Listener listener : new ArrayList<>(sListeners)) {
                listener.onDevicesChanged(devices);
            }
        }

        @Override
        public void onStatusChanged(QuickShareSender.Status status, int progress) {
            if (status == QuickShareSender.Status.SENDING) {
                sProgress = progress;
            }
            if (sSender != null && sSender.getTarget() != null) {
                if (isFinished(status)) {
                    stopService();
                    notifyResult(status);
                } else {
                    updateNotification(status, progress);
                }
            }
            for (QuickShareSender.Listener listener : new ArrayList<>(sListeners)) {
                listener.onStatusChanged(status, progress);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        sService = this;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                getString(R.string.quickshare_receive_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.quickshare_receive_channel_desc));
        nm.createNotificationChannel(channel);
        QuickShareReceiveService.createResultChannel(this);
        Notification notification = notification(this, QuickShareSender.Status.CONNECTING, 0).build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A send that ended before the service came up has nothing left to keep running
        if (!isBusy()) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        sService = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static void stopService() {
        if (sService != null) {
            sService.stopForeground(true);
            sService.stopSelf();
        }
    }

    private static void updateNotification(QuickShareSender.Status status, int progress) {
        if (sContext == null) {
            return;
        }
        // Nearby reports many times a second; the notification needs far fewer
        long now = SystemClock.elapsedRealtime();
        if (status == QuickShareSender.Status.SENDING && now - sNotifiedAt < 500) {
            return;
        }
        sNotifiedAt = now;
        NotificationManager nm = (NotificationManager) sContext.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, notification(sContext, status, progress).build());
    }

    private static void notifyResult(QuickShareSender.Status status) {
        if (sContext == null) {
            return;
        }
        NotificationManager nm = (NotificationManager) sContext.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIFICATION_ID, notification(sContext, status, 0)
                .setChannelId(QuickShareReceiveService.CHANNEL_RESULT)
                .setOnlyAlertOnce(false)
                .setOngoing(false)
                .setAutoCancel(true)
                .build());
    }

    private static NotificationCompat.Builder notification(Context context, QuickShareSender.Status status, int progress) {
        Intent open = new Intent(context, QuickShareSendActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(sSummary)
                .setContentText(statusText(context, status, progress))
                .setSmallIcon(R.drawable.ic_stat_server)
                .setContentIntent(openPi)
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (status == QuickShareSender.Status.SENDING) {
            builder.setProgress(100, progress, false);
        }
        return builder;
    }

    /** One line saying how the send is going, as the send screen and the Quick Share tab show it */
    public static String statusText(Context context, QuickShareSender.Status status, int progress) {
        String name = targetName(context);
        switch (status) {
            case CONNECTING:
                return context.getString(R.string.quickshare_send_connecting, name);
            case WAITING:
                return context.getString(R.string.quickshare_send_waiting, name);
            case SENDING:
                return String.format(Locale.getDefault(),
                        context.getString(R.string.quickshare_send_progress), progress);
            case SENT:
                return context.getString(R.string.quickshare_send_sent, name);
            case DECLINED:
                return context.getString(R.string.quickshare_send_declined, name);
            case FAILED:
                return context.getString(R.string.quickshare_send_failed);
            default:
                return context.getString(R.string.quickshare_send_searching);
        }
    }

    /** The picked device's name, or what kind of device it is when it hides its name */
    public static String targetName(Context context) {
        QuickShareSender.Device device = sSender == null ? null : sSender.getTarget();
        if (device == null) {
            return null;
        }
        return deviceName(context, device);
    }

    public static String deviceName(Context context, QuickShareSender.Device device) {
        if (device.name != null) {
            return device.name;
        }
        switch (device.type) {
            case PHONE:
                return context.getString(R.string.quickshare_send_nearby_phone);
            case TABLET:
                return context.getString(R.string.quickshare_send_nearby_tablet);
            case LAPTOP:
                return context.getString(R.string.quickshare_send_nearby_computer);
            default:
                return context.getString(R.string.quickshare_send_unknown_device);
        }
    }
}
