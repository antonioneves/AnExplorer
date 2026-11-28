/*
 * Copyright (C) 2014 Hari Krishna Dulipudi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.dworks.apps.anexplorer.fragment;

import android.Manifest;
import android.app.Fragment;
import android.app.FragmentManager;
import android.app.FragmentTransaction;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.util.List;
import java.util.Locale;

import dev.dworks.apps.anexplorer.R;
import dev.dworks.apps.anexplorer.quickshare.QuickShare;
import dev.dworks.apps.anexplorer.quickshare.QuickShareSender;
import dev.dworks.apps.anexplorer.service.QuickShareReceiveService;
import dev.dworks.apps.anexplorer.service.QuickShareSendService;
import dev.dworks.apps.anexplorer.setting.AppSettings;
import dev.dworks.apps.anexplorer.setting.FolderPickerDialog;

/**
 * Receives files with Quick Share. Shown in the main screen on TV, where stopping leaves the
 * screen open to start again, and on its own in {@link dev.dworks.apps.anexplorer.QuickShareReceiveActivity},
 * which closes when receiving stops.
 */
public class QuickShareFragment extends Fragment implements View.OnClickListener {

    public static final String TAG = "QuickShareFragment";
    public static final String EXTRA_STANDALONE = "standalone";

    private TextView status;
    private TextView visibility;
    private TextView folder;
    private Button action;
    private TextView hint;
    private View icon;
    private TextView cardTitle;
    private View sendDivider;
    private TransferRow receiveRow;
    private TransferRow sendRow;
    /** Screens showing Quick Share now, so accepting a transfer doesn't open a second one */
    private static int sStarted;
    private boolean standalone;
    // Off once the user stopped receiving, so coming back here doesn't start it again
    private static final int REQUEST_NEARBY = 49;

    private boolean wantReceiving = true;
    /** Whether the TV is receiving, for the button once no transfer needs it */
    private boolean running;

    private final BroadcastReceiver mStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String receivedAction = intent.getAction();
            if (QuickShareReceiveService.ACTION_QUICKSHARE_VISIBLE.equals(receivedAction)) {
                setRunning(true);
                status.setText(R.string.quickshare_receive_ready);
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_STARTED.equals(receivedAction)) {
                setRunning(true);
                status.setText(R.string.quickshare_receive_waiting);
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_STOPPED.equals(receivedAction)) {
                onStopped();
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_RECEIVING.equals(receivedAction)) {
                showProgress(intent.getExtras());
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_PROGRESS.equals(receivedAction)) {
                showProgress(intent.getExtras());
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_RECEIVED.equals(receivedAction)) {
                showProgress(null);
                status.setText(getString(R.string.quickshare_receive_saved,
                        intent.getIntExtra(QuickShareReceiveService.EXTRA_COUNT, 0), folderLabel()));
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_FAILED.equals(receivedAction)) {
                showProgress(null);
                status.setText(R.string.quickshare_receive_failed);
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_CANCELLED.equals(receivedAction)) {
                showProgress(null);
                status.setText(R.string.quickshare_cancelled);
            } else if (QuickShareReceiveService.ACTION_QUICKSHARE_TEXT.equals(receivedAction)) {
                status.setText(R.string.quickshare_receive_ready);
                showText(intent.getStringExtra(QuickShareReceiveService.EXTRA_DEVICE_NAME),
                        intent.getStringExtra(QuickShareReceiveService.EXTRA_TEXT));
            }
        }
    };

    /** Keeps the Sending row in step with the send carrying on in the background */
    private final QuickShareSender.Listener mSendListener = new QuickShareSender.Listener() {
        @Override
        public void onDevicesChanged(List<QuickShareSender.Device> devices) {
        }

        @Override
        public void onStatusChanged(QuickShareSender.Status state, int percent) {
            showSend();
        }
    };

    public static void show(FragmentManager fm) {
        final FragmentTransaction ft = fm.beginTransaction();
        ft.replace(R.id.container_directory, new QuickShareFragment(), TAG);
        ft.commitAllowingStateLoss();
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setHasOptionsMenu(false);
        standalone = null != getArguments() && getArguments().getBoolean(EXTRA_STANDALONE);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_quickshare, container, false);
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        status = (TextView) view.findViewById(R.id.status);
        visibility = (TextView) view.findViewById(R.id.visibility);
        action = (Button) view.findViewById(R.id.action);
        action.setOnClickListener(this);
        final String deviceName = QuickShare.getDeviceName(getActivity());
        hint = view.findViewById(R.id.hint);
        icon = view.findViewById(R.id.icon);
        hint.setText(getString(R.string.quickshare_receive_hint,
                deviceName));
        ((TextView) view.findViewById(R.id.device_name)).setText(deviceName);
        cardTitle = view.findViewById(R.id.card_title);
        sendDivider = view.findViewById(R.id.send_divider);
        receiveRow = new TransferRow(view.findViewById(R.id.receive_row));
        sendRow = new TransferRow(view.findViewById(R.id.send_row));
        folder = (TextView) view.findViewById(R.id.folder);
        showFolder();
        view.findViewById(R.id.folder_row).setOnClickListener(v ->
                FolderPickerDialog.show(getActivity(), AppSettings.getQuickShareFolder(getActivity()), picked -> {
                    AppSettings.setQuickShareFolder(getActivity(), picked);
                    showFolder();
                }));
    }

    private String folderLabel() {
        return AppSettings.getFolderLabel(getActivity(), AppSettings.getQuickShareFolder(getActivity()));
    }

    private void showFolder() {
        folder.setText(folderLabel());
    }

    @Override
    public void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter();
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_STARTED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_VISIBLE);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_STOPPED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_RECEIVING);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_PROGRESS);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_RECEIVED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_FAILED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_CANCELLED);
        filter.addAction(QuickShareReceiveService.ACTION_QUICKSHARE_TEXT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getActivity().registerReceiver(mStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            getActivity().registerReceiver(mStateReceiver, filter);
        }
        if (QuickShareReceiveService.isRunning(getActivity())) {
            setRunning(true);
            status.setText(R.string.quickshare_receive_ready);
        } else if (wantReceiving) {
            setRunning(true);
            status.setText(R.string.quickshare_receive_waiting);
            startReceiving();
        } else {
            setRunning(false);
        }
        showProgress(QuickShareReceiveService.getProgress());
        QuickShareSendService.addListener(mSendListener);
        showSend();
    }

    /**
     * Fits receiving and sending in the one card: a row for each transfer under way, and only
     * while there is none, whether the TV is ready to receive and how to send to it.
     */
    private void showCard() {
        final boolean incoming = receiveRow.isShown();
        final boolean outgoing = sendRow.isShown();
        final int idle = incoming || outgoing ? View.GONE : View.VISIBLE;
        icon.setVisibility(idle);
        status.setVisibility(idle);
        hint.setVisibility(idle);
        sendDivider.setVisibility(incoming && outgoing ? View.VISIBLE : View.GONE);
        cardTitle.setText(incoming || outgoing ? R.string.quickshare_transfers
                : R.string.quickshare_receive_sharing_with_you);
        showActionLabel();
    }

    /**
     * The send under way, once a device is picked; when it ends the card goes back to ready and
     * says how it went, as it does after files arrive.
     */
    private void showSend() {
        final QuickShareSender sender = QuickShareSendService.get();
        final QuickShareSender.Status state = sender == null || sender.getTarget() == null
                ? null : sender.getStatus();
        if (state == null || QuickShareSendService.isFinished(state)) {
            if (sendRow.isShown() && state != null) {
                status.setText(QuickShareSendService.statusText(getActivity(), state, 0));
            }
            sendRow.hide();
        } else if (state == QuickShareSender.Status.SENDING) {
            final int percent = QuickShareSendService.getProgress();
            final long total = QuickShareSendService.getSize();
            sendRow.show(getString(R.string.quickshare_send_sending),
                    total > 0 ? amount(total * percent / 100, total) : null, percent);
        } else {
            // Connecting, or waiting for the other device to accept
            sendRow.show(getString(R.string.quickshare_send_sending),
                    QuickShareSendService.statusText(getActivity(), state, 0), -1);
        }
        showCard();
    }

    /** The files on their way in and how far they've got; null once they're in or have failed */
    private void showProgress(Bundle values) {
        if (values == null) {
            receiveRow.hide();
        } else {
            final long bytes = values.getLong(QuickShareReceiveService.EXTRA_BYTES);
            final long total = values.getLong(QuickShareReceiveService.EXTRA_TOTAL_BYTES);
            receiveRow.show(getString(R.string.quickshare_receive_receiving),
                    total > 0 ? amount(bytes, total) : null,
                    total > 0 ? (int) (bytes * 100 / total) : -1);
        }
        showCard();
    }

    private String amount(long bytes, long total) {
        return getString(R.string.quickshare_receive_progress,
                Formatter.formatShortFileSize(getActivity(), bytes),
                Formatter.formatShortFileSize(getActivity(), total));
    }

    /** A transfer in the card: sending or receiving, how much so far, and a bar; -1 for one with no end yet */
    private static class TransferRow {
        final View view;
        final TextView status;
        final TextView detail;
        final LinearProgressIndicator progress;

        TransferRow(View view) {
            this.view = view;
            status = view.findViewById(R.id.transfer_status);
            detail = view.findViewById(R.id.transfer_detail);
            progress = view.findViewById(R.id.transfer_progress);
        }

        boolean isShown() {
            return view.getVisibility() == View.VISIBLE;
        }

        void hide() {
            view.setVisibility(View.GONE);
        }

        void show(String what, String howFar, int percent) {
            view.setVisibility(View.VISIBLE);
            status.setText(what);
            detail.setText(howFar);
            detail.setVisibility(howFar == null ? View.GONE : View.VISIBLE);
            final boolean indeterminate = percent < 0;
            if (progress.isIndeterminate() != indeterminate) {
                // Material's bar changes kind only while hidden
                progress.setVisibility(View.GONE);
                progress.setIndeterminate(indeterminate);
                progress.setVisibility(View.VISIBLE);
            }
            if (!indeterminate) {
                progress.setProgressCompat(percent, true);
            }
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        sStarted++;
    }

    @Override
    public void onStop() {
        sStarted--;
        super.onStop();
    }

    /** Whether a Quick Share screen is on view, even behind a dialog */
    public static boolean isShowing() {
        return sStarted > 0;
    }

    @Override
    public void onPause() {
        super.onPause();
        getActivity().unregisterReceiver(mStateReceiver);
        QuickShareSendService.removeListener(mSendListener);
    }

    private void setRunning(boolean running) {
        this.running = running;
        showActionLabel();
        visibility.setText(running ? R.string.quickshare_receive_visible
                : R.string.quickshare_receive_not_visible);
        if (!running) {
            status.setText(R.string.quickshare_receive_off);
        }
    }

    /** While files come in or go out the button cancels them; otherwise it stops or starts receiving */
    private void showActionLabel() {
        if (receiveRow.isShown() || sendRow.isShown()) {
            action.setText(android.R.string.cancel);
        } else {
            action.setText(running ? R.string.quickshare_receive_stop : R.string.quickshare_receive_start);
        }
    }

    private void onStopped() {
        showProgress(null);
        if (standalone) {
            getActivity().finish();
        } else {
            setRunning(false);
        }
    }

    private void showText(String deviceName, String text) {
        new MaterialAlertDialogBuilder(getActivity())
                .setTitle(String.format(Locale.US, getString(R.string.quickshare_receive_from), deviceName))
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    /** Bluetooth and Wi-Fi Direct, which phones use to find and reach the TV */
    public static String[] nearbyPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new String[]{Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.NEARBY_WIFI_DEVICES};
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    /** Finding receivers to send to also takes location, which Play services checks for */
    public static String[] sendPermissions() {
        final String[] nearby = nearbyPermissions();
        final String[] permissions = java.util.Arrays.copyOf(nearby, nearby.length + 2);
        permissions[nearby.length] = Manifest.permission.ACCESS_FINE_LOCATION;
        permissions[nearby.length + 1] = Manifest.permission.ACCESS_COARSE_LOCATION;
        return permissions;
    }

    /** Notifications are optional: without them only the Quick Share tab shows how transfers go */
    public static String[] withNotifications(String[] permissions) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return permissions;
        }
        final String[] all = java.util.Arrays.copyOf(permissions, permissions.length + 1);
        all[permissions.length] = Manifest.permission.POST_NOTIFICATIONS;
        return all;
    }

    public static boolean hasNearbyPermissions(Context context) {
        return hasPermissions(context, nearbyPermissions());
    }

    public static boolean hasPermissions(Context context, String[] permissions) {
        for (String permission : permissions) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void startReceiving() {
        final String[] permissions = withNotifications(nearbyPermissions());
        if (hasPermissions(getActivity(), permissions)) {
            QuickShareReceiveService.start(getActivity());
        } else {
            requestPermissions(permissions, REQUEST_NEARBY);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQUEST_NEARBY || !isAdded() || grantResults.length == 0) {
            return;
        }
        if (hasNearbyPermissions(getActivity())) {
            QuickShareReceiveService.start(getActivity());
        } else {
            // Receiving can't work without it; don't ask again on every resume
            wantReceiving = false;
            Toast.makeText(getActivity(), R.string.quickshare_receive_permission_needed,
                    Toast.LENGTH_LONG).show();
            onStopped();
        }
    }

    @Override
    public void onClick(View view) {
        if (view.getId() == R.id.action) {
            if (receiveRow.isShown() || sendRow.isShown()) {
                if (receiveRow.isShown()) {
                    QuickShareReceiveService.cancel(getActivity());
                }
                if (sendRow.isShown()) {
                    QuickShareSendService.cancel();
                    status.setText(R.string.quickshare_cancelled);
                }
            } else if (QuickShareReceiveService.isRunning(getActivity())) {
                wantReceiving = false;
                QuickShareReceiveService.stop(getActivity());
                onStopped();
            } else {
                wantReceiving = true;
                setRunning(true);
                status.setText(R.string.quickshare_receive_waiting);
                startReceiving();
            }
        }
    }
}
