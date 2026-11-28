package dev.dworks.apps.anexplorer.quickshare;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * Receives files and texts with Quick Share / Nearby Share.
 *
 * <p>{@link #create} picks how: {@link DirectReceiver} speaks Nearby Connections itself over
 * Bluetooth LE and a Wi-Fi Direct group of its own, which works whatever network the phone is
 * on; {@link PlayServicesReceiver} goes through Play services on TVs that can't.
 *
 * <p>The listener is always called on the main thread.
 */
public abstract class QuickShareReceiver {

    /** What a sender offers, while it waits for the user to answer */
    public static final class Incoming {
        public final int transferId;
        /** Null when the sender hides its name, as phones do unless this device is a contact */
        public final String deviceName;
        /** What the sender shows; null if there was no token to derive it from */
        public final String pin;
        public final List<String> fileNames;
        public final List<String> textTitles;

        Incoming(int transferId, String deviceName, String pin, List<String> fileNames,
                 List<String> textTitles) {
            this.transferId = transferId;
            this.deviceName = deviceName;
            this.pin = pin;
            this.fileNames = Collections.unmodifiableList(fileNames);
            this.textTitles = Collections.unmodifiableList(textTitles);
        }
    }

    /** Where received files go; asked again for each transfer */
    public interface Destination {
        /** The folder files are written to directly, which needs all-files access outside the app's own */
        File getFolder();

        /**
         * A folder under Download to save into through MediaStore instead, which needs no storage
         * access, or null to write to {@link #getFolder()}. Used on Android 10 and later.
         */
        String getDownloadsFolder();
    }

    public interface Listener {
        /** Senders can now find this device */
        void onVisible();

        /** Advertising failed, usually for a missing permission; nothing more will come */
        void onStartFailed(Exception error);

        /** A sender waits for the user's answer, to give with {@link #respond} */
        void onIncoming(Incoming incoming);

        /** The user accepted and the files are coming */
        void onReceiving(int transferId);

        /** How much of all the files has arrived, a few times a second at most */
        void onProgress(int transferId, long bytes, long totalBytes);

        /** Everything arrived; the count is 0 when only texts came */
        void onReceived(int transferId, String deviceName, int fileCount);

        void onTextReceived(int transferId, String deviceName, String text);

        /** A transfer the user was asked about failed, or the sender cancelled it */
        void onFailed(int transferId, String deviceName);

        /** The user cancelled the transfer while it came in */
        void onCancelled(int transferId);

        /** The transfer is over, however it ended */
        void onFinished(int transferId);
    }

    final Context context;
    final Destination destination;
    final Listener listener;
    final Handler mainHandler = new Handler(Looper.getMainLooper());

    QuickShareReceiver(Context context, Destination destination, Listener listener) {
        this.context = context.getApplicationContext();
        this.destination = destination;
        this.listener = listener;
    }

    /**
     * The receiver this device supports: our own over Bluetooth LE where Android 10's L2CAP
     * channels and LE advertising are there, Play services' otherwise.
     */
    public static QuickShareReceiver create(Context context, Destination destination, Listener listener) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && supportsLeAdvertising(context)) {
            return new DirectReceiver(context, destination, listener);
        }
        return new PlayServicesReceiver(context, destination, listener);
    }

    private static boolean supportsLeAdvertising(Context context) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        // Only known while Bluetooth is on; assume so while it is off, as TVs with LE all can
        return adapter != null && (!adapter.isEnabled() || adapter.isMultipleAdvertisementSupported());
    }

    /** Makes this device visible to senders */
    public abstract void start();

    /** Hides this device and drops any transfer under way; the receiver can't be started again */
    public abstract void stop();

    /** Answers a transfer reported by {@link Listener#onIncoming} */
    public abstract void respond(int transferId, boolean accept);

    /** Stops a transfer that is coming in, telling the sender, and throws away what came of it */
    public abstract void cancel(int transferId);

    static File makeUniqueFile(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) {
            return file;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 100; i++) {
            File candidate = new File(dir, base + " (" + i + ")" + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
        return new File(dir, base + " (" + System.currentTimeMillis() + ")" + ext);
    }
}
