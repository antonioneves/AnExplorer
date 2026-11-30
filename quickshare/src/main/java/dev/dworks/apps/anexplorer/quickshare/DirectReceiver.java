package dev.dworks.apps.anexplorer.quickshare;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.AdvertisingSet;
import android.bluetooth.le.AdvertisingSetCallback;
import android.bluetooth.le.AdvertisingSetParameters;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.google.android.gms.nearby.sharing.Protocol;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import dev.dworks.apps.anexplorer.protocol.BleAdvertisement;
import dev.dworks.apps.anexplorer.protocol.BleL2capSocket;
import dev.dworks.apps.anexplorer.protocol.EndpointInfo;
import dev.dworks.apps.anexplorer.protocol.InboundConnection;
import dev.dworks.apps.anexplorer.protocol.LanAdvertisement;

/**
 * Receives Quick Share without Play services: advertises over Bluetooth LE the way Nearby
 * Connections does, takes the sender's connection on an L2CAP channel, and moves the transfer to
 * a Wi-Fi Direct group this device hosts on its router's channel.
 *
 * <p>Phones reach it with Wi-Fi on or off, and the TV stays on its network throughout, where Play
 * services' own Wi-Fi Direct takes many TVs off the router and the transfer fails.
 *
 * <p>Each connection runs on a thread of its own; answers and cancels go out from a control
 * thread, as the transfer may be on Wi-Fi by then. The listener is called on the main thread.
 */
@RequiresApi(29)
final class DirectReceiver extends QuickShareReceiver {

    private static final String TAG = "QuickShareDirect";
    /** Senders send a keep-alive every few seconds; silence this long means they're gone */
    private static final long SILENCE_TIMEOUT_MS = 45_000;
    /** Time for the last frames to reach the sender before hanging up */
    private static final long CLOSE_DELAY_MS = 1000;
    /**
     * How long a sender has to read our cancel and hang up itself, as Nearby gives it; if we
     * hang up first, it reports the transfer as failed
     */
    private static final long CANCEL_CLOSE_DELAY_MS = 5000;
    private static final long PROGRESS_INTERVAL_MS = 500;
    /** Phones open a channel within seconds of linking up, even over a slow link */
    private static final long IDLE_LINK_MS = 15_000;
    private static final long RELEASE_TIMEOUT_MS = 5_000;

    private final BluetoothManager bluetoothManager;
    /** Channels open to us, by phone, which keep its link in use */
    private final Map<String, Integer> inUse = new ConcurrentHashMap<>();
    private final ExecutorService control = Executors.newSingleThreadExecutor();
    /** By transfer id; touched on the main thread */
    private final Map<Integer, Session> sessions = new HashMap<>();
    private int nextTransferId = 1;
    private boolean started;
    private volatile boolean stopped;

    // While Bluetooth is on and we listen; touched on the main thread
    private BluetoothServerSocket server;
    private BluetoothGattServer gatt;
    private BluetoothLeAdvertiser advertiser;
    private byte[] advertHeader;
    /** The AdvertisingSet and its AdvertisingSetCallback, on Android 8 and later */
    private Object advertisingSet;
    private Object advertisingSetCallback;
    private boolean visible;

    // While we are announced on the home network; touched on the main thread
    private ServerSocket lanServer;
    private NsdManager.RegistrationListener lanRegistration;

    DirectReceiver(Context context, Destination destination, Listener listener) {
        super(context, destination, listener);
        bluetoothManager = context.getSystemService(BluetoothManager.class);
    }

    @Override
    public void start() {
        if (started) {
            return;
        }
        started = true;
        announceOnNetwork();
        context.registerReceiver(bluetoothState, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        BluetoothAdapter adapter = adapter();
        if (adapter != null && adapter.isEnabled()) {
            listen();
        } else {
            Log.i(TAG, "Waiting for Bluetooth");
        }
    }

    @Override
    public void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        if (started) {
            context.unregisterReceiver(bluetoothState);
        }
        stopListening();
        stopAnnouncing();
        for (Session session : new ArrayList<>(sessions.values())) {
            control.execute(session::close);
        }
        sessions.clear();
        control.shutdown();
    }

    @Override
    public void respond(int transferId, boolean accept) {
        Session session = sessions.get(transferId);
        if (session != null) {
            Log.i(TAG, "User " + (accept ? "accepted" : "declined") + " transfer " + transferId);
            control.execute(accept ? session::accept : session::reject);
        }
    }

    @Override
    public void cancel(int transferId) {
        Session session = sessions.get(transferId);
        if (session != null) {
            Log.i(TAG, "User cancelled transfer " + transferId);
            control.execute(session::cancel);
        }
    }

    private BluetoothAdapter adapter() {
        return bluetoothManager == null ? null : bluetoothManager.getAdapter();
    }

    /** Senders find us only while Bluetooth is on, so we follow it on and off */
    private final BroadcastReceiver bluetoothState = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                listen();
            } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                stopListening();
            }
        }
    };

    /** The same each time, so a restart doesn't list this device twice on phones */
    private String endpointId() {
        SharedPreferences prefs = context.getSharedPreferences("quickshare_direct", Context.MODE_PRIVATE);
        String id = prefs.getString("endpoint_id", null);
        if (id == null || id.length() != 4) {
            id = BleAdvertisement.newEndpointId();
            prefs.edit().putString("endpoint_id", id).apply();
        }
        return id;
    }

    /** Opens the L2CAP channel, then the GATT slot and the advert that point phones to it */
    @SuppressLint("MissingPermission")
    private void listen() {
        if (stopped || server != null) {
            return;
        }
        BluetoothAdapter adapter = adapter();
        try {
            server = adapter.listenUsingInsecureL2capChannel();
            BleAdvertisement advertisement = new BleAdvertisement(EndpointInfo.serialize(
                    QuickShare.getDeviceName(context), EndpointInfo.DeviceType.LAPTOP), server.getPsm(),
                    endpointId());
            Log.i(TAG, "Listening on PSM " + server.getPsm());
            BluetoothServerSocket listening = server;
            Thread acceptor = new Thread(() -> acceptLoop(listening, advertisement.getSlot()), TAG);
            acceptor.start();
            openGatt(advertisement);
        } catch (IOException | SecurityException e) {
            stopListening();
            fail(e);
        }
    }

    private void openGatt(BleAdvertisement advertisement) throws IOException {
        byte[] slot = advertisement.getSlot();
        UUID slotUuid = UUID.fromString(BleAdvertisement.SLOT_UUID);
        BluetoothGattServer[] opened = new BluetoothGattServer[1];
        BluetoothGattServerCallback callback = new BluetoothGattServerCallback() {
            @SuppressLint("MissingPermission")
            @Override
            public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                    BluetoothGattCharacteristic characteristic) {
                byte[] value = slotUuid.equals(characteristic.getUuid()) ? slot : new byte[0];
                int from = Math.min(Math.max(offset, 0), value.length);
                try {
                    opened[0].sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                            Arrays.copyOfRange(value, from, value.length));
                } catch (SecurityException e) {
                    Log.w(TAG, "Couldn't answer a GATT read", e);
                }
            }

            /**
             * The controller ends a connectable advert when a phone links up, and this stack
             * doesn't start it again, so other phones, and this one after a share, can't find us.
             */
            @Override
            public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    mainHandler.post(() -> {
                        if (gatt == opened[0]) {
                            readvertise();
                        }
                    });
                    mainHandler.postDelayed(() -> releaseIfIdle(device), IDLE_LINK_MS);
                }
            }

            @Override
            public void onServiceAdded(int status, BluetoothGattService service) {
                mainHandler.post(() -> {
                    if (gatt != opened[0]) {
                        return;
                    }
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        advertise(advertisement.getHeader());
                    } else {
                        stopListening();
                        fail(new IOException("Couldn't add the GATT service: " + status));
                    }
                });
            }
        };
        gatt = bluetoothManager.openGattServer(context, callback);
        opened[0] = gatt;
        if (gatt == null) {
            throw new IOException("Couldn't open a GATT server");
        }
        // Links left from before we started, as when the app was stopped, are idle too
        for (BluetoothDevice linked : bluetoothManager.getConnectedDevices(BluetoothProfile.GATT_SERVER)) {
            mainHandler.postDelayed(() -> releaseIfIdle(linked), IDLE_LINK_MS);
        }
        BluetoothGattService service = new BluetoothGattService(
                UUID.fromString(BleAdvertisement.SERVICE_UUID), BluetoothGattService.SERVICE_TYPE_PRIMARY);
        service.addCharacteristic(new BluetoothGattCharacteristic(slotUuid,
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ));
        gatt.addService(service);
    }

    /**
     * A phone's stack can lose track of a link it has just opened: it never uses it, and never
     * hangs it up, and neither does this one. Each such link takes one of the few the radio
     * has, and once they're gone no phone can reach us. Joining the link as a GATT client and
     * leaving it hands it back to the stack, which closes it when no channel is open on it.
     */
    @SuppressLint("MissingPermission")
    private void releaseIfIdle(BluetoothDevice device) {
        if (stopped || inUse.containsKey(device.getAddress())
                || bluetoothManager.getConnectionState(device, BluetoothProfile.GATT_SERVER)
                != BluetoothProfile.STATE_CONNECTED) {
            return;
        }
        Log.i(TAG, "Closing a link no phone is using");
        try {
            BluetoothGatt client = device.connectGatt(context, false, new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(BluetoothGatt joined, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        joined.disconnect();
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        joined.close();
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE);
            if (client != null) {
                // Closed by now, unless the stack never answered
                mainHandler.postDelayed(client::close, RELEASE_TIMEOUT_MS);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't close an idle link", e);
        }
    }

    /**
     * Turns the advert back on after a phone links up. On Android 8 and later the same
     * advertising set is enabled again, so it keeps its address: the phone often drops its first
     * link and connects again to the address it found, which a new advert would no longer answer.
     */
    @SuppressLint("MissingPermission")
    private void readvertise() {
        if (advertiser == null || advertHeader == null || stopped) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (advertisingSet != null) {
                try {
                    ((AdvertisingSet) advertisingSet).enableAdvertising(true, 0, 0);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't advertise again", e);
                }
            }
            return;
        }
        try {
            advertiser.stopAdvertising(advertiseCallback);
        } catch (RuntimeException ignored) {
        }
        advertise(advertHeader);
    }

    @SuppressLint("MissingPermission")
    private void advertise(byte[] header) {
        advertHeader = header;
        advertiser = adapter().getBluetoothLeAdvertiser();
        if (advertiser == null) {
            stopListening();
            fail(new IOException("No Bluetooth LE advertiser"));
            return;
        }
        AdvertiseData data = new AdvertiseData.Builder()
                .addServiceData(ParcelUuid.fromString(BleAdvertisement.SERVICE_UUID), header)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AdvertisingSetCallback callback = new AdvertisingSetCallback() {
                @Override
                public void onAdvertisingSetStarted(AdvertisingSet set, int txPower, int status) {
                    if (status != AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                        stopListening();
                        fail(new IOException("Bluetooth LE advertising failed: " + status));
                        return;
                    }
                    advertisingSet = set;
                    advertiseCallback.onStartSuccess(null);
                }

                @Override
                public void onAdvertisingEnabled(AdvertisingSet set, boolean enable, int status) {
                    if (enable && status == AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                        Log.i(TAG, "Advertising again");
                    }
                }
            };
            advertisingSetCallback = callback;
            advertiser.startAdvertisingSet(new AdvertisingSetParameters.Builder()
                            .setLegacyMode(true)
                            .setConnectable(true)
                            .setScannable(true)
                            .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                            .build(),
                    data, null, null, null, callback);
            return;
        }
        advertiser.startAdvertising(new AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                        .setConnectable(true)
                        .setTimeout(0)
                        .build(),
                data,
                advertiseCallback);
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settings) {
            Log.i(TAG, "Advertising");
            if (!visible && !stopped) {
                visible = true;
                listener.onVisible();
            }
        }

        @Override
        public void onStartFailure(int errorCode) {
            stopListening();
            fail(new IOException("Bluetooth LE advertising failed: " + errorCode));
        }
    };

    @SuppressLint("MissingPermission")
    private void stopListening() {
        if (advertiser != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (advertisingSetCallback != null) {
                        advertiser.stopAdvertisingSet((AdvertisingSetCallback) advertisingSetCallback);
                    }
                } else {
                    advertiser.stopAdvertising(advertiseCallback);
                }
            } catch (RuntimeException ignored) {
                // Bluetooth is going off, which stops it anyway
            }
            advertiser = null;
            advertisingSet = null;
            advertisingSetCallback = null;
        }
        if (gatt != null) {
            try {
                gatt.close();
            } catch (RuntimeException ignored) {
            }
            gatt = null;
        }
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
            server = null;
        }
    }

    private void fail(Exception error) {
        Log.w(TAG, "Couldn't start receiving", error);
        if (!stopped) {
            listener.onStartFailed(error);
        }
    }

    private void acceptLoop(BluetoothServerSocket listening, byte[] slot) {
        while (true) {
            BluetoothSocket socket;
            try {
                socket = listening.accept();
            } catch (IOException e) {
                // Closed: Bluetooth went off or we stopped
                return;
            }
            new Thread(() -> serve(socket, slot), TAG + "-connection").start();
        }
    }

    /** Answers a phone that found us; once it asks for a data connection, runs the transfer */
    private void serve(BluetoothSocket socket, byte[] slot) {
        String address = socket.getRemoteDevice().getAddress();
        inUse.merge(address, 1, Integer::sum);
        try {
            TimedInputStream input = new TimedInputStream(socket.getInputStream());
            BleL2capSocket channel = BleL2capSocket.accept(input, socket.getOutputStream(), slot);
            if (channel == null || stopped) {
                // Phones that only look fetch our name and hang up
                return;
            }
            Session session = register(socket, input);
            if (session == null) {
                return;
            }
            session.run(channel.getInputStream(), channel.getOutputStream(), new WifiDirectLink(context, socket));
        } catch (IOException | InterruptedException e) {
            Log.i(TAG, "Connection ended before the transfer: " + e);
        } finally {
            close(socket);
            inUse.computeIfPresent(address, (phone, open) -> open > 1 ? open - 1 : null);
        }
    }

    /** Lists a sender's connection as a transfer; null when we are stopping */
    private Session register(Closeable socket, TimedInputStream input) throws InterruptedException {
        Session session = new Session(socket, input);
        CountDownLatch registered = new CountDownLatch(1);
        mainHandler.post(() -> {
            if (!stopped) {
                session.transferId = nextTransferId++;
                sessions.put(session.transferId, session);
                mainHandler.postDelayed(session.watchdog, SILENCE_TIMEOUT_MS);
            }
            registered.countDown();
        });
        registered.await(5, TimeUnit.SECONDS);
        return session.transferId == 0 ? null : session;
    }

    /**
     * Announces us on the home network over mDNS, as Quick Share receivers do, so a phone that
     * is on the network when the user picks us connects over TCP, without Bluetooth's slow start.
     */
    private void announceOnNetwork() {
        NsdManager nsd = context.getSystemService(NsdManager.class);
        if (nsd == null) {
            return;
        }
        try {
            lanServer = new ServerSocket(0);
        } catch (IOException e) {
            Log.w(TAG, "Couldn't listen on the home network", e);
            return;
        }
        ServerSocket listening = lanServer;
        new Thread(() -> lanAcceptLoop(listening), TAG + "-lan").start();
        NsdServiceInfo service = new NsdServiceInfo();
        service.setServiceName(LanAdvertisement.serviceName(endpointId()));
        service.setServiceType(LanAdvertisement.SERVICE_TYPE);
        service.setPort(listening.getLocalPort());
        service.setAttribute(LanAdvertisement.ENDPOINT_INFO_KEY, LanAdvertisement.endpointInfoRecord(
                EndpointInfo.serialize(QuickShare.getDeviceName(context), EndpointInfo.DeviceType.LAPTOP)));
        lanRegistration = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo info) {
                Log.i(TAG, "Announced on the home network on port " + listening.getLocalPort());
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                Log.w(TAG, "Couldn't announce on the home network: " + errorCode);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo info) {
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {
            }
        };
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, lanRegistration);
    }

    private void stopAnnouncing() {
        if (lanRegistration != null) {
            NsdManager nsd = context.getSystemService(NsdManager.class);
            try {
                nsd.unregisterService(lanRegistration);
            } catch (IllegalArgumentException ignored) {
            }
            lanRegistration = null;
        }
        close(lanServer);
        lanServer = null;
    }

    private void lanAcceptLoop(ServerSocket listening) {
        while (true) {
            Socket socket;
            try {
                socket = listening.accept();
            } catch (IOException e) {
                // Closed: we stopped
                return;
            }
            new Thread(() -> serveLan(socket), TAG + "-lan-connection").start();
        }
    }

    /** Runs a transfer from a phone that found us on the home network; it is on Wi-Fi already */
    private void serveLan(Socket socket) {
        Log.i(TAG, "Connection on the home network from " + socket.getInetAddress().getHostAddress());
        try {
            socket.setTcpNoDelay(true);
            TimedInputStream input = new TimedInputStream(socket.getInputStream());
            Session session = register(socket, input);
            if (session != null) {
                session.run(input, socket.getOutputStream(), null);
            }
        } catch (IOException | InterruptedException e) {
            Log.i(TAG, "Connection ended before the transfer: " + e);
        } finally {
            close(socket);
        }
    }

    private void post(Runnable call) {
        mainHandler.post(() -> {
            if (!stopped) {
                call.run();
            }
        });
    }

    private static void close(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    /** Notes when the sender was last heard from, so a sender gone quiet can be hung up on */
    private static final class TimedInputStream extends FilterInputStream {
        volatile long lastReadAt = SystemClock.elapsedRealtime();

        TimedInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            lastReadAt = SystemClock.elapsedRealtime();
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int count = super.read(b, off, len);
            lastReadAt = SystemClock.elapsedRealtime();
            return count;
        }
    }

    /** A file being received, written straight to its place */
    private static final class ReceivedFile {
        final String name;
        final String mimeType;
        Uri uri;
        File file;
        OutputStream out;
        boolean done;

        ReceivedFile(String name, String mimeType) {
            this.name = name;
            this.mimeType = mimeType;
        }
    }

    /**
     * One sender's connection: the protocol runs on the connection's thread, which also writes
     * the files; the user's answers come on the control thread.
     */
    private final class Session implements InboundConnection.Listener {
        private final Closeable socket;
        private final TimedInputStream input;
        /** Set on the main thread before the transfer starts */
        int transferId;
        private InboundConnection connection;
        private volatile WifiDirectLink link;
        private volatile String deviceName;
        private volatile String pin;
        private final Map<Long, ReceivedFile> files = new ConcurrentHashMap<>();
        private volatile long totalBytes;
        private long receivedBytes;
        private long lastProgressAt;
        private int savedFiles;
        private volatile boolean announced;
        private volatile boolean accepted;
        private volatile boolean declined;
        private volatile boolean cancelled;
        private volatile boolean completed;
        private volatile boolean saveFailed;

        Session(Closeable socket, TimedInputStream input) {
            this.socket = socket;
            this.input = input;
        }

        /** Hangs up on a sender gone quiet; once moved to Wi-Fi, the socket has its own read timeout */
        final Runnable watchdog = new Runnable() {
            @Override
            public void run() {
                // Once on Wi-Fi, Bluetooth stays quiet and the socket's read timeout takes over
                if (sessions.get(transferId) != Session.this || (link != null && link.isUpgraded())) {
                    return;
                }
                long silent = SystemClock.elapsedRealtime() - input.lastReadAt;
                if (silent >= SILENCE_TIMEOUT_MS) {
                    Log.w(TAG, "Nothing from the sender for " + silent + " ms");
                    control.execute(() -> DirectReceiver.close(socket));
                } else {
                    mainHandler.postDelayed(this, SILENCE_TIMEOUT_MS - silent);
                }
            }
        };

        /** @param upgrade the faster path to offer, or null when already on the home network */
        void run(InputStream in, OutputStream out, WifiDirectLink upgrade) {
            connection = new InboundConnection(in, out, this);
            link = upgrade;
            if (upgrade != null) {
                connection.setUpgrade(upgrade);
            }
            connection.run();
        }

        @Override
        public void onConnectionRequested(String name, EndpointInfo.DeviceType deviceType) {
            deviceName = name == null || name.trim().isEmpty() ? null : name;
            Log.i(TAG, "Connection from " + (deviceName == null ? "a hidden device" : deviceName));
        }

        @Override
        public void onTransferIntroduced(Protocol.IntroductionFrame introduction) {
            List<String> fileNames = new ArrayList<>();
            List<String> textTitles = new ArrayList<>();
            long total = 0;
            for (Protocol.FileMetadata meta : introduction.getFileMetadataList()) {
                String name = safeName(QuickShare.name(meta), meta.getPayloadId());
                files.put(meta.getPayloadId(), new ReceivedFile(name, meta.getMimeType()));
                fileNames.add(name);
                total += Math.max(0, meta.getSize());
            }
            for (Protocol.TextMetadata text : introduction.getTextMetadataList()) {
                textTitles.add(text.getTextTitle());
            }
            totalBytes = total;
            pin = QuickShare.pinCode(connection.getAuthToken());
            announced = true;
            Log.i(TAG, (deviceName == null ? "A hidden device" : deviceName) + " offers "
                    + fileNames.size() + " files and " + textTitles.size() + " texts");
            Incoming incoming = new Incoming(transferId, deviceName, pin, fileNames, textTitles);
            post(() -> listener.onIncoming(incoming));
        }

        /** On the control thread: makes the files' entries, then lets the sender go ahead */
        void accept() {
            if (!announced || accepted || declined || cancelled) {
                return;
            }
            accepted = true;
            for (ReceivedFile file : files.values()) {
                prepare(file);
            }
            connection.accept();
            post(() -> listener.onReceiving(transferId));
        }

        void reject() {
            if (!announced || accepted || declined) {
                return;
            }
            declined = true;
            connection.reject();
            mainHandler.postDelayed(() -> control.execute(this::close), CLOSE_DELAY_MS);
        }

        void cancel() {
            if (!accepted || completed || cancelled) {
                return;
            }
            cancelled = true;
            connection.cancel();
            post(() -> listener.onCancelled(transferId));
            mainHandler.postDelayed(() -> control.execute(this::close), CANCEL_CLOSE_DELAY_MS);
        }

        /** Hangs up on both links, which ends the connection's thread */
        void close() {
            if (link != null) {
                link.close();
            }
            DirectReceiver.close(socket);
        }

        @Override
        public void onPayloadChunk(long payloadId, byte[] body, int flags, long offset) {
            ReceivedFile file = files.get(payloadId);
            if (file == null || file.done || cancelled || saveFailed) {
                return;
            }
            try {
                if (file.out == null) {
                    file.out = open(file);
                }
                file.out.write(body);
                if ((flags & 1) != 0) {
                    file.out.close();
                    file.out = null;
                    finish(file);
                    savedFiles++;
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Couldn't save " + file.name, e);
                saveFailed = true;
                control.execute(this::close);
                return;
            }
            receivedBytes += body.length;
            long now = SystemClock.elapsedRealtime();
            if (now - lastProgressAt >= PROGRESS_INTERVAL_MS || (flags & 1) != 0) {
                lastProgressAt = now;
                long bytes = receivedBytes;
                long total = Math.max(bytes, totalBytes);
                // Checked again here, as a cancel can be posted between our check and this
                post(() -> {
                    if (!cancelled) {
                        listener.onProgress(transferId, bytes, total);
                    }
                });
            }
        }

        @Override
        public void onTextReceived(Protocol.TextMetadata metadata, String text) {
            post(() -> listener.onTextReceived(transferId, deviceName, text));
        }

        @Override
        public void onTransferComplete() {
            completed = true;
            int count = savedFiles;
            Log.i(TAG, "Received " + count + " files from " + deviceName);
            post(() -> listener.onReceived(transferId, deviceName, count));
        }

        @Override
        public void onConnectionClosed(Throwable error) {
            if (!completed) {
                discard();
            }
            if (error != null) {
                Log.i(TAG, "Connection closed: " + error);
            }
            boolean failed = announced && !completed && !declined && !cancelled;
            mainHandler.post(() -> {
                sessions.remove(transferId);
                mainHandler.removeCallbacks(watchdog);
                if (stopped) {
                    return;
                }
                if (failed) {
                    listener.onFailed(transferId, deviceName);
                }
                listener.onFinished(transferId);
            });
        }

        /** Throws away what came of a transfer that didn't complete */
        private void discard() {
            for (ReceivedFile file : files.values()) {
                if (file.out != null) {
                    DirectReceiver.close(file.out);
                    file.out = null;
                }
                if (file.done) {
                    continue;
                }
                try {
                    if (file.uri != null) {
                        context.getContentResolver().delete(file.uri, null, null);
                    } else if (file.file != null) {
                        file.file.delete();
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't delete the part of " + file.name + " that came", e);
                }
            }
        }

        /** A pending Downloads entry where MediaStore can take it, otherwise a file in the folder */
        private void prepare(ReceivedFile file) {
            String downloadsFolder = destination.getDownloadsFolder();
            if (downloadsFolder != null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, file.mimeType == null || file.mimeType.isEmpty()
                        ? "application/octet-stream" : file.mimeType);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/" + downloadsFolder);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                try {
                    file.uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't add " + file.name + " to Downloads", e);
                }
                if (file.uri != null) {
                    return;
                }
            }
            File dir = destination.getFolder();
            dir.mkdirs();
            file.file = makeUniqueFile(dir, file.name);
        }

        private OutputStream open(ReceivedFile file) throws IOException {
            if (file.uri != null) {
                OutputStream out = context.getContentResolver().openOutputStream(file.uri);
                if (out == null) {
                    throw new IOException("Couldn't open " + file.uri);
                }
                return out;
            }
            if (file.file == null) {
                throw new IOException("No place for " + file.name);
            }
            return new FileOutputStream(file.file);
        }

        /** Shows the file to other apps: published in Downloads, or found by the media scanner */
        private void finish(ReceivedFile file) {
            file.done = true;
            if (file.uri != null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                context.getContentResolver().update(file.uri, values, null, null);
            } else {
                MediaScannerConnection.scanFile(context, new String[]{file.file.getAbsolutePath()}, null, null);
            }
        }
    }

    /** The sender's file name, unless it would point outside the folder */
    private static String safeName(String name, long payloadId) {
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.equals(".") || name.equals("..")) {
            return "payload_" + payloadId;
        }
        return name;
    }
}
