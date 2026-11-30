package dev.dworks.apps.anexplorer.quickshare;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionType;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.android.gms.nearby.sharing.Protocol;
import com.google.protobuf.ByteString;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.dworks.apps.anexplorer.protocol.EndpointInfo;

/**
 * Receives Quick Share through Play services' Nearby Connections, for TVs older than Android 10,
 * which can't open the Bluetooth LE channel {@link DirectReceiver} listens on.
 *
 * <p>Advertises under Quick Share's own service id, so phones find the device the way they
 * find each other. Nearby Connections handles the connection and its encryption; this class
 * speaks the sharing frames on top (public Apache-2.0 protos, as in NearDrop). Play services
 * moves the files over Wi-Fi Direct when the phone is off Wi-Fi, which takes many TVs off
 * the router and breaks the transfer; {@link DirectReceiver} hosts that link itself instead.
 *
 * <p>Everything runs on the main thread, except file copies, and the listener is called there.
 */
final class PlayServicesReceiver extends QuickShareReceiver {

    private static final String TAG = "QuickShareReceive";
    /** Play services took under a second to drop a killed process's advertising; this leaves room */
    private static final long PROCESS_SETTLE_MS = 3000;

    /** Copies received files into place, off the main thread. */
    private final ExecutorService fileExecutor = Executors.newSingleThreadExecutor();
    private final ConnectionsClient connectionsClient;
    private boolean advertising;
    /** Sessions by Nearby endpoint id, and by the transfer id the app uses */
    private final Map<String, TransferSession> sessions = new HashMap<>();
    private final Map<Integer, TransferSession> transfers = new HashMap<>();
    private int transferIdCounter = 1;

    PlayServicesReceiver(Context context, Destination destination, Listener listener) {
        super(context, destination, listener);
        this.connectionsClient = Nearby.getConnectionsClient(context);
    }

    @Override
    public void start() {
        if (advertising) {
            return;
        }
        advertising = true;
        long settle = settleDelay();
        if (settle > 0) {
            Log.i(TAG, "Waiting " + settle + " ms for Play services to let go of the last process");
            mainHandler.postDelayed(startAdvertising, settle);
        } else {
            startAdvertising.run();
        }
    }

    /**
     * How long to wait before advertising from a process that has only just started. When the
     * previous process was killed (a force stop, a reinstall), Play services spends about a
     * second tearing its advertising down, Bluetooth included; advertising again in the middle
     * of that piles restarts onto the TV's Bluetooth chip, which has stopped transmitting after it.
     */
    private static long settleDelay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return 0;
        }
        long age = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime();
        return Math.max(0, PROCESS_SETTLE_MS - age);
    }

    private final Runnable startAdvertising = this::advertise;

    private void advertise() {
        byte[] endpointInfo = EndpointInfo.serialize(QuickShare.getDeviceName(context),
                EndpointInfo.DeviceType.LAPTOP);
        // Many TV Wi-Fi chips can't host Wi-Fi Direct and stay on the router at once, so a
        // disruptive upgrade takes the TV off the network for the whole transfer. The TV then
        // rejoins the router by itself and the transfer dies. The connection type alone leaves
        // the older disruptive flag on, which Play services still goes by.
        connectionsClient.startAdvertising(endpointInfo, QuickShare.SERVICE_ID, lifecycleCallback,
                        new AdvertisingOptions.Builder()
                                .setStrategy(Strategy.P2P_POINT_TO_POINT)
                                .setConnectionType(ConnectionType.NON_DISRUPTIVE)
                                .setDisruptiveUpgrade(false)
                                .build())
                .addOnSuccessListener(unused -> listener.onVisible())
                .addOnFailureListener(e -> {
                    Log.w(TAG, "Advertising failed", e);
                    advertising = false;
                    listener.onStartFailed(e);
                });
    }

    @Override
    public void stop() {
        mainHandler.removeCallbacks(startAdvertising);
        if (advertising) {
            connectionsClient.stopAdvertising();
            advertising = false;
        }
        for (TransferSession session : new ArrayList<>(sessions.values())) {
            session.onDisconnected();
        }
        connectionsClient.stopAllEndpoints();
        fileExecutor.shutdown();
    }

    @Override
    public void respond(int transferId, boolean accept) {
        TransferSession session = transfers.get(transferId);
        if (session == null) {
            return;
        }
        Log.i(TAG, "User " + (accept ? "accepted" : "declined") + " transfer " + transferId);
        if (accept) {
            session.accept();
        } else {
            session.reject();
        }
    }

    @Override
    public void cancel(int transferId) {
        TransferSession session = transfers.get(transferId);
        if (session != null) {
            session.cancel();
        }
    }

    private final ConnectionLifecycleCallback lifecycleCallback = new ConnectionLifecycleCallback() {
        @Override
        public void onConnectionInitiated(@NonNull String endpointId, @NonNull ConnectionInfo info) {
            TransferSession session = new TransferSession(transferIdCounter++, endpointId,
                    senderName(info.getEndpointInfo()), QuickShare.pinCode(info.getRawAuthenticationToken()));
            sessions.put(endpointId, session);
            transfers.put(session.transferId, session);
            // Consent comes later, once the sender says what it is sending
            connectionsClient.acceptConnection(endpointId, session.payloadCallback)
                    .addOnFailureListener(session::fail);
        }

        @Override
        public void onConnectionResult(@NonNull String endpointId, @NonNull ConnectionResolution result) {
            TransferSession session = sessions.get(endpointId);
            if (session == null) {
                return;
            }
            if (result.getStatus().isSuccess()) {
                session.onConnected();
            } else {
                session.fail(new IOException("Connection failed: " + result.getStatus()));
            }
        }

        @Override
        public void onDisconnected(@NonNull String endpointId) {
            TransferSession session = sessions.get(endpointId);
            if (session != null) {
                session.onDisconnected();
            }
        }
    };

    /** The sender's name from its endpoint info; phones hide it unless this device is a contact */
    private static String senderName(byte[] endpointInfo) {
        try {
            String name = EndpointInfo.parse(endpointInfo).getDeviceName();
            if (name != null && !name.trim().isEmpty()) {
                return name;
            }
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    private void onSessionFinished(TransferSession session) {
        sessions.remove(session.endpointId);
        transfers.remove(session.transferId);
        listener.onFinished(session.transferId);
    }

    private enum State {
        CONNECTING, SENT_PAIRED_ENCRYPTION, SENT_PAIRED_RESULT, AWAIT_INTRODUCTION,
        AWAIT_CONSENT, RECEIVING, DONE
    }

    /**
     * One incoming transfer: the sharing handshake (paired key frames, which we can't verify and
     * answer with UNABLE as other open receivers do), the introduction listing what is coming,
     * the user's answer, then the files and texts. Runs on the main thread, except file copies.
     */
    private final class TransferSession {
        private final int transferId;
        private final String endpointId;
        private final String deviceName;
        private final String pin;
        private final SecureRandom random = new SecureRandom();
        private State state = State.CONNECTING;
        private Protocol.IntroductionFrame pendingIntroduction;
        /** Announced files and texts not yet fully received, by payload id */
        private final Set<Long> pendingFiles = new HashSet<>();
        private final Map<Long, Protocol.TextMetadata> pendingTexts = new HashMap<>();
        /** File payloads as they arrive; their content is ready once the transfer succeeds */
        private final Map<Long, Payload> filePayloads = new HashMap<>();
        /** Files whose every byte has arrived, though they may still be being saved */
        private final Set<Long> arrivedFiles = new HashSet<>();
        /** Where each file is wanted; its final name is only picked once Nearby's copy exists */
        private final Map<Long, File> destinations = new HashMap<>();
        private final Map<Long, File> writtenFiles = new HashMap<>();
        private final Map<Long, Uri> uris = new HashMap<>();
        /** MediaStore entries not yet complete; deleted if the transfer fails. */
        private final List<Uri> pendingUris = new ArrayList<>();
        private int receivedFiles;
        private boolean rejected;
        /** Bytes arrived per file, against the sizes the sender announced */
        private final Map<Long, Long> transferredBytes = new HashMap<>();
        private long totalBytes;
        private long lastProgressAt;

        TransferSession(int transferId, String endpointId, String deviceName, String pin) {
            this.transferId = transferId;
            this.endpointId = endpointId;
            this.deviceName = deviceName;
            this.pin = pin;
        }

        final PayloadCallback payloadCallback = new PayloadCallback() {
            @Override
            public void onPayloadReceived(@NonNull String endpointId, @NonNull Payload payload) {
                if (payload.getType() == Payload.Type.FILE) {
                    if (state != State.RECEIVING || !pendingFiles.contains(payload.getId())) {
                        connectionsClient.cancelPayload(payload.getId());
                        return;
                    }
                    filePayloads.put(payload.getId(), payload);
                } else if (payload.getType() == Payload.Type.BYTES) {
                    onBytes(payload.getId(), payload.asBytes());
                }
            }

            @Override
            public void onPayloadTransferUpdate(@NonNull String endpointId,
                                                @NonNull PayloadTransferUpdate update) {
                long payloadId = update.getPayloadId();
                if (!pendingFiles.contains(payloadId)) {
                    return;
                }
                int status = update.getStatus();
                if (status == PayloadTransferUpdate.Status.IN_PROGRESS
                        || status == PayloadTransferUpdate.Status.SUCCESS) {
                    reportProgress(payloadId, update.getBytesTransferred(),
                            status == PayloadTransferUpdate.Status.SUCCESS);
                }
                if (status == PayloadTransferUpdate.Status.SUCCESS) {
                    Payload payload = filePayloads.remove(payloadId);
                    arrivedFiles.add(payloadId);
                    if (payload != null) {
                        fileExecutor.execute(() -> {
                            boolean saved = saveFile(payloadId, payload);
                            mainHandler.post(() -> onFileSaved(payloadId, saved));
                        });
                    }
                } else if (status == PayloadTransferUpdate.Status.FAILURE
                        || status == PayloadTransferUpdate.Status.CANCELED) {
                    fail(new IOException("File transfer " + (status == PayloadTransferUpdate.Status.CANCELED
                            ? "cancelled" : "failed")));
                }
            }
        };

        void onConnected() {
            Log.i(TAG, "Connected to " + deviceName + ", PIN " + pin);
            // We have no certificates to offer; the sender carries on without them
            state = State.SENT_PAIRED_ENCRYPTION;
            sendFrame(Protocol.V1Frame.newBuilder()
                    .setType(Protocol.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
                    .setPairedKeyEncryption(Protocol.PairedKeyEncryptionFrame.newBuilder()
                            .setSecretIdHash(ByteString.copyFrom(randomBytes(6)))
                            .setSignedData(ByteString.copyFrom(randomBytes(72)))));
        }

        private void onBytes(long payloadId, byte[] body) {
            if (body == null) {
                return;
            }
            Protocol.TextMetadata text = pendingTexts.remove(payloadId);
            if (text != null) {
                Log.i(TAG, "Text from " + deviceName + (state == State.RECEIVING ? "" : " before consent"));
                if (state == State.RECEIVING) {
                    String content = new String(body, StandardCharsets.UTF_8);
                    mainHandler.post(() -> listener.onTextReceived(transferId, deviceName, content));
                    completeIfDone();
                }
                return;
            }
            try {
                onFrame(Protocol.Frame.parseFrom(body));
            } catch (IOException e) {
                Log.w(TAG, "Unreadable frame from " + deviceName, e);
            }
        }

        private void onFrame(Protocol.Frame frame) {
            if (!frame.hasV1()) {
                return;
            }
            Protocol.V1Frame v1 = frame.getV1();
            if (v1.getType() == Protocol.V1Frame.FrameType.CANCEL) {
                fail(new IOException("Transfer cancelled by sender"));
                return;
            }
            switch (state) {
                case SENT_PAIRED_ENCRYPTION:
                    if (v1.getType() == Protocol.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION) {
                        state = State.SENT_PAIRED_RESULT;
                        sendFrame(Protocol.V1Frame.newBuilder()
                                .setType(Protocol.V1Frame.FrameType.PAIRED_KEY_RESULT)
                                .setPairedKeyResult(Protocol.PairedKeyResultFrame.newBuilder()
                                        .setStatus(Protocol.PairedKeyResultFrame.Status.UNABLE)));
                    }
                    break;
                case SENT_PAIRED_RESULT:
                    if (v1.getType() == Protocol.V1Frame.FrameType.PAIRED_KEY_RESULT) {
                        state = State.AWAIT_INTRODUCTION;
                    }
                    break;
                case AWAIT_INTRODUCTION:
                    if (v1.getType() == Protocol.V1Frame.FrameType.INTRODUCTION) {
                        Protocol.IntroductionFrame introduction = v1.getIntroduction();
                        List<String> fileNames = new ArrayList<>();
                        for (Protocol.FileMetadata file : introduction.getFileMetadataList()) {
                            pendingFiles.add(file.getPayloadId());
                            totalBytes += Math.max(0, file.getSize());
                            fileNames.add(QuickShare.name(file));
                        }
                        List<String> textTitles = new ArrayList<>();
                        for (Protocol.TextMetadata text : introduction.getTextMetadataList()) {
                            pendingTexts.put(text.getPayloadId(), text);
                            textTitles.add(text.getTextTitle());
                        }
                        pendingIntroduction = introduction;
                        Log.i(TAG, deviceName + " offers " + introduction.getFileMetadataCount()
                                + " files and " + introduction.getTextMetadataCount() + " texts");
                        state = State.AWAIT_CONSENT;
                        listener.onIncoming(new Incoming(transferId, deviceName, pin, fileNames, textTitles));
                    }
                    break;
                default:
                    break;
            }
        }

        void accept() {
            if (state != State.AWAIT_CONSENT) {
                return;
            }
            state = State.RECEIVING;
            // MediaStore entries are made off the main thread, before the answer goes out
            fileExecutor.execute(() -> {
                prepareDestinations();
                mainHandler.post(() -> {
                    if (state != State.RECEIVING) {
                        return;
                    }
                    sendFrame(Protocol.V1Frame.newBuilder()
                            .setType(Protocol.V1Frame.FrameType.RESPONSE)
                            .setConnectionResponse(Protocol.ConnectionResponseFrame.newBuilder()
                                    .setStatus(Protocol.ConnectionResponseFrame.Status.ACCEPT)));
                    listener.onReceiving(transferId);
                    // Nothing announced means nothing to wait for
                    completeIfDone();
                });
            });
        }

        void reject() {
            if (state != State.AWAIT_CONSENT) {
                return;
            }
            rejected = true;
            sendFrame(Protocol.V1Frame.newBuilder()
                    .setType(Protocol.V1Frame.FrameType.RESPONSE)
                    .setConnectionResponse(Protocol.ConnectionResponseFrame.newBuilder()
                            .setStatus(Protocol.ConnectionResponseFrame.Status.REJECT)));
            disconnectSoon();
        }

        private void onFileSaved(long payloadId, boolean saved) {
            if (state == State.DONE) {
                return;
            }
            if (!saved) {
                fail(new IOException("Couldn't save a received file"));
                return;
            }
            pendingFiles.remove(payloadId);
            receivedFiles++;
            completeIfDone();
        }

        private void completeIfDone() {
            if (state != State.RECEIVING || !pendingFiles.isEmpty() || !pendingTexts.isEmpty()) {
                return;
            }
            state = State.DONE;
            Log.i(TAG, "Received " + receivedFiles + " files from " + deviceName);
            listener.onReceived(transferId, deviceName, receivedFiles);
            disconnectSoon();
            onSessionFinished(this);
        }

        /** Gives the last frames time to reach the sender before hanging up */
        private void disconnectSoon() {
            state = State.DONE;
            mainHandler.postDelayed(() -> connectionsClient.disconnectFromEndpoint(endpointId), 1000);
            onSessionFinished(this);
        }

        void fail(Exception error) {
            if (state == State.DONE) {
                return;
            }
            Log.w(TAG, "Transfer from " + deviceName + " failed", error);
            boolean announced = state == State.RECEIVING || state == State.AWAIT_CONSENT;
            state = State.DONE;
            connectionsClient.disconnectFromEndpoint(endpointId);
            discardPartialPayloads();
            fileExecutor.execute(this::deletePendingEntries);
            if (announced) {
                listener.onFailed(transferId, deviceName);
            }
            onSessionFinished(this);
        }

        void cancel() {
            if (state != State.RECEIVING) {
                return;
            }
            Log.i(TAG, "User cancelled transfer " + transferId);
            state = State.DONE;
            sendFrame(Protocol.V1Frame.newBuilder().setType(Protocol.V1Frame.FrameType.CANCEL));
            discardPartialPayloads();
            fileExecutor.execute(this::deletePendingEntries);
            // Gives the cancel frame a moment to reach the sender
            mainHandler.postDelayed(() -> connectionsClient.disconnectFromEndpoint(endpointId), 500);
            listener.onCancelled(transferId);
            onSessionFinished(this);
        }

        /** The sender went away, or the receiver stopped */
        void onDisconnected() {
            if (state == State.DONE) {
                return;
            }
            Log.i(TAG, deviceName + " disconnected in state " + state);
            // Senders hang up once the last byte is out, which can be while a large file is
            // still being saved: the transfer is complete, and finishes when the saving does
            if (state == State.RECEIVING && arrivedFiles.containsAll(pendingFiles) && pendingTexts.isEmpty()) {
                return;
            }
            boolean wasReceiving = state == State.RECEIVING || state == State.AWAIT_CONSENT;
            state = State.DONE;
            discardPartialPayloads();
            fileExecutor.execute(this::deletePendingEntries);
            if (wasReceiving && !rejected) {
                listener.onFailed(transferId, deviceName);
            }
            onSessionFinished(this);
        }

        /**
         * Nearby writes each incoming file into Download as it arrives and leaves the part it
         * got there when a transfer breaks, so a failed video would quietly use up the space
         */
        private void discardPartialPayloads() {
            final List<Payload> partial = new ArrayList<>(filePayloads.values());
            filePayloads.clear();
            for (Payload payload : partial) {
                connectionsClient.cancelPayload(payload.getId());
            }
            fileExecutor.execute(() -> {
                for (Payload payload : partial) {
                    Payload.File file = payload.asFile();
                    if (file == null) {
                        continue;
                    }
                    try {
                        Uri uri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? file.asUri() : null;
                        if (uri != null) {
                            context.getContentResolver().delete(uri, null, null);
                        } else if (file.asJavaFile() != null) {
                            file.asJavaFile().delete();
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Couldn't delete a partly received file", e);
                    }
                }
            });
        }

        private void sendFrame(Protocol.V1Frame.Builder v1) {
            connectionsClient.sendPayload(endpointId, QuickShare.framePayload(v1))
                    .addOnFailureListener(this::fail);
        }

        private void reportProgress(long payloadId, long bytes, boolean force) {
            transferredBytes.put(payloadId, bytes);
            long now = SystemClock.elapsedRealtime();
            if (!force && now - lastProgressAt < 500) {
                return;
            }
            lastProgressAt = now;
            long sum = 0;
            for (long value : transferredBytes.values()) {
                sum += value;
            }
            listener.onProgress(transferId, sum, Math.max(sum, totalBytes));
        }

        private void prepareDestinations() {
            Protocol.IntroductionFrame introduction = pendingIntroduction;
            if (introduction == null) {
                return;
            }
            for (Protocol.FileMetadata meta : introduction.getFileMetadataList()) {
                long payloadId = meta.getPayloadId();
                String name = QuickShare.name(meta);
                if (name == null || name.isEmpty() || name.indexOf('/') >= 0) {
                    name = "payload_" + payloadId;
                }
                Uri uri = createMediaStoreEntry(name, meta.getMimeType());
                if (uri != null) {
                    uris.put(payloadId, uri);
                } else {
                    File dir = destination.getFolder();
                    dir.mkdirs();
                    destinations.put(payloadId, new File(dir, name));
                }
            }
        }

        private Uri createMediaStoreEntry(String name, String mimeType) {
            // MediaStore only places downloads under Download; a folder picked elsewhere is
            // written directly, which all-files access allows
            String downloadsFolder = destination.getDownloadsFolder();
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || downloadsFolder == null) {
                return null;
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE,
                    mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + downloadsFolder);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            try {
                Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    return null;
                }
                synchronized (pendingUris) {
                    pendingUris.add(uri);
                }
                return uri;
            } catch (Exception e) {
                Log.w(TAG, "Couldn't add " + name + " to Downloads", e);
                return null;
            }
        }

        /** Moves a received file from where Nearby put it to its place in the destination */
        private boolean saveFile(long payloadId, Payload payload) {
            Payload.File file = payload.asFile();
            if (file == null) {
                return false;
            }
            Uri sourceUri = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? file.asUri() : null;
            File sourceFile = sourceUri == null ? file.asJavaFile() : null;
            File nearbyFile = file.asJavaFile() != null ? file.asJavaFile()
                    : sourceUri != null ? pathOf(sourceUri) : null;
            Log.i(TAG, "Saving " + sourceUri + " at " + nearbyFile + " (file " + file.asJavaFile() + ")");
            if (moveFile(payloadId, nearbyFile)) {
                finalizeFile(payloadId);
                return true;
            }
            try (InputStream in = sourceUri != null
                    ? context.getContentResolver().openInputStream(sourceUri)
                    : sourceFile != null ? new FileInputStream(sourceFile)
                    : new ParcelFileDescriptor.AutoCloseInputStream(file.asParcelFileDescriptor());
                 OutputStream out = openWriter(payloadId)) {
                if (in == null || out == null) {
                    return false;
                }
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "Couldn't save a file from " + deviceName, e);
                return false;
            } finally {
                // Nearby's own copy is no longer needed
                try {
                    if (sourceUri != null) {
                        context.getContentResolver().delete(sourceUri, null, null);
                    } else if (sourceFile != null) {
                        sourceFile.delete();
                    }
                } catch (Exception ignored) {
                }
            }
            finalizeFile(payloadId);
            return true;
        }

        /**
         * Renames Nearby's copy into place, which takes no time where copying a film takes over
         * a minute. Only for files written directly, on the same drive as Nearby's copy.
         */
        private boolean moveFile(long payloadId, File source) {
            File wanted = destinations.get(payloadId);
            if (source == null || wanted == null || uris.get(payloadId) != null || !source.isFile()) {
                return false;
            }
            // Nearby saves into Download under the sender's name, so it may be in place already
            File dest = source.equals(wanted) ? wanted : makeUniqueFile(wanted.getParentFile(), wanted.getName());
            if (!dest.equals(source) && !source.renameTo(dest)) {
                Log.w(TAG, "Couldn't move " + source + " to " + dest);
                return false;
            }
            writtenFiles.put(payloadId, dest);
            return true;
        }

        /** Where a MediaStore entry's file is, readable with all-files access */
        private File pathOf(Uri uri) {
            // Nearby's entry is still pending while it is being written, and pending entries
            // are left out of queries unless asked for
            Bundle args = new Bundle();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
            }
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.IS_PENDING}, args, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    Log.i(TAG, uri + " is " + cursor.getString(0) + " pending " + cursor.getInt(1));
                }
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                    return new File(cursor.getString(0));
                }
            } catch (Exception e) {
                Log.w(TAG, "Couldn't find where " + uri + " is", e);
            }
            return null;
        }

        private OutputStream openWriter(long payloadId) throws IOException {
            Uri uri = uris.get(payloadId);
            if (uri != null) {
                return context.getContentResolver().openOutputStream(uri);
            }
            File wanted = destinations.get(payloadId);
            if (wanted == null) {
                return null;
            }
            // Nearby saves into Download under the sender's name, so with Download as the folder
            // the wanted file can be Nearby's own copy: writing to it would empty the source
            File dest = makeUniqueFile(wanted.getParentFile(), wanted.getName());
            writtenFiles.put(payloadId, dest);
            return new FileOutputStream(dest);
        }

        private void finalizeFile(long payloadId) {
            Uri uri = uris.get(payloadId);
            if (uri == null) {
                // Written directly, so media apps learn of it from the scanner
                File dest = writtenFiles.get(payloadId);
                File wanted = destinations.get(payloadId);
                // Nearby's copy is gone now, so the file can take the name it was sent with
                if (dest != null && wanted != null && !dest.equals(wanted) && !wanted.exists()
                        && dest.renameTo(wanted)) {
                    dest = wanted;
                }
                if (dest != null) {
                    MediaScannerConnection.scanFile(context, new String[]{dest.getAbsolutePath()}, null, null);
                }
                return;
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            try {
                context.getContentResolver().update(uri, values, null, null);
                synchronized (pendingUris) {
                    pendingUris.remove(uri);
                }
            } catch (Exception e) {
                Log.w(TAG, "Couldn't finish " + uri, e);
            }
        }

        private void deletePendingEntries() {
            synchronized (pendingUris) {
                for (Uri uri : pendingUris) {
                    try {
                        context.getContentResolver().delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                }
                pendingUris.clear();
            }
        }

        private byte[] randomBytes(int length) {
            byte[] bytes = new byte[length];
            random.nextBytes(bytes);
            return bytes;
        }
    }
}
