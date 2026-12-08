package xyz.oxalic.weblink.audio;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;

public final class RoundtripGen {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Usage: RoundtripGen <outDir>");
        }
        Path outDir = Path.of(args[0]);
        Files.createDirectories(outDir);

        runPushSecurityChecks();

        SecureRandom rng = new SecureRandom();
        byte[] key = new byte[PacketCodec.KEY_BYTES];
        byte[] jobId = new byte[PacketCodec.JOB_ID_BYTES];
        byte[] salt = new byte[PacketCodec.SALT_BYTES];
        rng.nextBytes(key);
        rng.nextBytes(jobId);
        rng.nextBytes(salt);

        int chunkMs = 5000;
        int preRollPackets = 3;
        int packetsPerChunk = chunkMs / 20; // 250
        int totalPackets = 625; // 12.5 seconds -> 2 chunks in FIRST, 1 partial chunk in SECOND

        List<byte[]> allPackets = new ArrayList<>(totalPackets);
        for (int p = 0; p < totalPackets; p++) {
            int len = (p % 40) + 10;
            byte[] pkt = new byte[len];
            for (int j = 0; j < len; j++) {
                pkt[j] = (byte) ((p * 31 + j) & 0xff);
            }
            allPackets.add(pkt);
        }

        SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
        List<PacketCodec.EncryptedChunk> firstChunks = new ArrayList<>();
        List<PacketCodec.EncryptedChunk> secondChunks = new ArrayList<>();

        int chunkIndex = 0;
        for (int start = 0; start < totalPackets; start += packetsPerChunk) {
            int end = Math.min(totalPackets, start + packetsPerChunk);
            List<byte[]> audio = allPackets.subList(start, end);
            List<byte[]> preRoll = chunkIndex == 0
                ? List.of()
                : allPackets.subList(Math.max(0, start - preRollPackets), start);

            PacketCodec.EncryptedChunk enc = PacketCodec.encryptChunk(
                keySpec, jobId, salt, chunkIndex, preRoll, audio
            );
            if (chunkIndex < 2) {
                firstChunks.add(enc);
            } else {
                secondChunks.add(enc);
            }
            chunkIndex++;
        }

        byte[] firstPacket = PacketCodec.buildPacket(
            PacketCodec.TYPE_FIRST, jobId, salt, chunkMs, preRollPackets, 0, 0, firstChunks
        );
        byte[] secondPacket = PacketCodec.buildPacket(
            PacketCodec.TYPE_SECOND, jobId, salt, chunkMs, preRollPackets, 2, chunkIndex, secondChunks
        );
        verifySecondAssembly(jobId, salt, keySpec, chunkMs, preRollPackets);

        Files.write(outDir.resolve("first.wlnk"), firstPacket);
        Files.write(outDir.resolve("second.wlnk"), secondPacket);

        // Also test a short track (< firstMs) where SECOND has chunkCount = 0
        List<PacketCodec.EncryptedChunk> shortFirst = List.of(
            PacketCodec.encryptChunk(keySpec, jobId, salt, 0, List.of(), allPackets.subList(0, 50))
        );
        byte[] shortFirstPacket = PacketCodec.buildPacket(
            PacketCodec.TYPE_FIRST, jobId, salt, chunkMs, preRollPackets, 0, 1, shortFirst
        );
        byte[] shortSecondPacket = PacketCodec.buildPacket(
            PacketCodec.TYPE_SECOND, jobId, salt, chunkMs, preRollPackets, 2, 1, List.of()
        );
        Files.write(outDir.resolve("short_first.wlnk"), shortFirstPacket);
        Files.write(outDir.resolve("short_second.wlnk"), shortSecondPacket);

        String keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        String meta = String.format(
            "{\"key\":\"%s\",\"chunkMs\":%d,\"preRollPackets\":%d,\"totalPackets\":%d,\"durationMs\":%d}",
            keyB64, chunkMs, preRollPackets, totalPackets, totalPackets * 20
        );
        Files.writeString(outDir.resolve("meta.json"), meta, StandardCharsets.UTF_8);
        System.out.println("RoundtripGen wrote test vectors to " + outDir);
    }

    private static void verifySecondAssembly(
        byte[] jobId, byte[] salt, SecretKeySpec key, int chunkMs, int preRollPackets
    ) throws Exception {
        PrepareJob job = new PrepareJob("assembly", jobId, salt, 20000, 10000, chunkMs, chunkMs, preRollPackets, 60);
        List<PacketCodec.EncryptedChunk> chunks = List.of(
            PacketCodec.encryptChunk(key, jobId, salt, 2, List.of(), List.of(new byte[] {1})),
            PacketCodec.encryptChunk(key, jobId, salt, 3, List.of(), List.of(new byte[] {2, 3}))
        );
        for (int i = 0; i < chunks.size(); i++) {
            job.segments.add(PacketCodec.buildPacket(
                PacketCodec.TYPE_SECOND, jobId, salt, chunkMs, preRollPackets, 2 + i, 0, List.of(chunks.get(i))
            ));
        }
        if (job.buildSecondPacket() != null) {
            throw new AssertionError("SECOND became available before encoding completed");
        }
        job.totalChunks = 4;
        job.state = PrepareJob.State.DONE;
        long storedBytes = job.getBytesStored();
        byte[] expected = PacketCodec.buildPacket(
            PacketCodec.TYPE_SECOND, jobId, salt, chunkMs, preRollPackets, 2, 4, chunks
        );
        if (!java.util.Arrays.equals(expected, job.buildSecondPacket()) || job.getBytesStored() != storedBytes) {
            throw new AssertionError("On-demand SECOND must match the original format without adding stored bytes");
        }
        var accessTime = job.createdAt.plusSeconds(59);
        if (!job.isAvailable(accessTime, true) || !job.expiresAt.equals(accessTime.plusSeconds(60))) {
            throw new AssertionError("A packet request must extend the idle lifetime");
        }
        if (!job.isAvailable(accessTime.plusSeconds(59), false)
            || job.isAvailable(accessTime.plusSeconds(60), true)) {
            throw new AssertionError("Status reads must not renew expired jobs");
        }
    }

    private static void runPushSecurityChecks() throws Exception {
        WeblinkConfig disabledCfg = new WeblinkConfig(
            10000, 5000, 15000, 3, 3600000, 600, 256, 4, "", "", "secret", "", -1
        );
        PushClient disabledClient = new PushClient(disabledCfg);
        assertMsg(disabledClient.validateTargetUrl("https://example.com/hook"), "disabled");

        WeblinkConfig allowCfg = new WeblinkConfig(
            10000, 5000, 15000, 3, 3600000, 600, 256, 4, "", "allowed.example.com", "mysecret", "", -1
        );
        PushClient client = new PushClient(allowCfg);
        assertMsg(client.validateTargetUrl("http://allowed.example.com/hook"), "HTTPS");
        assertMsg(client.validateTargetUrl("https://evil.example.com/hook"), "allowlist");

        String[] disallowed = {
            "127.0.0.1", "10.0.0.1", "192.168.1.1", "172.16.0.1",
            "169.254.169.254", "100.64.0.1", "::1", "fc00::1"
        };
        for (String ip : disallowed) {
            InetAddress addr = InetAddress.getByName(ip);
            if (!PushClient.isDisallowedAddress(addr)) {
                throw new AssertionError("Expected disallowed IP: " + ip);
            }
        }
        if (PushClient.isDisallowedAddress(InetAddress.getByName("93.184.216.34"))) {
            throw new AssertionError("Public IP should be allowed");
        }
        String hmac = PushClient.hmacSha256Hex("mysecret", "hello".getBytes(StandardCharsets.UTF_8));
        if (hmac.length() != 64) {
            throw new AssertionError("Unexpected HMAC length");
        }
        System.out.println("PushClient security checks passed.");
    }

    private static void assertMsg(String actual, String expectedSub) {
        if (actual == null || !actual.contains(expectedSub)) {
            throw new AssertionError("Expected message containing '" + expectedSub + "' but got: " + actual);
        }
    }
}
