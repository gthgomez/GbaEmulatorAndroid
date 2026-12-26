package com.gba.emulator.shell;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Linux HotSpot control. Android's ART, Oboe and SurfaceView still require installed tests. */
final class GbaRuntimeBridge {
    private static native long nativeCreate();
    private static native void nativeDestroy(long handle);
    private static native int nativeLoadRom(long handle, byte[] bytes);
    private static native int nativeLoadRomAt(long handle, byte[] bytes, byte[] calendar);
    private static native boolean nativeSupportsRtcSeed();
    private static native int nativeSeedDemoEnvironment(long handle);
    private static native int nativeSetButtonMask(long handle, int mask);
    private static native long[] nativeStepFrame(long handle, int budget);
    private static native int nativePixel(long handle, int x, int y);
    private static native void nativeCopyFramebuffer(long handle, short[] output);
    private static native int nativeDrainAudioBatch(long handle, short[] output);
    private static native long nativeSessionStateHash(long handle);
    private static native String nativeEngineIdentity();
    private static native String[] nativeGetCartridgeMetadata(long handle);

    private static void require(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    private static String stats(long[] values) {
        long cold = values[0];
        long[] warm = Arrays.copyOfRange(values, 10, values.length);
        Arrays.sort(warm);
        return "cold/p50/p95/p99 ns=" + cold + "/" + warm[warm.length / 2] +
            "/" + warm[warm.length * 95 / 100] + "/" + warm[warm.length * 99 / 100];
    }

    private static byte[] fixture() {
        ByteBuffer rom = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        // SyntheticRom.build12ByteTestRom
        while (rom.remaining() > 4) rom.putInt(0xe2800001);
        rom.putInt(0xeafffffb);
        return rom.array();
    }

    private static void clockBoot() {
        byte[] first = {24, 2, 28, 3, 23, 59, 59};
        byte[] later = {24, 2, 29, 4, 0, 0, 0};
        byte[] rom = fixture();
        long handle = nativeCreate();
        require(handle != 0, "RTC runtime");
        try {
            require(nativeLoadRom(handle, rom) == 0, "plain ROM");
            long plain = nativeSessionStateHash(handle);
            require(nativeLoadRomAt(handle, rom, first) == 0 &&
                nativeSessionStateHash(handle) == plain, "unmarked cartridge has no clock");
            byte[] marker = "SIIRTC_V001".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            System.arraycopy(marker, 0, rom, rom.length - marker.length, marker.length);
            require(nativeLoadRomAt(handle, rom, first) == 0, "RTC launch");
            long initial = nativeSessionStateHash(handle);
            if (nativeSupportsRtcSeed()) {
                require(nativeLoadRomAt(handle, rom, new byte[6]) == 1 &&
                    nativeSessionStateHash(handle) == initial, "incomplete calendar rejected atomically");
                require(nativeLoadRomAt(handle, rom, new byte[7]) == 1 &&
                    nativeSessionStateHash(handle) == initial, "invalid calendar rejected atomically");
            }
            require(nativeLoadRomAt(handle, rom, later) == 0, "later RTC launch");
            require((nativeSessionStateHash(handle) != initial) == nativeSupportsRtcSeed(),
                "only RTC-capable engines apply the launch calendar");
            require(nativeLoadRomAt(handle, rom, first) == 0 &&
                nativeSessionStateHash(handle) == initial, "same ROM and clock replay");
            System.out.println("RTC seed supported=" + nativeSupportsRtcSeed() + " checks passed");
        } finally {
            nativeDestroy(handle);
        }
    }

    private static void checkCartridgeBoundaries() {
        long handle = nativeCreate();
        require(handle != 0, "metadata runtime");
        try {
            byte[] image = new byte[512];
            byte[] title = {65, -1, 13, 32, 0, 66};
            System.arraycopy(title, 0, image, 0xa0, title.length);
            image[0xb2] = (byte) 0x96;
            int sum = 0x19;
            for (int i = 0xa0; i < 0xbd; i++) sum += image[i] & 255;
            image[0xbd] = (byte) -sum;
            require(nativeLoadRom(handle, image) == 0, "load unusual title");
            require("A??".equals(nativeGetCartridgeMetadata(handle)[0]), "safe ASCII metadata");
            long hash = nativeSessionStateHash(handle);
            byte[] over = new byte[32 * 1024 * 1024 + 2];
            require(nativeLoadRom(handle, over) == 2, "oversized replacement");
            require(nativeSessionStateHash(handle) == hash, "active game changed on failed load");
        } finally {
            nativeDestroy(handle);
        }
    }

    private static void boundedStart() {
        long handle = nativeCreate();
        require(handle != 0, "create");
        try {
            require(nativeLoadRom(handle, fixture()) == 0, "load");
            require(nativeSetButtonMask(handle, 9) == 0, "buttons");
            require(nativeSeedDemoEnvironment(handle) == 0, "seed");
            long[] partial = nativeStepFrame(handle, 3);
            require(partial[1] == 3 && partial[2] == 0, "bounded");
            long[] frame = nativeStepFrame(handle, 2_000_000);
            long unsplit = nativeCreate();
            require(unsplit != 0, "second session");
            try {
                require(nativeLoadRom(unsplit, fixture()) == 0, "second load");
                require(nativeSetButtonMask(unsplit, 9) == 0, "second buttons");
                require(nativeSeedDemoEnvironment(unsplit) == 0, "second seed");
                long[] whole = nativeStepFrame(unsplit, 2_000_000);
                require(partial[9] > 0 && partial[9] + frame[9] == whole[9], "partial cycles double-counted");
                require(nativeSessionStateHash(handle) == nativeSessionStateHash(unsplit), "split mismatch");
            } finally {
                nativeDestroy(unsplit);
            }
            short[] samples = new short[4096];
            int n = nativeDrainAudioBatch(handle, samples);
            require(frame[2] == 160 && frame[3] * 2 == n, "complete");
            boolean audible = false;
            for (int i = 0; i < n; i += 2) {
                require(samples[i] == 0, "left");
                audible |= samples[i + 1] != 0;
            }
            require(audible, "right");
            require(nativeStepFrame(handle, 1)[4] == 1, "empty batch");
            short[] image = new short[240 * 160];
            nativeCopyFramebuffer(handle, image);
            for (short v : image) require((v & 65535) == 0xa464, "backdrop");
        } finally {
            nativeDestroy(handle);
        }
    }

    private static long replay(boolean seed, int count) {
        long[] step = new long[count], video = new long[count], sound = new long[count];
        short[] pixels = new short[240 * 160], audio = new short[4096];
        long handle = nativeCreate();
        require(handle != 0, "create");
        try {
            require(nativeLoadRom(handle, fixture()) == 0, "load");
            if (seed) require(nativeSeedDemoEnvironment(handle) == 0, "seed");
            long hash = 1, samples = 0, cycles = 0;
            boolean tone = false;
            for (int i = 0; i < count; i++) {
                require(nativeSetButtonMask(handle, i % 4) == 0, "buttons");
                long start = System.nanoTime();
                long[] frame = nativeStepFrame(handle, 2_000_000);
                long stepped = System.nanoTime();
                nativeCopyFramebuffer(handle, pixels);
                long copied = System.nanoTime();
                int n = nativeDrainAudioBatch(handle, audio);
                long done = System.nanoTime();
                step[i] = stepped - start;
                video[i] = copied - stepped;
                sound[i] = done - copied;
                require(frame.length == 11 && frame[0] == 0 && frame[6] == 0 && frame[10] == 1, "step");
                require(frame[2] == 160 && n == frame[3] * 2, "frame contracts");
                if (seed) {
                    require(nativePixel(handle, 239, 159) == 0x1234, "bottom right");
                    for (short pixel : pixels) require((pixel & 65535) == 0xa464, "RGB565");
                    if (i == 0) require(nativeDrainAudioBatch(handle, new short[1]) == -1, "short PCM");
                }
                cycles += frame[9];
                long elapsed = cycles - (i + 1L) * 280896L;
                require(elapsed >= 0 && elapsed < 32, "cumulative cycle drift");
                samples += n / 2;
                if (seed) require(samples == 3 + cycles / 512, "seeded PCM clock drift");
                hash = hash * 31 + Arrays.hashCode(pixels);
                for (int j = 0; j < n; j++) {
                    if (j % 2 == 0) require(audio[j] == 0, "left channel leaked");
                    tone |= audio[j] != 0;
                    hash = hash * 31 + audio[j];
                }
            }
            require(tone == seed, "tone / silence");
            if (seed) require(Math.abs(samples - cycles / 512) <= 4, "32768 Hz");
            hash = hash * 31 + nativeSessionStateHash(handle);
            System.out.printf("seed=%s frames=%d samples=%d cycles=%d digest=%016x step %s pixels %s PCM %s%n",
                seed, count, samples, cycles, hash, stats(step), stats(video), stats(sound));
            return hash;
        } finally {
            nativeDestroy(handle);
        }
    }

    public static void main(String[] args) {
        System.loadLibrary("bridge");
        System.out.println(nativeEngineIdentity());
        clockBoot();
        checkCartridgeBoundaries();
        boundedStart();
        require(replay(true, 180) == replay(true, 180), "divergent replay");
        require(replay(false, 30) == replay(false, 30), "divergent silence control");
    }
}
