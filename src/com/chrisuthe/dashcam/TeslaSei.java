package com.chrisuthe.dashcam;

import java.io.ByteArrayOutputStream;

/**
 * Drive data in the form Tesla writes into its own clips, so TeslaCam viewers can show the
 * speed and map the route: an H.264 SEI message of type "user data unregistered" ahead of
 * each frame, holding the SeiMetadata protobuf from github.com/teslamotors/dashcam. The
 * 16-byte UUID slot is fifteen 0x42 bytes and a 0x69, which is what Tesla's readers look for.
 */
final class TeslaSei {
    static final int GEAR_PARK = 0, GEAR_DRIVE = 1, GEAR_REVERSE = 2;

    /** Hands each frame its SEI NAL. Called on the encoder thread. */
    interface Source {
        /** The NAL without a start code or length, or null to write none for this frame. */
        byte[] nalForFrame();
    }

    // The readers take one byte of payload size, so the message must stay under 255 bytes.
    private static final int UUID_LENGTH = 16;
    private static final byte MARKER = 0x42, MARKER_END = 0x69;
    private static final int NAL_SEI = 0x06;
    private static final int PAYLOAD_USER_DATA_UNREGISTERED = 5;
    // GPS wanders by a fraction of a metre per second while parked.
    static final float STANDSTILL_MPS = 0.5f;

    private TeslaSei() {
    }

    /** The SeiMetadata protobuf. headingDeg and speedMps may be NaN, and are then left out. */
    static byte[] metadata(int gear, float speedMps, double latDeg, double lonDeg, float headingDeg) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(48);
        varintField(o, 1, 1);                       // version
        if (gear != GEAR_PARK) varintField(o, 2, gear);   // gear_state; proto3 leaves out the default
        if (!Float.isNaN(speedMps)) {
            float mps = speedMps < STANDSTILL_MPS ? 0f : speedMps;
            if (mps != 0f) {
                o.write(4 << 3 | 5);                // vehicle_speed_mps, fixed32
                int bits = Float.floatToIntBits(mps);
                for (int i = 0; i < 4; i++) o.write(bits >>> (8 * i));
            }
        }
        doubleField(o, 11, latDeg);                 // latitude_deg
        doubleField(o, 12, lonDeg);                 // longitude_deg
        if (!Float.isNaN(headingDeg)) doubleField(o, 13, headingDeg);
        return o.toByteArray();
    }

    /** A complete SEI NAL around a SeiMetadata protobuf, emulation prevention included. */
    static byte[] nal(byte[] metadata) {
        int payloadSize = UUID_LENGTH + metadata.length;
        if (payloadSize > 254) throw new IllegalArgumentException("SEI payload too large: " + payloadSize);
        ByteArrayOutputStream rbsp = new ByteArrayOutputStream(payloadSize + 3);
        rbsp.write(PAYLOAD_USER_DATA_UNREGISTERED);
        rbsp.write(payloadSize);
        for (int i = 0; i < UUID_LENGTH - 1; i++) rbsp.write(MARKER);
        rbsp.write(MARKER_END);
        rbsp.write(metadata, 0, metadata.length);
        rbsp.write(0x80);                           // rbsp_trailing_bits
        byte[] body = rbsp.toByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 8);
        out.write(NAL_SEI);
        int zeros = 0;
        for (byte b : body) {
            // Two zeros and then 0..3 would read as a start code inside the NAL.
            if (zeros >= 2 && (b & 0xFF) <= 3) {
                out.write(3);
                zeros = 0;
            }
            out.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    private static void varintField(ByteArrayOutputStream o, int field, long value) {
        o.write(field << 3);
        while ((value & ~0x7FL) != 0) {
            o.write((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        o.write((int) value);
    }

    private static void doubleField(ByteArrayOutputStream o, int field, double value) {
        o.write(field << 3 | 1);                    // fixed64
        long bits = Double.doubleToLongBits(value);
        for (int i = 0; i < 8; i++) o.write((int) (bits >>> (8 * i)));
    }
}
