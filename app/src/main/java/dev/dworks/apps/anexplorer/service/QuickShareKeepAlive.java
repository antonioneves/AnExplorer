package dev.dworks.apps.anexplorer.service;

import android.service.notification.NotificationListenerService;
import android.util.Log;

import dev.dworks.apps.anexplorer.fragment.QuickShareFragment;
import dev.dworks.apps.anexplorer.setting.AppSettings;

/**
 * Brings Quick Share receiving back after the app is force stopped, as the TV's own "TV Care Hub"
 * clean-up does to every app not on its list. A force-stopped app gets no broadcasts until it is
 * opened again, but the system keeps the notification listeners it has allowed bound, and binds
 * them again moments after their app is stopped. Reads no notifications. TVs have no page to allow
 * it, so it is allowed once from a computer:
 * adb shell cmd notification allow_listener dev.dworks.apps.anexplorer/.service.QuickShareKeepAlive
 */
public class QuickShareKeepAlive extends NotificationListenerService {

    private static final String TAG = "QuickShareKeepAlive";

    @Override
    public void onListenerConnected() {
        if (AppSettings.isQuickShareAtStartup(this) && AppSettings.isQuickShareReceiving(this)
                && QuickShareFragment.hasNearbyPermissions(this)
                && !QuickShareReceiveService.isRunning(this)) {
            Log.i(TAG, "Bound by the system: starting Quick Share receiving");
            QuickShareReceiveService.start(this);
        }
    }
}
