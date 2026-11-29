package dev.dworks.apps.anexplorer.quickshare;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.dworks.apps.anexplorer.protocol.InboundConnection;

/**
 * The faster link a sender moves to once it has connected over Bluetooth: a Wi-Fi Direct group
 * this device hosts on the channel it is already on with the router, so it never leaves the
 * router, which is what breaks Play services' own upgrade on many TVs. The group's IPv6
 * link-local address goes along with the IPv4 one: a phone off Wi-Fi reaches IPv4 addresses
 * over mobile data until its routes catch up, and loses seconds to a timeout.
 * <p>
 * On a radar (DFS) channel the radio can't host a group, and moves one started elsewhere onto
 * the router's channel, where the phone drops off. The sender is then offered this device's
 * address on the home network instead, which the phone rejoins seconds into a share.
 */
@RequiresApi(29)
final class WifiDirectLink implements InboundConnection.Upgrade {

    private static final String TAG = "QuickShareWifiDirect";
    /** One group at a time; a second sender stays on Bluetooth */
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static final long GROUP_TIMEOUT_MS = 10_000;
    /** The sender joins within seconds, or not at all */
    private static final int ACCEPT_TIMEOUT_MS = 30_000;
    /** Senders send a keep-alive every few seconds; silence this long means they're gone */
    private static final int READ_TIMEOUT_MS = 45_000;
    private static final String ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    private final Context context;
    /** The Bluetooth channel the sender moves off, closed once it has */
    private final Closeable prior;
    private boolean owner;
    private boolean closed;
    private volatile boolean upgraded;
    private HandlerThread thread;
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private ServerSocket server;
    private Socket socket;

    WifiDirectLink(Context context, Closeable prior) {
        this.context = context;
        this.prior = prior;
    }

    @SuppressLint("MissingPermission")
    @Override
    public InboundConnection.UpgradePath prepare() throws Exception {
        synchronized (this) {
            if (closed) {
                return null;
            }
        }
        if (!BUSY.compareAndSet(false, true)) {
            Log.i(TAG, "Another transfer has the group; staying on Bluetooth");
            return null;
        }
        owner = true;
        int frequency = routerFrequency();
        if (isRadarChannel(frequency)) {
            // Asking for a group anyway costs seconds before it fails
            return homeNetworkPath();
        }
        manager = context.getSystemService(WifiP2pManager.class);
        if (manager == null) {
            return null;
        }
        // The callbacks come on a thread of our own, as this one waits for them
        thread = new HandlerThread(TAG);
        thread.start();
        channel = manager.initialize(context, thread.getLooper(), null);
        if (channel == null) {
            return null;
        }
        String ssid = "DIRECT-" + randomId(2) + "-" + randomId(6);
        String passphrase = randomId(12);
        WifiP2pConfig.Builder config = new WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false);
        if (frequency > 0) {
            config.setGroupOperatingFrequency(frequency);
        }
        int failure = createGroup(config.build());
        if (failure == WifiP2pManager.BUSY) {
            // A group left behind, by a process that was killed, holds the radio
            removeGroup();
            failure = createGroup(config.build());
        }
        if (failure != -1) {
            Log.w(TAG, "Couldn't create a group on " + frequency + " MHz: " + failure);
            return homeNetworkPath();
        }
        long deadline = SystemClock.elapsedRealtime() + GROUP_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            WifiP2pGroup group = requestGroup();
            NetworkInterface face = group == null || group.getInterface() == null ? null
                    : NetworkInterface.getByName(group.getInterface());
            Inet4Address ipV4 = null;
            Inet6Address ipV6 = null;
            if (face != null) {
                for (InetAddress address : Collections.list(face.getInetAddresses())) {
                    if (address instanceof Inet4Address) {
                        ipV4 = (Inet4Address) address;
                    } else if (address instanceof Inet6Address && address.isLinkLocalAddress()) {
                        ipV6 = (Inet6Address) address;
                    }
                }
            }
            if (ipV4 != null) {
                synchronized (this) {
                    if (closed) {
                        // The transfer ended while the group came up; close() may have run first
                        manager.removeGroup(channel, null);
                        return null;
                    }
                    server = new ServerSocket(0);
                }
                server.setSoTimeout(ACCEPT_TIMEOUT_MS);
                Log.i(TAG, "Group up on " + group.getFrequency() + " MHz, port " + server.getLocalPort());
                return new InboundConnection.UpgradePath(ssid, passphrase, ipV4.getHostAddress(),
                        server.getLocalPort(), group.getFrequency(),
                        ipV6 == null ? null : ipV6.getAddress());
            }
            SystemClock.sleep(200);
        }
        Log.w(TAG, "The group got no address");
        removeGroup();
        return homeNetworkPath();
    }

    /** This device's address on its network, for a sender on the same one; null if it has none */
    private InboundConnection.UpgradePath homeNetworkPath() throws IOException {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        Network network = connectivity == null ? null : connectivity.getActiveNetwork();
        LinkProperties link = network == null ? null : connectivity.getLinkProperties(network);
        if (link == null) {
            return null;
        }
        for (LinkAddress address : link.getLinkAddresses()) {
            InetAddress ip = address.getAddress();
            if (ip instanceof Inet4Address && !ip.isLoopbackAddress()) {
                synchronized (this) {
                    if (closed) {
                        return null;
                    }
                    server = new ServerSocket(0, 1, ip);
                }
                server.setSoTimeout(ACCEPT_TIMEOUT_MS);
                Log.i(TAG, "Offering " + ip.getHostAddress() + ", port " + server.getLocalPort());
                return new InboundConnection.UpgradePath(ip.getAddress(), server.getLocalPort());
            }
        }
        return null;
    }

    /** The channel this device is on with the router, so hosting the group doesn't move it */
    private int routerFrequency() {
        WifiManager wifi = context.getSystemService(WifiManager.class);
        WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
        return info == null ? -1 : info.getFrequency();
    }

    /** Channels 52 to 144, where the router must watch for radar and a group can't be hosted */
    private static boolean isRadarChannel(int frequency) {
        return frequency >= 5260 && frequency <= 5720;
    }

    /** @return -1 once created, or the failure reason */
    @SuppressLint("MissingPermission")
    private int createGroup(WifiP2pConfig config) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        int[] result = {WifiP2pManager.ERROR};
        manager.createGroup(channel, config, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                result[0] = -1;
                done.countDown();
            }

            @Override
            public void onFailure(int reason) {
                result[0] = reason;
                done.countDown();
            }
        });
        done.await(GROUP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        return result[0];
    }

    @SuppressLint("MissingPermission")
    private WifiP2pGroup requestGroup() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        WifiP2pGroup[] group = {null};
        manager.requestGroupInfo(channel, info -> {
            group[0] = info;
            done.countDown();
        });
        done.await(2, TimeUnit.SECONDS);
        return group[0];
    }

    private void removeGroup() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                done.countDown();
            }

            @Override
            public void onFailure(int reason) {
                done.countDown();
            }
        });
        done.await(2, TimeUnit.SECONDS);
    }

    @Override
    public Socket accept() throws Exception {
        socket = server.accept();
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(READ_TIMEOUT_MS);
        Log.i(TAG, "Sender joined from " + socket.getInetAddress());
        return socket;
    }

    @Override
    public void onUpgraded() {
        Log.i(TAG, "Sender moved off Bluetooth");
        upgraded = true;
        try {
            prior.close();
        } catch (IOException ignored) {
        }
    }

    /** Called by the connection when it ends, and by the receiver to hang up; once is enough */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException ignored) {
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
        if (manager != null && channel != null) {
            manager.removeGroup(channel, null);
            channel.close();
        }
        if (thread != null) {
            thread.quitSafely();
        }
        if (owner) {
            owner = false;
            BUSY.set(false);
        }
    }

    /** Whether the sender has moved here, leaving Bluetooth silent */
    boolean isUpgraded() {
        return upgraded;
    }

    private static String randomId(int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder id = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            id.append(ID_CHARS.charAt(random.nextInt(ID_CHARS.length())));
        }
        return id.toString();
    }
}
