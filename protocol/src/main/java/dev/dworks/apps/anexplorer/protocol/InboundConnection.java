package dev.dworks.apps.anexplorer.protocol;

import com.google.android.gms.nearby.sharing.Protocol;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.BandwidthUpgradeNegotiationFrame;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.ConnectionRequestFrame;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OfflineFrame;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.OsInfo;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.PayloadTransferFrame.PayloadHeader.PayloadType;
import com.google.location.nearby.connections.proto.OfflineWireFormatsProto.V1Frame;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.security.cryptauth.lib.securegcm.D2DConnectionContext;
import com.google.security.cryptauth.lib.securegcm.HandshakeException;
import com.google.security.cryptauth.lib.securegcm.Ukey2Handshake;
import com.google.security.cryptauth.lib.securegcm.Ukey2Handshake.AlertException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.SignatureException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Inbound (responder) side of the Quick Share connection handshake and transfer.
 *
 * <p>Wire sequence for the receiver (state machine):
 * <ol>
 *   <li>Read {@code OfflineFrame}{@literal >ConnectionRequestFrame}; parse device info
 *       from {@code endpoint_info}.</li>
 *   <li>Read {@code Ukey2Message} (CLIENT_INIT) and answer with SERVER_INIT.</li>
 *   <li>Read {@code Ukey2Message} (CLIENT_FINISH), verify commitment, derive keys.</li>
 *   <li>Read the sender's {@code ConnectionResponseFrame}; answer with ours (ACCEPT) +
 *       {@code OsInfo}. Every frame after this is an encrypted {@code OfflineFrame}.</li>
 *   <li>Send {@code PairedKeyEncryptionFrame} (random placeholder).</li>
 *   <li>Read {@code PairedKeyEncryptionFrame}, answer with {@code PairedKeyResultFrame} (UNABLE).</li>
 *   <li>Read {@code PairedKeyResultFrame}.</li>
 *   <li>Read {@code IntroductionFrame} with the file list.</li>
 *   <li>On consent, send a {@code ConnectionResponseFrame} (ACCEPT) sharing frame.</li>
 *   <li>Receive FILE / BYTES payload chunks and stream them to the listener.</li>
 *   <li>Once every announced payload is complete, send a disconnection frame and close.</li>
 * </ol>
 *
 * <p>Sharing frames ({@link Protocol.Frame}) never travel bare: each one is the body of a
 * BYTES payload ({@code PayloadTransferFrame}, a data chunk followed by an empty
 * {@code LAST_CHUNK}) inside an encrypted {@code OfflineFrame}. Keep-alives may arrive at
 * any point and are acknowledged.
 *
 * <p>Clean-room implementation: protocol behavior derived from the public wire
 * format (Apache-2.0 Google protos) and the public Nearby Connections / UKEY2
 * specifications. Cryptographic primitives come from Google's Apache-2.0
 * {@code ukey2} library.
 */
public final class InboundConnection {

    /** Notifies the host app of protocol events. */
    public interface Listener {
        /** Device name parsed from the connection request. */
        void onConnectionRequested(String deviceName, EndpointInfo.DeviceType deviceType);

        /**
         * Called when the introduction frame arrives with the list of files.
         * The host should prompt the user and call {@link #accept()} or {@link #reject()}.
         */
        void onTransferIntroduced(Protocol.IntroductionFrame introduction);

        /** Called for each received chunk of an announced file. */
        void onPayloadChunk(long payloadId, byte[] body, int flags, long offset);

        /** Called with the content of an announced text item (plain text, URL, ...). */
        void onTextReceived(Protocol.TextMetadata metadata, String text);

        /** Called when every announced file and text item has been received. */
        void onTransferComplete();

        /**
         * Called once when the connection ends: {@code error} is null after a completed
         * transfer or a rejection, otherwise it says why the connection failed.
         */
        void onConnectionClosed(Throwable error);
    }

    /**
     * A faster medium the sender is asked to move to once the connection is accepted, following
     * Nearby's bandwidth upgrade: we offer the path, the sender connects and introduces itself,
     * then both sides drain the prior socket before writing on the new one.
     */
    public interface Upgrade {
        /** Brings a faster medium up and returns how to reach it, or null to stay put. Blocks. */
        UpgradePath prepare() throws Exception;

        /** Waits for the sender's socket on the medium. Blocks. */
        Socket accept() throws Exception;

        /** The sender moved over; the prior socket is no longer read or written. */
        void onUpgraded();

        /** Tears the medium down; called once when the connection ends or the upgrade fails. */
        void close();
    }

    /**
     * Where the sender is to connect: a Wi-Fi Direct group we own, or our address on the network
     * the sender shares with us; with the TCP port we listen on there.
     */
    public static final class UpgradePath {
        /** Null for a path over the shared network */
        final String ssid;
        final String password;
        final String gateway;
        final int port;
        final int frequency;
        /** The group's IPv6 link-local address, which the phone can reach before its IPv4 routes exist. */
        final byte[] ipV6Address;

        /** Our address on the shared network */
        final byte[] lanAddress;

        /** A Wi-Fi Direct group */
        public UpgradePath(String ssid, String password, String gateway, int port, int frequency,
                byte[] ipV6Address) {
            this.ssid = ssid;
            this.password = password;
            this.gateway = gateway;
            this.port = port;
            this.frequency = frequency;
            this.ipV6Address = ipV6Address;
            this.lanAddress = null;
        }

        /** Our address on the network the sender shares with us */
        public UpgradePath(byte[] lanAddress, int port) {
            this.ssid = null;
            this.password = null;
            this.gateway = null;
            this.port = port;
            this.frequency = -1;
            this.ipV6Address = null;
            this.lanAddress = lanAddress;
        }
    }

    private enum State {
        AWAIT_CONNECTION_REQUEST,
        AWAIT_UKEY2_CLIENT_INIT,
        AWAIT_UKEY2_CLIENT_FINISH,
        AWAIT_CONNECTION_RESPONSE,
        SENT_PAIRED_ENCRYPTION,
        SENT_PAIRED_RESULT,
        AWAIT_INTRODUCTION,
        AWAIT_CONSENT,
        RECEIVING,
        /** We cancelled; waiting for the sender to hang up, as it reports a cancel only then */
        CANCELLING,
        CLOSED
    }

    private static final int LAST_CHUNK = 0x1;
    private static final int MAX_BYTES_PAYLOAD = 1024 * 1024;
    /** A sender that turned the faster path down is offered it again this much later */
    static final long REOFFER_DELAY_MS = 2_000;
    /** How long the sender gets to hang up the retired channel before we do */
    static final long RETIRE_TIMEOUT_MS = 5_000;
    /** Offers in all; with the delay, about as long as the faster path waits for the sender */
    private static final int MAX_OFFERS = 10;

    private volatile InputStream in;
    private OutputStream out;
    private final Listener listener;
    private final Object writeLock = new Object();
    private final SecureRandom random = new SecureRandom();

    private volatile State state = State.AWAIT_CONNECTION_REQUEST;
    private Ukey2Handshake handshake;
    private D2DConnectionContext connectionContext;
    /** The handshake's verification string, from which both sides show the same PIN. */
    private volatile byte[] authToken;
    private boolean closedReported;

    private Upgrade upgrade;
    /** The prior socket's output, from our LAST_WRITE until our SAFE_TO_CLOSE on it. */
    private OutputStream priorOut;
    /** The new socket's input, read once the sender says the prior one is safe to close. */
    private InputStream upgradedIn;
    private boolean peerLastWrite;
    private final AtomicBoolean retired = new AtomicBoolean();
    /** The prior socket's output, kept for the plain DISCONNECTION that ends the upgrade. */
    private OutputStream retiredOut;
    /** Frames held back while the prior socket drains; encoded in order once it has. */
    private List<byte[]> heldWrites;
    /** The faster path as last offered, and how many times it has been */
    private volatile V1Frame.Builder offer;
    private int offers;

    /** BYTES payloads being reassembled, by payload id. */
    private final Map<Long, ByteArrayOutputStream> bytesPayloads = new HashMap<>();
    /** Announced files and texts not yet fully received. */
    private final Set<Long> pendingFiles = new HashSet<>();
    /** Files we told the sender we cancelled, once each */
    private final Set<Long> refusedFiles = new HashSet<>();
    private final Map<Long, Protocol.TextMetadata> pendingTexts = new HashMap<>();

    public InboundConnection(InputStream in, OutputStream out, Listener listener) {
        this.in = in;
        this.out = out;
        this.listener = listener;
    }

    /** Offers {@code upgrade} to the sender once the connection is accepted. */
    public void setUpgrade(Upgrade upgrade) {
        this.upgrade = upgrade;
    }

    /**
     * The connection's authentication token, as Nearby Connections reports it, once the
     * handshake is done; null before.
     */
    public byte[] getAuthToken() {
        byte[] token = authToken;
        return token == null ? null : token.clone();
    }

    /**
     * Runs the full inbound protocol loop until the peer disconnects, a transfer
     * completes, or an unrecoverable error occurs.
     */
    public void run() {
        Throwable error = null;
        try {
            while (state != State.CLOSED) {
                byte[] raw = Framing.readFrame(in);
                if (raw == null) {
                    if (state != State.CLOSED && state != State.CANCELLING) {
                        throw new IOException("Connection closed by peer");
                    }
                    break;
                }
                dispatch(raw);
            }
        } catch (Exception e) {
            // Once we closed on purpose (completed, rejected or cancelled), the host tearing
            // the socket down is expected and not an error.
            if (state != State.CLOSED && state != State.CANCELLING) {
                error = e;
            }
        }
        state = State.CLOSED;
        closeUpgrade();
        reportClosed(error);
    }

    private void dispatch(byte[] raw) throws Exception {
        switch (state) {
            case AWAIT_CONNECTION_REQUEST:
                handleConnectionRequest(raw);
                break;
            case AWAIT_UKEY2_CLIENT_INIT:
                handleUkey2ClientInit(raw);
                break;
            case AWAIT_UKEY2_CLIENT_FINISH:
                handleUkey2ClientFinish(raw);
                break;
            case AWAIT_CONNECTION_RESPONSE:
                handleConnectionResponse(raw);
                break;
            case CLOSED:
                break;
            default:
                handleEncryptedFrame(raw);
                break;
        }
    }

    private void handleConnectionRequest(byte[] raw) throws InvalidProtocolBufferException {
        OfflineFrame frame = OfflineFrame.parseFrom(raw);
        if (!frame.hasV1() || !frame.getV1().hasConnectionRequest()) {
            throw new ProtocolViolation("Expected connection_request frame");
        }
        ConnectionRequestFrame request = frame.getV1().getConnectionRequest();
        if (!request.hasEndpointInfo()) {
            throw new ProtocolViolation("connection_request missing endpoint_info");
        }
        EndpointInfo info = EndpointInfo.parse(request.getEndpointInfo().toByteArray());
        state = State.AWAIT_UKEY2_CLIENT_INIT;
        listener.onConnectionRequested(info.getDeviceName(), info.getDeviceType());
    }

    private void handleUkey2ClientInit(byte[] raw) throws HandshakeException, AlertException, IOException {
        handshake = Ukey2Handshake.forResponder(Ukey2Handshake.HandshakeCipher.P256_SHA512);
        handshake.parseHandshakeMessage(raw);
        writeRaw(handshake.getNextHandshakeMessage());
        state = State.AWAIT_UKEY2_CLIENT_FINISH;
    }

    private void handleUkey2ClientFinish(byte[] raw)
            throws HandshakeException, AlertException, SignatureException {
        handshake.parseHandshakeMessage(raw);
        // Nearby Connections takes 32 bytes of the verification string as its authentication
        // token, and Quick Share's PIN is derived from that. The ukey2 library also only marks
        // the handshake finished after getVerificationString + verifyHandshake.
        authToken = handshake.getVerificationString(32);
        handshake.verifyHandshake();
        connectionContext = handshake.toConnectionContext();
        state = State.AWAIT_CONNECTION_RESPONSE;
    }

    private void handleConnectionResponse(byte[] raw) throws Exception {
        OfflineFrame frame = OfflineFrame.parseFrom(raw);
        if (frame.hasV1() && frame.getV1().getType() == V1Frame.FrameType.KEEP_ALIVE) {
            return;
        }
        if (!frame.hasV1() || !frame.getV1().hasConnectionResponse()) {
            throw new ProtocolViolation("Expected connection_response frame");
        }
        if (frame.getV1().getConnectionResponse().getResponse()
                != OfflineWireFormatsProto.ConnectionResponseFrame.ResponseStatus.ACCEPT) {
            throw new ProtocolViolation("Sender rejected the connection");
        }
        // The sender accepted; accept on our side too. This is the last plaintext frame.
        OfflineFrame response = OfflineFrame.newBuilder()
                .setVersion(OfflineFrame.Version.V1)
                .setV1(V1Frame.newBuilder()
                        .setType(V1Frame.FrameType.CONNECTION_RESPONSE)
                        .setConnectionResponse(
                                OfflineWireFormatsProto.ConnectionResponseFrame.newBuilder()
                                        .setStatus(0)
                                        .setResponse(
                                                OfflineWireFormatsProto.ConnectionResponseFrame
                                                        .ResponseStatus.ACCEPT)
                                        .setOsInfo(OsInfo.newBuilder()
                                                .setType(OsInfo.OsType.ANDROID))))
                .build();
        writeRaw(response.toByteArray());
        if (upgrade != null) {
            Thread thread = new Thread(this::runUpgrade, "QuickShareUpgrade");
            thread.setDaemon(true);
            thread.start();
        }

        // Begin the paired-key handshake dance; we have no certificates to offer.
        state = State.SENT_PAIRED_ENCRYPTION;
        sendSharingFrame(Protocol.V1Frame.newBuilder()
                .setType(Protocol.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION)
                .setPairedKeyEncryption(Protocol.PairedKeyEncryptionFrame.newBuilder()
                        .setSecretIdHash(ByteString.copyFrom(randomBytes(6)))
                        .setSignedData(ByteString.copyFrom(randomBytes(72)))));
    }

    private void handleEncryptedFrame(byte[] raw) throws Exception {
        OfflineFrame frame = OfflineFrame.parseFrom(decrypt(raw));
        if (!frame.hasV1()) {
            return;
        }
        switch (frame.getV1().getType()) {
            case KEEP_ALIVE:
                if (!frame.getV1().getKeepAlive().getAck()) {
                    sendKeepAlive(true, frame.getV1().getKeepAlive().getSeqNum());
                }
                break;
            case DISCONNECTION:
                if (state == State.CANCELLING) {
                    state = State.CLOSED;
                } else if (state == State.RECEIVING && isTransferDone()) {
                    finish();
                } else {
                    throw new IOException("Sender disconnected");
                }
                break;
            case PAYLOAD_TRANSFER:
                handlePayloadTransfer(frame.getV1().getPayloadTransfer());
                break;
            case BANDWIDTH_UPGRADE_NEGOTIATION:
                handleUpgradeFrame(frame.getV1().getBandwidthUpgradeNegotiation());
                break;
            default:
                break;
        }
    }

    /**
     * Offers the faster path as soon as both sides have accepted the connection, as Nearby does,
     * and moves the writes over once the sender has connected to it. Over Bluetooth some phones
     * send a message only every 2 s, so the key exchange and the file details go faster there.
     */
    private void runUpgrade() {
        Socket socket = null;
        try {
            UpgradePath path = upgrade.prepare();
            if (path == null || state == State.CLOSED || state == State.CANCELLING) {
                closeUpgrade();
                return;
            }
            BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Builder info =
                    BandwidthUpgradeNegotiationFrame.UpgradePathInfo.newBuilder()
                            .setSupportsClientIntroductionAck(true);
            if (path.lanAddress != null) {
                info.setMedium(BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_LAN)
                        .setWifiLanSocket(BandwidthUpgradeNegotiationFrame.UpgradePathInfo.WifiLanSocket
                                .newBuilder()
                                .setIpAddress(com.google.protobuf.ByteString.copyFrom(path.lanAddress))
                                .setWifiPort(path.port));
            } else {
                BandwidthUpgradeNegotiationFrame.UpgradePathInfo.WifiDirectCredentials.Builder credentials =
                        BandwidthUpgradeNegotiationFrame.UpgradePathInfo.WifiDirectCredentials.newBuilder()
                                .setSsid(path.ssid)
                                .setPassword(path.password)
                                .setPort(path.port)
                                .setFrequency(path.frequency)
                                .setGateway(path.gateway);
                if (path.ipV6Address != null) {
                    credentials.setIpV6Address(com.google.protobuf.ByteString.copyFrom(path.ipV6Address));
                }
                info.setMedium(BandwidthUpgradeNegotiationFrame.UpgradePathInfo.Medium.WIFI_DIRECT)
                        .setWifiDirectCredentials(credentials.build());
            }
            offer = upgradeFrame(BandwidthUpgradeNegotiationFrame.newBuilder()
                    .setEventType(BandwidthUpgradeNegotiationFrame.EventType.UPGRADE_PATH_AVAILABLE)
                    .setUpgradePathInfo(info));
            offers = 1;
            sendOfflineFrame(offer.clone());
            socket = upgrade.accept();
            InputStream newIn = socket.getInputStream();
            OutputStream newOut = socket.getOutputStream();
            // The introduction and its ack travel unencrypted, before the socket is adopted.
            byte[] raw = Framing.readFrame(newIn);
            OfflineFrame intro = raw == null ? null : OfflineFrame.parseFrom(raw);
            if (intro == null || intro.getV1().getBandwidthUpgradeNegotiation().getEventType()
                    != BandwidthUpgradeNegotiationFrame.EventType.CLIENT_INTRODUCTION) {
                throw new ProtocolViolation("Expected client introduction");
            }
            Framing.writeFrame(newOut, OfflineFrame.newBuilder()
                    .setVersion(OfflineFrame.Version.V1)
                    .setV1(upgradeFrame(BandwidthUpgradeNegotiationFrame.newBuilder()
                            .setEventType(BandwidthUpgradeNegotiationFrame.EventType
                                    .CLIENT_INTRODUCTION_ACK)))
                    .build().toByteArray());
            synchronized (writeLock) {
                writeEncrypted(out, upgradeFrame(BandwidthUpgradeNegotiationFrame.newBuilder()
                        .setEventType(BandwidthUpgradeNegotiationFrame.EventType
                                .LAST_WRITE_TO_PRIOR_CHANNEL)));
                priorOut = out;
                retiredOut = out;
                out = newOut;
                heldWrites = new ArrayList<>();
                upgradedIn = newIn;
                if (peerLastWrite) {
                    sendSafeToClose();
                }
            }
        } catch (Exception e) {
            if (socket != null && upgradedIn == null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            // The sender can carry on over the prior socket.
            if (upgradedIn == null) {
                closeUpgrade();
            }
        }
    }

    private void handleUpgradeFrame(BandwidthUpgradeNegotiationFrame frame) throws Exception {
        switch (frame.getEventType()) {
            case LAST_WRITE_TO_PRIOR_CHANNEL:
                synchronized (writeLock) {
                    if (priorOut == null) {
                        peerLastWrite = true;
                    } else {
                        sendSafeToClose();
                    }
                }
                break;
            case SAFE_TO_CLOSE_PRIOR_CHANNEL:
                if (upgradedIn == null) {
                    throw new ProtocolViolation("Safe to close before the upgrade");
                }
                retirePriorChannel();
                break;
            case UPGRADE_FAILURE:
                if (upgradedIn == null) {
                    reofferOrGiveUp();
                }
                break;
            default:
                break;
        }
    }

    /**
     * Ends the prior socket as Nearby does: after SAFE_TO_CLOSE the sender turns encryption off on
     * it, writes a plain DISCONNECTION and waits to read one frame back before it reports the
     * faster link and sends files. We answer only once its DISCONNECTION has arrived: an answer
     * sent sooner reaches it while it still expects encrypted frames, is thrown away, and leaves
     * it waiting until the socket times out.
     */
    private void retirePriorChannel() {
        InputStream priorIn = in;
        in = upgradedIn;
        Thread drain = new Thread(() -> {
            try {
                Framing.readFrame(priorIn);
                synchronized (writeLock) {
                    if (retiredOut != null) {
                        Framing.writeFrame(retiredOut, OfflineFrame.newBuilder()
                                .setVersion(OfflineFrame.Version.V1)
                                .setV1(V1Frame.newBuilder()
                                        .setType(V1Frame.FrameType.DISCONNECTION)
                                        .setDisconnection(OfflineWireFormatsProto.DisconnectionFrame.newBuilder()))
                                .build().toByteArray());
                    }
                }
                // Closing now can drop the answer still queued on a slow link, and the sender then
                // stalls until it gives up; it hangs up itself once the answer is in
                Thread deadline = new Thread(() -> {
                    try {
                        Thread.sleep(RETIRE_TIMEOUT_MS);
                    } catch (InterruptedException ignored) {
                    }
                    finishRetiring();
                }, "QuickShareRetireDeadline");
                deadline.setDaemon(true);
                deadline.start();
                while (Framing.readFrame(priorIn) != null) {
                    // Anything else on the retired channel is of no use
                }
            } catch (IOException ignored) {
                // The sender's read fails instead, which also lets it go on.
            }
            finishRetiring();
        }, "QuickShareRetire");
        drain.setDaemon(true);
        drain.start();
    }

    /** Lets the faster link close the prior one, once */
    private void finishRetiring() {
        if (!retired.compareAndSet(false, true)) {
            return;
        }
        synchronized (writeLock) {
            retiredOut = null;
        }
        Upgrade current = upgrade;
        if (current != null) {
            current.onUpgraded();
        }
    }

    /**
     * Tells the sender the prior socket is drained, then releases the frames held back meanwhile:
     * the D2D sequence numbers are shared by both sockets, so nothing may be encoded for the new
     * one before this last frame on the prior one.
     */
    private void sendSafeToClose() throws Exception {
        writeEncrypted(priorOut, upgradeFrame(BandwidthUpgradeNegotiationFrame.newBuilder()
                .setEventType(BandwidthUpgradeNegotiationFrame.EventType.SAFE_TO_CLOSE_PRIOR_CHANNEL)));
        priorOut = null;
        List<byte[]> held = heldWrites;
        heldWrites = null;
        for (byte[] frame : held) {
            Framing.writeFrame(out, connectionContext.encodeMessageToPeer(frame));
        }
    }

    private static V1Frame.Builder upgradeFrame(BandwidthUpgradeNegotiationFrame.Builder frame) {
        return V1Frame.newBuilder()
                .setType(V1Frame.FrameType.BANDWIDTH_UPGRADE_NEGOTIATION)
                .setBandwidthUpgradeNegotiation(frame);
    }

    /**
     * Phones turn Wi-Fi off as a share starts and are back on it seconds later, so a fast
     * Bluetooth link can make the first offer arrive while the sender has no network. It turns the
     * offer down then, and takes it once asked again.
     */
    private void reofferOrGiveUp() {
        V1Frame.Builder again = offer;
        if (again == null || offers >= MAX_OFFERS) {
            closeUpgrade();
            return;
        }
        offers++;
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(REOFFER_DELAY_MS);
                synchronized (this) {
                    if (upgrade == null) {
                        return;
                    }
                }
                if (upgradedIn == null && state != State.CLOSED && state != State.CANCELLING) {
                    sendOfflineFrame(again.clone());
                }
            } catch (Exception ignored) {
                // The connection is ending; it tidies the faster path up itself
            }
        }, "QuickShareReoffer");
        thread.setDaemon(true);
        thread.start();
    }

    private void closeUpgrade() {
        Upgrade current;
        synchronized (this) {
            current = upgrade;
            upgrade = null;
        }
        if (current != null) {
            current.close();
        }
    }

    private void handlePayloadTransfer(PayloadTransferFrame transfer) throws Exception {
        if (state == State.CANCELLING) {
            refuseAfterCancel(transfer);
            return;
        }
        if (transfer.getPacketType() == PayloadTransferFrame.PacketType.CONTROL) {
            if (transfer.getControlMessage().getEvent()
                    == PayloadTransferFrame.ControlMessage.EventType.PAYLOAD_CANCELED) {
                throw new ProtocolViolation("Payload canceled by peer");
            }
            return;
        }
        if (transfer.getPacketType() != PayloadTransferFrame.PacketType.DATA) {
            return;
        }
        long payloadId = transfer.getPayloadHeader().getId();
        PayloadTransferFrame.PayloadChunk chunk = transfer.getPayloadChunk();
        boolean last = (chunk.getFlags() & LAST_CHUNK) != 0;

        if (transfer.getPayloadHeader().getType() == PayloadType.FILE) {
            if (state != State.RECEIVING || !pendingFiles.contains(payloadId)) {
                throw new ProtocolViolation("Unexpected file payload " + payloadId);
            }
            listener.onPayloadChunk(payloadId, chunk.getBody().toByteArray(),
                    chunk.getFlags(), chunk.getOffset());
            if (last) {
                pendingFiles.remove(payloadId);
                completeIfDone();
            }
            return;
        }

        // BYTES: reassemble, then it's either an announced text item or a sharing frame.
        ByteArrayOutputStream buffer = bytesPayloads.get(payloadId);
        if (buffer == null) {
            buffer = new ByteArrayOutputStream();
            bytesPayloads.put(payloadId, buffer);
        }
        if (buffer.size() + chunk.getBody().size() > MAX_BYTES_PAYLOAD) {
            throw new ProtocolViolation("Bytes payload too large");
        }
        chunk.getBody().writeTo(buffer);
        if (!last) {
            return;
        }
        bytesPayloads.remove(payloadId);
        byte[] body = buffer.toByteArray();

        Protocol.TextMetadata text = pendingTexts.remove(payloadId);
        if (text != null) {
            if (state != State.RECEIVING) {
                throw new ProtocolViolation("Text payload before consent");
            }
            listener.onTextReceived(text, new String(body, StandardCharsets.UTF_8));
            completeIfDone();
            return;
        }
        handleSharingFrame(Protocol.Frame.parseFrom(body));
    }

    private void handleSharingFrame(Protocol.Frame frame) throws Exception {
        if (!frame.hasV1()) {
            return;
        }
        Protocol.V1Frame v1 = frame.getV1();
        if (v1.getType() == Protocol.V1Frame.FrameType.CANCEL) {
            throw new ProtocolViolation("Transfer cancelled by sender");
        }
        switch (state) {
            case SENT_PAIRED_ENCRYPTION:
                if (v1.getType() == Protocol.V1Frame.FrameType.PAIRED_KEY_ENCRYPTION) {
                    state = State.SENT_PAIRED_RESULT;
                    sendSharingFrame(Protocol.V1Frame.newBuilder()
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
                    for (Protocol.FileMetadata file : introduction.getFileMetadataList()) {
                        pendingFiles.add(file.getPayloadId());
                    }
                    for (Protocol.TextMetadata text : introduction.getTextMetadataList()) {
                        pendingTexts.put(text.getPayloadId(), text);
                    }
                    state = State.AWAIT_CONSENT;
                    listener.onTransferIntroduced(introduction);
                }
                break;
            default:
                break;
        }
    }

    /**
     * What the sender sent before it read our cancel: like Nearby's own receiver, answer the
     * next chunk of each file with PAYLOAD_CANCELED, which stops it sending and has it report
     * the transfer as cancelled.
     */
    private void refuseAfterCancel(PayloadTransferFrame transfer) throws Exception {
        if (transfer.getPacketType() != PayloadTransferFrame.PacketType.DATA
                || transfer.getPayloadHeader().getType() != PayloadType.FILE
                || (transfer.getPayloadChunk().getFlags() & LAST_CHUNK) != 0
                || !refusedFiles.add(transfer.getPayloadHeader().getId())) {
            return;
        }
        sendOfflineFrame(V1Frame.newBuilder()
                .setType(V1Frame.FrameType.PAYLOAD_TRANSFER)
                .setPayloadTransfer(PayloadTransferFrame.newBuilder()
                        .setPacketType(PayloadTransferFrame.PacketType.CONTROL)
                        .setPayloadHeader(transfer.getPayloadHeader())
                        .setControlMessage(PayloadTransferFrame.ControlMessage.newBuilder()
                                .setEvent(PayloadTransferFrame.ControlMessage.EventType.PAYLOAD_CANCELED)
                                .setOffset(transfer.getPayloadChunk().getOffset()))));
    }

    private boolean isTransferDone() {
        return pendingFiles.isEmpty() && pendingTexts.isEmpty();
    }

    private void completeIfDone() throws Exception {
        if (state == State.RECEIVING && isTransferDone()) {
            sendOfflineFrame(V1Frame.newBuilder()
                    .setType(V1Frame.FrameType.DISCONNECTION)
                    .setDisconnection(OfflineWireFormatsProto.DisconnectionFrame.newBuilder()));
            finish();
        }
    }

    private void finish() {
        state = State.CLOSED;
        listener.onTransferComplete();
    }

    /**
     * The user accepted the offered transfer: send the accept response and enter
     * the receiving state.
     */
    public void accept() {
        if (state != State.AWAIT_CONSENT) {
            return;
        }
        try {
            state = State.RECEIVING;
            sendSharingFrame(Protocol.V1Frame.newBuilder()
                    .setType(Protocol.V1Frame.FrameType.RESPONSE)
                    .setConnectionResponse(Protocol.ConnectionResponseFrame.newBuilder()
                            .setStatus(Protocol.ConnectionResponseFrame.Status.ACCEPT)));
        } catch (Exception e) {
            state = State.CLOSED;
            reportClosed(e);
        }
    }

    /**
     * The user rejected the offered transfer: send a reject response and close.
     */
    public void reject() {
        if (state != State.AWAIT_CONSENT) {
            return;
        }
        try {
            sendSharingFrame(Protocol.V1Frame.newBuilder()
                    .setType(Protocol.V1Frame.FrameType.RESPONSE)
                    .setConnectionResponse(Protocol.ConnectionResponseFrame.newBuilder()
                            .setStatus(Protocol.ConnectionResponseFrame.Status.REJECT)));
            sendOfflineFrame(V1Frame.newBuilder()
                    .setType(V1Frame.FrameType.DISCONNECTION)
                    .setDisconnection(OfflineWireFormatsProto.DisconnectionFrame.newBuilder()));
        } catch (Exception ignored) {
            // The sender may already be gone; we are closing either way.
        } finally {
            state = State.CLOSED;
        }
    }

    /**
     * The user stopped the transfer while it came in: tell the sender, then keep reading until it
     * hangs up. A sender that sees the connection drop before it has read the cancel reports the
     * transfer as failed, so we never disconnect first; the host closes the socket after a few
     * seconds if the sender doesn't.
     */
    public void cancel() {
        if (state != State.RECEIVING && state != State.AWAIT_CONSENT) {
            return;
        }
        state = State.CANCELLING;
        try {
            sendSharingFrame(Protocol.V1Frame.newBuilder().setType(Protocol.V1Frame.FrameType.CANCEL));
        } catch (Exception ignored) {
            // The sender may already be gone; we are closing either way.
        }
    }

    /** Sends a keep-alive frame on the (encrypted) channel. */
    public void sendKeepAlive(boolean ack, int seqNum) {
        if (connectionContext == null) {
            return;
        }
        try {
            sendOfflineFrame(V1Frame.newBuilder()
                    .setType(V1Frame.FrameType.KEEP_ALIVE)
                    .setKeepAlive(OfflineWireFormatsProto.KeepAliveFrame.newBuilder()
                            .setAck(ack)
                            .setSeqNum(seqNum)));
        } catch (Exception ignored) {
        }
    }

    /** Wraps a sharing frame in a BYTES payload: one data chunk, then an empty last chunk. */
    private void sendSharingFrame(Protocol.V1Frame.Builder v1) throws Exception {
        byte[] body = Protocol.Frame.newBuilder()
                .setVersion(Protocol.Frame.Version.V1)
                .setV1(v1)
                .build()
                .toByteArray();
        PayloadTransferFrame.PayloadHeader header = PayloadTransferFrame.PayloadHeader.newBuilder()
                .setId(random.nextLong())
                .setType(PayloadType.BYTES)
                .setTotalSize(body.length)
                .setIsSensitive(false)
                .build();
        synchronized (writeLock) {
            sendOfflineFrame(V1Frame.newBuilder()
                    .setType(V1Frame.FrameType.PAYLOAD_TRANSFER)
                    .setPayloadTransfer(PayloadTransferFrame.newBuilder()
                            .setPacketType(PayloadTransferFrame.PacketType.DATA)
                            .setPayloadHeader(header)
                            .setPayloadChunk(PayloadTransferFrame.PayloadChunk.newBuilder()
                                    .setOffset(0)
                                    .setFlags(0)
                                    .setBody(ByteString.copyFrom(body)))));
            sendOfflineFrame(V1Frame.newBuilder()
                    .setType(V1Frame.FrameType.PAYLOAD_TRANSFER)
                    .setPayloadTransfer(PayloadTransferFrame.newBuilder()
                            .setPacketType(PayloadTransferFrame.PacketType.DATA)
                            .setPayloadHeader(header)
                            .setPayloadChunk(PayloadTransferFrame.PayloadChunk.newBuilder()
                                    .setOffset(body.length)
                                    .setFlags(LAST_CHUNK))));
        }
    }

    private void sendOfflineFrame(V1Frame.Builder v1) throws Exception {
        byte[] frame = OfflineFrame.newBuilder()
                .setVersion(OfflineFrame.Version.V1)
                .setV1(v1)
                .build()
                .toByteArray();
        synchronized (writeLock) {
            if (heldWrites != null) {
                heldWrites.add(frame);
                return;
            }
            // Encoding advances the D2D sequence number, so it must stay in send order.
            Framing.writeFrame(out, connectionContext.encodeMessageToPeer(frame));
        }
    }

    private void writeEncrypted(OutputStream target, V1Frame.Builder v1) throws Exception {
        byte[] frame = OfflineFrame.newBuilder()
                .setVersion(OfflineFrame.Version.V1)
                .setV1(v1)
                .build()
                .toByteArray();
        Framing.writeFrame(target, connectionContext.encodeMessageToPeer(frame));
    }

    private void writeRaw(byte[] frame) throws IOException {
        synchronized (writeLock) {
            Framing.writeFrame(out, frame);
        }
    }

    private byte[] decrypt(byte[] raw) throws SignatureException {
        return connectionContext.decodeMessageFromPeer(raw);
    }

    private synchronized void reportClosed(Throwable error) {
        if (closedReported) {
            return;
        }
        closedReported = true;
        listener.onConnectionClosed(error);
    }

    /** Signals a protocol-level error (peer sent something we cannot understand). */
    public static final class ProtocolViolation extends RuntimeException {
        public ProtocolViolation(String message) {
            super(message);
        }
    }

    private byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }
}
