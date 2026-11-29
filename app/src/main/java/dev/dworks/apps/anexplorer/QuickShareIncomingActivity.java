package dev.dworks.apps.anexplorer;

import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.WindowManager;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Locale;

import dev.dworks.apps.anexplorer.common.ActionBarActivity;
import dev.dworks.apps.anexplorer.fragment.QuickShareFragment;
import dev.dworks.apps.anexplorer.service.QuickShareReceiveService;
import dev.dworks.apps.anexplorer.service.QuickSharePopup;

/**
 * Asks whether to accept an incoming Quick Share transfer, over whatever is on screen: TV
 * notifications can't show the Accept and Decline actions, and the dialog buttons work
 * with a remote's D-pad.
 */
public class QuickShareIncomingActivity extends ActionBarActivity {

    public static final String TAG = "QuickShareIncoming";

    private Dialog dialog;
    private int transferId = -1;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (QuickShareReceiveService.ACTION_QUICKSHARE_INCOMING.equals(intent.getAction())) {
                showIncoming(intent.getExtras());
            } else {
                // The sender gave up or receiving stopped, so there is nothing left to answer
                finish();
            }
        }
    };

    /** Shows the transfer waiting for consent, if there is one and the pop-up isn't asking. */
    public static void show(Context context) {
        if (QuickShareReceiveService.getPendingIncoming() == null || QuickSharePopup.isAsking()) {
            return;
        }
        context.startActivity(new Intent(context, QuickShareIncomingActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Otherwise the dialog opens hidden behind the screensaver and the sender times out
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_INCOMING);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_FAILED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_STOPPED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(mReceiver, filter);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Bundle pending = QuickShareReceiveService.getPendingIncoming();
        if (pending == null) {
            finish();
        } else {
            showIncoming(pending);
        }
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(mReceiver);
        dismiss();
        super.onDestroy();
    }

    @Override
    public String getTag() {
        return TAG;
    }

    private void showIncoming(Bundle incoming) {
        if (incoming == null || isFinishing()) {
            return;
        }
        final int id = incoming.getInt(QuickShareReceiveService.EXTRA_TRANSFER_ID, -1);
        if (id == transferId && dialog != null && dialog.isShowing()) {
            return;
        }
        dismiss();
        transferId = id;
        final Context context = getApplicationContext();
        String deviceName = incoming.getString(QuickShareReceiveService.EXTRA_DEVICE_NAME);
        dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(String.format(Locale.US, getString(R.string.quickshare_receive_incoming), deviceName))
                .setMessage(message(incoming))
                // Back declines, so the phone hears at once instead of waiting until it gives up
                .setOnCancelListener(d -> decline())
                .setPositiveButton(R.string.quickshare_receive_accept, (d, which) -> {
                    QuickShareReceiveService.respond(context, id, true);
                    // Shows how the transfer is going; the TV has nowhere else to show it. The
                    // screen has a task of its own, so this doesn't just bring back the browser.
                    if (!QuickShareFragment.isShowing()) {
                        startActivity(new Intent(context, QuickShareReceiveActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                    }
                    finish();
                })
                .setNegativeButton(R.string.quickshare_receive_decline, (d, which) -> decline())
                .show();
    }

    /** Leaving with Home is turning the share down too; a screensaver or the screen going off isn't */
    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (dialog != null && dialog.isShowing()) {
            decline();
        }
    }

    private void decline() {
        if (transferId != -1) {
            QuickShareReceiveService.respond(getApplicationContext(), transferId, false);
        }
        dismiss();
        finish();
    }

    /** The summary, then the PIN large enough to compare with the phone from the sofa */
    private CharSequence message(Bundle incoming) {
        final String summary = incoming.getString(QuickShareReceiveService.EXTRA_SUMMARY);
        final String pin = incoming.getString(QuickShareReceiveService.EXTRA_PIN);
        if (pin == null) {
            return summary;
        }
        final SpannableStringBuilder message = new SpannableStringBuilder(summary).append("\n\n");
        final int start = message.length();
        message.append(getString(R.string.quickshare_receive_pin, pin));
        message.setSpan(new RelativeSizeSpan(2f), start, message.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        message.setSpan(new StyleSpan(Typeface.BOLD), start, message.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return message;
    }

    private void dismiss() {
        if (dialog != null) {
            dialog.dismiss();
            dialog = null;
        }
        transferId = -1;
    }
}
