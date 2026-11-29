package dev.dworks.apps.anexplorer.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * What a Quick Share receiver advertises over Bluetooth LE, as Nearby Connections lays it out.
 *
 * <p>The LE advert carries only a short header under the Copresence service (FEF3): a bloom
 * filter of the service ids, a hash of the full advertisement and the L2CAP PSM. Phones that
 * match the filter fetch the full advertisement (the endpoint's name and type) from slot 0 of a
 * GATT service, or over L2CAP, then connect over L2CAP to the PSM. With the Bluetooth address
 * left as zeros the phone needs no classic Bluetooth at all.
 */
public final class BleAdvertisement {

    /** Quick Share's Nearby Connections service */
    public static final String SERVICE_ID = "NearbySharing";
    /** Copresence, the service the header and the GATT slots live under */
    public static final String SERVICE_UUID = "0000fef3-0000-1000-8000-00805f9b34fb";
    /** The GATT characteristic of slot 0 */
    public static final String SLOT_UUID = "00000000-0000-3000-8000-000000000000";

    /** P2P_POINT_TO_POINT, the strategy Quick Share connects with */
    private static final int PCP_POINT_TO_POINT = 3;
    private static final String ENDPOINT_ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private final byte[] slot;
    private final byte[] header;

    /**
     * @param endpointInfo the endpoint info phones show (name and device type)
     * @param psm the L2CAP channel phones connect to
     * @param endpointId the 4-character id phones tell senders apart by; kept across restarts,
     *                   or phones list the device again for each one until the old entry expires
     */
    public BleAdvertisement(byte[] endpointInfo, int psm, String endpointId) {
        SecureRandom random = new SecureRandom();
        slot = buildSlot(endpointInfo, psm, endpointId);
        header = buildHeader(slot, psm, random);
    }

    /** The full advertisement, served from GATT slot 0 and over L2CAP */
    public byte[] getSlot() {
        return slot.clone();
    }

    /** The service data of the LE advert */
    public byte[] getHeader() {
        return header.clone();
    }

    /** The first bytes of the service id's SHA-256, which tag Quick Share's packets */
    public static byte[] serviceIdHash() {
        return Arrays.copyOf(sha256(SERVICE_ID.getBytes(StandardCharsets.UTF_8)), 3);
    }

    /** A new id for {@link #BleAdvertisement}, to keep */
    public static String newEndpointId() {
        SecureRandom random = new SecureRandom();
        StringBuilder id = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            id.append(ENDPOINT_ID_CHARS.charAt(random.nextInt(ENDPOINT_ID_CHARS.length())));
        }
        return id.toString();
    }

    private static byte[] buildSlot(byte[] endpointInfo, int psm, String endpointId) {
        byte[] hash = serviceIdHash();
        // The endpoint advertisement: version 1, the strategy, the endpoint id, the info,
        // and a zero Bluetooth address, so the phone connects over L2CAP
        ByteArrayOutputStream endpoint = new ByteArrayOutputStream();
        endpoint.write((1 << 5) | PCP_POINT_TO_POINT);
        endpoint.write(hash, 0, hash.length);
        byte[] id = endpointId.getBytes(StandardCharsets.US_ASCII);
        endpoint.write(id, 0, 4);
        endpoint.write(endpointInfo.length);
        endpoint.write(endpointInfo, 0, endpointInfo.length);
        endpoint.write(new byte[6], 0, 6);
        // No extra fields
        endpoint.write(0);
        endpoint.write(0);
        byte[] inner = endpoint.toByteArray();

        // The medium advertisement around it: version 2, socket version 2, a device token and the PSM
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((2 << 5) | (2 << 2));
        out.write(hash, 0, hash.length);
        writeInt(out, inner.length);
        out.write(inner, 0, inner.length);
        byte[] token = sha256(id);
        out.write(token, 0, 2);
        out.write(0x01);
        out.write(psm >>> 8);
        out.write(psm);
        return out.toByteArray();
    }

    /**
     * Version 2 with one slot, the bloom filter, the advertisement hash and the PSM, base64
     * encoded web-safe as Nearby decodes it: a '+' or '/' would corrupt the hash and the PSM.
     */
    private static byte[] buildHeader(byte[] slot, int psm, SecureRandom random) {
        // Nearby mixes a random id into the filter and the hash, so the advert changes each time
        byte[] dummy = new byte[10];
        random.nextBytes(dummy);
        byte[] bloom = new byte[10];
        addToBloomFilter(bloom, dummy);
        addToBloomFilter(bloom, SERVICE_ID.getBytes(StandardCharsets.UTF_8));
        byte[] dummyHash = Arrays.copyOf(sha256(dummy), 4);
        byte[] both = new byte[4 + slot.length];
        System.arraycopy(dummyHash, 0, both, 0, 4);
        System.arraycopy(slot, 0, both, 4, slot.length);
        byte[] advertisementHash = Arrays.copyOf(sha256(both), 4);

        byte[] raw = new byte[17];
        raw[0] = (byte) ((2 << 5) | 1);
        System.arraycopy(bloom, 0, raw, 1, 10);
        System.arraycopy(advertisementHash, 0, raw, 11, 4);
        raw[15] = (byte) (psm >>> 8);
        raw[16] = (byte) psm;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
                .getBytes(StandardCharsets.US_ASCII);
    }

    /** Guava's bloom filter, as Nearby uses it: 5 hashes over 80 bits from MurmurHash3. */
    static void addToBloomFilter(byte[] bits, byte[] value) {
        long hash = murmur3Low64(value);
        int hash1 = (int) hash;
        int hash2 = (int) (hash >>> 32);
        for (int i = 1; i <= 5; i++) {
            int combined = hash1 + i * hash2;
            if (combined < 0) {
                combined = ~combined;
            }
            int bit = combined % (bits.length * 8);
            bits[bit / 8] |= (byte) (1 << (bit % 8));
        }
    }

    /** The low 64 bits of MurmurHash3 x64 128 with seed 0. */
    static long murmur3Low64(byte[] data) {
        final long c1 = 0x87c37b91114253d5L;
        final long c2 = 0x4cf5ad432745937fL;
        long h1 = 0;
        long h2 = 0;
        int length = data.length;
        int blocks = length / 16;
        for (int i = 0; i < blocks; i++) {
            long k1 = littleEndian(data, i * 16, 8);
            long k2 = littleEndian(data, i * 16 + 8, 8);
            k1 *= c1;
            k1 = Long.rotateLeft(k1, 31);
            k1 *= c2;
            h1 ^= k1;
            h1 = Long.rotateLeft(h1, 27);
            h1 += h2;
            h1 = h1 * 5 + 0x52dce729;
            k2 *= c2;
            k2 = Long.rotateLeft(k2, 33);
            k2 *= c1;
            h2 ^= k2;
            h2 = Long.rotateLeft(h2, 31);
            h2 += h1;
            h2 = h2 * 5 + 0x38495ab5;
        }
        int tail = blocks * 16;
        int rest = length - tail;
        if (rest > 8) {
            long k2 = littleEndian(data, tail + 8, rest - 8);
            k2 *= c2;
            k2 = Long.rotateLeft(k2, 33);
            k2 *= c1;
            h2 ^= k2;
        }
        if (rest > 0) {
            long k1 = littleEndian(data, tail, Math.min(rest, 8));
            k1 *= c1;
            k1 = Long.rotateLeft(k1, 31);
            k1 *= c2;
            h1 ^= k1;
        }
        h1 ^= length;
        h2 ^= length;
        h1 += h2;
        h2 += h1;
        h1 = fmix(h1);
        h2 = fmix(h2);
        return h1 + h2;
    }

    private static long littleEndian(byte[] data, int offset, int length) {
        long value = 0;
        for (int i = length - 1; i >= 0; i--) {
            value = (value << 8) | (data[offset + i] & 0xff);
        }
        return value;
    }

    private static long fmix(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return k;
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
