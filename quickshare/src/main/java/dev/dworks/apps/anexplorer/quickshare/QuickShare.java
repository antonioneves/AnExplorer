package dev.dworks.apps.anexplorer.quickshare;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.sharing.Protocol;

import java.util.Locale;

/** What sending and receiving have in common. */
public final class QuickShare {

    /** Quick Share's Nearby Connections service */
    static final String SERVICE_ID = "NearbySharing";

    /** The MIME type Quick Share marks app files with */
    private static final String APK_MIME = "application/vnd.android.package-archive";

    private QuickShare() {
    }

    /**
     * Apps are announced by their label, without the ".apk" suffix, so add it before showing
     * or saving the file.
     */
    public static String withApkExtension(String name) {
        if (name != null && !name.toLowerCase(Locale.US).endsWith(".apk")) {
            return name + ".apk";
        }
        return name;
    }

    /** The name to show or save for one file in an introduction frame */
    public static String name(Protocol.FileMetadata file) {
        final String name = file.getName();
        if (file.getType() == Protocol.FileMetadata.Type.ANDROID_APP
                || APK_MIME.equals(file.getMimeType())) {
            return withApkExtension(name);
        }
        return name;
    }

    /**
     * The four digits the sender shows, from the connection's authentication token, the way
     * Quick Share derives them, so the user can tell it is talking to their phone.
     */
    public static String pinCode(byte[] authToken) {
        if (authToken == null) {
            return null;
        }
        int hash = 0;
        int multiplier = 1;
        for (byte b : authToken) {
            hash = (hash + b * multiplier) % 9973;
            multiplier = (multiplier * 31) % 9973;
        }
        return String.format(Locale.US, "%04d", Math.abs(hash));
    }

    /** The name other devices see: the one the user gave the device (e.g. "Living room TV"). */
    public static String getDeviceName(Context context) {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (name == null || name.isEmpty()) {
            name = Build.MODEL;
        }
        return name == null ? "Android TV" : name;
    }

    static Payload framePayload(Protocol.V1Frame.Builder v1) {
        return Payload.fromBytes(Protocol.Frame.newBuilder()
                .setVersion(Protocol.Frame.Version.V1)
                .setV1(v1)
                .build()
                .toByteArray());
    }
}
