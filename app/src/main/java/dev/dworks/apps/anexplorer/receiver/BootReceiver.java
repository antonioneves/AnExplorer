package dev.dworks.apps.anexplorer.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import dev.dworks.apps.anexplorer.fragment.QuickShareFragment;
import dev.dworks.apps.anexplorer.service.QuickShareReceiveService;
import dev.dworks.apps.anexplorer.setting.AppSettings;

/**
 * Makes the TV visible to Quick Share as soon as it starts, so sending to it doesn't wait for
 * someone to open the app. Play services does the advertising; the app only waits for callbacks.
 * An update stops the app, so it starts again after one too.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        final String action = intent.getAction();
        if (!(Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
                || !AppSettings.isQuickShareAtStartup(context)
                // Asking for permissions needs a screen, so that waits for the app to be opened
                || !QuickShareFragment.hasNearbyPermissions(context)) {
            return;
        }
        QuickShareReceiveService.start(context);
    }
}
