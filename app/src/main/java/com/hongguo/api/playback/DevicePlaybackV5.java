// SPDX-License-Identifier: GPL-3.0-only
// Request shapes follow capsopasme/hongguo-android-cast RegisteredPlaybackModel (playerV1 / preloadV1, 2026-12-03).
package com.hongguo.api.playback;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Playback model requests in the current official app profile: 7.4.5.32 with the real-device Medusa layout
 * (field 21 = 369). The platform answers the older 7.4.3.32 / field 21 = 312 shapes with empty 200s since
 * 2026-12-02, which pushed playback onto the low-resolution web guest file. These routes run first; the older
 * routes stay behind them as fallbacks.
 */
public final class DevicePlaybackV5 {
    private DevicePlaybackV5() {}

    public static final int VERSION_CODE = 74532;
    public static final String VERSION_NAME = "7.4.5.32";

    public static final String PLAYER_V1 = DeviceSignerV5.PLAYER_V1_API;
    public static final String PRELOAD_V1 = DeviceSignerV5.PRELOAD_V1_API;
    public static final String PRELOAD_V1_BACKUP = DeviceSignerV5.PRELOAD_V1_BACKUP_API;

    /** A signed request: send exactly this URL, these headers and this body. */
    public static final class Request {
        public final String url;
        public final Map<String, String> headers;
        public final byte[] body;
        Request(String url, Map<String, String> headers, byte[] body) {
            this.url = url; this.headers = Collections.unmodifiableMap(headers); this.body = body;
        }
    }

    /** Device query of the 7.4.5.32 profile, in the official order; the identity comes from device registration. */
    static Map<String, String> query(String deviceId, String iid, String cdid) {
        String code = Integer.toString(VERSION_CODE);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("aid", "8662"); query.put("app_name", "novelread");
        query.put("version_code", code); query.put("version_name", VERSION_NAME);
        query.put("update_version_code", code); query.put("manifest_version_code", code);
        query.put("os", "android"); query.put("ssmix", "a");
        query.put("channel", "update_64"); query.put("device_platform", "android");
        query.put("device_type", "25053RT47C"); query.put("device_brand", "Redmi");
        query.put("os_version", "16"); query.put("os_api", "36");
        query.put("ac", "wifi"); query.put("language", "zh");
        query.put("host_abi", "arm64-v8a");
        query.put("iid", iid);
        query.put("cdid", cdid);
        query.put("device_id", deviceId);
        return query;
    }

    /**
     * player/v1 POST (dr_scene player, device_level 1) or preload/v1 POST (dr_scene preload, device_level 4),
     * both signed with the real-device Medusa layout.
     */
    public static Request request(String endpoint, String vid, String deviceId, String iid, String cdid, long now)
            throws IOException {
        for (String id : new String[]{vid, deviceId, iid})
            if (id == null || !id.matches("[0-9]{1,30}")) throw new IllegalArgumentException("播放请求编号无效");
        if (cdid == null || cdid.isEmpty()) throw new IllegalArgumentException("播放请求设备信息无效");
        boolean player = PLAYER_V1.equals(endpoint);
        if (!player && !PRELOAD_V1.equals(endpoint) && !PRELOAD_V1_BACKUP.equals(endpoint))
            throw new IllegalArgumentException("未知的播放接口");
        String payload = "{\"biz_param\":{\"detail_page_version\":0,\"device_level\":" + (player ? 1 : 4)
                + ",\"disable_digg_stat\":false,\"disable_video_relate_book\":false,\"need_all_video_definition\":true,"
                + "\"need_mp4_align\":false,\"use_os_player\":false,\"use_server_dns\":false,\"video_platform\":1024},"
                + "\"mixed_video_id_map\":{\"1004\":[\"" + vid + "\"]},\"dr_scene\":\"" + (player ? "player" : "preload") + "\"}";
        byte[] body = gzip(payload.getBytes(StandardCharsets.UTF_8));
        DeviceSignerV5.Request signed = DeviceSignerV5.signPlayback(endpoint, query(deviceId, iid, cdid), body, now,
                DeviceSignerV5.DEVICE_FIELD21, true, DeviceSignerV5.FLAGS_ZERO);
        Map<String, String> headers = new LinkedHashMap<>(signed.headers);
        headers.put("User-Agent", DeviceSignerV5.cronetUserAgent(VERSION_CODE));
        headers.put("Accept", "application/json; charset=utf-8,application/x-protobuf");
        headers.put("x-xs-from-web", "0");
        headers.put("Content-Encoding", "gzip");
        return new Request(signed.url, headers, signed.body);
    }

    private static byte[] gzip(byte[] value) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) { gzip.write(value); }
        return output.toByteArray();
    }
}
