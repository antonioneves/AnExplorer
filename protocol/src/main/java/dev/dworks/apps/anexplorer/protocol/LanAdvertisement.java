package dev.dworks.apps.anexplorer.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * How Quick Share receivers announce themselves on the home network over mDNS, so a phone that
 * is on the same network can connect over TCP straight away instead of over Bluetooth.
 *
 * <p>The service type is the upper-case hex of the first 6 bytes of SHA-256 of the service id.
 * The service name is URL-safe base64 of the PCP byte, the endpoint id, the service id hash and
 * two zero bytes; the {@code n} TXT record is URL-safe base64 of the endpoint info.
 */
public final class LanAdvertisement {

    /** The mDNS service type, "_FC9F5ED42C8A._tcp" for "NearbySharing" */
    public static final String SERVICE_TYPE = "_FC9F5ED42C8A._tcp";
    /** The TXT record carrying the endpoint info */
    public static final String ENDPOINT_INFO_KEY = "n";

    private static final int PCP_POINT_TO_POINT = 0x23;

    private LanAdvertisement() {
    }

    /** The mDNS service name for the 4-character {@code endpointId} */
    public static String serviceName(String endpointId) {
        byte[] id = endpointId.getBytes(StandardCharsets.US_ASCII);
        byte[] hash = BleAdvertisement.serviceIdHash();
        byte[] name = new byte[1 + id.length + hash.length + 2];
        name[0] = PCP_POINT_TO_POINT;
        System.arraycopy(id, 0, name, 1, id.length);
        System.arraycopy(hash, 0, name, 1 + id.length, hash.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(name);
    }

    /** The value of the {@link #ENDPOINT_INFO_KEY} TXT record */
    public static String endpointInfoRecord(byte[] endpointInfo) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(endpointInfo);
    }
}
