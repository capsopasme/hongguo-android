package com.hongguo.api.playback;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import static org.junit.Assert.*;

public final class DevicePlaybackV5Test {
    private static String gunzip(byte[] body) throws Exception {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Test public void playerV1UsesTheCurrentProfileAndRealDeviceSignature() throws Exception {
        DevicePlaybackV5.Request request = DevicePlaybackV5.request(DevicePlaybackV5.PLAYER_V1,
                "7300000000000000001", "1234567890", "9876543210", "cdid-fixture", 1_800_000_000_000L);
        assertTrue(request.url.startsWith(DevicePlaybackV5.PLAYER_V1 + "?aid=8662&app_name=novelread&version_code=74532&version_name=7.4.5.32"));
        assertTrue(request.url.contains("&device_id=1234567890&_rticket="));
        String query = request.url.substring(request.url.indexOf('?') + 1);
        assertEquals(12, DeviceSignerV5.branchClass(query, request.body, 1_800_000_000L));
        assertEquals("1800000000", request.headers.get("x-khronos"));
        assertNotNull(request.headers.get("x-medusa"));
        assertNotNull(request.headers.get("x-helios"));
        assertTrue(request.headers.get("User-Agent").startsWith("com.phoenix.read/74532 "));
        assertEquals("gzip", request.headers.get("Content-Encoding"));
        String body = gunzip(request.body);
        assertTrue(body.contains("\"device_level\":1"));
        assertTrue(body.contains("\"mixed_video_id_map\":{\"1004\":[\"7300000000000000001\"]}"));
        assertTrue(body.endsWith("\"dr_scene\":\"player\"}"));
    }

    @Test public void preloadUsesDeviceLevelFourAndRejectsUnknownInput() throws Exception {
        String body = gunzip(DevicePlaybackV5.request(DevicePlaybackV5.PRELOAD_V1_BACKUP,
                "1", "2", "3", "c", 1_800_000_000_000L).body);
        assertTrue(body.contains("\"device_level\":4"));
        assertTrue(body.contains("\"dr_scene\":\"preload\""));
        try { DevicePlaybackV5.request("https://example.invalid/", "1", "2", "3", "c", 0); fail(); }
        catch (IllegalArgumentException expected) { }
        try { DevicePlaybackV5.request(DevicePlaybackV5.PLAYER_V1, "1\"]", "2", "3", "c", 0); fail(); }
        catch (IllegalArgumentException expected) { }
    }
}
